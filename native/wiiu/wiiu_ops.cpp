/* SPDX-License-Identifier: GPL-3.0-only */

#include "wiiu_ops.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <unistd.h>
#include <sys/stat.h>
#include <unordered_map>
#include <unordered_set>
#include <memory>
#include <utility>

#include <mbedtls/private/sha256.h>
#include <zarchive/zarchivewriter.h>

#include "../jni/copy_file.h"

namespace {

constexpr uint64_t kCacheWindow = 64ull * 1024 * 1024;
constexpr uint32_t kWuxSectorSize = 0x8000;
constexpr size_t kWuaWriteBuffer = 64 * 1024;

std::string sanitizeValue(const std::string &value) {
    std::string out = value;
    for (char &c : out) {
        unsigned char u = (unsigned char)c;
        if (u < 0x20 || u == 0x7F) c = ' ';
    }
    return out;
}

bool startsWith(const std::string &s, const char *prefix) {
    size_t n = std::strlen(prefix);
    return s.size() >= n && s.compare(0, n, prefix) == 0;
}

std::string siPath(int partitionIndex, const char *file) {
    char buf[64];
    std::snprintf(buf, sizeof(buf), "%02x/%s", partitionIndex, file);
    return buf;
}

struct ProgressThrottle {
    int lastPercent = -1;
    std::string lastMsg;
    void post(const WiiuEnv &env, uint64_t done, uint64_t total,
              const std::string &msg) {
        uint64_t shown = done;
        if (total > 0 && shown >= total) shown = total - 1;
        int pct = total ? (int)(shown * 100 / total) : 100;
        if (pct != lastPercent || msg != lastMsg) {
            lastPercent = pct;
            lastMsg = msg;
            env.post(shown, total, msg);
        }
    }
};

std::string wiiuFormatBytes(uint64_t bytes) {
    char buf[48];
    if (bytes < 1024) {
        std::snprintf(buf, sizeof(buf), "%llu B", (unsigned long long)bytes);
    } else if (bytes < 1024ull * 1024) {
        std::snprintf(buf, sizeof(buf), "%.1f KB", bytes / 1024.0);
    } else if (bytes < 1024ull * 1024 * 1024) {
        std::snprintf(buf, sizeof(buf), "%.1f MB", bytes / 1048576.0);
    } else {
        std::snprintf(buf, sizeof(buf), "%.1f GB", bytes / 1073741824.0);
    }
    return buf;
}

std::string wiiuFormatElapsed(double seconds) {
    uint64_t s = (uint64_t)(seconds + 0.5);
    char buf[48];
    if (s >= 3600) {
        std::snprintf(buf, sizeof(buf), "%lluh %02llum",
                      (unsigned long long)(s / 3600),
                      (unsigned long long)((s % 3600) / 60));
    } else if (s >= 60) {
        std::snprintf(buf, sizeof(buf), "%llum %02llus",
                      (unsigned long long)(s / 60),
                      (unsigned long long)(s % 60));
    } else {
        std::snprintf(buf, sizeof(buf), "%llus", (unsigned long long)s);
    }
    return buf;
}

uint64_t wiiuOutputSize(int outFd, uint64_t fallback) {
    struct stat st {};
    if (fstat(outFd, &st) == 0 && st.st_size >= 0) {
        return (uint64_t)st.st_size;
    }
    return fallback;
}

struct GmVolume {
    int partitionIndex = -1;
    std::string partitionName;
    WiiuPartitionHeader header;
    WiiuTicket ticket;
    WiiuTmd tmd;
    bool hasTmd = false;
    std::string keySource;
    WiiuFst fst;
};

struct OpenDisc {
    WudImage image;
    std::string productCode;
    std::string regionHint;
    std::vector<WiiuPartition> partitions;
    int siIndex = -1;
    WiiuFst siFst;
    std::vector<GmVolume> gms;
    WiiuKey discKey{};
    bool hasDiscKey = false;

