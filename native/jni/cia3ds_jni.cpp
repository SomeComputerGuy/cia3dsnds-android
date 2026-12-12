#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <cinttypes>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdarg>
#include <dirent.h>
#include <fcntl.h>
#include <fstream>
#include <memory>
#include <regex>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <sys/types.h>
#include <thread>
#include <unistd.h>
#include <vector>

extern "C" {
#include "ncch_flags.h"
#include "aes_armv8.h"
int makerom_main(int argc, char *argv[]);
}

#include "mbedtls/aesni.h"

#include "argv.h"
#include "cancel_flag.h"
#include "copy_file.h"
#include "io_util.h"
#include "jni_util.h"
#include "metadata_sniff.h"
#include "ncsd_header.h"
#include "stdout_capture.h"

int ctrtool_main(int argc, char *argv[], char *envp[]);

#define LOG_TAG "cia3ds-jni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Defined here, declared in cancel_flag.h so nds_jni.cpp can poll the
 * same flag and take the same process mutex (nativeCancel sets the
 * flag). */
std::atomic<bool> g_cancel{false};
std::mutex g_process_mutex;

namespace {

enum class CiaKind {
    Game = 0,
    Demo = 1,
    System = 2,
    DLC = 3,
    Patch = 4,
    TWL = 5,
    Unknown = 6,
};

struct CiaInfo {
    std::string title_id;
    std::string title_version;
    bool already_decrypted = false;
    bool is_3ds = false;
    /* The sniff's NCCH seed-crypto need (SniffedMetadata::needs_seed:
     * 1/0/-1), carried out of whichever sniff filled this struct so
     * the seed gate need not sniff the same input again. Stays -1
     * (unknown) when no sniff settled it (the ctrtool --info text
     * fallback below reads no NCCH header flags). */
    int needs_seed = -1;
    CiaKind kind = CiaKind::Unknown;
    int info_rc = 0;
};

/* DSiWare (TWL) titles carry bit 47 of the title id
 * (is_twl_title_id in metadata_sniff.h, the same test sniffing
 * and ctrtool use). */
bool is_twl_title_id_hex(const std::string &title_id_hex) {
    if (title_id_hex.size() < 16) return false;
    return is_twl_title_id(strtoull(title_id_hex.c_str(), nullptr, 16));
}

/* Whether the bundled seeddb.bin carries title_id (hex), in the
 * format ctrtool's KeyBagInitializer::importSeedDb parses
 * (ctrtool/src/KeyBag.h:110-123, KeyBag.cpp:881-925): u32 LE entry
 * count, 12 pad bytes, then count entries of u64 LE title id +
 * 16-byte seed + 8 pad (0x20 stride). Like importSeedDb (the size
 * check at KeyBag.cpp:912, the one bulk pullData of all entries at
 * :918), the file is size-checked against the header count and read
 * in a single transfer, then scanned in memory. Any read or format
 * failure answers false, leaving the CDN fallback to decide. */
bool seeddb_contains(const std::string &seeddb_path,
                     const std::string &title_id_hex) {
    uint64_t want = strtoull(title_id_hex.c_str(), nullptr, 16);
    int fd = open(seeddb_path.c_str(), O_RDONLY | O_LARGEFILE);
    if (fd < 0) return false;
    bool found = false;
    struct stat st;
    uint8_t hdr[16];
    if (fstat(fd, &st) == 0 && st.st_size >= (off_t)sizeof(hdr)
        && pread_full(fd, hdr, sizeof(hdr), 0)) {
        uint32_t count = rd_u32_le(hdr);
        uint64_t entries_size = (uint64_t)count * 32;
        if ((uint64_t)st.st_size >= sizeof(hdr) + entries_size) {
            std::vector<uint8_t> entries((size_t)entries_size);
            if (entries_size == 0
                || pread_full(fd, entries.data(), entries.size(),
                              sizeof(hdr))) {
                for (uint32_t i = 0; i < count && !found; ++i) {
                    const uint8_t *id = entries.data() + (size_t)i * 32;
                    uint64_t v = 0;
                    for (int b = 0; b < 8; ++b) {
                        v |= (uint64_t)id[b] << (b * 8);
                    }
                    found = (v == want);
                }
            }
        }
    }
    close(fd);
    return found;
}

/* The one CDN-seed fetch, shared by the decrypt and preview entry
 * points, gated the way ctrtool's NcchProcess uses seeds
 * (ctrtool/src/NcchProcess.cpp:349-364): a seed is consulted only
 * when the NCCH carries OtherFlag_SeededAesKeyY, and the bundled
 * seeddb -- always passed as --seeddb= -- is looked up first, the
 * --seed= CDN value being only the fallback when the title is not
 * in it. So the CDN is asked only when the title needs a seed
 * (needs_seed != 0; see SniffedMetadata) and seeddb.bin lacks it.
 * When needs_seed is unknown (-1: the NCCH header could not be
 * read, even header-only-decrypted for a TMD-encrypted content 0),
 * the seeddb lookup alone decides. One line names the source ctrtool
 * will really use; preview passes nullptr and calls it bare. */
std::string fetch_cdn_seed_hex(const SeedFetcher &fetcher, const Log *sink,
                               const std::string &title_id,
                               bool already_decrypted, int needs_seed,
                               const std::string &seeddb_path) {
    if (title_id.empty()) return "";
    if (already_decrypted || needs_seed == 0) {
        if (sink) sink->emit("seed: not needed");
        return "";
    }
    if (seeddb_contains(seeddb_path, title_id)) {
        if (sink) sink->emit("seed: from bundled seeddb.bin");
        return "";
    }
    if (!fetcher.callback) {
        if (sink) sink->emit("seed: none found (offline / not on CDN)");
        return "";
    }
    std::string raw = fetcher.fetch(title_id);
    if (raw.size() != 16) {
        if (sink) sink->emit("seed: none found (offline / not on CDN)");
        return "";
    }
    char buf[33];
    for (size_t i = 0; i < 16; ++i) {
        snprintf(buf + i * 2, 3, "%02x", (unsigned char)raw[i]);
    }
    buf[32] = '\0';
    if (sink) sink->emit("seed: from CDN");
    return buf;
}

CiaKind classify_kind(const std::string &title_id_hex) {
    if (title_id_hex.size() < 8) return CiaKind::Unknown;
    std::string hi = title_id_hex.substr(0, 8);
    for (auto &c : hi) c = (char)tolower(c);
    if (hi == "00040000") return CiaKind::Game;
    if (hi == "00040002") return CiaKind::Demo;
    if (hi == "0004000e") return CiaKind::Patch;
    if (hi == "0004008c") return CiaKind::DLC;
    if (hi == "00040010" || hi == "0004001b" || hi == "00040030"
        || hi == "0004009b" || hi == "000400db" || hi == "00040130"
        || hi == "00040138") return CiaKind::System;
    if (is_twl_title_id_hex(title_id_hex))
        return CiaKind::TWL;
    return CiaKind::Unknown;
}

/* The container the decrypt pipeline produces for a requested
 * output: an NCSD when CCI/3DS output is wanted and either the
 * input already is an NCSD (the streaming rebuild below preserves
 * its layout) or the title is a Game (the makerom rebuild, which
 * keeps a CIA -- with a warning -- for every other kind). One rule
 * shared by the rebuild choices and the already-decrypted no-op
 * check, so the produced container cannot disagree with the
 * container that check compares the input against. */
bool produced_is_ncsd(bool wantCci, bool is_3ds_input, CiaKind kind) {
    if (!wantCci) return false;
    if (is_3ds_input) return true;
    return kind == CiaKind::Game;
}

CiaInfo run_ctrtool_info(const std::string &input_path,
                         const std::string &seeddb_path,
                         const std::string &capture_path,
                         const LogSink &sink) {
    CiaInfo out;
    /* The staged input is a regular file (or a /proc/self/fd path to
     * one), so the binary sniff that failed on the picked fd -- a
     * pipe cannot be pread -- can just run again here and read the
     * title/version/crypto/NCSD fields from the formats directly.
     * That is the metadata of record when it succeeds (the regular
     * fd path never runs ctrtool --info either), so the full
     * in-process ctrtool --info below runs only as the fallback
     * for inputs the sniff does not parse (e.g. a bare NCCH). */
    SniffedMetadata sniffed;
    bool sniffed_ok = false;
    {
        FdGuard staged_fd;
        staged_fd.fd = open(input_path.c_str(), O_RDONLY | O_LARGEFILE);
        if (staged_fd.fd >= 0) {
            sniffed_ok = sniff_metadata_from_fd(staged_fd.fd, sniffed)
                      && sniffed.valid;
        }
    }
    if (sniffed_ok) {
        out.title_id = sniffed.title_id;
        out.title_version = sniffed.title_version;
        out.already_decrypted = sniffed.already_decrypted;
        out.is_3ds = sniffed.is_3ds;
        out.needs_seed = sniffed.needs_seed;
        out.kind = classify_kind(out.title_id);
        return out;
    }

    sink.emitf("$ ctrtool --info --seeddb=%s %s",
               seeddb_path.c_str(), input_path.c_str());
    StdoutCapture cap(capture_path);
    Argv argv({"ctrtool", "--info", "--seeddb=" + seeddb_path, input_path});
    char *empty_envp[] = {nullptr};
    int rc = ctrtool_main(argv.size(), argv.data(), empty_envp);
    std::string text = cap.read();
    sink.emitBlock(text);
    sink.emitf("[ctrtool --info exit=%d]", rc);
    out.info_rc = rc;

    // ctrtool prints "TitleId:" (CIA/CCI) or "Title id:" (bare NCCH).
    std::regex tid_re(R"(Title\s*[iI][dD]\s*:\s*([0-9a-fA-F]{16}))");
    std::smatch m;
    if (std::regex_search(text, m, tid_re)) {
        out.title_id = m[1].str();
        out.kind = classify_kind(out.title_id);
    }
    // "TitleVersion:  1.2.3 (1234)" (CIA) or "... (v1234)" (CCI): the
    // parenthesised decimal is the version makerom's -ver takes.
    std::regex ver_re(R"(TitleVersion\s*:[^\n(]*\(v?(\d+)\))");
    if (std::regex_search(text, m, ver_re)) {
        out.title_version = m[1].str();
    }
    /* No TitleVersion line (a bare NCCH prints none): leave the
     * version empty rather than inventing "0" -- the -ver gate
     * below passes a version only when one was actually read, so
     * makerom keeps its exheader-remaster default otherwise. */
    // NCCH prints "Crypto Key ... None" when no encryption is used
    // ("Secure (n)" / "Fixed (...)" otherwise); a CCI's CryptoType
    // line (Secure0/1/2, FixedKey) always describes encryption.
    std::regex ct_re(R"(Crypto\s+Key\s+None)");
    if (std::regex_search(text, m, ct_re)) {
        out.already_decrypted = true;
    }
    // A CCI prints "Header: ... NCSD" (a bare NCCH prints NCCH);
    // there is no "NCSD:" line.
    std::regex ncsd_re(R"(Header:\s+NCSD\b)");
    if (std::regex_search(text, m, ncsd_re)) {
        out.is_3ds = true;
    }
    return out;
}

struct Partition {
    std::string path;
    int slot;
    uint32_t content_id;
    /* NCSD carve only: the partition's offset and size in the source
     * image, stored at carve time so the NCSD rebuild streams back
     * into the same slots without re-parsing the NCSD header. Zero
     * for ctrtool-extracted (CIA) partitions. */
    uint64_t offset = 0;
    uint64_t size = 0;
    /* The first 0x200 bytes of the carved partition (signature plus
     * NCCH header), read once at carve time for the update-CFA test
     * and kept so read_ncch_regions does not read them again. Valid
     * only when ncch_header_valid (the carve read it; partitions
     * extracted by ctrtool never set it). */
    uint8_t ncch_header[0x200] = {};
    bool ncch_header_valid = false;
};

/* makerom's IsUpdateCfa test (makerom/src/ncch.c) on a partition's
 * first 0x200 bytes (signature plus NCCH header, as read once by the
 * carve): the NCCH content type is flags[5] >> 2 (byte 0x18D;
 * ncch_content_bitmask in makerom/src/ncch.h), 1 = SystemUpdate,
 * 5 = ExtendedSystemUpdate. Bytes that are not an NCCH header are
 * not an update CFA. */
bool partition_is_update_cfa(const uint8_t *hdr) {
    if (memcmp(hdr + 0x100, "NCCH", 4) != 0) return false;
    uint8_t content_type = hdr[0x18D] >> 2;
    return content_type == 1 || content_type == 5;
}

bool carve_ncsd_partitions(const std::string &input_path,
                           const std::string &contents_dir,
                           std::vector<Partition> &out,
                           bool skip_update_cfa,
                           const LogSink *sink = nullptr,
                           const CopyOptions &opts = {}) {
    int fd = open(input_path.c_str(), O_RDONLY | O_LARGEFILE);
    if (fd < 0) return false;
    uint8_t hdr[0x100];
    NcsdHeader ncsd;
    if (!pread_full(fd, hdr, sizeof(hdr), 0x100) || !parse_ncsd_header(hdr, ncsd)) {
        close(fd);
        return false;
    }
    bool any = false;
    bool failed = false;
    for (int i = 0; i < 8; ++i) {
        uint32_t blk_off  = ncsd.partitions[i].offset_blocks;
        uint32_t blk_size = ncsd.partitions[i].size_blocks;
        if (blk_size == 0) continue;
        uint64_t off = (uint64_t)blk_off * ncsd.block_size;
        uint64_t len = (uint64_t)blk_size * ncsd.block_size;
        /* The partition's NCCH header, read once here: the
         * update-CFA test below consumes it, and it is stored on
         * the Partition for read_ncch_regions. A failed read leaves
         * it invalid (not an update CFA, and the region pass reads
         * the carved file again). */
        uint8_t ncch_hdr[0x200];
        bool ncch_hdr_ok = pread_full(fd, ncch_hdr, sizeof(ncch_hdr), (off_t)off);
        /* System-update CFAs belong to the NCSD layout, not to a CIA:
         * makerom's own CCI->CIA conversion drops them (cia.c
         * IsUpdateCfa test), but its -i path does not, so a CIA-bound
         * carve must not copy, decrypt or pass them on (tens to
         * hundreds of MiB of bloat as a bogus content). The NCSD
         * rebuild keeps every partition, so it never skips. */
        if (skip_update_cfa && ncch_hdr_ok && partition_is_update_cfa(ncch_hdr)) {
            if (sink) sink->emitf("skipping system-update partition in slot %d (%llu bytes): not part of a CIA",
                                  i, (unsigned long long)len);
            continue;
        }
        char name[32];
        snprintf(name, sizeof(name), "c.%04x.%08x", i, i);
        std::string dst = contents_dir + "/" + name;
        CopyOutcome copy_out;
        if (!copy_range_to_path(fd, off, len, dst, copy_out, opts)) { failed = true; break; }
        Partition p;
        p.path = dst;
        p.slot = i;
        p.content_id = (uint32_t)i;
        p.offset = off;
        p.size = len;
        if (ncch_hdr_ok) {
            memcpy(p.ncch_header, ncch_hdr, sizeof(p.ncch_header));
            p.ncch_header_valid = true;
        }
        out.push_back(std::move(p));
        any = true;
    }
    close(fd);
    return any && !failed;
}

// Rebuilding an NCSD via makerom first creates a CIA and then loads that whole
// multi-gigabyte file into memory for CIA-to-CCI conversion. That is not viable
// on Android. The decrypted partitions have exactly the same sizes as the
// originals, so preserve the source NCSD byte-for-byte and stream each updated
// partition back into its original slot instead. Segments go through the
// shared copy helper's range copy (pread from the source files opened here,
// sequential writes to the caller's fd, which is never seeked or truncated
// here so a pipe-backed SAF output works), accumulate into `out` (total preset
// to the NCSD size), and the finished final output is flushed once at the end.
bool stream_rebuilt_ncsd_to_fd(const std::string &input_path,
                               const std::vector<Partition> &partitions,
                               int out_fd, CopyOutcome &out,
                               const CopyOptions &opts = {}) {
    out = CopyOutcome{};
    int src_fd = open(input_path.c_str(), O_RDONLY | O_LARGEFILE | O_CLOEXEC);
    if (src_fd < 0) {
        out.error = errno;
        out.phase = CopyPhase::Open;
        return false;
    }

    struct stat src_st{};
    /* Only the total size comes from the source here: each
     * partition's offset and size were stored at carve time (the
     * carve already validated them against the same NCSD header),
     * so the header is not parsed a second time. */
    if (fstat(src_fd, &src_st) != 0 || src_st.st_size < 0x200) {
        out.error = EIO;
        out.phase = CopyPhase::Read;
        close(src_fd);
        return false;
    }
    out.total = (uint64_t)src_st.st_size;

    struct Region {
        uint64_t offset;
        uint64_t size;
        const Partition *partition;
    };
    std::vector<Region> regions;
    for (const auto &partition : partitions) {
        uint64_t offset = partition.offset;
        uint64_t size = partition.size;
        if (size == 0 || offset > out.total || size > out.total - offset) {
            out.error = EIO;
            out.phase = CopyPhase::Read;
            close(src_fd);
            return false;
        }
        regions.push_back({offset, size, &partition});
    }
    std::sort(regions.begin(), regions.end(),
              [](const Region &a, const Region &b) {
                  return a.offset < b.offset;
              });

    uint64_t cursor = 0;
    bool ok = true;
    for (const auto &region : regions) {
        if (region.offset < cursor) {
            out.error = EIO;
            out.phase = CopyPhase::Read;
            ok = false;
            break;
        }
        ok = copy_range_to_fd(src_fd, cursor, region.offset - cursor, out_fd,
                              out, opts);
        if (!ok) break;
        int part_fd = open(region.partition->path.c_str(),
                           O_RDONLY | O_LARGEFILE | O_CLOEXEC);
        if (part_fd < 0) {
            out.error = errno;
            out.phase = CopyPhase::Open;
            ok = false;
            break;
        }
        struct stat part_st{};
        if (fstat(part_fd, &part_st) != 0
            || (uint64_t)part_st.st_size != region.size) {
            out.error = EIO;
            out.phase = CopyPhase::Read;
            close(part_fd);
            ok = false;
            break;
        }
        ok = copy_range_to_fd(part_fd, 0, region.size, out_fd, out, opts);
        close(part_fd);
        if (!ok) break;
        cursor = region.offset + region.size;
    }
    if (ok) {
        ok = copy_range_to_fd(src_fd, cursor, out.total - cursor, out_fd, out, opts);
    }
    close(src_fd);
    if (!ok) {
        out.ok = false;
        return false;
    }
    if (out.copied != out.total) {
        out.error = EIO;
        out.phase = CopyPhase::Read;
        out.ok = false;
        return false;
    }
    return copy_flush_fd(out_fd, out);
}

bool splice_region(const std::string &part_path,
                   uint64_t dst_offset,
                   const std::string &src_path,
                   const CopyOptions &opts = {}) {
    int src = open(src_path.c_str(), O_RDONLY | O_LARGEFILE | O_CLOEXEC);
    if (src < 0) return false;
    int dst = open(part_path.c_str(), O_WRONLY | O_LARGEFILE | O_CLOEXEC);
    if (dst < 0) { close(src); return false; }
    /* Scratch partition file we own: position it at the splice offset,
     * then stream sequentially (the shared helper never seeks its
     * destination). No flush: the file lives in the work dir and is
     * deleted with it. */
    if (lseek(dst, (off_t)dst_offset, SEEK_SET) == (off_t)-1) {
        close(src); close(dst); return false;
    }
    CopyOutcome out;
    bool ok = copy_fd_to_fd(src, dst, out, opts);
    close(src);
    close(dst);
    return ok;
}

struct NcchRegions {
    uint64_t exhdr_off, exhdr_size;
    uint64_t exefs_off, exefs_size;
    uint64_t romfs_off, romfs_size;
    char hdr_hex_0[33];
    char hdr_hex_100[33];
};

bool read_ncch_regions(const Partition &part, NcchRegions &out) {
    /* The carve already read this partition's first 0x200 bytes for
     * the update-CFA test and stored them on the Partition; reuse
     * them instead of reading the carved file a second time. */
    uint8_t hdr_storage[0x200];
    const uint8_t *hdr = part.ncch_header;
    if (!part.ncch_header_valid) {
        FILE *f = fopen(part.path.c_str(), "rb");
        if (!f) return false;
        size_t got = fread(hdr_storage, 1, sizeof(hdr_storage), f);
        fclose(f);
        if (got != sizeof(hdr_storage)) return false;
        hdr = hdr_storage;
    }
    auto rd_u32 = [&](size_t off) -> uint32_t {
        return rd_u32_le(hdr + off);
    };
    uint32_t exhdr_size_field = rd_u32(0x180);
    uint32_t exefs_blk_off    = rd_u32(0x1A0);
    uint32_t exefs_blk_size   = rd_u32(0x1A4);
    uint32_t romfs_blk_off    = rd_u32(0x1B0);
    uint32_t romfs_blk_size   = rd_u32(0x1B4);
    out.exhdr_off  = 0x200;
    out.exhdr_size = exhdr_size_field;
    out.exefs_off  = (uint64_t)exefs_blk_off * 0x200ULL;
    out.exefs_size = (uint64_t)exefs_blk_size * 0x200ULL;
    out.romfs_off  = (uint64_t)romfs_blk_off * 0x200ULL;
    out.romfs_size = (uint64_t)romfs_blk_size * 0x200ULL;
    for (int i = 0; i < 16; ++i) {
        snprintf(&out.hdr_hex_0[i*2], 3, "%02x", hdr[i]);
        snprintf(&out.hdr_hex_100[i*2], 3, "%02x", hdr[0x100 + i]);
    }
    out.hdr_hex_0[32] = '\0';
    out.hdr_hex_100[32] = '\0';
    return true;
}

bool list_extracted_partitions(const std::string &dir_path,
                               std::vector<Partition> &out) {
    DIR *d = opendir(dir_path.c_str());
    if (!d) return false;
    struct dirent *e;
    std::regex re(R"(^c\.([0-9a-fA-F]{4})\.([0-9a-fA-F]{8})$)");
    while ((e = readdir(d)) != nullptr) {
        std::string name = e->d_name;
        if (name == "." || name == "..") continue;
        std::smatch m;
        if (!std::regex_match(name, m, re)) continue;
        Partition p;
        p.path = dir_path + "/" + name;
        p.slot = std::stoi(m[1].str(), nullptr, 16);
        p.content_id = (uint32_t)std::stoul(m[2].str(), nullptr, 16);
        out.push_back(std::move(p));
    }
    closedir(d);
    std::sort(out.begin(), out.end(),
              [](const Partition &a, const Partition &b) { return a.slot < b.slot; });
    return !out.empty();
}

const char *kind_to_suffix(CiaKind k) {
    switch (k) {
        case CiaKind::Game: return "Game";
        case CiaKind::Demo: return "Demo";
        case CiaKind::System: return "System";
        case CiaKind::DLC: return "DLC";
        case CiaKind::Patch: return "Patch";
        case CiaKind::TWL: return "TWL";
        default: return "Unknown";
    }
}

/* Fill the sniff fields PreviewResult and CiaProfileResult share
 * (kind, alreadyDecrypted, isNcsd) from one sniff: nativePreview
 * and nativeCiaProfile both build their result objects this way,
 * so the field ids are looked up (and null-checked) exactly once
 * here instead of in two copies that drift apart. */
void fill_sniff_fields(JNIEnv *env, jclass cls, jobject result,
                       const SniffedMetadata &sniffed, CiaKind kind) {
    jfieldID fk = env->GetFieldID(cls, "kind", "Ljava/lang/String;");
    if (fk) {
        jstring js = env->NewStringUTF(kind_to_suffix(kind));
        env->SetObjectField(result, fk, js);
        env->DeleteLocalRef(js);
    }
    if (sniffed.already_decrypted) {
        jfieldID fa = env->GetFieldID(cls, "alreadyDecrypted", "Z");
        if (fa) env->SetBooleanField(result, fa, JNI_TRUE);
    }
    if (sniffed.is_3ds) {
        jfieldID fn = env->GetFieldID(cls, "isNcsd", "Z");
        if (fn) env->SetBooleanField(result, fn, JNI_TRUE);
    }
}

constexpr size_t kSmdhSize       = 0x36C0;
constexpr size_t kSmdhTitleBase  = 0x08;
constexpr size_t kSmdhTitleStride = 0x200;
constexpr size_t kSmdhShortLen   = 0x40;
constexpr size_t kSmdhLargeIcon  = 0x24C0;
constexpr int    kIconDim        = 48;

std::string smdh_title_utf8(const uint8_t *title_struct) {
    std::string out;
    for (size_t i = 0; i < kSmdhShortLen; ++i) {
        uint32_t c = (uint32_t)title_struct[i * 2] | ((uint32_t)title_struct[i * 2 + 1] << 8);
        if (c == 0) break;
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < kSmdhShortLen) {
            uint32_t lo = (uint32_t)title_struct[(i + 1) * 2]
                        | ((uint32_t)title_struct[(i + 1) * 2 + 1] << 8);
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                c = 0x10000 + ((c - 0xD800) << 10) + (lo - 0xDC00);
                ++i;
            }
        }
        if (c < 0x80) {
            out.push_back((char)c);
        } else if (c < 0x800) {
            out.push_back((char)(0xC0 | (c >> 6)));
            out.push_back((char)(0x80 | (c & 0x3F)));
        } else if (c < 0x10000) {
            out.push_back((char)(0xE0 | (c >> 12)));
            out.push_back((char)(0x80 | ((c >> 6) & 0x3F)));
            out.push_back((char)(0x80 | (c & 0x3F)));
        } else {
            out.push_back((char)(0xF0 | (c >> 18)));
            out.push_back((char)(0x80 | ((c >> 12) & 0x3F)));
            out.push_back((char)(0x80 | ((c >> 6) & 0x3F)));
            out.push_back((char)(0x80 | (c & 0x3F)));
        }
    }
    while (!out.empty() && (out.back() == ' ' || out.back() == '\n' || out.back() == '\r'))
        out.pop_back();
    return out;
}

