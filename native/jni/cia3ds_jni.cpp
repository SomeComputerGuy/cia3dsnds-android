/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cinttypes>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdarg>
#include <dirent.h>
#include <fcntl.h>
#include <fstream>
#include <functional>
#include <memory>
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

struct CiaInfo {
    std::string title_id;
    std::string title_version;
    bool already_decrypted = false;
    /* The sniffed container is an NCSD (CCI/3DS) -- never a bare
     * NCCH: the Decrypt pipeline takes CIA and NCSD inputs only
     * (nativeDecryptCia refuses container "ncch" at both sniff
     * points), so this field's NCSD meaning is the only one its
     * readers (produced_is_ncsd, the carve branch) may assume. */
    bool is_ncsd = false;
    /* The sniff's NCCH seed-crypto need (SniffedMetadata::needs_seed:
     * 1/0/-1), carried out of the sniff that filled this struct so
     * the seed gate need not sniff the same input again. */
    int needs_seed = -1;
    /* The sniff's claimed extent (SniffedMetadata::claimed_size),
     * carried with the rest so the already-decrypted exit can
     * compare it against the actual input/staged size. */
    uint64_t claimed_size = 0;
    CiaKind kind = CiaKind::Unknown;
};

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
 * Unknown (needs_seed == -1: the NCCH header could not be read,
 * even header-only-decrypted for a TMD-encrypted content 0) takes
 * the same path -- seeddb first, CDN fallback -- so a title whose
 * header the sniff could not read can still be rescued when it
 * genuinely needs a seed. One line names the source ctrtool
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

/* The container the decrypt pipeline produces for a requested
 * output: an NCSD when CCI/3DS output is wanted and either the
 * input already is an NCSD (the streaming rebuild below preserves
 * its layout) or the title is a Game (the makerom rebuild, which
 * keeps a CIA -- with a warning -- for every other kind). One rule
 * shared by the rebuild choices and the already-decrypted no-op
 * check, so the produced container cannot disagree with the
 * container that check compares the input against. */
bool produced_is_ncsd(bool wantCci, bool is_ncsd_input, CiaKind kind) {
    if (!wantCci) return false;
    if (is_ncsd_input) return true;
    return kind == CiaKind::Game;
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

/* Poll-sliced pread_full for the carve's header reads, under the
 * copy options' cancel token: the partition-body copies below run
 * through copy_loop poll-sliced under opts.cancelled, and a plain
 * blocking pread for the NCSD/NCCH headers between them parked
 * Stop the same way on a stalled provider fd (the input here is
 * the reopened /proc/self/fd path on the direct-fd path). With a
 * token the fd runs non-blocking for the read (flags restored on
 * exit, copy_loop's guard shape) behind wait_ready's 100 ms
 * slices; without one the plain blocking pread_full keeps its old
 * behaviour. False on cancel, a poll error, or a failed/short
 * read -- the caller settles the carve as failed either way and
 * re-checks its own token when it maps the outcome, and a failure
 * that is not a copy failure leaves CopyOutcome untouched there. */
bool pread_full_polled(int fd, void *dst, size_t n, uint64_t off,
                       const CopyOptions &opts) {
    if (!opts.cancelled) return pread_full(fd, dst, n, off);
    copy_file_detail::FdFlagsGuard flags_guard;
    {
        int flags = fcntl(fd, F_GETFL, 0);
        if (flags >= 0 && (flags & O_NONBLOCK) == 0
            && fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0) {
            flags_guard.fd = fd;
            flags_guard.flags = flags;
            flags_guard.active = true;
        }
    }
    uint8_t *p = (uint8_t *)dst;
    size_t got = 0;
    while (got < n) {
        if (opts.cancelled()) return false;
        CopyOutcome wait_out;
        if (!copy_file_detail::wait_ready(fd, POLLIN, opts, wait_out,
                                          CopyPhase::Read)) {
            return false;
        }
        ssize_t r = pread(fd, p + got, n - got, (off_t)(off + got));
        if (r < 0 && errno == EINTR) continue;
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            /* A ready-at-once fd (a proxy polls ready while pread
             * answers EAGAIN) loops straight back to wait_ready,
             * which returns at once -- sleep briefly so the retry
             * cannot busy-spin a core under g_process_mutex until
             * bytes move or the user cancels (the token is still
             * polled every iteration), as in copy_file.h. */
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
            continue;
        }
        if (r <= 0) return false;
        got += (size_t)r;
    }
    return true;
}

/* copy_out, when given, receives the failing partition copy's
 * CopyOutcome (phase/error/copied/total of that one copy) so the
 * caller can name the real cause -- a full cache, a refused file
 * size -- with emit_copy_error instead of blaming a corrupt dump
 * for every failure. Carve failures that are not copy failures
 * (unreadable header, an extent past the input) leave it untouched
 * (error 0, phase None) and the caller keeps its corrupt-dump
 * wording for those. */