    ~OpenDisc() {
        if (hasDiscKey) wiiuZeroize(discKey);
    }
};

int loadProvenDisc(OpenDisc &disc, const WiiuKey &discKey,
                   std::vector<WiiuPartition> partitions,
                   const WiiuEnv &env) {
    WudImage &image = disc.image;
    disc.partitions = std::move(partitions);

    disc.discKey = discKey;
    disc.hasDiscKey = true;

    bool anyGm = false;
    for (size_t i = 0; i < disc.partitions.size(); i++) {
        const std::string &name = disc.partitions[i].name;
        if (startsWith(name, "SI")) {
            if (disc.siIndex >= 0) return kWiiuCorrupt;
            disc.siIndex = (int)i;
        }
        if (startsWith(name, "GM")) anyGm = true;
    }
    if (disc.siIndex < 0 || !anyGm) return kWiiuCorrupt;

    int rc = 0;
    WiiuPartitionHeader siHeader;
    rc = wiiuReadPartitionHeader(image, disc.partitions[disc.siIndex], siHeader);
    if (rc != 0) return rc;
    rc = wiiuLoadFst(image, siHeader, discKey, disc.siFst);
    if (rc == kWiiuBadFstMagic) return kWiiuCorrupt;
    if (rc != 0) return rc;
    WiiuClusterSource siSource = wiiuDiscClusterSource(image, disc.siFst);

    for (size_t i = 0; i < disc.partitions.size(); i++) {
        const WiiuPartition &part = disc.partitions[i];
        if (!startsWith(part.name, "GM")) continue;
        GmVolume gm;
        gm.partitionIndex = (int)i;
        gm.partitionName = part.name;
        rc = wiiuReadPartitionHeader(image, part, gm.header);
        if (rc != 0) return rc;

        WiiuWipedBuffer ticketData;
        bool found = false;
        rc = wiiuExtractFile(siSource, disc.siFst, siPath((int)i, "title.tik"),
                             1024 * 1024, env, ticketData.bytes, found);
        if (rc != 0) return rc;
        if (!found || !wiiuParseTicket(ticketData.bytes.data(),
                                       ticketData.bytes.size(), gm.ticket)) {
            return kWiiuCorrupt;
        }
        if (gm.ticket.personalized) {
            if (env.log) env.log->emitf("wiiu: ticket for partition %s is personalized to a console; not supported",
                 part.name.c_str());
            return kWiiuCorrupt;
        }
        std::vector<uint8_t> tmdData;
        rc = wiiuExtractFile(siSource, disc.siFst, siPath((int)i, "title.tmd"),
                             1024 * 1024, env, tmdData, found);
        if (rc == 0 && found &&
            wiiuParseTmd(tmdData.data(), tmdData.size(), gm.tmd)) {
            gm.hasTmd = true;
        }
        disc.gms.push_back(std::move(gm));
    }
    return 0;
}

bool gmPartitionTitleId(const std::string &name, uint64_t &out) {
    if (!startsWith(name, "GM") || name.size() < 18) return false;
    return wiiuParseHexExact(name.data() + 2, 16, out);
}

bool candidateMatchesGm(const WiiuCandidate &candidate,
                        const GmVolume &gm) {
    if (candidate.titleId == 0) return false;
    if (candidate.titleId == gm.ticket.titleId) return true;
    if (gm.hasTmd && candidate.titleId == gm.tmd.titleId) return true;
    uint64_t partitionTitleId = 0;
    return gmPartitionTitleId(gm.partitionName, partitionTitleId) &&
           candidate.titleId == partitionTitleId;
}

struct GmKeyMatch {
    int keyIndex = -1;
    const char *source = "none";
    WiiuKey titleKey{};
    bool hasTitleKey = false;