std::string smdh_best_title(const uint8_t *smdh) {
    static const int order[] = {1, 0, 2, 3, 4, 5, 8, 9, 6, 7, 10, 11};
    for (int lang : order) {
        const uint8_t *t = smdh + kSmdhTitleBase + (size_t)lang * kSmdhTitleStride;
        std::string s = smdh_title_utf8(t);
        if (!s.empty()) return s;
    }
    return "";
}

void smdh_decode_large_icon(const uint8_t *icon, uint8_t *out) {
    constexpr int tile = 8;
    constexpr int tiles_per_row = kIconDim / tile;
    for (int ty = 0; ty < tiles_per_row; ++ty) {
        for (int tx = 0; tx < tiles_per_row; ++tx) {
            for (int py = 0; py < tile; ++py) {
                for (int px = 0; px < tile; ++px) {
                    int morton = 0;
                    for (int b = 0; b < 3; ++b) {
                        morton |= ((px >> b) & 1) << (2 * b);
                        morton |= ((py >> b) & 1) << (2 * b + 1);
                    }
                    int tile_index = (ty * tiles_per_row + tx) * (tile * tile) + morton;
                    uint16_t pix = (uint16_t)icon[tile_index * 2]
                                 | ((uint16_t)icon[tile_index * 2 + 1] << 8);
                    int r5 = (pix >> 11) & 0x1F;
                    int g6 = (pix >> 5) & 0x3F;
                    int b5 = pix & 0x1F;
                    uint8_t r = (uint8_t)((r5 << 3) | (r5 >> 2));
                    uint8_t g = (uint8_t)((g6 << 2) | (g6 >> 4));
                    uint8_t b = (uint8_t)((b5 << 3) | (b5 >> 2));
                    int ox = tx * tile + px;
                    int oy = ty * tile + py;
                    uint8_t *p = out + ((size_t)oy * kIconDim + ox) * 4;
                    p[0] = r; p[1] = g; p[2] = b; p[3] = 0xFF;
                }
            }
        }
    }
}

