/* SPDX-License-Identifier: GPL-3.0-only */

/* Title-folder inputs for WUA export (RESEARCH.md section 10):
 * encrypted NUS folders and installed (decrypted) folders. The
 * NUS path reuses the disc FST/cluster code through
 * WiiuClusterSource: cluster i is the .app file of the TMD content
 * with index i, read at offset 0 inside its own file (Cemu
 * FSTDataSourceApp, src-cache FST.cpp:73-119; its folder open at
 * FST.cpp:404-461 reads the FST from content 0). The installed
 * path is a plain byte copy of the enumerated files. Both end in
 * the one WUA writer in wiiu_ops.cpp, once per title. */

#include "wiiu_folders.h"

#include "wiiu_wua.h"

#include "../jni/copy_file.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <map>
#include <memory>
#include <unistd.h>
#include <sys/stat.h>
#include <unordered_set>

#include <mbedtls/sha1.h>
#include <mbedtls/sha256.h>

namespace {

constexpr size_t kMetaMaxBytes = 256 * 1024;
constexpr size_t kIconMaxBytes = 4 * 1024 * 1024;
constexpr uint64_t kFstMaxBytes = 64ull * 1024 * 1024;

struct FdGuard {
    int fd = -1;
    ~FdGuard() {
        if (fd >= 0) close(fd);
    }
    FdGuard() = default;
    FdGuard(const FdGuard &) = delete;
    FdGuard &operator=(const FdGuard &) = delete;
};

/* Poll fd readable-with-cancel before one sequential read, so a
 * stalled pipe-backed SAF fd cannot park the read past Stop (the
 * between-chunk cancel check is only reached once a read returns).
 * No-op when the env carries no cancel callback. Returns 0, 13 when
 * cancelled while waiting, 33 on a poll failure. */
int waitReadable(int fd, const WiiuEnv &env) {
    if (!env.cancelled) return 0;
    CopyOptions opts;
    opts.cancelled = [&env]() { return env.isCancelled(); };
    CopyOutcome out;
    if (!copy_file_detail::wait_ready(fd, POLLIN, opts, out,
                                      CopyPhase::Read)) {
        return out.cancelled ? kWiiuCancelled : kWiiuIo;
    }
    return 0;
}

/* Sequential whole-file read of one opened fd into memory, bounded
 * by maxBytes: 34 past the bound, 33 on a read error, 13 when
 * cancelled between chunks. */
int readFdWhole(int fd, size_t maxBytes, const WiiuEnv &env,
                std::vector<uint8_t> &out) {
    out.clear();
    uint8_t buf[64 * 1024];
    while (true) {
        if (env.isCancelled()) return kWiiuCancelled;
        int wrc = waitReadable(fd, env);
        if (wrc != 0) return wrc;
        ssize_t n = read(fd, buf, sizeof(buf));
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return kWiiuIo;
        if (n == 0) return 0;
        if ((size_t)n > maxBytes - out.size()) return kWiiuCorrupt;
        out.insert(out.end(), buf, buf + n);
    }
}

bool parseMetaVersion(const std::string &text, uint32_t &out) {
    /* meta.xml title_version is a decimal unsignedInt on real
     * titles (app.xml's is hex; see resolvePlainIds). */
    size_t b = 0, e = text.size();
    while (b < e && (text[b] == ' ' || text[b] == '\t' || text[b] == '\n' ||
                     text[b] == '\r')) b++;
    while (e > b && (text[e - 1] == ' ' || text[e - 1] == '\t' ||
                     text[e - 1] == '\n' || text[e - 1] == '\r')) e--;
    if (b == e) return false;
    uint64_t v = 0;
    for (size_t i = b; i < e; i++) {
        if (text[i] < '0' || text[i] > '9') return false;
        v = v * 10 + (uint64_t)(text[i] - '0');
        if (v > 0xFFFFFFFFull) return false;
    }
    out = (uint32_t)v;
    return true;
}

/* ---------------- NUS volumes ---------------- */

/* Per-content .app reader with one fd open at a time: opening a
 * different content closes the previous one. A content the opener
 * cannot open is corrupt data (the TMD names it; the dump is
 * incomplete), a short tail past the file end reads as zeros (the
 * last raw sector of a content is only padded to 16 bytes in its
 * .app, and the bytes past the plaintext are never sliced out). */
class NusContentSource {
public:
    NusContentSource(std::function<int(uint32_t)> openContent,
                     std::vector<uint32_t> contentIdByIndex)
        : openContent_(std::move(openContent)),
          ids_(std::move(contentIdByIndex)),
          sizes_(ids_.size(), UINT64_MAX) {}

    ~NusContentSource() { closeFd(); }
    NusContentSource(const NusContentSource &) = delete;
    NusContentSource &operator=(const NusContentSource &) = delete;

    WiiuClusterSource clusterSource() {
        WiiuClusterSource source;
        source.readCluster =
            [this](uint32_t clusterIndex, uint64_t offsetInCluster,
                   uint8_t *buf, size_t len) {
                return readCluster(clusterIndex, offsetInCluster, buf, len);
            };
        return source;
    }

    /* True once an opener reported a provider/IO failure (-2)
     * rather than a merely missing .app (-1): reads then surface
     * as I/O (33), not corrupt (34). */
    bool ioFailed() const { return ioFailed_; }