    ~GmKeyMatch() { wipe(); }
    void wipe() {
        if (hasTitleKey) wiiuZeroize(titleKey);
        hasTitleKey = false;
    }
};

int findDiscKey(WudImage &image,
                const std::vector<WiiuCandidate> &candidates,
                const WiiuEnv &env, int &indexOut,
                std::vector<WiiuPartition> *partitionsOut) {
    indexOut = -1;
    if (partitionsOut) partitionsOut->clear();
    if (image.imageSize() < 0x18000 + 16) return kWiiuCorrupt;

    uint8_t first[16];
    WiiuReadStatus st = image.readAt(0x18000, first, 16);
    if (st == WiiuReadStatus::IoError) return kWiiuIo;
    if (st != WiiuReadStatus::Ok) return kWiiuCorrupt;

    for (size_t i = 0; i < candidates.size(); i++) {
        if (env.isCancelled()) return kWiiuCancelled;
        if (!wiiuDiscKeyMatches(first, candidates[i].key)) continue;
        std::vector<WiiuPartition> trial;
        int rc = wiiuTryDiscKey(image, candidates[i].key, &trial);
        if (rc == 0) {
            indexOut = (int)i;
            if (partitionsOut) *partitionsOut = std::move(trial);
            return 0;
        }
        if (rc == kWiiuCorrupt) {
            indexOut = (int)i;
            return rc;
        }
        if (rc == kWiiuIo) return rc;
    }
    return kWiiuDiscKey;
}

int matchGmTitle(OpenDisc &disc, const GmVolume &gm,
                 const std::vector<WiiuCandidate> &candidates,
                 const WiiuKey &commonKey, const WiiuEnv &env,
                 GmKeyMatch &out) {
    uint64_t fstAt = gm.header.partitionByteOffset +
                     (uint64_t)gm.header.fstSector * kWuxSectorSize;
    uint8_t first[16];
    WiiuReadStatus st = disc.image.readAt(fstAt, first, 16);
    if (st == WiiuReadStatus::IoError) return kWiiuIo;
    if (st != WiiuReadStatus::Ok) return kWiiuCorrupt;

    for (size_t i = 0; i < candidates.size(); i++) {
        if (!candidateMatchesGm(candidates[i], gm)) continue;
        if (env.isCancelled()) return kWiiuCancelled;
        if (wiiuFstMagicMatches(first, candidates[i].key)) {
            out.keyIndex = (int)i;
            out.source = "titlekey";
            out.titleKey = candidates[i].key;
            out.hasTitleKey = true;
            return 0;
        }
        WiiuKey unwrapped{};
        uint64_t unwrapTid = gm.ticket.titleId != 0 ? gm.ticket.titleId
                                                    : candidates[i].titleId;
        wiiuUnwrapTitleKeyBytes(unwrapTid, candidates[i].key.data(),
                                commonKey, unwrapped);
        bool ok = wiiuFstMagicMatches(first, unwrapped);
        if (ok) {
            out.keyIndex = (int)i;
            out.source = "titlekey";
            out.titleKey = unwrapped;
            out.hasTitleKey = true;
        }
        wiiuZeroize(unwrapped);
        if (ok) return 0;
    }
    if (env.isCancelled()) return kWiiuCancelled;
    {
        WiiuKey titleKey{};
        wiiuUnwrapTitleKey(gm.ticket, commonKey, titleKey);
        bool ok = wiiuFstMagicMatches(first, titleKey);
        if (ok) {
            out.keyIndex = -1;
            out.source = "common";
            out.titleKey = titleKey;
            out.hasTitleKey = true;
        }
        wiiuZeroize(titleKey);
        if (ok) return 0;
    }
    return kWiiuNoTitleKey;
}

int loadMatchedGm(OpenDisc &disc, GmVolume &gm, const WiiuKey &titleKey) {
    int rc = wiiuLoadFst(disc.image, gm.header, titleKey, gm.fst);
    if (rc == kWiiuBadFstMagic) return kWiiuNoTitleKey;
    return rc;
}

int probeImpl(int fd, const std::vector<WiiuCandidate> &candidates,
              const WiiuKey &commonKey, const WiiuEnv &env,
              WiiuProbeInfo &out) {
    out = WiiuProbeInfo{};
    OpenDisc disc;
    WiiuReadStatus st = disc.image.open(fd);
    out.fileSize = disc.image.fileSize();
    out.imageSize = disc.image.imageSize();
    out.sectorSize = disc.image.sectorSize();
    out.isWux = disc.image.isWux();
    if (st == WiiuReadStatus::IoError) {
        out.probeFailed = true;
        return kWiiuIo;
    }
    if (st == WiiuReadStatus::Corrupt) {
        out.isWiiu = true;
        out.isWux = true;
        out.state = "corrupt";
        return 0;
    }

    WiiuDetect det = wiiuDetect(disc.image, disc.productCode, disc.regionHint);
    out.productCode = disc.productCode;
    out.regionHint = disc.regionHint;
    if (det == WiiuDetect::NotWiiu) {
        out.state = "notwiiu";
        return 0;
    }
    if (det == WiiuDetect::IoError) {
        out.probeFailed = true;
        return kWiiuIo;
    }
    if (det == WiiuDetect::Corrupt) {
        out.isWiiu = true;
        out.state = "corrupt";
        return 0;
    }
    out.isWiiu = true;

    std::vector<WiiuPartition> partitions;
    int discIdx = -1;
    int drc = findDiscKey(disc.image, candidates, env, discIdx, &partitions);
    if (wiiuProbeFatal(out, drc)) return drc;
    if (drc == kWiiuCorrupt) {
        out.discKeyIndex = discIdx;
        out.state = "corrupt";
        return 0;
    }
    if (drc != 0) {
        out.state = "nodisckey";
        return 0;
    }
    out.discKeyIndex = discIdx;
    for (const auto &p : partitions) out.partitions.push_back(p.name);

    int rc = loadProvenDisc(disc, candidates[discIdx].key,
                            std::move(partitions), env);
    if (auto br = wiiuProbeBail(out, rc)) return *br;

    for (const auto &gm : disc.gms) {
        WiiuTitleProbe t;
        t.titleId = gm.hasTmd ? gm.tmd.titleId : gm.ticket.titleId;
        t.version = gm.hasTmd ? gm.tmd.version : gm.ticket.version;
        out.titles.push_back(std::move(t));
    }
    if (disc.gms.empty()) {
        out.state = "corrupt";
        return 0;
    }

    bool anyMissing = false;
    for (size_t gi = 0; gi < disc.gms.size(); gi++) {
        GmVolume &gm = disc.gms[gi];
        GmKeyMatch match;
        int mrc = matchGmTitle(disc, gm, candidates, commonKey, env, match);
        if (wiiuProbeFatal(out, mrc)) return mrc;
        if (mrc == kWiiuCorrupt) {
            out.state = "corrupt";
            return 0;
        }
        if (mrc != 0) {
            anyMissing = true;
            out.titles[gi].keySource = "none";
            out.titles[gi].keyIndex = -1;
            continue;
        }
        out.titles[gi].keySource = match.source;
        out.titles[gi].keyIndex = match.keyIndex;
        int lrc = loadMatchedGm(disc, gm, match.titleKey);
        if (auto br = wiiuProbeBail(out, lrc)) return *br;
    }
    if (anyMissing) {
        out.state = "notitlekey";
        return 0;
    }

    uint64_t totalData = 0;
    for (size_t gi = 0; gi < disc.gms.size(); gi++) {
        GmVolume &gm = disc.gms[gi];
        uint32_t count = 0;
        uint64_t bytes = wiiuFstDataBytes(gm.fst, &count);
        out.titles[gi].dataBytes = bytes;
        out.titles[gi].fileCount = count;
        totalData += bytes;
        WiiuClusterSource source = wiiuDiscClusterSource(disc.image, gm.fst);

        int erc = wiiuFillProbeMeta(source, gm.fst, env, out.titles[gi]);
        if (auto br = wiiuProbeBail(out, erc)) return *br;
        if (gi == 0) {
            int irc = wiiuFillProbeIcon(source, gm.fst, env, out);
            if (auto br = wiiuProbeBail(out, irc)) return *br;
        }
    }
    out.dataBytes = totalData;
    out.state = "ready";
    return 0;
}

struct WuaCtx {
    int fd = -1;
    bool error = false;
    std::vector<uint8_t> pending;
    CopyOutcome ioOut;
    CopyOptions opts;
    uint64_t windowStart = 0;
    uint64_t windowLen = 0;
};

void wuaNewFile(int32_t partIndex, void *ctx) {
    if (partIndex != -1) static_cast<WuaCtx *>(ctx)->error = true;
}

bool wuaFlushPending(WuaCtx *ctx) {
    if (ctx->error) return false;
    if (ctx->pending.empty()) return true;
    if (!copy_file_detail::write_all(ctx->fd, (const char *)ctx->pending.data(),
                                     ctx->pending.size(), ctx->ioOut,
                                     ctx->opts)) {
        ctx->error = true;
        return false;
    }
    ctx->pending.clear();
    return true;
}

void wuaWrite(const void *data, size_t length, void *ctxPtr) {
    WuaCtx *ctx = static_cast<WuaCtx *>(ctxPtr);
    if (ctx->error) return;
    const uint8_t *bytes = (const uint8_t *)data;
    if (length >= kWuaWriteBuffer) {
        if (!ctx->pending.empty() && !wuaFlushPending(ctx)) return;
        if (!copy_file_detail::write_all(ctx->fd, (const char *)data, length,
                                         ctx->ioOut, ctx->opts)) {
            ctx->error = true;
            return;
        }
    } else {
        ctx->pending.insert(ctx->pending.end(), bytes, bytes + length);
    }
    ctx->windowLen += length;
    if (ctx->windowLen >= kCacheWindow) {
        if (!wuaFlushPending(ctx)) return;
        copy_file_detail::drop_cache_behind(ctx->fd, ctx->windowStart,
                                            kCacheWindow);
        ctx->windowStart += kCacheWindow;
        ctx->windowLen -= kCacheWindow;
    }
    if (ctx->pending.size() >= kWuaWriteBuffer) {
        wuaFlushPending(ctx);
    }
}

int processWua(int inFd, int outFd,
               const std::vector<WiiuCandidate> &candidates,
               const WiiuKey &commonKey, const WiiuEnv &env) {
    WiiuPreparedBundle bundle;
    int rc = wiiuPrepareDisc(inFd, candidates, commonKey, env, bundle);
    if (rc != 0) return rc;
    return wiiuWriteWua(outFd, bundle.titles, env);
}

struct Sha256Key {
    uint8_t digest[32];
    bool operator==(const Sha256Key &o) const {
        return std::memcmp(digest, o.digest, 32) == 0;
    }
};

struct Sha256KeyHash {
    size_t operator()(const Sha256Key &k) const {
        uint64_t h = 1469598103934665603ull;
        for (int i = 0; i < 32; i++) {
            h = (h ^ k.digest[i]) * 1099511628211ull;
        }
        return (size_t)h;
    }
};

void storeU32Le(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)v;
    p[1] = (uint8_t)(v >> 8);
    p[2] = (uint8_t)(v >> 16);
    p[3] = (uint8_t)(v >> 24);
}
void storeU64Le(uint8_t *p, uint64_t v) {
    storeU32Le(p, (uint32_t)v);
    storeU32Le(p + 4, (uint32_t)(v >> 32));
}