bool parse_exefs_icon(const std::string &exefs_path,
                      std::string &name_out,
                      std::vector<uint8_t> &icon_out) {
    int fd = open(exefs_path.c_str(), O_RDONLY);
    if (fd < 0) return false;
    uint8_t header[0x200];
    bool ok = pread_full(fd, header, sizeof(header), 0);
    if (!ok) { close(fd); return false; }
    uint64_t icon_off = 0, icon_size = 0;
    bool found = false;
    for (int i = 0; i < 8; ++i) {
        const uint8_t *e = header + i * 0x10;
        char nm[9];
        memcpy(nm, e, 8);
        nm[8] = '\0';
        if (strncmp(nm, "icon", 8) == 0) {
            icon_off  = rd_u32_le(e + 0x08);
            icon_size = rd_u32_le(e + 0x0C);
            found = true;
            break;
        }
    }
    if (!found || icon_size < kSmdhSize) { close(fd); return false; }
    std::vector<uint8_t> smdh(kSmdhSize);
    ok = pread_full(fd, smdh.data(), kSmdhSize, 0x200 + icon_off);
    close(fd);
    if (!ok) return false;
    if (memcmp(smdh.data(), "SMDH", 4) != 0) return false;
    name_out = smdh_best_title(smdh.data());
    icon_out.assign((size_t)kIconDim * kIconDim * 4, 0);
    smdh_decode_large_icon(smdh.data() + kSmdhLargeIcon, icon_out.data());
    return true;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeDecryptCia(
    JNIEnv *env, jobject /*thiz*/,
    jint inFd, jint outFd,
    jstring jSeedDb, jstring jTmpDir,
    jstring jOriginalName, jboolean wantCci,
    jobject progressCallback,
    jobject logCallback,
    jobject seedFetcherCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    std::string seeddb_path;
    std::string tmp_dir;
    std::string orig_name;
    if (!jstring_to_string(env, jSeedDb, seeddb_path) ||
        !jstring_to_string(env, jTmpDir, tmp_dir) ||
        !jstring_to_string(env, jOriginalName, orig_name)) {
        return 1;
    }

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    SeedFetcher seedFetcher = seed_fetcher(env, seedFetcherCallback);

    sink.emitf("== cia3ds: decrypt %s (wantCci=%d) ==",
               orig_name.c_str(), (int)wantCci);
    /* Name the AES backend actually in use: ARMv8 crypto extensions,
     * AES-NI on x86_64 (mbedtls_aesni_has_support, as aes.c dispatches),
     * or plain software otherwise. */
    const char *aes_backend = "software";
    if (cia3ds_aes_arm_available()) {
        aes_backend = "ARMv8 crypto";
    }
#if defined(MBEDTLS_AESNI_C) && defined(MBEDTLS_HAVE_X86_64)
    else if (mbedtls_aesni_has_support(MBEDTLS_AESNI_AES)) {
        aes_backend = "AES-NI";
    }
#endif
    sink.emitf("aes-backend: %s", aes_backend);

    /* The cancel flag is cleared by Kotlin in runNative, under
     * nativeJobMutex before this call (see nativeClearCancel): a
     * stop pressed while this job waits for g_process_mutex must
     * survive into the poll below, so this entry point never clears
     * it itself after taking the lock. */
    auto cancelled = [&]() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    auto bail_if_cancelled = [&]() -> bool {
        if (!cancelled()) return false;
        sink.emit("Cancelled by user.");
        return true;
    };

    auto emit_workdir_help = [&]() {
        sink.emit("Most common reasons:");
        sink.emit("  - The device is out of free storage.");
        sink.emit("  - The app's cache directory is unwritable.");
        sink.emit("Free up space (or clear the app's cache from Android settings) and try again.");
    };

    std::string work = tmp_dir + "/work";
    WorkGuard work_guard{work};
    if (!prepare_work_dir(tmp_dir, work)) {
        sink.emitf("ERR: cannot create work dir %s", work.c_str());
        emit_workdir_help();
        return 1;
    }

    std::string input_path  = work + "/input.bin";
    std::string output_path = work + "/output.bin";
    std::string contents_dir = work + "/contents";
    std::string log_path = work + "/tool.log";
    std::string input_path_for_tools;
    if (!make_dir_p(contents_dir)) {
        sink.emitf("ERR: cannot create contents dir %s", contents_dir.c_str());
        emit_workdir_help();
        return 1;
    }

    progress.post(2, "Reading metadata");
    SniffedMetadata sniffed;
    bool sniffed_ok = sniff_metadata_from_fd(inFd, sniffed);

    CiaInfo info;
    if (sniffed_ok) {
        info.title_id = sniffed.title_id;
        info.title_version = sniffed.title_version;
        info.already_decrypted = sniffed.already_decrypted;
        info.is_3ds = sniffed.is_3ds;
        info.needs_seed = sniffed.needs_seed;
        info.kind = classify_kind(info.title_id);
        info.info_rc = 0;
        sink.emitf("metadata (sniff): title=%s version=%s kind=%d already=%d is_3ds=%d",
                   info.title_id.c_str(),
                   info.title_version.empty() ? "0" : info.title_version.c_str(),
                   (int)info.kind, (int)info.already_decrypted, (int)info.is_3ds);
        sink.emitf("META: title_id=%s", info.title_id.c_str());
        sink.emitf("META: kind=%s", kind_to_suffix(info.kind));
        sink.emitf("META: version=%s",
                   info.title_version.empty() ? "0" : info.title_version.c_str());
    }

    /* A DSiWare (TWL) CIA holds an SRL, not NCCH partitions: it is
     * handled by the NDS path (nativeProcessNds extracts the title
     * and decrypts/trims it like a cart dump). Never send it down
     * the NCCH pipeline below. Refused here with its own code (25),
     * not the NDS path's 24: nothing was attempted on this path, so
     * the user is told to use the DS path, not that extraction
     * failed. */
    if (sniffed_ok && sniffed.is_twl_cia) {
        sink.emit("ERR: this is a DSiWare CIA; it is decrypted as a DS/DSi title, not as a 3DS title.");
        return 25;
    }

    /* Already-decrypted input: when the requested output is the
     * container the input already is (CIA -> CIA, NCSD -> CCI/3DS --
     * .cci and .3ds are the same NCSD image) there is nothing to
     * write, so return 10 without touching the output fd. A
     * container change is a real conversion: the partitions carved
     * or extracted below are already final (ctrtool passes
     * NoCrypto NCCH regions through plain -- the
     * OtherFlag_NoEncryption branch in NcchProcess.cpp -- so the
     * region pass is skipped for them, see converted_already_decrypted
     * at the loop), and already_decrypted=1 reports it so the UI
     * can say the input was already decrypted. The exit is asked
     * at both sniff points (the fd sniff here and the ctrtool-info
     * fallback below); the guard keeps the conversion note to one
     * line. */
    bool converted_already_decrypted = false;
    auto already_decrypted_exit = [&]() -> bool {
        if (!info.already_decrypted || converted_already_decrypted) {
            return false;
        }
        if (produced_is_ncsd(wantCci, info.is_3ds, info.kind) == info.is_3ds) {
            sink.emit("Already decrypted, nothing to do.");
            progress.post(100, "Already decrypted, nothing to do.");
            return true;
        }
        converted_already_decrypted = true;
        sink.emit("input is already decrypted; converting container");
        return false;
    };

    if (already_decrypted_exit()) return 10;

    FdGuard fd_guard;

    {
        int dup_fd = -1;
        std::string p = try_fd_path(inFd, dup_fd);
        if (!p.empty()) {
            fd_guard.fd = dup_fd;
            input_path_for_tools = p;
            sink.emitf("staging: passing source fd directly via %s (no copy)",
                       p.c_str());
        } else {
            progress.post(5, "Staging input");
            CopyOutcome copy_out;
            CopyOptions copy_opts;
            copy_opts.cancelled = cancelled;
            copy_opts.progress = [&](int pct) {
                progress.post(5 + pct * 5 / 100, "Staging input");
            };
            if (!copy_fd_to_path(inFd, input_path, copy_out, copy_opts)) {
                if (copy_out.cancelled) {
                    sink.emit("Cancelled by user.");
                    return 13;
                }
                emit_copy_error(sink, "staging input to work file", copy_out, false);
                return 2;
            }
            input_path_for_tools = input_path;
            struct stat st;
            if (stat(input_path.c_str(), &st) == 0) {
                sink.emitf("staged input: %lld bytes",
                           (long long)st.st_size);
            }
        }
    }

    if (bail_if_cancelled()) return 13;
    if (!sniffed_ok) {
        progress.post(10, "Reading metadata (fallback)");
        info = run_ctrtool_info(input_path_for_tools, seeddb_path, log_path, sink);
        sink.emitf("metadata: title=%s version=%s kind=%d already=%d is_3ds=%d",
                   info.title_id.empty() ? "(unknown)" : info.title_id.c_str(),
                   info.title_version.empty() ? "0" : info.title_version.c_str(),
                   (int)info.kind, (int)info.already_decrypted, (int)info.is_3ds);
        sink.emitf("META: title_id=%s",
                   info.title_id.empty() ? "" : info.title_id.c_str());
        sink.emitf("META: kind=%s", kind_to_suffix(info.kind));
        sink.emitf("META: version=%s",
                   info.title_version.empty() ? "0" : info.title_version.c_str());

        if (info.info_rc != 0 && info.title_id.empty()) {
            sink.emit("ERR: ctrtool could not identify this file as a CIA, 3DS or CCI.");
            sink.emit("Most common reasons:");
            sink.emit("  - The file is not a Nintendo 3DS CIA/3DS/CCI at all.");
            sink.emit("  - The file is corrupt or truncated.");
            return 12;
        }

        /* Sniffing failed but ctrtool still identified the title.
         * A DSiWare (TWL) CIA holds an SRL, not NCCH partitions, so
         * it must not enter the NCCH pipeline below either. */
        if (is_twl_title_id_hex(info.title_id)) {
            sink.emit("ERR: this is a DSiWare CIA; it is decrypted as a DS/DSi title, not as a 3DS title.");
            return 25;
        }
    }

    /* Re-ask the already-decrypted exit before the seed fetch: when
     * the fd sniff failed (a pipe cannot be pread) and the metadata
     * came from the ctrtool-info fallback, a same-container no-op
     * must return 10 without the seed fetch's possible network work.
     * The guard in already_decrypted_exit keeps this to one line
     * when the first ask already ran. */
    if (already_decrypted_exit()) return 10;

    /* Seed gating reads needs_seed off the sniff that filled info
     * (the fd sniff above, or run_ctrtool_info's re-sniff of the
     * staged input): -1 when no sniff settled it, and the seeddb
     * lookup alone then decides inside fetch_cdn_seed_hex. */
    std::string cdn_seed_hex = fetch_cdn_seed_hex(seedFetcher, &sink,
                                                  info.title_id,
                                                  info.already_decrypted,
                                                  info.needs_seed, seeddb_path);

    if (bail_if_cancelled()) return 13;
    progress.post(20, "Extracting partitions");
    std::vector<Partition> partitions;
    if (info.is_3ds) {
        sink.emit("input is NCSD (.3ds/.cci); carving partitions directly");
        CopyOptions carve_opts;
        carve_opts.cancelled = cancelled;
        /* A CIA output drops system-update partitions at carve time
         * (see carve_ncsd_partitions); an NCSD rebuild keeps them. */
        bool skip_update_cfa = !produced_is_ncsd(wantCci, info.is_3ds, info.kind);
        if (!carve_ncsd_partitions(input_path_for_tools, contents_dir, partitions,
                                   skip_update_cfa, &sink, carve_opts)) {
            if (cancelled()) {
                sink.emit("Cancelled by user.");
                return 13;
            }
            sink.emit("ERR: could not carve NCCH partitions from this NCSD (.3ds/.cci) file.");
            sink.emit("Most common reasons:");
            sink.emit("  - The file is corrupt or truncated (incomplete dump).");
            sink.emit("  - The cartridge layout is unusual and unsupported.");
            sink.emit("Try re-dumping the cartridge, or pick a different file.");
            return 5;
        }
    } else {
        std::string contents_prefix = contents_dir + "/c";
        sink.emitf("$ ctrtool --seeddb=%s --contents=%s %s",
                   seeddb_path.c_str(), contents_prefix.c_str(),
                   input_path_for_tools.c_str());
        StdoutCapture cap(log_path);
        Argv argv({
            "ctrtool",
            "--seeddb=" + seeddb_path,
            "--contents=" + contents_prefix,
        });
        if (!cdn_seed_hex.empty()) argv.push("--seed=" + cdn_seed_hex);
        argv.push(input_path_for_tools);
        char *empty_envp[] = {nullptr};
        int rc = ctrtool_main(argv.size(), argv.data(), empty_envp);
        std::string out = cap.read();
        sink.emitBlock(out);
        sink.emitf("[ctrtool extract exit=%d]", rc);
        if (rc != 0) {
            sink.emit("ERR: ctrtool failed while extracting partitions from this file.");
            sink.emit("Most common reasons:");
            sink.emit("  - The file is corrupt or truncated (incomplete download).");
            sink.emit("  - A required title key or seed is missing for this title id.");
            sink.emit("  - The file uses encryption keys this build cannot handle.");
            sink.emit("Try re-downloading the file, or pick a different one.");
            return 5;
        }

        if (!list_extracted_partitions(contents_dir, partitions)) {
            int file_count = 0;
            bool any_c_prefix = false;
            DIR *d = opendir(contents_dir.c_str());
            if (d) {
                struct dirent *e;
                while ((e = readdir(d)) != nullptr) {
                    std::string n = e->d_name;
                    if (n == "." || n == "..") continue;
                    file_count++;
                    if (n.rfind("c.", 0) == 0) any_c_prefix = true;
                    sink.emitf("  contents/%s", n.c_str());
                }
                closedir(d);
            }
            if (file_count == 0) {
                sink.emit("ERR: ctrtool extracted no contents from this file.");
                sink.emit("The file is corrupt or uses a layout this build does not support.");
                sink.emit("Try re-downloading the file, or pick a different one.");
                return 11;
            }
            if (any_c_prefix) {
                sink.emit("ERR: ctrtool wrote partition files but with an unexpected naming pattern.");
                sink.emit("This usually means the engine and ctrtool versions are out of sync,");
                sink.emit("which is a packaging bug rather than a problem with your file.");
                sink.emit("Please report this with the log above so it can be fixed.");
            } else {
                sink.emitf("ERR: ctrtool extracted files into %s, but none look like NCCH partitions.", contents_dir.c_str());
                sink.emit("Most common reasons:");
                sink.emit("  - The CIA/3DS/CCI is malformed or truncated.");
                sink.emit("  - The title uses an unusual layout the engine doesn't recognise.");
                sink.emit("Try re-downloading the file, or pick a different one.");
            }
            return 6;
        }
    }
    sink.emitf("extracted %zu partition(s)%s", partitions.size(),
               info.is_3ds ? "" : " (TMD enabled count above)");
    for (auto &p : partitions) {
        struct stat pst;
        long long psize = (stat(p.path.c_str(), &pst) == 0) ? (long long)pst.st_size : -1;
        sink.emitf("  slot=%d id=0x%08x size=%lld %s", p.slot, p.content_id, psize, p.path.c_str());
    }

    auto emit_region_help = [&]() {
        sink.emit("Most common reasons:");
        sink.emit("  - The CIA/3DS/CCI is malformed or truncated.");
        sink.emit("  - The device ran out of free storage mid-decryption.");
        sink.emit("  - A required title key or seed is missing for this title id.");
        sink.emit("Try re-downloading the file, free up space, and try again.");
    };

    if (bail_if_cancelled()) return 13;
    /* Already-decrypted conversion: every NCCH is NoCrypto and no
     * content is encrypted (the sniff verdict), and ctrtool passes
     * NoCrypto regions through plain, so the partitions extracted
     * above are already final. Running the region pass would copy
     * every region out with ctrtool and splice the same bytes
     * back for nothing; go straight to the rebuild. The flag
     * marking below still runs (one byte per partition). */
    if (converted_already_decrypted) {
        sink.emit("already decrypted: skipping NCCH region pass");
    } else {
        progress.post(50, "Decrypting NCCH regions");
    }
    for (auto &p : partitions) {
        if (converted_already_decrypted) continue;
        if (bail_if_cancelled()) return 13;
        NcchRegions reg;
        if (!read_ncch_regions(p, reg)) {
            sink.emitf("ERR: cannot read NCCH header from %s", p.path.c_str());
            emit_region_help();
            return 9;
        }
        sink.emitf("partition slot=%d regions: exhdr@0x%llx(%llu) exefs@0x%llx(%llu) romfs@0x%llx(%llu)",
                   p.slot,
                   (unsigned long long)reg.exhdr_off, (unsigned long long)reg.exhdr_size,
                   (unsigned long long)reg.exefs_off, (unsigned long long)reg.exefs_size,
                   (unsigned long long)reg.romfs_off, (unsigned long long)reg.romfs_size);
        sink.emitf("  hdr[0..16]=%s hdr[0x100..0x110]=%s", reg.hdr_hex_0, reg.hdr_hex_100);

        std::string region_dir = work + "/regions_" + std::to_string(p.slot);
        if (!make_dir_p(region_dir)) {
            sink.emitf("ERR: cannot create region dir %s", region_dir.c_str());
            emit_region_help();
            return 9;
        }
        std::string eh_path = region_dir + "/exheader.bin";
        std::string ef_path = region_dir + "/exefs.bin";
        std::string rf_path = region_dir + "/romfs.bin";

        /* Decrypt regions from the partition file itself, for CIA
         * inputs exactly as for NCSD (carved p.path above, no -n):
         * the --contents pass already titlekey-decrypted this
         * content into p.path, and ctrtool's bare-NCCH branch takes
         * the same --seeddb=/--seed= keybag (main.cpp sets it on the
         * NcchProcess branch too). Going back through the container
         * with -n <slot> would re-derive the titlekey and re-run the
         * content AES pass over the whole partition. */
        sink.emitf("$ ctrtool --exheader=%s --exefs=%s --romfs=%s --seeddb=%s %s",
                   eh_path.c_str(), ef_path.c_str(), rf_path.c_str(),
                   seeddb_path.c_str(), p.path.c_str());
        StdoutCapture cap(log_path);
        Argv argv({"ctrtool"});
        argv.push("--exheader=" + eh_path);
        argv.push("--exefs=" + ef_path);
        argv.push("--romfs=" + rf_path);
        argv.push("--seeddb=" + seeddb_path);
        if (!cdn_seed_hex.empty()) argv.push("--seed=" + cdn_seed_hex);
        argv.push(p.path);
        char *empty_envp2[] = {nullptr};
        int rc = ctrtool_main(argv.size(), argv.data(), empty_envp2);
        std::string out = cap.read();
        sink.emitBlock(out);
        sink.emitf("[ctrtool decrypt-regions exit=%d]", rc);
        if (rc != 0) {
            sink.emit("ERR: ctrtool failed while decrypting NCCH regions for this partition.");
            emit_region_help();
            return 9;
        }

        struct SpliceJob {
            bool needed = false;
            uint64_t dst_offset = 0;
            std::string src_path;
            const char *region_name = "";
        };
        std::array<SpliceJob, 3> jobs;
        struct stat st;
        if (reg.exhdr_size > 0) {
            if (stat(eh_path.c_str(), &st) != 0) {
                sink.emitf("ERR: ctrtool reported success but the exheader region file is missing (%s).",
                           eh_path.c_str());
                emit_region_help();
                return 9;
            }
            sink.emitf("  splicing exheader (%lld bytes) -> 0x%llx",
                       (long long)st.st_size, (unsigned long long)reg.exhdr_off);
            jobs[0] = { true, reg.exhdr_off, eh_path, "exheader" };
        }
        if (reg.exefs_size > 0) {
            if (stat(ef_path.c_str(), &st) != 0) {
                sink.emitf("ERR: ctrtool reported success but the exefs region file is missing (%s).",
                           ef_path.c_str());
                emit_region_help();
                return 9;
            }
            sink.emitf("  splicing exefs (%lld bytes) -> 0x%llx",
                       (long long)st.st_size, (unsigned long long)reg.exefs_off);
            jobs[1] = { true, reg.exefs_off, ef_path, "exefs" };
        }
        if (reg.romfs_size > 0) {
            if (stat(rf_path.c_str(), &st) != 0) {
                sink.emitf("ERR: ctrtool reported success but the romfs region file is missing (%s).",
                           rf_path.c_str());
                emit_region_help();
                return 9;
            }
            sink.emitf("  splicing romfs (%lld bytes) -> 0x%llx",
                       (long long)st.st_size, (unsigned long long)reg.romfs_off);
            jobs[2] = { true, reg.romfs_off, rf_path, "romfs" };
        }

        CopyOptions splice_opts;
        splice_opts.cancelled = cancelled;
        std::array<std::thread, 3> threads;
        std::array<bool, 3> results{ true, true, true };
        for (int i = 0; i < 3; ++i) {
            if (!jobs[i].needed) continue;
            threads[i] = std::thread([&, i]() {
                results[i] = splice_region(p.path, jobs[i].dst_offset, jobs[i].src_path, splice_opts);
            });
        }
        for (auto &t : threads) if (t.joinable()) t.join();
        if (cancelled()) {
            sink.emit("Cancelled by user.");
            return 13;
        }

        for (int i = 0; i < 3; ++i) {
            if (jobs[i].needed && !results[i]) {
                sink.emitf("ERR: failed to splice %s back into the partition.", jobs[i].region_name);
                emit_region_help();
                return 9;
            }
        }

        /* The spliced region files are dead once spliced (makerom
         * and the NCSD rebuild read only the partition file):
         * free them now instead of holding a partition-size of
         * cache per slot in the work dir until the job ends. */
        rmtree(region_dir);
    }

    progress.post(60, "Marking partitions decrypted");
    for (auto &p : partitions) {
        int rc = ncch_flags_mark_decrypted(p.path.c_str());
        if (rc != 0) {
            sink.emitf("ncch_flags_mark_decrypted(%s) -> %d (%s) [non-fatal]",
                       p.path.c_str(), rc, strerror(rc));
        }
    }

    if (info.is_3ds && produced_is_ncsd(wantCci, info.is_3ds, info.kind)) {
        if (bail_if_cancelled()) return 13;
        progress.post(80, "Rebuilding 3DS");
        sink.emit("rebuild: streaming decrypted partitions into the original NCSD layout");
        CopyOutcome rebuild_out;
        CopyOptions rebuild_opts;
        rebuild_opts.cancelled = [&]() { return cancelled(); };
        rebuild_opts.progress = [&](int pct) {
            progress.post(80 + pct * 19 / 100, "Rebuilding 3DS");
        };
        if (!stream_rebuilt_ncsd_to_fd(input_path_for_tools, partitions, outFd,
                                       rebuild_out, rebuild_opts)) {
            if (rebuild_out.cancelled) {
                sink.emit("Cancelled by user.");
                return 13;
            }
            emit_copy_error(sink, "rebuild of the 3DS image to the output fd",
                            rebuild_out, true);
            return 8;
        }
        sink.emitf("rebuilt NCSD: %lld bytes",
                   (long long)rebuild_out.copied);
        sink.emit("META: format_actual=ncsd");
        if (converted_already_decrypted) {
            sink.emit("META: already_decrypted=1");
        }
        progress.post(100, "Done");
        return 0;
    }

    if (bail_if_cancelled()) return 13;
    bool build_ncsd = produced_is_ncsd(wantCci, info.is_3ds, info.kind);
    progress.post(75, build_ncsd ? "Rebuilding 3DS" : "Rebuilding CIA");
    {
        Argv argv({
            "makerom",
            "-f", build_ncsd ? "cci" : "cia",
            "-ignoresign",
            "-target", "p",
            "-o", output_path,
        });
        if (!build_ncsd && info.kind == CiaKind::DLC) {
            argv.push("-dlc");
        }
        for (auto &p : partitions) {
            argv.push("-i");
            if (build_ncsd) {
                argv.push(p.path + ":" + std::to_string(p.slot));
            } else {
                char buf[32];
                snprintf(buf, sizeof(buf), "%d:0x%08x", p.slot, p.content_id);
                argv.push(p.path + ":" + buf);
            }
        }
        /* Pass the TMD version only when the input was a CIA: an
         * NCSD has no TMD (its sniffed version is empty), and -ver
         * would set makerom's useFullTitleVer, suppressing its
         * default of taking the major version from the CXI
         * exheader remaster version. is_3ds also covers the
         * ctrtool-info fallback, whose CCI TitleVersion line is
         * mastering metadata, not a TMD version. */
        if (!build_ncsd && !info.is_3ds && !info.title_version.empty()) {
            argv.push("-ver");
            argv.push(info.title_version);
        }
        std::string cmd = "$";
        for (int j = 0; j < argv.size(); ++j) cmd += " " + std::string(argv.data()[j]);
        sink.emit(cmd);
        StdoutCapture cap(log_path);
        int rc = makerom_main(argv.size(), argv.data());
        std::string out = cap.read();
        sink.emitBlock(out);
        sink.emitf("[makerom streaming %s rebuild exit=%d]",
                   build_ncsd ? "NCSD" : "CIA", rc);
        if (rc != 0) {
            sink.emitf("ERR: makerom failed to rebuild the %s from the decrypted partitions.",
                       build_ncsd ? "3DS/CCI" : "CIA");
            sink.emit("Most common reasons:");
            sink.emit("  - The decrypted partitions on disk got corrupted (often disk full).");
            sink.emit("  - The title's metadata (kind/version) is in a shape makerom rejects.");
            sink.emit("  - This is a bug in the engine; please report it with the log above.");
            sink.emit("Free up space and try again, or pick a different file.");
            return 7;
        }
    }

    /* makerom has written output.bin: the extracted partitions are
     * dead (the copy-out below reads only output_path), so free
     * them before it instead of holding partitions + output
     * together in cache through the copy. */
    for (auto &p : partitions) {
        unlink(p.path.c_str());
    }

    if (wantCci && !build_ncsd) {
        sink.emitf("WARN: %s is not a Game title; keeping CIA",
                   kind_to_suffix(info.kind));
    }
    sink.emitf("META: format_actual=%s", build_ncsd ? "ncsd" : "cia");
    if (converted_already_decrypted) {
        sink.emit("META: already_decrypted=1");
    }

    progress.post(90, "Saving output");
    CopyOutcome copy_out;
    CopyOptions copy_opts;
    copy_opts.flush = true;
    copy_opts.cancelled = cancelled;
    copy_opts.progress = [&](int pct) {
        progress.post(90 + pct * 10 / 100, "Saving output");
    };
    if (!copy_path_to_fd(output_path, outFd, copy_out, copy_opts)) {
        if (copy_out.cancelled) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        emit_copy_error(sink, "copy of result to caller fd", copy_out, true);
        return 8;
    }
    sink.emitf("wrote %lld bytes to output", (long long)copy_out.copied);

    progress.post(100, "Done");
    return 0;
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativePreview(
    JNIEnv *env, jobject /*thiz*/,
    jint inFd, jstring jSeedDb, jstring jTmpDir,
    jobject seedFetcherCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    std::string seeddb_path;
    std::string tmp_dir;
    if (!jstring_to_string(env, jSeedDb, seeddb_path) ||
        !jstring_to_string(env, jTmpDir, tmp_dir)) {
        return nullptr;
    }

    SeedFetcher seedFetcher = seed_fetcher(env, seedFetcherCallback);

    /* Never clear g_cancel here: preview does not poll it (ctrtool
     * does not poll), so clearing would only steal a stop pressed
     * for a job queued on g_process_mutex behind this preview.
     * Jobs clear the flag in Kotlin before entering native (see
     * nativeClearCancel). */

    /* Sniff inFd directly (pread, as nativeCiaProfile does). A pipe
     * fd cannot be pread at all, so it still gets no preview here:
     * staging a whole copy just for a sniff and an icon would cost a
     * full-input copy under g_process_mutex, and the job then stages
     * it again -- the job's single staging settles the fields. A
     * seekable regular fd whose /proc/self/fd path will not reopen
     * (another app's private file through a provider) sniffs fine
     * this way; only the ctrtool icon/name run below needs a path,
     * so when try_fd_path gives none that run is skipped
     * (parsed=false, like the TWL branch) and the sniff fields are
     * still returned. */
    SniffedMetadata sniffed;
    if (!sniff_metadata_from_fd(inFd, sniffed) || !sniffed.valid) {
        return nullptr;
    }
    CiaKind kind = classify_kind(sniffed.title_id);

    /* A DSiWare (TWL) CIA holds an SRL, not NCCH partitions, so
     * there is no ExeFS name/icon to read -- and ctrtool would
     * refuse the --exefs run outright (CiaProcess throws for a TWL
     * title with NCCH output requested). Skip both the seed fetch
     * (a CDN lookup under g_process_mutex for a seed nothing would
     * use) and that run, and build the result from the sniff alone,
     * the same early-TWL shape the decrypt path takes. */
    std::string name;
    std::vector<uint8_t> icon;
    bool parsed = false;

    /* The ctrtool icon/name run needs a reopenable path and the
     * pwork dir it extracts into; both are set up only when that run
     * will happen (never for a TWL sniff, never when try_fd_path
     * gives no path), and a failed setup likewise just skips it. */
    FdGuard fd_guard;
    WorkGuard work_guard;
    std::string input_for_tools;
    std::string log_path;
    std::string exefs_path;
    bool run_icon = !sniffed.is_twl_cia;
    if (run_icon) {
        int dup_fd = -1;
        input_for_tools = try_fd_path(inFd, dup_fd);
        if (input_for_tools.empty()) {
            run_icon = false;
        } else {
            fd_guard.fd = dup_fd;
            std::string work = tmp_dir + "/pwork";
            work_guard.p = work;
            if (!prepare_work_dir(tmp_dir, work)) {
                run_icon = false;
            } else {
                log_path = work + "/tool.log";
                exefs_path = work + "/exefs.bin";
            }
        }
    }

    if (run_icon) {
        std::string cdn_seed_hex = fetch_cdn_seed_hex(seedFetcher, nullptr,
                                                      sniffed.title_id,
                                                      sniffed.already_decrypted,
                                                      sniffed.needs_seed,
                                                      seeddb_path);

        {
            StdoutCapture cap(log_path);
            /* -n 0 selects content 0 of a CIA and partition 0 of an
             * NCSD alike (CiaProcess/CciProcess setContentIndex), so
             * ctrtool reads the partition in place through a substream
             * instead of carving every partition to cache first. */
            Argv argv({"ctrtool", "-n", "0"});
            argv.push("--exefs=" + exefs_path);
            argv.push("--seeddb=" + seeddb_path);
            if (!cdn_seed_hex.empty()) argv.push("--seed=" + cdn_seed_hex);
            argv.push(input_for_tools);
            char *empty_envp[] = {nullptr};
            int rc = ctrtool_main(argv.size(), argv.data(), empty_envp);
            cap.read();
            /* A failed --exefs run (a seed missing offline, a
             * corrupt ExeFS span) loses only the name/icon: fall
             * through with parsed=false and build the result from
             * the sniff, exactly as the TWL case (which skips this
             * run) does. */
            if (rc == 0) parsed = parse_exefs_icon(exefs_path, name, icon);
        }
    }

    jclass cls = env->FindClass("io/github/cia3ds/jni/Cia3ds$PreviewResult");
    if (!cls) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jobject result = env->NewObject(cls, ctor);
    if (!result) return nullptr;

    auto set_string = [&](const char *field, const std::string &val) {
        jfieldID f = env->GetFieldID(cls, field, "Ljava/lang/String;");
        if (!f) return;
        jstring js = env->NewStringUTF(val.c_str());
        env->SetObjectField(result, f, js);
        env->DeleteLocalRef(js);
    };
    set_string("name", parsed ? name : std::string());
    set_string("titleId", sniffed.title_id);
    /* As sniffed: a CIA's TMD version, or empty for an NCSD (which
     * has none -- the UI subtitle omits a blank version). */
    set_string("version", sniffed.title_version);
    fill_sniff_fields(env, cls, result, sniffed, kind);

    if (parsed && icon.size() == (size_t)kIconDim * kIconDim * 4) {
        jbyteArray arr = env->NewByteArray((jsize)icon.size());
        jfieldID f = env->GetFieldID(cls, "iconRgba", "[B");
        if (f && arr) {
            env->SetByteArrayRegion(arr, 0, (jsize)icon.size(), (const jbyte *)icon.data());
            env->SetObjectField(result, f, arr);
        }
        if (arr) env->DeleteLocalRef(arr);
    }
    return result;
}

/* Tile fields from a CIA/NCSD entry's retained prefix bytes (the
 * sniff_tile_prefix half of nativePreview's result: title id,
 * version, kind, NCSD-or-CIA -- no name/icon, which live deep in the
 * encrypted ExeFS and preview's ctrtool run reads them from a whole
 * extracted entry). Display only for an archive entry's tile; the fd
 * sniff decides the process fields. A TWL CIA (bit 47) reads null
 * here too, as in nativeCiaProfile: it is an NDS-family input whose
 * tile comes from the NDS side. Takes no lock and polls nothing:
 * a pure buffer parse like nativeCiaProfile's sniff. */
extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeCiaTileInfo(
    JNIEnv *env, jobject /*thiz*/, jbyteArray jPrefix) {
    ByteArrayGuard prefix(env, jPrefix);
    if (!prefix.ok()) return nullptr;
    SniffedMetadata sniffed;
    if (!sniff_tile_prefix((const uint8_t *)prefix.bytes,
                           (size_t)prefix.len, sniffed) || !sniffed.valid
        || sniffed.is_twl_cia) {
        return nullptr;
    }
    CiaKind kind = classify_kind(sniffed.title_id);

    jclass cls = env->FindClass("io/github/cia3ds/jni/Cia3ds$PreviewResult");
    if (!cls) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jobject result = ctor ? env->NewObject(cls, ctor) : nullptr;
    if (!result) {
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    auto set_string = [&](const char *field, const std::string &val) {
        jfieldID f = env->GetFieldID(cls, field, "Ljava/lang/String;");
        if (!f) return;
        jstring js = env->NewStringUTF(val.c_str());
        env->SetObjectField(result, f, js);
        env->DeleteLocalRef(js);
    };
    set_string("name", std::string());
    set_string("titleId", sniffed.title_id);
    set_string("version", sniffed.title_version);
    fill_sniff_fields(env, cls, result, sniffed, kind);
    env->DeleteLocalRef(cls);
    return result;
}

/* The header-only 3DS profile behind the already-decrypted
 * same-type decision (Kotlin Cia3ds.ciaProfile): the fd sniff
 * alone -- kind, decrypted state, NCSD-or-CIA -- with no
 * staging copy, ctrtool run or seed fetch, so deciding a skip
 * never pays for the pipeline it skips. Null when the sniff
 * cannot settle (a pipe fd cannot be pread, or the file is not
 * a CIA/NCSD): the caller falls through to the decrypt entry,
 * whose own sniff settles the same fields. A DSiWare CIA is
 * null here too: it is an NDS-family input and the NDS sniff
 * decides for it. Takes no g_process_mutex and never clears or
 * polls g_cancel: the whole call is a pure pread sniff plus
 * building its own result object, so it touches none of the
 * shared job state (g_cancel, StdoutCapture, the staging dirs)
 * the mutex exists for -- per-item profile calls must not queue
 * behind a running job (cancel_flag.h). */
extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeCiaProfile(
    JNIEnv *env, jobject /*thiz*/, jint inFd) {

    SniffedMetadata sniffed;
    if (!sniff_metadata_from_fd(inFd, sniffed) || !sniffed.valid
        || sniffed.is_twl_cia) {
        return nullptr;
    }
    CiaKind kind = classify_kind(sniffed.title_id);

    jclass cls = env->FindClass("io/github/cia3ds/jni/Cia3ds$CiaProfileResult");
    if (!cls) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jobject result = env->NewObject(cls, ctor);
    if (!result) return nullptr;

    fill_sniff_fields(env, cls, result, sniffed, kind);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeCancel(JNIEnv * /*env*/, jobject /*thiz*/) {
    g_cancel.store(true, std::memory_order_relaxed);
}

/* Clears the flag from Kotlin, in runNative under nativeJobMutex
 * immediately before the native call: the one place a stale flag
 * can be dropped without stealing a stop pressed for the job that
 * is about to run (a stop after the clear sets it again and the
 * job polls it; a stop before it is caught by the isCancelled
 * check that follows). The job entry points themselves never clear
 * it -- they used to, after taking g_process_mutex, which lost
 * stops pressed while they waited behind a preview. */
extern "C" JNIEXPORT void JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeClearCancel(JNIEnv * /*env*/, jobject /*thiz*/) {
    g_cancel.store(false, std::memory_order_relaxed);
}