    /* Stored byte size of one content's .app; 0 when there is no
     * such content or it cannot be opened. */
    uint64_t discSize(uint32_t clusterIndex) {
        if (clusterIndex >= ids_.size()) return 0;
        if (fdFor(clusterIndex) < 0) return 0;
        if (sizes_[clusterIndex] == UINT64_MAX) {
            struct stat st {};
            if (fstat(fd_, &st) == 0 && st.st_size >= 0) {
                sizes_[clusterIndex] = (uint64_t)st.st_size;
            } else {
                return UINT64_MAX;
            }
        }
        return sizes_[clusterIndex];
    }

private:
    int fdFor(uint32_t clusterIndex) {
        if (clusterIndex >= ids_.size()) return -1;
        if (fd_ >= 0 && fdIndex_ == clusterIndex) return fd_;
        closeFd();
        int fd = openContent_ ? openContent_(ids_[clusterIndex]) : -1;
        if (fd == -2) ioFailed_ = true;
        if (fd < 0) return -1;
        fd_ = fd;
        fdIndex_ = clusterIndex;
        struct stat st {};
        if (fstat(fd, &st) == 0 && st.st_size >= 0) {
            sizes_[clusterIndex] = (uint64_t)st.st_size;
        }
        return fd_;
    }

    WiiuReadStatus readCluster(uint32_t clusterIndex, uint64_t off,
                               uint8_t *buf, size_t len) {
        if (len == 0) return WiiuReadStatus::Ok;
        if (fdFor(clusterIndex) < 0) {
            return ioFailed_ ? WiiuReadStatus::IoError
                             : WiiuReadStatus::Corrupt;
        }
        const uint64_t knownSize = sizes_[clusterIndex];
        if (knownSize != UINT64_MAX && off >= knownSize) {
            return WiiuReadStatus::OutOfBounds;
        }
        size_t done = 0;
        while (done < len) {
            if (knownSize != UINT64_MAX && off + done >= knownSize) {
                std::memset(buf + done, 0, len - done);
                break;
            }
            size_t want = len - done;
            if (knownSize != UINT64_MAX) {
                want = std::min<uint64_t>(want, knownSize - (off + done));
            }
            ssize_t n = pread(fd_, buf + done, want, (off_t)(off + done));
            if (n < 0 && errno == EINTR) continue;
            if (n < 0) return WiiuReadStatus::IoError;
            if (n == 0) {
                std::memset(buf + done, 0, len - done);
                break;
            }
            done += (size_t)n;
        }
        return WiiuReadStatus::Ok;
    }

    void closeFd() {
        if (fd_ >= 0) close(fd_);
        fd_ = -1;
        fdIndex_ = UINT32_MAX;
    }