std::string wuaTitleRoot(const WiiuPreparedTitle &title) {
    char buf[64];
    std::snprintf(buf, sizeof(buf), "%016llx_v%u",
                  (unsigned long long)title.folderId, title.folderVersion);
    return buf;
}

int processWudToWux(int inFd, int outFd, const WiiuEnv &env) {
    WudImage image;
    WiiuReadStatus st = image.open(inFd);
    if (st == WiiuReadStatus::IoError) return kWiiuIo;
    if (st == WiiuReadStatus::Corrupt) return kWiiuCorrupt;
    std::string product, hint;
    WiiuDetect det = wiiuDetect(image, product, hint);
    if (det == WiiuDetect::NotWiiu) return kWiiuNotWiiu;
    if (det == WiiuDetect::IoError) return kWiiuIo;
    if (det == WiiuDetect::Corrupt) return kWiiuCorrupt;
    if (image.isWux()) return kWiiuNotWiiu;

    errno = 0;
    if (lseek(outFd, 0, SEEK_CUR) < 0) return kWiiuNotSeekable;

    const uint32_t sectorSize = kWuxSectorSize;
    const uint64_t imageSize = image.imageSize();
    const uint64_t count = (imageSize + sectorSize - 1) / sectorSize;
    const uint64_t indexBytes = count * 4;
    const uint64_t rawArrayStart = 0x20 + indexBytes;
    const uint64_t arrayStart =
        (rawArrayStart + sectorSize - 1) / sectorSize * sectorSize;
    if (env.jobLog) env.jobLog->begin();

    uint8_t header[0x20] = {};
    storeU32Le(header + 0, 0x30585557u);
    storeU32Le(header + 4, 0x1099d02eu);
    storeU32Le(header + 8, sectorSize);
    storeU64Le(header + 16, imageSize);
    CopyOutcome ioOut;
    CopyOptions opts = wiiuEnvCopyOptions(env);
    if (!copy_file_detail::pwrite_all(outFd, (const char *)header,
                                      sizeof(header), 0, ioOut)) {
        return (ioOut.error == ESPIPE) ? kWiiuNotSeekable : kWiiuIo;
    }
    {
        std::vector<uint8_t> zeros(1024 * 1024, 0);
        uint64_t at = 0x20;
        uint64_t left = indexBytes;
        if (lseek(outFd, (off_t)at, SEEK_SET) < 0) return kWiiuNotSeekable;
        while (left > 0) {
            if (env.isCancelled()) return kWiiuCancelled;
            size_t chunk = (size_t)std::min<uint64_t>(left, zeros.size());
            if (!copy_file_detail::write_all(outFd, (const char *)zeros.data(),
                                             chunk, ioOut, opts)) {
                return ioOut.cancelled ? kWiiuCancelled : kWiiuIo;
            }
            at += chunk;
            left -= chunk;
        }
        if (arrayStart > at) {
            if (lseek(outFd, (off_t)arrayStart, SEEK_SET) < 0) {
                return kWiiuNotSeekable;
            }
        }
    }

    std::unordered_map<Sha256Key, uint32_t, Sha256KeyHash> seen;
    seen.reserve((size_t)std::min<uint64_t>(count, 1ull << 20));
    std::vector<uint32_t> index((size_t)count, 0);
    std::vector<uint8_t> sector(sectorSize);
    uint64_t appended = 0;
    uint64_t outWindowStart = arrayStart;
    uint64_t outWindowLen = 0;
    ProgressThrottle throttle;

    for (uint64_t i = 0; i < count; i++) {
        if (env.isCancelled()) return kWiiuCancelled;
        uint64_t logicalAt = i * sectorSize;
        size_t logicalLen =
            (size_t)std::min<uint64_t>(sectorSize, imageSize - logicalAt);
        std::memset(sector.data(), 0, sectorSize);
        WiiuReadStatus rst = image.readAt(logicalAt, sector.data(), logicalLen);
        if (rst == WiiuReadStatus::IoError) return kWiiuIo;
        if (rst != WiiuReadStatus::Ok) return kWiiuCorrupt;

        Sha256Key hash{};
        mbedtls_sha256(sector.data(), sectorSize, hash.digest, 0);
        uint32_t physIdx = UINT32_MAX;
        auto it = seen.find(hash);
        if (it != seen.end()) physIdx = it->second;
        if (physIdx == UINT32_MAX) {
            if (appended > 0xFFFFFFFFull) return kWiiuCorrupt;
            if (!copy_file_detail::write_all(outFd, (const char *)sector.data(),
                                             sectorSize, ioOut, opts)) {
                return ioOut.cancelled ? kWiiuCancelled : kWiiuIo;
            }
            physIdx = (uint32_t)appended++;
            seen.emplace(hash, physIdx);
            outWindowLen += sectorSize;
            if (outWindowLen >= kCacheWindow) {
                copy_file_detail::drop_cache_behind(outFd, outWindowStart,
                                                    kCacheWindow);
                outWindowStart += kCacheWindow;
                outWindowLen -= kCacheWindow;
            }
        }
        index[(size_t)i] = physIdx;

        throttle.post(env, std::min<uint64_t>((i + 1) * sectorSize, imageSize),
                      imageSize, "WUX");
        if (env.jobLog) {
            env.jobLog->progress(
                std::min<uint64_t>((i + 1) * sectorSize, imageSize), imageSize, 0);
        }
    }

    if (env.jobLog) env.jobLog->finishing();
    env.post(imageSize > 0 ? imageSize - 1 : imageSize, imageSize, "Finishing");
    {
        std::vector<uint8_t> buf(8192 * 4);
        uint64_t entriesDone = 0;
        while (entriesDone < count) {
            if (env.isCancelled()) return kWiiuCancelled;
            size_t n = (size_t)std::min<uint64_t>(count - entriesDone, 8192);
            for (size_t k = 0; k < n; k++) {
                storeU32Le(buf.data() + k * 4, index[(size_t)entriesDone + k]);
            }
            if (!copy_file_detail::pwrite_all(outFd, (const char *)buf.data(),
                                              n * 4, 0x20 + entriesDone * 4,
                                              ioOut)) {
                return (ioOut.error == ESPIPE) ? kWiiuNotSeekable : kWiiuIo;
            }
            entriesDone += n;
        }
    }
    if (!copy_flush_fd(outFd, ioOut)) return kWiiuIo;
    env.post(imageSize, imageSize, "Done");
    if (env.jobLog) env.jobLog->done(wiiuOutputSize(outFd, appended * sectorSize));
    return 0;
}