bool carve_ncsd_partitions(const std::string &input_path,
                           const std::string &contents_dir,
                           std::vector<Partition> &out,
                           bool skip_update_cfa,
                           const LogSink *sink = nullptr,
                           const CopyOptions &opts = {},
                           CopyOutcome *copy_out = nullptr) {
    int fd = open(input_path.c_str(), O_RDONLY | O_LARGEFILE);
    if (fd < 0) return false;
    uint8_t hdr[0x100];
    NcsdHeader ncsd;
    if (!pread_full_polled(fd, hdr, sizeof(hdr), 0x100, opts)
        || !parse_ncsd_header(hdr, ncsd)) {
        close(fd);
        return false;
    }
    /* Every partition extent is bound against the input size
     * before anything is copied (below): a header claiming a
     * partition past the end of the file -- or one whose
     * offset/size overflowed u64 in the multiply
     * (ncsd_partition_extent) -- is malformed, never a short or
     * empty copy reported as success. */
    struct stat input_st;
    if (fstat(fd, &input_st) != 0 || input_st.st_size < 0) {
        close(fd);
        return false;
    }
    const uint64_t input_size = (uint64_t)input_st.st_size;
    bool any = false;
    bool failed = false;
    for (int i = 0; i < 8; ++i) {
        if (ncsd.partitions[i].size_blocks == 0) continue;
        uint64_t off = 0;
        uint64_t len = 0;
        if (!ncsd_partition_extent(ncsd, ncsd.partitions[i], off, len)
            || off > input_size || len > input_size - off) {
            failed = true;
            break;
        }
        /* The partition's NCCH header, read once here: the
         * update-CFA test below consumes it, and it is stored on
         * the Partition for read_ncch_regions. A failed read leaves
         * it invalid (not an update CFA, and the region pass reads
         * the carved file again). */
        uint8_t ncch_hdr[0x200];
        bool ncch_hdr_ok = pread_full_polled(fd, ncch_hdr,
                                             sizeof(ncch_hdr), off, opts);
        /* A cancel that fired inside that read ends the carve
         * here, before the doomed partition copy below opens its
         * destination; the caller maps the token to its cancelled
         * outcome. */
        if (!ncch_hdr_ok && opts.cancelled && opts.cancelled()) {
            failed = true;
            break;
        }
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
        CopyOutcome copy_failure;
        if (!copy_range_to_path(fd, off, len, dst, copy_failure, opts)) {
            if (copy_out) *copy_out = copy_failure;
            failed = true;
            break;
        }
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
     * carve already validated them against the same NCSD header
     * and this file's size), so the header is not parsed a second
     * time. */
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
                   uint64_t len,
                   const CopyOptions &opts = {}) {
    int src = open(src_path.c_str(), O_RDONLY | O_LARGEFILE | O_CLOEXEC);
    if (src < 0) return false;
    int dst = open(part_path.c_str(), O_WRONLY | O_LARGEFILE | O_CLOEXEC);
    if (dst < 0) { close(src); return false; }
    /* Scratch partition file we own: position it at the splice offset,
     * then stream sequentially (the shared helper never seeks its
     * destination). Exactly len bytes are copied -- the caller
     * validated [dst_offset, dst_offset+len) against the partition
     * and capped len at the region's declared size, so a splice can
     * never write past its region. No flush: the file lives in the
     * work dir and is deleted with it. The destination close is
     * still checked (copy_range_to_path's close_dest_checked): a
     * delayed writeback failure surfacing at close (full cache
     * volume during a large partition splice) must fail the splice
     * here, not read back as a good partition by the rebuild. */
    if (lseek(dst, (off_t)dst_offset, SEEK_SET) == (off_t)-1) {
        close(src); close(dst); return false;
    }
    CopyOutcome out;
    out.total = len;
    bool ok = copy_range_to_fd(src, 0, len, dst, out, opts);
    close(src);
    return copy_file_detail::close_dest_checked(dst, ok, out);
}

struct NcchRegions {
    uint64_t exhdr_off, exhdr_size;
    uint64_t exefs_off, exefs_size;
    uint64_t romfs_off, romfs_size;
    char hdr_hex_0[33];
    char hdr_hex_100[33];
};

/* How a partition read settled: Ok (NCCH regions read), NotNcch
 * (no NCCH magic at +0x100 -- a manual/data content, which passes
 * through the region pass unmodified, exactly as the marking stage
 * passes it: ncch_flags.c's magic gate), or Bad (an NCCH whose
 * header or regions could not be read/validated). */
enum class NcchRegionsResult { Ok, NotNcch, Bad };

NcchRegionsResult read_ncch_regions(const Partition &part, NcchRegions &out) {
    /* The carve already read this partition's first 0x200 bytes for
     * the update-CFA test and stored them on the Partition; reuse
     * them instead of reading the carved file a second time. */
    uint8_t hdr_storage[0x200];
    const uint8_t *hdr = part.ncch_header;
    if (!part.ncch_header_valid) {
        FILE *f = fopen(part.path.c_str(), "rb");
        if (!f) return NcchRegionsResult::Bad;
        size_t got = fread(hdr_storage, 1, sizeof(hdr_storage), f);
        fclose(f);
        if (got < 0x100 + 4
            || memcmp(hdr_storage + 0x100, "NCCH", 4) != 0) {
            return NcchRegionsResult::NotNcch;
        }
        if (got != sizeof(hdr_storage)) return NcchRegionsResult::Bad;
        hdr = hdr_storage;
    } else if (memcmp(hdr + 0x100, "NCCH", 4) != 0) {
        return NcchRegionsResult::NotNcch;
    }
    auto rd_u32 = [&](size_t off) -> uint32_t {
        return rd_u32_le(hdr + off);
    };
    uint32_t exhdr_size_field = rd_u32(0x180);
    uint16_t format_version   = rd_u16_le(hdr + 0x112);
    uint32_t exefs_blk_off    = rd_u32(0x1A0);
    uint32_t exefs_blk_size   = rd_u32(0x1A4);
    uint32_t romfs_blk_off    = rd_u32(0x1B0);
    uint32_t romfs_blk_size   = rd_u32(0x1B4);
    out.exhdr_off  = 0x200;
    /* The splice extent ctrtool extracts is the NCCH field plus the
     * 0x400-byte AccessDescriptor that follows the ExtendedHeader
     * (ctrtool NcchProcess::determineRegionLayout, NcchProcess.cpp:
     * 175-181: size = exhdr_size + sizeof(AccessDescriptor)); a zero
     * field means no exheader region at all. That function's next
     * branch (:182-188) mirrors here exactly: for format version 1
     * (CXI prototype, u16 at NCCH+0x12) with a nonzero first
     * exhdr_hash byte (NCCH+0x60, hdr+0x160) the region size is
     * reset to ExtendedHeader + AccessDescriptor (0x400 + 0x400)
     * whatever the field says -- SDK 0.10 CXIs carry the full 0x800
     * there, which field+0x400 would overstate as 0xC00 and phantom-
     * overlap the ExeFS that follows the exheader. */
    out.exhdr_size = exhdr_size_field ? (uint64_t)exhdr_size_field + 0x400ULL : 0;
    if (format_version == 1 && hdr[0x160] != 0) {
        out.exhdr_size = 0x800;
    }
    /* The block unit ExeFS/RomFS offsets and sizes are counted in:
     * ctrtool's NcchProcess::importHeader (NcchProcess.cpp:129-141)
     * sets mBlockSize to 1 for format 1 (prototype) and to
     * 1 << (flags.block_size_log + 9) otherwise -- the exponent byte
     * is NcchFlags index 6 at NCCH+0x8E (hdr+0x18E here) -- and
     * determineRegionLayout (:203-215) multiplies every region
     * offset/size by it. Exponents above 24 are rejected as in
     * parse_ncsd_header instead of shifting by an unchecked amount,
     * and a block count that would overflow the multiply is
     * rejected with it (the bounds check below is in wrapped
     * arithmetic otherwise). The exheader above is counted in
     * bytes, not blocks, so no unit applies there. */
    uint64_t block_unit;
    if (format_version == 1) {
        block_unit = 1;
    } else {
        uint8_t exponent = hdr[0x18E];
        if (exponent > 24) return NcchRegionsResult::Bad;
        block_unit = (uint64_t)0x200ULL << exponent;
    }
    if ((uint64_t)exefs_blk_off > UINT64_MAX / block_unit
        || (uint64_t)exefs_blk_size > UINT64_MAX / block_unit
        || (uint64_t)romfs_blk_off > UINT64_MAX / block_unit
        || (uint64_t)romfs_blk_size > UINT64_MAX / block_unit) {
        return NcchRegionsResult::Bad;
    }
    out.exefs_off  = (uint64_t)exefs_blk_off * block_unit;
    out.exefs_size = (uint64_t)exefs_blk_size * block_unit;
    out.romfs_off  = (uint64_t)romfs_blk_off * block_unit;
    out.romfs_size = (uint64_t)romfs_blk_size * block_unit;
    /* Every field above is untrusted input: reject regions that lie
     * outside the partition file or overlap each other, so the
     * parallel splices below are provably confined to their own
     * declared extents. Zero-size regions (absent) are exempt. The
     * offset+size <= part_size form keeps each check overflow-safe
     * (extents are u32-derived and their sums were just bounded by
     * the partition size). A nonzero region starting inside
     * [0, 0x200) is rejected with them: that span is the partition's
     * own signature + NCCH header (the exheader is fixed at 0x200),
     * so a spliced ExeFS/RomFS there -- blk_off 0, or any sub-0x200
     * offset at block unit 1 -- would overwrite the header the
     * rebuild then trusts. Every legitimate region starts at or
     * after 0x200. */
    {
        struct stat part_st;
        if (stat(part.path.c_str(), &part_st) != 0 || part_st.st_size < 0) return NcchRegionsResult::Bad;
        const uint64_t part_size = (uint64_t)part_st.st_size;
        const uint64_t offs[3] = {out.exhdr_off, out.exefs_off, out.romfs_off};
        const uint64_t sizes[3] = {out.exhdr_size, out.exefs_size, out.romfs_size};
        for (int i = 0; i < 3; ++i) {
            if (sizes[i] > 0 && offs[i] < 0x200) return NcchRegionsResult::Bad;
            if (sizes[i] > 0 && (offs[i] > part_size || sizes[i] > part_size - offs[i])) return NcchRegionsResult::Bad;
        }
        for (int i = 0; i < 3; ++i) {
            for (int j = i + 1; j < 3; ++j) {
                if (sizes[i] == 0 || sizes[j] == 0) continue;
                if (offs[i] < offs[j] + sizes[j] && offs[j] < offs[i] + sizes[i]) return NcchRegionsResult::Bad;
            }
        }
    }
    for (int i = 0; i < 16; ++i) {
        snprintf(&out.hdr_hex_0[i*2], 3, "%02x", hdr[i]);
        snprintf(&out.hdr_hex_100[i*2], 3, "%02x", hdr[0x100 + i]);
    }
    out.hdr_hex_0[32] = '\0';
    out.hdr_hex_100[32] = '\0';
    return NcchRegionsResult::Ok;
}

bool list_extracted_partitions(const std::string &dir_path,
                               std::vector<Partition> &out) {
    DIR *d = opendir(dir_path.c_str());
    if (!d) return false;
    struct dirent *e;
    /* ctrtool names each extracted content "{prefix}.{slot:04x}.{id:08x}"
     * (contents prefix "c" here): "c." + 4 hex + "." + 8 hex. */
    auto hex_digit = [](char c) -> int {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    };
    while ((e = readdir(d)) != nullptr) {
        std::string name = e->d_name;
        if (name.size() != 15 || name[0] != 'c' || name[1] != '.'
            || name[6] != '.') continue;
        uint32_t slot = 0, content_id = 0;
        bool hex_ok = true;
        for (size_t i = 2; i < 6; ++i) {
            int v = hex_digit(name[i]);
            if (v < 0) { hex_ok = false; break; }
            slot = slot * 16 + (uint32_t)v;
        }
        if (!hex_ok) continue;
        for (size_t i = 7; i < 15; ++i) {
            int v = hex_digit(name[i]);
            if (v < 0) { hex_ok = false; break; }
            content_id = content_id * 16 + (uint32_t)v;
        }
        if (!hex_ok) continue;
        Partition p;
        p.path = dir_path + "/" + name;
        p.slot = (int)slot;
        p.content_id = content_id;
        out.push_back(std::move(p));
    }
    closedir(d);
    std::sort(out.begin(), out.end(),
              [](const Partition &a, const Partition &b) { return a.slot < b.slot; });
    return !out.empty();
}

/* The sniffed metadata, emitted once as the META: lines Cia3ds.kt
 * parses (title_id/kind/version merged into DecryptMetadata); the
 * kind goes through kind_to_suffix, never the raw enum value. */
void emit_metadata(const LogSink &sink, const CiaInfo &info) {
    sink.emitf("META: title_id=%s", info.title_id.c_str());
    sink.emitf("META: kind=%s", kind_to_suffix(info.kind));
    sink.emitf("META: version=%s",
               info.title_version.empty() ? "0" : info.title_version.c_str());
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
    /* isNcsd is the NCSD container only: a bare NCCH (container
     * "ncch") is a 3DS title but not an NCSD image, and the Kotlin
     * already-decrypted no-op compares this field against the
     * produced container -- reporting true for an NCCH would skip
     * the job (or misname the container) for a file this pipeline
     * cannot take at all. */
    if (sniffed.container == "ncsd") {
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
        if (c >= 0xD800 && c <= 0xDBFF) {
            bool paired = false;
            if (i + 1 < kSmdhShortLen) {
                uint32_t lo = (uint32_t)title_struct[(i + 1) * 2]
                            | ((uint32_t)title_struct[(i + 1) * 2 + 1] << 8);
                if (lo >= 0xDC00 && lo <= 0xDFFF) {
                    c = 0x10000 + ((c - 0xD800) << 10) + (lo - 0xDC00);
                    ++i;
                    paired = true;
                }
            }
            /* An unpaired surrogate must not reach NewStringUTF as
             * CESU-8: encode it as U+FFFD like any other invalid
             * scalar. */
            if (!paired) c = 0xFFFD;
        } else if (c >= 0xDC00 && c <= 0xDFFF) {
            c = 0xFFFD;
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

namespace {

/* The decrypt/preview/profile bodies below, factored out of their
 * JNI entries so each entry can run under catch(...): an exception
 * escaping across JNI (a bad_alloc from a copy buffer or a record
 * read) aborts the process, so the thin entries after this block
 * settle any escape as their ordinary failure result instead. */
jint decrypt_cia_impl(
    JNIEnv *env, jobject /*thiz*/,
    jint inFd, jint outFd,
    jstring jSeedDb, jstring jTmpDir,
    jstring jOriginalName, jboolean wantCci, jlong inputSizeHint,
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
    std::function<bool()> cancelled = [&]() -> bool {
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

    auto emit_not_identified = [&]() {
        sink.emit("ERR: ctrtool could not identify this file as a CIA, 3DS or CCI.");
        sink.emit("Most common reasons:");
        sink.emit("  - The file is not a Nintendo 3DS CIA/3DS/CCI at all.");
        sink.emit("  - The file is corrupt or truncated.");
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
    /* The sniff polls this job's cancel token per CIA content (as
     * the bundle lister polls its own): a crafted all-clear CIA
     * would otherwise pread up to 65535 content headers before any
     * poll point below. A poll that fires settles nothing
     * (sniffed_ok false), so the cancelled outcome is taken here,
     * before the seekable-refusal shortcut below could read the
     * aborted sniff as a not-identified file (12, not 13). */
    bool sniffed_ok = sniff_metadata_from_fd(inFd, sniffed, true, &cancelled);
    if (!sniffed_ok && bail_if_cancelled()) return 13;

    CiaInfo info;
    if (sniffed_ok) {
        info.title_id = sniffed.title_id;
        info.title_version = sniffed.title_version;
        info.already_decrypted = sniffed.already_decrypted;
        info.is_ncsd = (sniffed.container == "ncsd");
        info.needs_seed = sniffed.needs_seed;
        info.claimed_size = sniffed.claimed_size;
        info.kind = classify_kind(info.title_id);
        emit_metadata(sink, info);
    }

    /* This pipeline takes CIA and NCSD inputs only. A bare NCCH
     * (container "ncch": a CXI/APP, however it was named) is
     * refused here, before the already-decrypted exit and staging
     * below could treat it as an NCSD -- the preview and bundle
     * paths still sniff NCCHs through nativePreview and the bundle
     * lister; only the Decrypt pipeline refuses them. The
     * staged-file sniff below asks the same question for pipe
     * inputs. */
    if (sniffed_ok && sniffed.container != "cia"
        && sniffed.container != "ncsd") {
        emit_not_identified();
        return 12;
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
     * at both sniff points (the fd sniff here and the staged-file
     * sniff below); the guard keeps the conversion note to one
     * line, and the truncated note latches the same way (below). */
    bool converted_already_decrypted = false;
    /* The truncated note's latch, the claimed-extent arm's twin of
     * converted_already_decrypted: that arm returns false without
     * latching anything, so the ask at both sniff points below
     * would emit the note against the fd size and again against
     * the staged size (the same file, stat-ed twice on the direct
     * fd path). Latched on first emission; the arm still refuses
     * the exit on every ask, it only stops re-printing. */
    bool truncated_note_emitted = false;
    /* The actual input size at the fd ask (a regular file's fstat
     * size; 0 when the fd carries none): the staged ask below
     * passes the staged file's size instead. */
    uint64_t fd_actual_size = 0;
    {
        struct stat in_st;
        if (fstat(inFd, &in_st) == 0 && S_ISREG(in_st.st_mode)
            && in_st.st_size > 0) {
            fd_actual_size = (uint64_t)in_st.st_size;
        }
    }
    auto already_decrypted_exit = [&](uint64_t actual_size) -> bool {
        if (!info.already_decrypted || converted_already_decrypted) {
            return false;
        }
        /* Headers alone settled the verdict: a file (or a staged
         * pipe copy) that ends after its NCCH/partition headers
         * still reads already-decrypted. Claimed extents past the
         * actual bytes are a truncated input, not a no-op -- fall
         * through to the pipeline, whose own reads refuse it. */
        if (actual_size != 0 && info.claimed_size > actual_size) {
            if (!truncated_note_emitted) {
                truncated_note_emitted = true;
                sink.emitf("the input's headers claim %llu bytes but the input holds %llu; treating it as truncated.",
                           (unsigned long long)info.claimed_size,
                           (unsigned long long)actual_size);
            }
            return false;
        }
        if (produced_is_ncsd(wantCci, info.is_ncsd, info.kind) == info.is_ncsd) {
            sink.emit("Already decrypted, nothing to do.");
            progress.post(100, "Already decrypted, nothing to do.");
            return true;
        }
        converted_already_decrypted = true;
        sink.emit("input is already decrypted; converting container");
        return false;
    };

    if (already_decrypted_exit(fd_actual_size)) return 10;

    FdGuard fd_guard;

    {
        int dup_fd = -1;
        std::string p = try_fd_path(inFd, dup_fd);
        if (!sniffed_ok && fd_is_seekable_regular(inFd)) {
            /* A seekable regular file the fd sniff already rejected:
             * sniffing the same bytes again cannot identify them as
             * a CIA/NCSD, so refuse here rather than staging a copy
             * (a bare NCCH never reaches this branch -- the
             * container gate above refused it). Decided on
             * seekability alone, not on try_fd_path's reopenable
             * path: a seekable fd whose /proc/self/fd path will not
             * reopen still had an authoritative pread sniff, and
             * staging it whole would only relearn the verdict at
             * multi-gigabyte cost. Only a pipe (not seekable
             * regular) stages below to be sniffed. */
            if (dup_fd >= 0) close(dup_fd);
            emit_not_identified();
            return 12;
        }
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
            /* The reported input size (the NDS shape): for a
             * pipe-backed fd it is both the progress denominator
             * and the expected count the staging copy verifies, so
             * a provider ending its stream early fails here as a
             * read error instead of staging a truncated file the
             * staged sniff would happily read headers off. A
             * regular source verifies against its fstat size
             * regardless (copy_file.h). */
            uint64_t size_hint = inputSizeHint > 0
                                 ? (uint64_t)inputSizeHint : 0;
            if (!copy_fd_to_path(inFd, input_path, copy_out, copy_opts,
                                 size_hint, size_hint)) {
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
        /* The fd sniff failed (a pipe cannot be pread), so the
         * input was staged to a regular file above: sniff that
         * staged file once. Anything it does not identify as a
         * CIA/NCSD is refused with 12 here. */
        progress.post(10, "Reading metadata");
        SniffedMetadata staged;
        bool staged_ok = false;
        {
            FdGuard staged_fd;
            staged_fd.fd = open(input_path_for_tools.c_str(),
                                O_RDONLY | O_LARGEFILE);
            if (staged_fd.fd >= 0) {
                staged_ok = sniff_metadata_from_fd(staged_fd.fd, staged,
                                                   true, &cancelled)
                         && staged.valid;
            }
        }
        /* As at the fd sniff above: a cancel that aborted this
         * sniff is the cancelled outcome (13), not the
         * not-identified refusal below. */
        if (!staged_ok && bail_if_cancelled()) return 13;
        if (!staged_ok) {
            emit_not_identified();
            return 12;
        }
        /* The staged counterpart of the fd-sniff container gate
         * above: a pipe-delivered bare NCCH is refused the same
         * way, before its fields can reach the pipeline. */
        if (staged.container != "cia" && staged.container != "ncsd") {
            emit_not_identified();
            return 12;
        }
        info.title_id = staged.title_id;
        info.title_version = staged.title_version;
        info.already_decrypted = staged.already_decrypted;
        info.is_ncsd = (staged.container == "ncsd");
        info.needs_seed = staged.needs_seed;
        info.claimed_size = staged.claimed_size;
        info.kind = classify_kind(info.title_id);
        emit_metadata(sink, info);

        /* A DSiWare (TWL) CIA holds an SRL, not NCCH partitions, so
         * it must not enter the NCCH pipeline below either. */
        if (staged.is_twl_cia) {
            sink.emit("ERR: this is a DSiWare CIA; it is decrypted as a DS/DSi title, not as a 3DS title.");
            return 25;
        }
    }

    /* Re-ask the already-decrypted exit before the seed fetch: when
     * the fd sniff failed (a pipe cannot be pread) and the metadata
     * came from the staged-file sniff, a same-container no-op
     * must return 10 without the seed fetch's possible network work.
     * The guard in already_decrypted_exit keeps this to one line
     * when the first ask already ran -- the conversion latch and,
     * for a truncated claim, the truncated note's latch. */
    uint64_t staged_actual_size = 0;
    {
        struct stat staged_st;
        if (stat(input_path_for_tools.c_str(), &staged_st) == 0
            && staged_st.st_size > 0) {
            staged_actual_size = (uint64_t)staged_st.st_size;
        }
    }
    if (already_decrypted_exit(staged_actual_size)) return 10;

    /* Poll before the seed fetch too: it can spend seconds in the
     * Kotlin callback (bounded there by connect/read timeouts, but
     * still under g_process_mutex), and a stop pressed during the
     * staging above should not start it. The check after the fetch
     * below covers a stop pressed while it runs. */
    if (bail_if_cancelled()) return 13;

    /* Seed gating reads needs_seed off the sniff that filled info
     * (the fd sniff above, or the staged-file sniff): -1 when no
     * sniff settled it, which takes the same seeddb-first,
     * CDN-fallback path inside fetch_cdn_seed_hex as a title known
     * to need a seed. */
    std::string cdn_seed_hex = fetch_cdn_seed_hex(seedFetcher, &sink,
                                                  info.title_id,
                                                  info.already_decrypted,
                                                  info.needs_seed, seeddb_path);

    if (bail_if_cancelled()) return 13;
    progress.post(20, "Extracting partitions");
    std::vector<Partition> partitions;
    if (info.is_ncsd) {
        sink.emit("input is NCSD (.3ds/.cci); carving partitions directly");
        CopyOptions carve_opts;
        carve_opts.cancelled = cancelled;
        /* A CIA output drops system-update partitions at carve time
         * (see carve_ncsd_partitions); an NCSD rebuild keeps them. */
        bool skip_update_cfa = !produced_is_ncsd(wantCci, info.is_ncsd, info.kind);
        CopyOutcome carve_copy;
        if (!carve_ncsd_partitions(input_path_for_tools, contents_dir, partitions,
                                   skip_update_cfa, &sink, carve_opts, &carve_copy)) {
            if (cancelled() || carve_copy.cancelled) {
                sink.emit("Cancelled by user.");
                return 13;
            }
            /* A copy failure (full cache, refused size, lost write
             * access) names its own errno via emit_copy_error, like
             * every other copy path; only a carve that never copied
             * (bad header, extent past the input) is blamed on the
             * dump below. */
            if (carve_copy.error != 0) {
                emit_copy_error(sink, "carve of an NCSD partition to the working file",
                                carve_copy, false);
                return 5;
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
        if (bail_if_cancelled()) return 13;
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
            DIR *d = opendir(contents_dir.c_str());
            if (d) {
                struct dirent *e;
                while ((e = readdir(d)) != nullptr) {
                    std::string n = e->d_name;
                    if (n == "." || n == "..") continue;
                    file_count++;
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
            sink.emitf("ERR: ctrtool extracted files into %s, but none look like NCCH partitions.", contents_dir.c_str());
            sink.emit("Most common reasons:");
            sink.emit("  - The CIA/3DS/CCI is malformed or truncated.");
            sink.emit("  - The title uses an unusual layout the engine doesn't recognise.");
            sink.emit("Try re-downloading the file, or pick a different one.");
            return 6;
        }
    }
    sink.emitf("extracted %zu partition(s)%s", partitions.size(),
               info.is_ncsd ? "" : " (TMD enabled count above)");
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
        NcchRegionsResult regions = read_ncch_regions(p, reg);
        if (regions == NcchRegionsResult::NotNcch) {
            /* A manual/data content carries no NCCH header: it
             * passes through the region pass unmodified (the
             * marking stage below passes it the same way). */
            sink.emitf("partition slot=%d is not an NCCH; leaving it as extracted", p.slot);
            continue;
        }
        if (regions != NcchRegionsResult::Ok) {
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
        if (bail_if_cancelled()) return 13;
        sink.emitf("[ctrtool decrypt-regions exit=%d]", rc);
        if (rc != 0) {
            sink.emit("ERR: ctrtool failed while decrypting NCCH regions for this partition.");
            emit_region_help();
            return 9;
        }

        struct SpliceJob {
            bool needed = false;
            uint64_t dst_offset = 0;
            uint64_t copy_len = 0;
            std::string src_path;
            const char *region_name = "";
        };
        std::array<SpliceJob, 3> jobs;
        struct stat st;
        /* A region file larger than its declared extent is refused
         * outright: the NCCH header (validated in-bounds and
         * disjoint in read_ncch_regions) caps every splice, so
         * ctrtool output can never write past offset+declared. A
         * file at exactly the declared size is the norm; a shorter
         * one (ctrtool's proto-format exheader, a padded ExeFS)
         * splices in full, as before. */
        auto check_region_file = [&](const char *path, uint64_t declared,
                                     uint64_t dst_offset,
                                     const char *region_name) -> bool {
            if (stat(path, &st) != 0) {
                sink.emitf("ERR: ctrtool reported success but the %s region file is missing (%s).",
                           region_name, path);
                emit_region_help();
                return false;
            }
            if (st.st_size < 0 || (uint64_t)st.st_size > declared) {
                sink.emitf("ERR: ctrtool wrote %lld bytes for the %s region, more than the %llu declared in the NCCH header (%s).",
                           (long long)st.st_size, region_name,
                           (unsigned long long)declared, path);
                emit_region_help();
                return false;
            }
            sink.emitf("  splicing %s (%lld bytes) -> 0x%llx",
                       region_name, (long long)st.st_size,
                       (unsigned long long)dst_offset);
            return true;
        };
        if (reg.exhdr_size > 0) {
            if (!check_region_file(eh_path.c_str(), reg.exhdr_size, reg.exhdr_off, "exheader")) return 9;
            jobs[0] = { true, reg.exhdr_off, (uint64_t)st.st_size, eh_path, "exheader" };
        }
        if (reg.exefs_size > 0) {
            if (!check_region_file(ef_path.c_str(), reg.exefs_size, reg.exefs_off, "exefs")) return 9;
            jobs[1] = { true, reg.exefs_off, (uint64_t)st.st_size, ef_path, "exefs" };
        }
        if (reg.romfs_size > 0) {
            if (!check_region_file(rf_path.c_str(), reg.romfs_size, reg.romfs_off, "romfs")) return 9;
            jobs[2] = { true, reg.romfs_off, (uint64_t)st.st_size, rf_path, "romfs" };
        }

        CopyOptions splice_opts;
        splice_opts.cancelled = cancelled;
        std::array<std::thread, 3> threads;
        std::array<bool, 3> results{ true, true, true };
        std::array<bool, 3> started{ false, false, false };
        /* Thread creation can throw under resource exhaustion: an
         * escaping throw here would destroy `threads` holding
         * joinable threads and terminate the process. Catch the
         * creation failure, join what started, and run the splices
         * whose threads never started inline below; an exception
         * inside a splice thread settles its slot false instead of
         * terminating. */
        for (int i = 0; i < 3; ++i) {
            if (!jobs[i].needed) continue;
            try {
                threads[i] = std::thread([&, i]() {
                    try {
                        results[i] = splice_region(p.path, jobs[i].dst_offset, jobs[i].src_path, jobs[i].copy_len, splice_opts);
                    } catch (...) {
                        results[i] = false;
                    }
                });
                started[i] = true;
            } catch (...) {
                started[i] = false;
            }
        }
        for (auto &t : threads) if (t.joinable()) t.join();
        for (int i = 0; i < 3; ++i) {
            if (!jobs[i].needed || started[i]) continue;
            try {
                results[i] = splice_region(p.path, jobs[i].dst_offset, jobs[i].src_path, jobs[i].copy_len, splice_opts);
            } catch (...) {
                results[i] = false;
            }
        }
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
            sink.emitf("ERR: could not mark %s as decrypted (%d: %s).",
                       p.path.c_str(), rc, strerror(rc));
            emit_region_help();
            return 9;
        }
    }

    if (info.is_ncsd && produced_is_ncsd(wantCci, info.is_ncsd, info.kind)) {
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
    bool build_ncsd = produced_is_ncsd(wantCci, info.is_ncsd, info.kind);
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
        /* Stock card-info data for a CCI build: without -devcci
         * makerom seeds its card-seed block from rand() (srand(time(0))),
         * so the same CIA decrypts to a different .cci every run; the
         * stock variant (fixed title key, zero nonce) keeps the output
         * byte-reproducible like every other transform here. */
        if (build_ncsd) {
            argv.push("-devcci");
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
         * exheader remaster version. */
        if (!build_ncsd && !info.is_ncsd && !info.title_version.empty()) {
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
        if (bail_if_cancelled()) return 13;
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

jobject preview_impl(
    JNIEnv *env, jobject /*thiz*/,
    jint inFd, jstring jSeedDb, jstring jTmpDir,
    jobject seedFetcherCallback,
    jobject sniffCancelCallback) {

    /* This preview's own token, built before the lock so taking
     * g_process_mutex below can poll it: a preview started behind a
     * running job would otherwise park on the blocking lock for the
     * whole job, ignore Stop, and then run its sniff for a caller
     * already gone (the ndsInfo slow paths' shape). A fire while
     * queued settles as the plain null below, like every other
     * failed preview; Kotlin's re-check after this call propagates
     * the cancellation. */
    CancelPoller sniff_cancel = cancel_poller(env, sniffCancelCallback);
    std::unique_lock<std::mutex> lock;
    if (!lock_process_mutex_polling(
            [&]() -> bool { return sniff_cancel.cancelled(); }, lock)) {
        return nullptr;
    }

    std::string seeddb_path;
    std::string tmp_dir;
    if (!jstring_to_string(env, jSeedDb, seeddb_path) ||
        !jstring_to_string(env, jTmpDir, tmp_dir)) {
        return nullptr;
    }

    SeedFetcher seedFetcher = seed_fetcher(env, seedFetcherCallback);

    /* Never clear or poll g_cancel here: clearing would steal a stop
     * pressed for a job queued on g_process_mutex behind this
     * preview, and polling it would let a stale flag from a finished
     * job skip this preview (and a preview cancellation never
     * reaches the global flag at all). The preview polls its own
     * per-call token instead (the sniff-cancel callback, the
     * ndsInfo pattern): to bound the sniff walk below and to skip
     * its ctrtool icon run when the caller job has already
     * cancelled -- the sniff fields are then returned without a
     * name/icon, exactly like a failed --exefs run -- and Kotlin
     * re-checks its job after this call and propagates the
     * cancellation. Passing the per-call token keeps that true for
     * the walk too: the token polls the caller job, never g_cancel,
     * so a cancelled sniff cannot poison a job queued behind this
     * preview. Jobs clear the global flag in Kotlin before entering
     * native (see nativeClearCancel). */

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
    /* The sniff polls this preview's own token once per CIA
     * content (the decrypt job's shape at its fd sniff, the bundle
     * lister's at its enrichment sniff): a crafted all-clear CIA
     * would otherwise pread up to 65535 content headers under
     * g_process_mutex while the caller waits to stop. A fired poll
     * settles nothing (the sniff answers false), so the preview
     * answers null at once below and Kotlin's re-check after this
     * call propagates the cancellation. */
    std::function<bool()> sniff_cancelled = [&]() -> bool {
        return sniff_cancel.cancelled();
    };
    SniffedMetadata sniffed;
    if (!sniff_metadata_from_fd(inFd, sniffed, true, &sniff_cancelled)
        || !sniffed.valid) {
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
    bool run_icon = !sniffed.is_twl_cia && !sniff_cancel.cancelled();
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
            int rc = 1;
            /* A cancellation landing during the seed fetch above
             * (the Kotlin callback folds it to a null seed) skips
             * the icon run entirely; one landing during the run
             * lets it finish in-process, and Kotlin's re-check
             * after this call drops the result. */
            if (!sniff_cancel.cancelled()) {
                rc = ctrtool_main(argv.size(), argv.data(), empty_envp);
            }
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

    /* Through utf8_sanitised like every other string crossing to
     * Kotlin: the SMDH title name is standard UTF-8 (4-byte
     * supplementary sequences included), which NewStringUTF would
     * reject verbatim, and any control in it must not ride along. */
    auto set_string = [&](const char *field, const std::string &val) {
        jfieldID f = env->GetFieldID(cls, field, "Ljava/lang/String;");
        if (!f) return;
        jstring js = env->NewStringUTF(utf8_sanitised(val).c_str());
        env->SetObjectField(result, f, js);
        env->DeleteLocalRef(js);
    };
    set_string("name", parsed ? name : std::string());
    set_string("titleId", sniffed.title_id);
    /* As sniffed: a CIA's TMD version, or empty for an NCSD (which
     * has none -- the UI subtitle omits a blank version). */
    set_string("version", sniffed.title_version);
    fill_sniff_fields(env, cls, result, sniffed, kind);
    set_string("container", sniffed.container);
    /* The raw NCCH header version (u16 at NCCH+0x12) and its content
     * size, for callers that pack (the bundle metadata blob carries
     * the NCCH version; the display version above never does). */
    {
        jfieldID fv = env->GetFieldID(cls, "ncchVersion", "I");
        if (fv) env->SetIntField(result, fv, (jint)sniffed.ncch_version);
        jfieldID fs = env->GetFieldID(cls, "contentSize", "J");
        if (fs) env->SetLongField(result, fs, (jlong)sniffed.content_size);
    }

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
jobject cia_tile_info_impl(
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
        jstring js = env->NewStringUTF(utf8_sanitised(val).c_str());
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
 * cannot settle (a pipe fd cannot be pread, the file is not
 * a CIA/NCSD -- a bare NCCH included, its container is neither,
 * however NoCrypto it reads -- or the native call failed): the
 * caller falls through to the decrypt entry, whose own sniff
 * settles the same fields (and refuses the NCCH there). A DSiWare CIA is
 * null here too: it is an NDS-family input and the NDS sniff
 * decides for it. Takes no g_process_mutex and never clears or
 * polls g_cancel: the whole call is a pure pread sniff plus
 * building its own result object, so it touches none of the
 * shared job state (g_cancel, StdoutCapture, the staging dirs)
 * the mutex exists for -- per-item profile calls must not queue
 * behind a running job (cancel_flag.h). The sniff polls only the
 * caller job's own per-call token (the sniff-cancel callback, as
 * nativePreview takes): a crafted all-clear CIA's walk, which no
 * settlement break can stop while every content reads plain
 * NoCrypto, answers null at the first poll after the caller stops
 * instead of pread-ing up to 65535 content headers on the
 * batch-prep path. */
jobject cia_profile_impl(
    JNIEnv *env, jobject /*thiz*/, jint inFd,
    jobject sniffCancelCallback) {

    CancelPoller sniff_cancel = cancel_poller(env, sniffCancelCallback);
    std::function<bool()> sniff_cancelled = [&]() -> bool {
        return sniff_cancel.cancelled();
    };
    SniffedMetadata sniffed;
    /* Profile sniff (want_needs_seed=false): fill_sniff_fields
     * carries no seed need, so no content pays the title-key
     * derivation and header decrypt a seed verdict costs, and the
     * CIA walk stops once already_decrypted is settled -- or at
     * the token poll per content when it never settles. */
    if (!sniff_metadata_from_fd(inFd, sniffed, false, &sniff_cancelled)
        || !sniffed.valid
        || sniffed.is_twl_cia
        || (sniffed.container != "cia" && sniffed.container != "ncsd")) {
        return nullptr;
    }
    CiaKind kind = classify_kind(sniffed.title_id);

    jclass cls = env->FindClass("io/github/cia3ds/jni/Cia3ds$CiaProfileResult");
    if (!cls) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jobject result = env->NewObject(cls, ctor);
    if (!result) return nullptr;

    fill_sniff_fields(env, cls, result, sniffed, kind);
    /* The sniffed container ("cia"/"ncsd" -- this entry refuses
     * every other container above), carried whole like
     * PreviewResult's: the Kotlin no-op decision reads it, so a
     * bare-NCCH profile can never settle as a same-container skip
     * on isNcsd alone. */
    {
        jfieldID f = env->GetFieldID(cls, "container", "Ljava/lang/String;");
        if (f) {
            jstring js = env->NewStringUTF(utf8_sanitised(sniffed.container).c_str());
            env->SetObjectField(result, f, js);
            env->DeleteLocalRef(js);
        }
    }
    return result;
}

} // namespace

/* The JNI entries over the impls above, each under catch(...): an
 * exception escaping across JNI aborts the process, so an escape
 * settles as the entry's ordinary failure result instead (the
 * archive_jni.cpp shape). nativeDecryptCia answers 3, which is in
 * no rc table -- Kotlin renders it as a generic engine failure --
 * rather than a coded failure (workdir, staging, ctrtool) that
 * never happened. The preview waiters and the tile entry answer
 * null, which Kotlin already reads as "could not settle". nativeCancel and
 * nativeClearCancel below stay unwrapped: a single atomic store
 * cannot throw. */
extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeDecryptCia(
    JNIEnv *env, jobject thiz,
    jint inFd, jint outFd,
    jstring jSeedDb, jstring jTmpDir,
    jstring jOriginalName, jboolean wantCci, jlong inputSizeHint,
    jobject progressCallback,
    jobject logCallback,
    jobject seedFetcherCallback) {
    try {
        return decrypt_cia_impl(env, thiz, inFd, outFd, jSeedDb, jTmpDir,
                                jOriginalName, wantCci, inputSizeHint,
                                progressCallback,
                                logCallback, seedFetcherCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGE("nativeDecryptCia: exception escaped the engine");
        return 3;
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativePreview(
    JNIEnv *env, jobject thiz,
    jint inFd, jstring jSeedDb, jstring jTmpDir,
    jobject seedFetcherCallback,
    jobject sniffCancelCallback) {
    try {
        return preview_impl(env, thiz, inFd, jSeedDb, jTmpDir,
                            seedFetcherCallback, sniffCancelCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGE("nativePreview: exception escaped the engine");
        return nullptr;
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeCiaTileInfo(
    JNIEnv *env, jobject thiz, jbyteArray jPrefix) {
    try {
        return cia_tile_info_impl(env, thiz, jPrefix);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGE("nativeCiaTileInfo: exception escaped the engine");
        return nullptr;
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeCiaProfile(
    JNIEnv *env, jobject thiz, jint inFd,
    jobject sniffCancelCallback) {
    try {
        return cia_profile_impl(env, thiz, inFd, sniffCancelCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGE("nativeCiaProfile: exception escaped the engine");
        return nullptr;
    }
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