    std::function<int(uint32_t)> openContent_;
    std::vector<uint32_t> ids_;
    std::vector<uint64_t> sizes_;
    int fd_ = -1;
    uint32_t fdIndex_ = UINT32_MAX;
    bool ioFailed_ = false;
};

struct NusVolume {
    WiiuTmd tmd;
    std::vector<const WiiuTmdContent *> byIndex;
    WiiuTicket ticket;
    bool hasTicket = false;
    std::unique_ptr<NusContentSource> sourceImpl;
    WiiuClusterSource source;
    WiiuFst fst;
    std::string keySource; /* "titlekey" | "common" */
    int keyIndex = -1;
};

/* Open a NUS title: parse the TMD (contents by index) and ticket,
 * match the title key (TID-matched candidate first, then the
 * common key unwrapping the ticket; RESEARCH.md sections 9/10.2),
 * and load the FST from content 0. Each key is proven by the FST
 * first block, read raw (content 0 as one IV-0 CBC stream, Cemu's
 * OpenFST) and, when the TMD marks content 0 hashed and the raw
 * read shows no magic, as a hashed first block. Returns 0, 32 (no
 * title key), 13/33/34. */
int openNusVolume(const WiiuNusTitle &title,
                  const std::vector<WiiuCandidate> &candidates,
                  const WiiuKey &commonKey, const WiiuEnv &env,
                  NusVolume &vol) {
    if (!wiiuParseTmd(title.tmd.data(), title.tmd.size(), vol.tmd)) {
        return kWiiuCorrupt;
    }
    const uint32_t count = vol.tmd.contentCount;
    if (count == 0) return kWiiuCorrupt;
    vol.byIndex.assign(count, nullptr);
    std::vector<uint32_t> ids(count, 0);
    for (const auto &c : vol.tmd.contents) {
        if (c.index >= count || vol.byIndex[c.index] != nullptr) {
            return kWiiuCorrupt;
        }
        vol.byIndex[c.index] = &c;
        ids[c.index] = c.contentId;
    }
    if (!title.ticket.empty()) {
        if (!wiiuParseTicket(title.ticket.data(), title.ticket.size(),
                             vol.ticket)) {
            return kWiiuCorrupt;
        }
        vol.hasTicket = true;
        if (vol.ticket.personalized) return kWiiuCorrupt;
    }

    const WiiuTmdContent &c0 = *vol.byIndex[0];
    if (c0.size < 0x20 || c0.size > kFstMaxBytes) return kWiiuCorrupt;
    const bool hashedFlag = (c0.type & 0x0002) != 0;

    vol.sourceImpl =
        std::make_unique<NusContentSource>(title.openContent, ids);
    vol.source = vol.sourceImpl->clusterSource();

    /* 0 = key proven raw, 2 = proven hashed, 32 = no magic under
     * this key; 33/34 are read failures, never wrong-key results. */
    auto tryKey = [&](const WiiuKey &key, int &modeOut) -> int {
        uint8_t plain[16];
        int rc = wiiuClusterFirstBlock(vol.source, 0, 0, key, plain);
        if (rc == 0 && wiiuFstPlainIsMagic(plain)) {
            modeOut = 0;
            return 0;
        }
        if (rc != 0) return rc;
        if (hashedFlag) {
            rc = wiiuClusterFirstBlock(vol.source, 0, 2, key, plain);
            if (rc == 0 && wiiuFstPlainIsMagic(plain)) {
                modeOut = 2;
                return 0;
            }
            if (rc != 0) return rc;
        }
        return kWiiuNoTitleKey;
    };

    int mode = -1;
    WiiuKey titleKey{};
    bool haveKey = false;
    for (size_t i = 0; i < candidates.size() && !haveKey; i++) {
        if (candidates[i].titleId == 0 ||
            candidates[i].titleId != vol.tmd.titleId) {
            continue;
        }
        if (env.isCancelled()) return kWiiuCancelled;
        int trc = tryKey(candidates[i].key, mode);
        if (trc == kWiiuIo || trc == kWiiuCorrupt) return trc;
        if (trc == 0) {
            vol.keySource = "titlekey";
            vol.keyIndex = (int)i;
            titleKey = candidates[i].key;
            haveKey = true;
        }
    }
    if (!haveKey && vol.hasTicket) {
        if (env.isCancelled()) return kWiiuCancelled;
        WiiuKey unwrapped{};
        wiiuUnwrapTitleKey(vol.ticket, commonKey, unwrapped);
        int trc = tryKey(unwrapped, mode);
        if (trc == kWiiuIo || trc == kWiiuCorrupt) {
            wiiuZeroize(unwrapped);
            return trc;
        }
        if (trc == 0) {
            vol.keySource = "common";
            vol.keyIndex = -1;
            titleKey = unwrapped;
            haveKey = true;
        }
        wiiuZeroize(unwrapped);
    }
    if (!haveKey) return kWiiuNoTitleKey;

    /* The FST is content 0 read as one file through a synthetic
     * one-cluster volume, so raw CBC chaining and hashed-block
     * decryption (with H0 checks) are exactly the disc code. For
     * a hashed content the plaintext is at most blocks*0xFC00 of
     * its stored size; the TMD size may name either number. */
    uint64_t readSize = c0.size;
    if (mode == 2) {
        uint64_t stored = vol.sourceImpl->discSize(0);
        if (vol.sourceImpl->ioFailed()) {
            wiiuZeroize(titleKey);
            return kWiiuIo;
        }
        uint64_t blocks = (stored + 0xFFFF) / 0x10000;
        readSize = std::min<uint64_t>(c0.size, blocks * 0xFC00ull);
        if (readSize < 0x20) {
            wiiuZeroize(titleKey);
            return kWiiuCorrupt;
        }
    }
    WiiuFst tmp;
    tmp.offsetFactor = 1;
    tmp.partitionByteOffset = 0;
    tmp.key = titleKey;
    tmp.hasKey = true;
    WiiuCluster cl;
    cl.offsetSectors = 0;
    cl.sizeSectors = (uint32_t)((readSize + 0x7FFF) / 0x8000);
    cl.hashMode = (uint8_t)mode;
    tmp.clusters.push_back(cl);
    WiiuFileEntry entry;
    entry.offset = 0;
    entry.size = (uint32_t)readSize;
    entry.clusterIndex = 0;
    std::vector<uint8_t> fstBytes((size_t)readSize);
    int rc = wiiuReadFileAt(vol.source, tmp, entry, 0, fstBytes.data(),
                            fstBytes.size());
    tmp.wipe();
    if (rc != 0) {
        wiiuZeroize(titleKey);
        return rc;
    }
    rc = wiiuParseFstBytes(
        fstBytes.data(), fstBytes.size(), titleKey,
        [&](uint32_t clusterIndex, const WiiuCluster &cluster) {
            if (clusterIndex >= vol.byIndex.size() ||
                vol.byIndex[clusterIndex] == nullptr) {
                return false;
            }
            if (cluster.sizeSectors == 0) return true;
            /* Validate against the TMD record, not by opening the
             * .app: opening every content here costs a provider
             * round-trip each to learn nothing the TMD does not
             * say, and a missing .app surfaces as corrupt on the
             * read that needs it. (An exact stored-size check
             * would also reject real folders: an .app raw tail is
             * padded to 16 bytes, not to a disc sector.) */
            return vol.byIndex[clusterIndex]->size > 0;
        },
        0, vol.fst);
    wiiuZeroize(titleKey);
    if (rc == kWiiuBadFstMagic) return kWiiuNoTitleKey;
    if (rc != 0) return rc;
    /* One FST cluster per TMD content (Cemu OpenFST). */
    if (vol.fst.clusters.size() != count) return kWiiuCorrupt;
    return 0;
}


/* Verify every content of an opened NUS volume against its TMD
 * (Bundle inputs only; the Decrypt folder path keeps its probe-
 * level proof). Hashed contents (type 0x0002): the .h3 file must
 * be present, its digest must equal the TMD content hash (SHA-1
 * when type 0x2000 is set, SHA-256 otherwise -- JNUSLib
 * DataProviderUtils.saveContentH3Hash, Cemu FST.cpp OpenFST), and
 * every H3 entry must cover its H2 block: SHA-1 of the 16 H2
 * hashes in the first hashed block of each 4096-block group
 * (JNUSLib HashUtil.checkFileChunkHashes). Raw contents: SHA-1 /
 * SHA-256 over the decrypted content in order (Cemu FST.cpp
 * GetDecryptedRawBlock). Any absence or mismatch refuses the
 * title (34) with the content ID in the log. */
void logContentRefusal(const WiiuEnv &env, const char *what,
                       uint32_t contentId) {
    if (!env.log) return;
    char buf[128];
    std::snprintf(buf, sizeof(buf), "content %08x: %s", contentId, what);
    env.log->emit(buf);
}

int verifyNusContents(NusVolume &vol, const WiiuNusTitle &nus,
                      const WiiuEnv &env) {
    if (!vol.fst.hasKey) return kWiiuCorrupt;
    const uint32_t count = vol.tmd.contentCount;
    for (uint32_t idx = 0; idx < count; idx++) {
        if (env.isCancelled()) return kWiiuCancelled;
        const WiiuTmdContent &c = *vol.byIndex[idx];
        const uint64_t stored = vol.sourceImpl->discSize(idx);
        if (vol.sourceImpl->ioFailed()) return kWiiuIo;
        if (stored == 0) {
            logContentRefusal(env, "missing .app file", c.contentId);
            return kWiiuCorrupt;
        }
        const bool useSha1 = (c.type & 0x2000) != 0;
        if ((c.type & 0x0002) != 0) {
            /* Hashed: .h3 present, digest, then H3 covers H2. */
            if (!nus.openH3) {
                logContentRefusal(env, "missing .h3 file", c.contentId);
                return kWiiuCorrupt;
            }
            FdGuard guard;
            guard.fd = nus.openH3(c.contentId);
            if (guard.fd == -2) return kWiiuIo;
            if (guard.fd < 0) {
                logContentRefusal(env, "missing .h3 file", c.contentId);
                return kWiiuCorrupt;
            }
            std::vector<uint8_t> h3;
            int rc = readFdWhole(guard.fd, 32 * 1024 * 1024, env, h3);
            if (rc != 0) return rc;
            uint8_t digest[32];
            if (useSha1) {
                mbedtls_sha1(h3.data(), h3.size(), digest);
                if (std::memcmp(digest, c.hash, 20) != 0) {
                    logContentRefusal(env, ".h3 hash mismatch", c.contentId);
                    return kWiiuCorrupt;
                }
            } else {
                mbedtls_sha256(h3.data(), h3.size(), digest, 0);
                if (std::memcmp(digest, c.hash, 32) != 0) {
                    logContentRefusal(env, ".h3 hash mismatch", c.contentId);
                    return kWiiuCorrupt;
                }
            }
            const uint64_t blocks = (stored + 0xFFFF) / 0x10000;
            uint8_t hashArea[0x400];
            const uint8_t zeroIv[16] = {};
            for (uint64_t group = 0; group < blocks; group += 4096) {
                if (env.isCancelled()) return kWiiuCancelled;
                WiiuReadStatus st = vol.source.readCluster(
                    idx, group * 0x10000, hashArea, sizeof(hashArea));
                if (st == WiiuReadStatus::IoError) return kWiiuIo;
                if (st != WiiuReadStatus::Ok) {
                    logContentRefusal(env, "unreadable hashed block",
                                      c.contentId);
                    return kWiiuCorrupt;
                }
                if (!wiiuAesCbcDecryptInPlace(hashArea, sizeof(hashArea),
                                              vol.fst.key, zeroIv)) {
                    return kWiiuIo;
                }
                /* H2[16] at +640 of this block's hash area hash to
                 * the group's H3 entry (JNUSLib checkFileChunkHashes:
                 * H3 index ((block/4096)%16) into the .h3 file). */
                const size_t entryIdx = (size_t)((group / 4096) % 16);
                if (h3.size() < entryIdx * 20 + 20) {
                    logContentRefusal(env, ".h3 file too short",
                                      c.contentId);
                    return kWiiuCorrupt;
                }
                uint8_t h3Digest[20];
                mbedtls_sha1(hashArea + 640, 320, h3Digest);
                if (std::memcmp(h3Digest, h3.data() + entryIdx * 20, 20) != 0) {
                    logContentRefusal(env, ".h3 does not cover its H2 block",
                                      c.contentId);
                    return kWiiuCorrupt;
                }
            }
            continue;
        }
        /* Raw: hash the decrypted content in order. */
        /* Read through a synthetic one-cluster volume sized by
         * the TMD, as the FST load reads content 0: a real FST
         * cluster row's sector count need not cover the TMD size
         * (Smash's FST content names 0x10000 in the TMD over a
         * smaller FST row), and the capacity check would refuse
         * the tail the hash must cover. The cluster index stays
         * the content index, which the .app source maps. */
        WiiuFst tmpFst;
        tmpFst.offsetFactor = 1;
        tmpFst.partitionByteOffset = 0;
        tmpFst.key = vol.fst.key;
        tmpFst.hasKey = true;
        tmpFst.clusters.assign(idx + 1, WiiuCluster{});
        tmpFst.clusters[idx].sizeSectors =
            (uint32_t)std::max<uint64_t>((c.size + 0x7FFF) / 0x8000, 1);
        tmpFst.clusters[idx].hashMode = vol.fst.clusters[idx].hashMode;
        WiiuFileEntry entry;
        entry.clusterIndex = (uint16_t)idx;
        entry.offset = 0;
        entry.size = (uint32_t)std::min<uint64_t>(c.size, 0xFFFFFFFFull);
        mbedtls_sha1_context sha1Ctx;
        mbedtls_sha256_context sha256Ctx;
        if (useSha1) {
            mbedtls_sha1_init(&sha1Ctx);
            mbedtls_sha1_starts_ret(&sha1Ctx);
        } else {
            mbedtls_sha256_init(&sha256Ctx);
            mbedtls_sha256_starts_ret(&sha256Ctx, 0);
        }
        std::vector<uint8_t> buf(1024 * 1024);
        uint64_t done = 0;
        int rc = 0;
        while (done < c.size) {
            if (env.isCancelled()) {
                rc = kWiiuCancelled;
                break;
            }
            size_t want = (size_t)std::min<uint64_t>(buf.size(), c.size - done);
            rc = wiiuReadFileAt(vol.source, tmpFst, entry, done, buf.data(),
                                want);
            if (rc != 0) break;
            if (useSha1) {
                mbedtls_sha1_update_ret(&sha1Ctx, buf.data(), want);
            } else {
                mbedtls_sha256_update_ret(&sha256Ctx, buf.data(), want);
            }
            done += want;
        }
        uint8_t digest[32];
        if (useSha1) {
            mbedtls_sha1_finish_ret(&sha1Ctx, digest);
            mbedtls_sha1_free(&sha1Ctx);
            if (rc == 0 && std::memcmp(digest, c.hash, 20) != 0) {
                logContentRefusal(env, "content hash mismatch", c.contentId);
                return kWiiuCorrupt;
            }
        } else {
            mbedtls_sha256_finish_ret(&sha256Ctx, digest);
            mbedtls_sha256_free(&sha256Ctx);
            if (rc == 0 && std::memcmp(digest, c.hash, 32) != 0) {
                logContentRefusal(env, "content hash mismatch", c.contentId);
                return kWiiuCorrupt;
            }
        }
        if (rc != 0) {
            logContentRefusal(env, "unreadable content", c.contentId);
            return rc;
        }
    }
    return 0;
}

int probeNus(const WiiuNusTitle &title,
             const std::vector<WiiuCandidate> &candidates,
             const WiiuKey &commonKey, const WiiuEnv &env,
             WiiuProbeInfo &out) {
    out = WiiuProbeInfo{};
    out.container = "nus";
    out.isWiiu = true;
    out.sectorSize = 0x8000;

    NusVolume vol;
    int rc = openNusVolume(title, candidates, commonKey, env, vol);
    if (rc == kWiiuCancelled || rc == kWiiuIo) {
        out.probeFailed = true;
        return rc;
    }
    if (rc == kWiiuCorrupt) {
        out.state = "corrupt";
        return 0;
    }
    WiiuTitleProbe t;
    t.titleId = vol.tmd.titleId;
    t.version = vol.tmd.version;
    if (rc == kWiiuNoTitleKey) {
        t.keySource = "none";
        t.keyIndex = -1;
        out.titles.push_back(std::move(t));
        out.state = "notitlekey";
        return 0;
    }
    if (rc != 0) {
        out.state = "corrupt";
        return 0;
    }
    t.keySource = vol.keySource;
    t.keyIndex = vol.keyIndex;
    uint32_t count = 0;
    t.dataBytes = wiiuFstDataBytes(vol.fst, &count);
    t.fileCount = count;

    /* Same rule as the disc probe: a present but corrupt
     * meta/icon extract past a proven key is corrupt, not ready. */
    std::vector<uint8_t> metaData;
    bool found = false;
    int erc = wiiuExtractFile(vol.source, vol.fst, "meta/meta.xml",
                              kMetaMaxBytes, env, metaData, found);
    if (erc == kWiiuCancelled || erc == kWiiuIo) {
        out.probeFailed = true;
        return erc;
    }
    if (erc != 0) {
        out.state = "corrupt";
        return 0;
    }
    if (found) {
        t.name = wiiuMetaField(metaData, "longname_en");
        t.shortName = wiiuMetaField(metaData, "shortname_en");
        t.publisher = wiiuMetaField(metaData, "publisher_en");
        if (t.name.empty()) t.name = t.shortName;
    }
    std::vector<uint8_t> iconData;
    bool iconFound = false;
    int irc = wiiuExtractFile(vol.source, vol.fst, "meta/iconTex.tga",
                              kIconMaxBytes, env, iconData, iconFound);
    if (irc == kWiiuCancelled || irc == kWiiuIo) {
        out.probeFailed = true;
        return irc;
    }
    if (irc != 0) {
        out.state = "corrupt";
        return 0;
    }
    if (iconFound) out.icon = std::move(iconData);
    out.dataBytes = t.dataBytes;
    out.titles.push_back(std::move(t));
    out.state = "ready";
    return 0;
}

/* ---------------- installed (plain) volumes ---------------- */

std::string lowerOf(const std::string &s) {
    std::string out = s;
    for (char &c : out) {
        if (c >= 'A' && c <= 'Z') c = (char)(c - 'A' + 'a');
    }
    return out;
}

bool pathComponentsOk(const std::string &path, bool isDir) {
    if (path.empty() || path.front() == '/' || path.back() == '/') {
        return false;
    }
    size_t comps = 0;
    size_t at = 0;
    while (at <= path.size()) {
        size_t slash = path.find('/', at);
        size_t end = (slash == std::string::npos) ? path.size() : slash;
        if (end == at) return false;
        std::string comp = path.substr(at, end - at);
        if (comp == "." || comp == "..") return false;
        for (char c : comp) {
            if (c == '\\' || c == '\0') return false;
        }
        if (comps == 0) {
            std::string first = lowerOf(comp);
            if (first != "code" && first != "content" && first != "meta") {
                return false;
            }
        }
        comps++;
        if (slash == std::string::npos) break;
        at = slash + 1;
    }
    return isDir || comps >= 2;
}

/* Structural validation of an installed folder's enumeration:
 * component-safe paths under code/ content/ meta/, no duplicate
 * files, and the RESEARCH.md 10.1 shape (meta/ plus code/ or
 * content/). Dirs may name the three roots themselves. */
int validatePlain(const WiiuPlainTitle &title) {
    bool hasMeta = false, hasCodeOrContent = false;
    auto noteRoot = [&](const std::string &path) {
        size_t slash = path.find('/');
        std::string first = lowerOf(path.substr(0, slash));
        if (first == "meta") hasMeta = true;
        if (first == "code" || first == "content") hasCodeOrContent = true;
    };
    for (const auto &dir : title.dirs) {
        if (!pathComponentsOk(dir, true)) return kWiiuCorrupt;
        noteRoot(dir);
    }
    std::unordered_set<std::string> seen;
    for (const auto &f : title.files) {
        if (!pathComponentsOk(f.path, false)) return kWiiuCorrupt;
        if (!seen.insert(f.path).second) return kWiiuCorrupt;
        noteRoot(f.path);
    }
    if (!hasMeta || !hasCodeOrContent) return kWiiuNotWiiu;
    return 0;
}

bool equalLower(const std::string &a, const char *b) {
    size_t i = 0;
    for (; b[i] != '\0'; i++) {
        if (i >= a.size()) return false;
        char ca = a[i], cb = b[i];
        if (ca >= 'A' && ca <= 'Z') ca = (char)(ca - 'A' + 'a');
        if (cb >= 'A' && cb <= 'Z') cb = (char)(cb - 'A' + 'a');
        if (ca != cb) return false;
    }
    return i == a.size();
}

int findPlainFile(const WiiuPlainTitle &title, const char *path) {
    for (size_t i = 0; i < title.files.size(); i++) {
        if (equalLower(title.files[i].path, path)) return (int)i;
    }
    return -1;
}

/* Read one enumerated file whole (bounded). found=false when the
 * path is not in the enumeration. */
int readPlainFile(const WiiuPlainTitle &title, const char *path,
                  size_t maxBytes, const WiiuEnv &env,
                  std::vector<uint8_t> &out, bool &found) {
    found = false;
    out.clear();
    int index = findPlainFile(title, path);
    if (index < 0) return 0;
    found = true;
    if (title.files[index].size != UINT64_MAX &&
        title.files[index].size > maxBytes) {
        return kWiiuCorrupt;
    }
    FdGuard guard;
    guard.fd = title.openFile ? title.openFile((size_t)index) : -1;
    if (guard.fd < 0) return kWiiuIo;
    return readFdWhole(guard.fd, maxBytes, env, out);
}

/* Title identity for the WUA root: code/app.xml (title_id and
 * title_version as hex, Cemu TitleInfo.cpp), falling back to
 * meta/meta.xml (title_id hex, title_version decimal), then to
 * the caller-supplied fallback. Supplied-ness is tracked per
 * field: `version` is -1 when the caller supplied none (0 is a
 * real version), so a supplied title ID alone still lets
 * meta.xml supply the version. When the meta fallback read
 * meta/meta.xml, its bytes are handed back through metaOut /
 * metaFound so the probe does not open the same file twice. */
int resolvePlainIds(const WiiuPlainTitle &title, const WiiuEnv &env,
                    uint64_t &folderId, uint32_t &folderVersion,
                    std::vector<uint8_t> &metaOut, bool &metaFound) {
    folderId = title.titleId;
    folderVersion = title.version >= 0 ? (uint32_t)title.version : 0;
    bool haveId = folderId != 0;
    bool haveVer = title.version >= 0;
    metaOut.clear();
    metaFound = false;

    std::vector<uint8_t> data;
    bool found = false;
    int rc = readPlainFile(title, "code/app.xml", kMetaMaxBytes, env, data,
                           found);
    if (rc != 0) return rc;
    if (found) {
        WiiuAppXmlIdentity appIds = wiiuParseAppXml(data);
        if (appIds.hasTitleId) {
            folderId = appIds.titleId;
            haveId = true;
        }
        if (appIds.hasVersion) {
            folderVersion = appIds.version;
            haveVer = true;
        }
    }
    if (!haveId || !haveVer) {
        rc = readPlainFile(title, "meta/meta.xml", kMetaMaxBytes, env, data,
                           found);
        if (rc != 0) return rc;
        metaFound = found;
        if (found) {
            metaOut = data;
            std::string xml((const char *)data.data(), data.size());
            std::string idText, verText;
            uint64_t parsed = 0;
            if (wiiuXmlTag(xml, "title_id", idText) &&
                wiiuParseHexU64(idText, parsed) && parsed != 0) {
                folderId = parsed;
                haveId = true;
            }
            uint32_t parsedVer = 0;
            if (wiiuXmlTag(xml, "title_version", verText) &&
                parseMetaVersion(verText, parsedVer)) {
                /* A title version is a u16 everywhere else (TMD,
                 * app.xml masked in wiiuParseAppXml); mask the
                 * decimal meta value the same way. */
                folderVersion = parsedVer & 0xFFFF;
                haveVer = true;
            }
        }
    }
    return 0;
}

int probePlain(const WiiuPlainTitle &title, const WiiuEnv &env,
               WiiuProbeInfo &out) {
    out = WiiuProbeInfo{};
    out.container = "folder";
    out.isWiiu = true;
    out.sectorSize = 0x8000;

    int vrc = validatePlain(title);
    if (vrc == kWiiuNotWiiu) {
        out.state = "notwiiu";
        return 0;
    }
    if (vrc != 0) {
        out.state = "corrupt";
        return 0;
    }
    uint64_t folderId = 0;
    uint32_t folderVersion = 0;
    std::vector<uint8_t> resolvedMeta;
    bool resolvedMetaFound = false;
    int rc = resolvePlainIds(title, env, folderId, folderVersion,
                             resolvedMeta, resolvedMetaFound);
    if (rc == kWiiuCancelled || rc == kWiiuIo) {
        out.probeFailed = true;
        return rc;
    }
    if (rc != 0 || folderId == 0) {
        out.state = "corrupt";
        return 0;
    }

    WiiuTitleProbe t;
    t.titleId = folderId;
    t.version = folderVersion;
    t.keySource = "";
    uint64_t total = 0;
    for (const auto &f : title.files) {
        if (f.size != UINT64_MAX) total += f.size;
    }
    t.dataBytes = total;
    t.fileCount = (uint32_t)title.files.size();

    /* Reuse the meta.xml resolvePlainIds already read for the
     * identity fallback; only read it here when app.xml supplied
     * both fields and the fallback never opened it. */
    std::vector<uint8_t> metaData = resolvedMeta;
    bool found = resolvedMetaFound;
    if (!found) {
        rc = readPlainFile(title, "meta/meta.xml", kMetaMaxBytes, env,
                           metaData, found);
    } else {
        rc = 0;
    }
    if (rc == kWiiuCancelled || rc == kWiiuIo) {
        out.probeFailed = true;
        return rc;
    }
    if (rc != 0) {
        out.state = "corrupt";
        return 0;
    }
    if (found) {
        t.name = wiiuMetaField(metaData, "longname_en");
        t.shortName = wiiuMetaField(metaData, "shortname_en");
        t.publisher = wiiuMetaField(metaData, "publisher_en");
        if (t.name.empty()) t.name = t.shortName;
    }
    std::vector<uint8_t> iconData;
    bool iconFound = false;
    rc = readPlainFile(title, "meta/iconTex.tga", kIconMaxBytes, env,
                       iconData, iconFound);
    if (rc == kWiiuCancelled || rc == kWiiuIo) {
        out.probeFailed = true;
        return rc;
    }
    if (rc != 0) {
        out.state = "corrupt";
        return 0;
    }
    if (iconFound) out.icon = std::move(iconData);
    out.dataBytes = t.dataBytes;
    out.titles.push_back(std::move(t));
    out.state = "ready";
    return 0;
}

/* Stream one enumerated plain file to the WUA sink: sequential
 * reads (the fd need not be seekable), at most the enumerated
 * size when one is known. */
int streamPlainFile(const WiiuPlainTitle &title, size_t index,
                    const WiiuEnv &env,
                    const std::function<bool(const uint8_t *, size_t)> &sink) {
    const WiiuPlainFile &file = title.files[index];
    FdGuard guard;
    guard.fd = title.openFile ? title.openFile(index) : -1;
    if (guard.fd < 0) return kWiiuIo;
    const bool known = file.size != UINT64_MAX;
    uint64_t done = 0;
    uint8_t buf[64 * 1024];
    while (!known || done < file.size) {
        if (env.isCancelled()) return kWiiuCancelled;
        size_t want = sizeof(buf);
        if (known) {
            want = (size_t)std::min<uint64_t>(want, file.size - done);
        }
        int wrc = waitReadable(guard.fd, env);
        if (wrc != 0) return wrc;
        ssize_t n = read(guard.fd, buf, want);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return kWiiuIo;
        if (n == 0) break;
        if (!sink(buf, (size_t)n)) return kWiiuIo;
        done += (uint64_t)n;
    }
    if (known && done != file.size) return kWiiuCorrupt;
    return 0;
}

/* Prepare every folder title into the bundle (the loop the
 * folders-to-WUA export and the Bundle writer share). With
 * `verify`, each NUS title's contents are checked against its
 * TMD before anything is written. */
int prepareFolderTitles(const std::vector<WiiuFolderTitle> &titles,
                        const std::vector<WiiuCandidate> &candidates,
                        const WiiuKey &commonKey, const WiiuEnv &env,
                        bool verify, WiiuPreparedBundle &out) {

    /* NUS volumes stay alive in the bundle until the write
     * finishes; the prepared stream callbacks reference them. */
    std::vector<std::unique_ptr<NusVolume>> nusVolumes;
    out.titles.reserve(titles.size());

    for (const auto &input : titles) {
        if (const WiiuNusTitle *nus = std::get_if<WiiuNusTitle>(&input)) {
            auto vol = std::make_unique<NusVolume>();
            int rc = openNusVolume(*nus, candidates, commonKey, env, *vol);
            if (rc != 0) return rc;
            if (verify) {
                rc = verifyNusContents(*vol, *nus, env);
                if (rc != 0) return rc;
            }

            WiiuPreparedTitle preparedTitle;
            preparedTitle.folderId = vol->tmd.titleId;
            preparedTitle.folderVersion = vol->tmd.version;
            preparedTitle.dataBytes = wiiuFstDataBytes(vol->fst, nullptr);
            std::vector<uint8_t> appData;
            bool found = false;
            int erc = wiiuExtractFile(vol->source, vol->fst, "code/app.xml",
                                      kMetaMaxBytes, env, appData, found);
            if (erc == kWiiuCancelled) return kWiiuCancelled;
            if (erc == 0 && found) {
                WiiuAppXmlIdentity appIds = wiiuParseAppXml(appData);
                if (appIds.hasTitleId) {
                    preparedTitle.folderId = appIds.titleId;
                }
                if (appIds.hasVersion) {
                    preparedTitle.folderVersion = appIds.version;
                }
            }
            /* Each file's stream binds its FST entry here; the
             * writer never searches by path. */
            NusVolume *volPtr = vol.get();
            for (const WiiuFileEntry *entry : wiiuSortedFiles(vol->fst)) {
                WiiuPreparedFile file;
                file.path = entry->path;
                file.stream = [volPtr, entry](
                                  const WiiuEnv &streamEnv,
                                  const std::function<bool(const uint8_t *,
                                                           size_t)> &sink) {
                    return wiiuStreamFile(volPtr->source, volPtr->fst,
                                          *entry, streamEnv, sink);
                };
                preparedTitle.files.push_back(std::move(file));
            }
            out.titles.push_back(std::move(preparedTitle));
            nusVolumes.push_back(std::move(vol));
            continue;
        }

        const WiiuPlainTitle &plain = std::get<WiiuPlainTitle>(input);
        int vrc = validatePlain(plain);
        if (vrc != 0) return vrc;
        uint64_t folderId = 0;
        uint32_t folderVersion = 0;
        std::vector<uint8_t> resolvedMeta;
        bool resolvedMetaFound = false;
        int rc = resolvePlainIds(plain, env, folderId, folderVersion,
                                 resolvedMeta, resolvedMetaFound);
        if (rc != 0) return rc;
        if (folderId == 0) return kWiiuNotWiiu;

        WiiuPreparedTitle preparedTitle;
        preparedTitle.folderId = folderId;
        preparedTitle.folderVersion = folderVersion;
        preparedTitle.dirs = plain.dirs;
        /* One shared copy of the plain title serves every file's
         * stream (capturing it by value per file would copy the
         * whole file list once per file). Each stream binds its
         * enumerated index here; the writer never searches the
         * list by path. */
        auto plainPtr = std::make_shared<WiiuPlainTitle>(plain);
        for (size_t i = 0; i < plain.files.size(); i++) {
            const WiiuPlainFile &f = plain.files[i];
            if (f.size != UINT64_MAX) preparedTitle.dataBytes += f.size;
            WiiuPreparedFile file;
            file.path = f.path;
            file.stream = [plainPtr, i](const WiiuEnv &streamEnv,
                                        const std::function<bool(
                                            const uint8_t *, size_t)> &sink) {
                return streamPlainFile(*plainPtr, i, streamEnv, sink);
            };
            preparedTitle.files.push_back(std::move(file));
        }
        out.titles.push_back(std::move(preparedTitle));
    }


    out.keepAlive.push_back([vols = std::make_shared<
                                 std::vector<std::unique_ptr<NusVolume>>>(
                                 std::move(nusVolumes))] {});
    return 0;
}

} // namespace