int processWuxToWud(int inFd, int outFd, const WiiuEnv &env) {
    WudImage image;
    WiiuReadStatus st = image.open(inFd);
    if (st == WiiuReadStatus::IoError) return kWiiuIo;
    if (st == WiiuReadStatus::Corrupt) return kWiiuCorrupt;
    if (!image.isWux()) return kWiiuNotWiiu;
    std::string product, hint;
    WiiuDetect det = wiiuDetect(image, product, hint);
    if (det == WiiuDetect::NotWiiu) return kWiiuNotWiiu;
    if (det == WiiuDetect::IoError) return kWiiuIo;
    if (det == WiiuDetect::Corrupt) return kWiiuCorrupt;

    const uint64_t imageSize = image.imageSize();
    if (env.jobLog) env.jobLog->begin();
    std::vector<uint8_t> buf(1024 * 1024);
    CopyOutcome ioOut;
    CopyOptions opts = wiiuEnvCopyOptions(env);
    uint64_t written = 0;
    uint64_t outWindowStart = 0;
    uint64_t outWindowLen = 0;
    ProgressThrottle throttle;
    while (written < imageSize) {
        if (env.isCancelled()) return kWiiuCancelled;
        size_t want = (size_t)std::min<uint64_t>(buf.size(), imageSize - written);
        WiiuReadStatus rst = image.readAt(written, buf.data(), want);
        if (rst == WiiuReadStatus::IoError) return kWiiuIo;
        if (rst != WiiuReadStatus::Ok) return kWiiuCorrupt;
        if (!copy_file_detail::write_all(outFd, (const char *)buf.data(), want,
                                         ioOut, opts)) {
            return ioOut.cancelled ? kWiiuCancelled : kWiiuIo;
        }
        written += want;
        outWindowLen += want;
        if (outWindowLen >= kCacheWindow) {
            copy_file_detail::drop_cache_behind(outFd, outWindowStart,
                                                kCacheWindow);
            outWindowStart += kCacheWindow;
            outWindowLen -= kCacheWindow;
        }
        throttle.post(env, written, imageSize, "WUD");
        if (env.jobLog) env.jobLog->progress(written, imageSize, 0);
    }
    if (env.jobLog) env.jobLog->finishing();
    env.post(imageSize > 0 ? imageSize - 1 : imageSize, imageSize, "Finishing");
    if (!copy_flush_fd(outFd, ioOut)) return kWiiuIo;
    env.post(imageSize, imageSize, "Done");
    if (env.jobLog) env.jobLog->done(wiiuOutputSize(outFd, imageSize));
    return 0;
}

}

WiiuJobLog::WiiuJobLog(const Log *logIn, std::string input, std::string output)
    : log(logIn),
      inputLine(std::move(input)),
      outputName(std::move(output)),
      started(std::chrono::steady_clock::now()) {}

void WiiuJobLog::begin() {
    if (!log || begun) return;
    begun = true;
    if (!inputLine.empty()) log->emit(inputLine);
}

void WiiuJobLog::titles(const std::vector<WiiuPreparedTitle> &titles) {
    if (!log) return;
    totalFiles = 0;
    for (const auto &title : titles) {
        totalFiles += title.files.size();
        std::string size = title.dataBytes == UINT64_MAX
                               ? "unknown size"
                               : wiiuFormatBytes(title.dataBytes);
        log->emitf("Title %016llx v%u, %llu files, %s",
                   (unsigned long long)title.folderId, title.folderVersion,
                   (unsigned long long)title.files.size(), size.c_str());
        if (title.keySource == "common") {
            log->emit(title.fromDisc
                          ? "Key: disc key from stored keys, title key from the disc's ticket"
                          : "Key: from ticket");
        } else if (title.keySource == "titlekey") {
            log->emit(title.fromDisc
                          ? "Key: disc key from stored keys, title key from stored keys"
                          : "Key: from stored keys");
        } else {
            log->emit("Key: not needed");
        }
        if (title.checkedContents > 0) {
            log->emitf("Checking title folders… ok (%u contents, hashes ok)",
                       title.checkedContents);
        }
    }
}

void WiiuJobLog::progress(uint64_t doneBytes, uint64_t totalBytes,
                          uint64_t doneFiles) {
    if (!log || totalBytes == 0) return;
    uint64_t pct = doneBytes * 100 / totalBytes;
    if (pct > 100) pct = 100;
    int decile = (int)(pct / 10);
    if (decile <= lastDecile || decile >= 10) return;
    lastDecile = decile;
    double elapsed = std::chrono::duration<double>(
        std::chrono::steady_clock::now() - started).count();
    std::string speed;
    if (elapsed >= 0.5) {
        char buf[32];
        std::snprintf(buf, sizeof(buf), ", %.1f MB/s",
                      doneBytes / 1048576.0 / elapsed);
        speed = buf;
    }
    if (totalFiles > 0) {
        log->emitf("Writing files: %d%% (%llu/%llu, %s)%s", decile * 10,
                   (unsigned long long)doneFiles,
                   (unsigned long long)totalFiles,
                   wiiuFormatBytes(doneBytes).c_str(), speed.c_str());
    } else {
        log->emitf("Writing: %d%% (%s)%s", decile * 10,
                   wiiuFormatBytes(doneBytes).c_str(), speed.c_str());
    }
}

void WiiuJobLog::finishing() {
    if (log) log->emit("Finishing: closing output");
}

void WiiuJobLog::done(uint64_t sizeBytes) {
    if (!log) return;
    double elapsed = std::chrono::duration<double>(
        std::chrono::steady_clock::now() - started).count();
    std::string size = wiiuFormatBytes(sizeBytes);
    std::string time = wiiuFormatElapsed(elapsed);
    if (outputName.empty()) {
        log->emitf("Done: %s, %s", size.c_str(), time.c_str());
    } else {
        log->emitf("Done: %s, %s, %s", outputName.c_str(), size.c_str(),
                   time.c_str());
    }
}