int wiiuProbeFolder(const WiiuFolderTitle &title,
                    const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env,
                    WiiuProbeInfo &out) {
    if (const WiiuNusTitle *nus = std::get_if<WiiuNusTitle>(&title)) {
        return probeNus(*nus, candidates, commonKey, env, out);
    }
    return probePlain(std::get<WiiuPlainTitle>(title), env, out);
}

int wiiuFoldersToWua(int outFd, const std::vector<WiiuFolderTitle> &titles,
                     const std::vector<WiiuCandidate> &candidates,
                     const WiiuKey &commonKey, const WiiuEnv &env) {
    if (titles.empty()) return kWiiuNotWiiu;
    WiiuPreparedBundle bundle;
    int rc = prepareFolderTitles(titles, candidates, commonKey, env,
                                 false, bundle);
    if (rc != 0) return rc;
    return wiiuWriteWua(outFd, bundle.titles, env);
}

int wiiuBundleToWua(int outFd,
                    const std::vector<WiiuTitleSource> &sources,
                    const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env) {
    if (sources.empty()) return kWiiuNotWiiu;
    /* Every source prepared first (NUS verification included), so
     * a refused title fails before the writer touches the output;
     * then the one WUA writer over the whole list, in order. */
    WiiuPreparedBundle bundle;
    for (const auto &source : sources) {
        if (env.isCancelled()) return kWiiuCancelled;
        int rc = 0;
        if (const auto *disc = std::get_if<WiiuDiscTitle>(&source)) {
            rc = wiiuPrepareDisc(disc->fd, candidates, commonKey, env,
                                 bundle);
        } else if (const auto *folder =
                       std::get_if<WiiuFolderTitle>(&source)) {
            rc = prepareFolderTitles({*folder}, candidates, commonKey, env,
                                     true, bundle);
        } else {
            const auto &wua = std::get<WiiuWuaTitle>(source);
            rc = wiiuPrepareWuaTitle(wua.fd, "", env, bundle);
        }
        if (rc != 0) return rc;
    }
    return wiiuWriteWua(outFd, bundle.titles, env);
}