int wiiuPrepareDisc(int inFd,
                    const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env,
                    WiiuPreparedBundle &out) {
    auto discOwned = std::make_unique<OpenDisc>();
    OpenDisc &disc = *discOwned;
    WiiuReadStatus st = disc.image.open(inFd);
    if (st == WiiuReadStatus::IoError) return kWiiuIo;
    if (st == WiiuReadStatus::Corrupt) return kWiiuCorrupt;

    WiiuDetect det = wiiuDetect(disc.image, disc.productCode,
                                disc.regionHint);
    if (det == WiiuDetect::NotWiiu) return kWiiuNotWiiu;
    if (det == WiiuDetect::IoError) return kWiiuIo;
    if (det == WiiuDetect::Corrupt) return kWiiuCorrupt;

    int discIdx = -1;
    std::vector<WiiuPartition> partitions;
    int rc = findDiscKey(disc.image, candidates, env, discIdx, &partitions);
    if (rc != 0) return rc;

    rc = loadProvenDisc(disc, candidates[discIdx].key,
                        std::move(partitions), env);
    if (rc != 0) return rc;
    for (size_t gi = 0; gi < disc.gms.size(); gi++) {
        GmVolume &gm = disc.gms[gi];
        GmKeyMatch match;
        int mrc = matchGmTitle(disc, gm, candidates, commonKey, env, match);
        if (mrc != 0) return mrc;
        gm.keySource = match.source;
        int lrc = loadMatchedGm(disc, gm, match.titleKey);
        if (lrc != 0) return lrc;
    }

    out.titles.reserve(disc.gms.size());
    for (auto &gm : disc.gms) {
        if (env.isCancelled()) return kWiiuCancelled;
        WiiuPreparedTitle title;
        title.folderId = gm.hasTmd ? gm.tmd.titleId : gm.ticket.titleId;
        title.folderVersion =
            gm.hasTmd ? gm.tmd.version : gm.ticket.version;
        title.keySource = gm.keySource;
        title.fromDisc = true;
        title.dataBytes = wiiuFstDataBytes(gm.fst, nullptr);
        WiiuClusterSource source =
            wiiuDiscClusterSource(disc.image, gm.fst);
        int erc = wiiuResolveAppXmlIdentity(source, gm.fst, env,
                                            title.folderId,
                                            title.folderVersion);
        if (erc != 0) return erc;

        GmVolume *gmPtr = &gm;
        for (const WiiuFileEntry *entry : wiiuSortedFiles(gm.fst)) {
            WiiuPreparedFile file;
            file.path = entry->path;
            file.stream = [source, gmPtr, entry](
                              const WiiuEnv &streamEnv,
                              const std::function<bool(const uint8_t *,
                                                       size_t)> &sink) {
                return wiiuStreamFile(source, gmPtr->fst, *entry, streamEnv,
                                      sink);
            };
            title.files.push_back(std::move(file));
        }
        out.titles.push_back(std::move(title));
    }

    std::shared_ptr<OpenDisc> owned(discOwned.release());
    out.keepAlive.push_back([owned] {});
    return 0;
}

int wiiuWriteWua(int outFd, std::vector<WiiuPreparedTitle> &titles,
                 const WiiuEnv &env) {
    uint64_t totalData = 0;
    bool totalUnknown = false;
    for (const auto &t : titles) {
        if (t.dataBytes == UINT64_MAX) {
            totalUnknown = true;
        } else {
            totalData += t.dataBytes;
        }
    }
    if (totalUnknown) totalData = UINT64_MAX;

    if (env.jobLog) {
        env.jobLog->begin();
        env.jobLog->titles(titles);
    }

    {
        std::unordered_set<std::string> roots;
        for (const auto &t : titles) {
            std::string root = wuaTitleRoot(t);
            if (!roots.insert(root).second) {
                if (env.log) env.log->emitf("wiiu: two titles share WUA root %s", root.c_str());
                return kWiiuCorrupt;
            }
        }
    }

    WuaCtx ctx;
    ctx.fd = outFd;
    ctx.opts = wiiuEnvCopyOptions(env);
    ctx.pending.reserve(kWuaWriteBuffer);
    ZArchiveWriter writer(wuaNewFile, wuaWrite, &ctx);

    uint64_t doneBytes = 0;
    uint64_t doneFiles = 0;
    ProgressThrottle throttle;
    auto postProgress = [&](const std::string &msg) {
        throttle.post(env, doneBytes, totalData, msg);
    };

    for (auto &title : titles) {
        if (env.isCancelled()) return kWiiuCancelled;
        std::string folder = wuaTitleRoot(title);
        if (!writer.MakeDir(folder.c_str(), true)) return kWiiuIo;
        std::unordered_set<std::string> madeDirs;
        madeDirs.insert(folder);
        for (const auto &dir : title.dirs) {
            std::string full = folder + "/" + dir;
            if (!writer.MakeDir(full.c_str(), true)) return kWiiuIo;
            madeDirs.insert(std::move(full));
        }
        for (const auto &file : title.files) {
            if (env.isCancelled()) return kWiiuCancelled;
            std::string archivePath = folder + "/" + file.path;
            size_t slash = archivePath.rfind('/');
            if (slash != std::string::npos) {
                std::string parent = archivePath.substr(0, slash);
                if (madeDirs.insert(parent).second &&
                    !writer.MakeDir(parent.c_str(), true)) {
                    return kWiiuIo;
                }
            }
            if (!writer.StartNewFile(archivePath.c_str())) return kWiiuIo;
            postProgress(archivePath);
            int src = file.stream(
                env, [&](const uint8_t *data, size_t len) {
                    writer.AppendData(data, len);
                    if (ctx.error) return false;
                    doneBytes += len;
                    if (env.jobLog) {
                        env.jobLog->progress(doneBytes, totalData, doneFiles);
                    }
                    postProgress(archivePath);
                    return true;
                });
            if (src == kWiiuCancelled || env.isCancelled()) {
                return kWiiuCancelled;
            }
            if (src != 0) return src;
            doneFiles++;
        }
    }

    if (env.jobLog) env.jobLog->finishing();
    postProgress("Finishing");
    writer.Finalize();
    wuaFlushPending(&ctx);
    if (ctx.error) {
        return env.isCancelled() ? kWiiuCancelled : kWiiuIo;
    }
    {
        CopyOutcome flushOut;
        if (!copy_flush_fd(outFd, flushOut)) return kWiiuIo;
    }
    uint64_t writtenBytes = totalUnknown ? doneBytes : totalData;
    env.post(writtenBytes, writtenBytes, "Done");
    if (env.jobLog) env.jobLog->done(wiiuOutputSize(outFd, writtenBytes));
    return 0;
}

const WiiuKey &wiiuBundledCommonKey() {
    static const WiiuKey kWiiuCommonKey = {0xD7,0xB0,0x04,0x02,0x65,0x9B,0xA2,0xAB,0xD2,0xCB,0x0D,0xB2,0x7F,0xA2,0xB6,0x56};
    return kWiiuCommonKey;
}

int wiiuProbe(int fd, const std::vector<WiiuCandidate> &candidates,
              const WiiuKey &commonKey, const WiiuEnv &env,
              WiiuProbeInfo &out) {
    return probeImpl(fd, candidates, commonKey, env, out);
}

int wiiuFillProbeMeta(const WiiuClusterSource &source, const WiiuFst &fst,
                      const WiiuEnv &env, WiiuTitleProbe &title) {
    std::vector<uint8_t> metaData;
    bool found = false;
    int rc = wiiuExtractFile(source, fst, "meta/meta.xml", kWiiuMetaMaxBytes,
                             env, metaData, found);
    if (rc == 0 && found) {
        title.name = wiiuMetaField(metaData, "longname_en");
        title.shortName = wiiuMetaField(metaData, "shortname_en");
        title.publisher = wiiuMetaField(metaData, "publisher_en");
        if (title.name.empty()) title.name = title.shortName;
    }
    return rc;
}

int wiiuFillProbeIcon(const WiiuClusterSource &source, const WiiuFst &fst,
                      const WiiuEnv &env, WiiuProbeInfo &out) {
    std::vector<uint8_t> iconData;
    bool found = false;
    int rc = wiiuExtractFile(source, fst, "meta/iconTex.tga", kWiiuIconMaxBytes,
                             env, iconData, found);
    if (rc == 0 && found) out.icon = std::move(iconData);
    return rc;
}

std::string wiiuProbeText(const WiiuProbeInfo &info) {
    std::string s;
    auto line = [&](const std::string &k, const std::string &v) {
        s += k;
        s += '=';
        s += sanitizeValue(v);
        s += '\n';
    };
    line("container", !info.container.empty()
                          ? info.container
                          : (info.isWux ? "wux" : (info.isWiiu ? "wud" : "")));
    line("fileSize", std::to_string(info.fileSize));
    line("imageSize", std::to_string(info.imageSize));
    line("sectorSize", std::to_string(info.sectorSize));
    line("productCode", info.productCode);
    line("regionHint", info.regionHint);
    line("state", info.state);
    line("discKeyIndex", std::to_string(info.discKeyIndex));
    {
        std::string joined;
        for (size_t i = 0; i < info.partitions.size(); i++) {
            if (i) joined += ',';
            joined += info.partitions[i];
        }
        line("partitions", joined);
    }
    for (size_t i = 0; i < info.titles.size(); i++) {
        const WiiuTitleProbe &t = info.titles[i];
        std::string base = "title." + std::to_string(i);
        char buf[64];
        std::snprintf(buf, sizeof(buf), "%016llx",
                      (unsigned long long)t.titleId);
        line(base + ".titleId", buf);
        line(base + ".version", std::to_string(t.version));
        line(base + ".keySource", t.keySource.empty() ? "none" : t.keySource);
        line(base + ".keyIndex", std::to_string(t.keyIndex));
        line(base + ".lockedTicket", t.lockedTicket ? "1" : "0");
        if (info.state == "ready") {
            line(base + ".name", t.name);
            line(base + ".shortName", t.shortName);
            line(base + ".publisher", t.publisher);
            line(base + ".dataBytes", std::to_string(t.dataBytes));
            line(base + ".fileCount", std::to_string(t.fileCount));
            line(base + ".wiiDisc", t.wiiDisc ? "1" : "0");
        }
    }
    line("dataBytes", std::to_string(info.dataBytes));
    if (!s.empty() && s.back() == '\n') s.pop_back();
    return s;
}

int wiiuProcess(int inFd, int outFd, int op,
                const std::vector<WiiuCandidate> &candidates,
                const WiiuKey &commonKey, const WiiuEnv &env) {
    switch (op) {
        case 1: return processWua(inFd, outFd, candidates, commonKey, env);
        case 2: return processWudToWux(inFd, outFd, env);
        case 3: return processWuxToWud(inFd, outFd, env);
        default: return kWiiuNotWiiu;
    }
}
