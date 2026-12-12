/* SPDX-License-Identifier: GPL-3.0-only */

/* Wii U probe and process ops: WUA export through ZArchive, and the
 * WUD <-> WUX container conversions. Formats per RESEARCH.md
 * sections 1.4/1.5/5/6.1, verified against Cemu's wud.cpp/FST.cpp,
 * JNUSLib's WUDService (WUX writing order) and ZArchive's writer API.
 *
 * Page-cache hygiene follows copy_file.h: every 64 MiB written to the
 * output is synced and dropped behind the writer, and the image
 * reader drops consumed input windows the same way. The cancel flag
 * is polled at least once per MiB everywhere (per 32 KiB sector or
 * 64 KiB chunk in practice). Key material lives in WiiuKey copies
 * that are wiped on every exit path and never reaches a log line. */

#include "wiiu_ops.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstdarg>
#include <cstring>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <memory>
#include <utility>

#include <mbedtls/sha256.h>
#include <zarchive/zarchivewriter.h>

#include "../jni/copy_file.h"

namespace {

constexpr uint64_t kCacheWindow = 64ull * 1024 * 1024;
constexpr uint32_t kWuxSectorSize = 0x8000;

/* CopyOptions whose cancelled hook polls the Wii U env's cancel
 * flag, so a stalled pipe-backed SAF destination cannot park a
 * write past Stop (copy_file.h's wait_ready). The env must outlive
 * the options; every caller keeps it in scope for the whole op. */
CopyOptions envCopyOptions(const WiiuEnv &env) {
    CopyOptions opts;
    if (env.cancelled) {
        opts.cancelled = [&env]() { return env.isCancelled(); };
    }
    return opts;
}

void logf(const WiiuEnv &env, const char *fmt, ...) {
    if (!env.log) return;
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    env.log->emit(buf);
}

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

/* One GM partition fully opened for the keyed paths. The FST owns a
 * copy of the title key and wipes it; `ticketKey` scratch copies are
 * wiped by the opener right after each load. */
struct GmVolume {
    int partitionIndex = -1;
    std::string partitionName;
    WiiuPartitionHeader header;
    WiiuTicket ticket;
    WiiuTmd tmd;
    bool hasTmd = false;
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

/* Load the SI volume and collect each GM partition's ticket (and
 * TMD when present) into an OpenDisc whose image has already been
 * opened and detected and whose disc key has already been proven by
 * findDiscKey (`partitions` is that proof's table). The title key
 * itself is matched by the caller through matchGmTitle below,
 * shared by probe and process. One image and one detection/proof
 * per operation: nothing here reopens or re-proves anything. */
int loadProvenDisc(OpenDisc &disc, const WiiuKey &discKey,
                   std::vector<WiiuPartition> partitions,
                   const WiiuEnv &env) {
    WudImage &image = disc.image;
    disc.partitions = std::move(partitions);

    disc.discKey = discKey;
    disc.hasDiscKey = true;

    for (size_t i = 0; i < disc.partitions.size(); i++) {
        if (startsWith(disc.partitions[i].name, "SI")) {
            if (disc.siIndex >= 0) return kWiiuCorrupt; /* two SI partitions */
            disc.siIndex = (int)i;
        }
    }
    bool anyGm = false;
    for (const auto &p : disc.partitions) {
        if (startsWith(p.name, "GM")) anyGm = true;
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

        std::vector<uint8_t> ticketData;
        bool found = false;
        rc = wiiuExtractFile(siSource, disc.siFst, siPath((int)i, "title.tik"),
                             1024 * 1024, env, ticketData, found);
        if (rc != 0) return rc;
        if (!found || !wiiuParseTicket(ticketData.data(), ticketData.size(),
                                       gm.ticket)) {
            return kWiiuCorrupt;
        }
        wiiuZeroize(ticketData.data(), ticketData.size());
        if (gm.ticket.personalized) {
            logf(env, "wiiu: ticket for partition %s is personalized to a console; not supported",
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

/* ---------------- candidate key matching ----------------
 * The one matching path shared by probe and process (RESEARCH.md
 * section 9), so the two can never disagree about which key a disc
 * or title uses. Trials run against single blocks read once: the
 * partition table's first block for the disc key, and each GM
 * title's first FST block for its title key. The winning candidate
 * is always re-proven by the full parse before use. */

/* The title ID in a GM partition's name: the 16 hex digits right
 * after the 2-letter prefix. Real discs pad the name past the ID
 * ("GM0005000010143500000000000000" measured on a Wind Waker HD
 * dump, as with the UP partition next to it); anything shorter or
 * non-hex carries no ID. */
bool gmPartitionTitleId(const std::string &name, uint64_t &out) {
    if (!startsWith(name, "GM") || name.size() < 18) return false;
    uint64_t id = 0;
    for (size_t i = 2; i < 18; i++) {
        char c = name[i];
        unsigned digit;
        if (c >= '0' && c <= '9') digit = (unsigned)(c - '0');
        else if (c >= 'a' && c <= 'f') digit = (unsigned)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') digit = (unsigned)(c - 'A' + 10);
        else return false;
        id = (id << 4) | digit;
    }
    out = id;
    return true;
}

/* The GM title ID a candidate's stored TID is matched against: the
 * ticket's title ID, plus the TMD's when one was read and the one in
 * the partition name (on a real disc all three agree; accepting any
 * of them only widens the direct trial, and the FST magic still
 * decides). */
bool candidateMatchesGm(const WiiuCandidate &candidate,
                        const GmVolume &gm) {
    if (candidate.titleId == 0) return false;
    if (candidate.titleId == gm.ticket.titleId) return true;
    if (gm.hasTmd && candidate.titleId == gm.tmd.titleId) return true;
    uint64_t partitionTitleId = 0;
    return gmPartitionTitleId(gm.partitionName, partitionTitleId) &&
           candidate.titleId == partitionTitleId;
}

/* One GM title's matched key. `titleKey` is a scratch copy owned by
 * the match; the FST made from it keeps its own (wiped) copy, and
 * this one is wiped when the match goes out of scope. */
struct GmKeyMatch {
    int keyIndex = -1;
    const char *source = "none"; /* "titlekey" | "common" */
    WiiuKey titleKey{};
    bool hasTitleKey = false;

    ~GmKeyMatch() { wipe(); }
    void wipe() {
        if (hasTitleKey) wiiuZeroize(titleKey);
        hasTitleKey = false;
    }
};

/* Find the disc key among the candidates. The partition table's
 * first encrypted block is read once and every candidate is tested
 * on that copy (one AES block each); only a cheap pass goes through
 * the full table parse. Returns 0 (index+partitions filled), 31 no
 * candidate matched, 34 a candidate decrypted the head but the
 * table is malformed (index filled), 33 on I/O, 13 when cancelled. */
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
        /* 31 here cannot happen (the cheap test passed on the same
         * bytes); keep trying the remaining candidates regardless. */
    }
    return kWiiuDiscKey;
}


/* Match one GM title's key (RESEARCH.md section 9 order): first the
 * candidates whose stored TID equals this title's ID, used directly
 * as the already-decrypted title key; then `commonKey` unwrapping
 * the ticket. Each attempt is tested on the FST's first encrypted
 * block, read once for the whole trial. Returns 0 with `out`
 * filled, 32 when neither matches, or 13/33/34 from reading the
 * block / cancellation. */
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
        if (!wiiuFstMagicMatches(first, candidates[i].key)) continue;
        out.keyIndex = (int)i;
        out.source = "titlekey";
        out.titleKey = candidates[i].key;
        out.hasTitleKey = true;
        return 0;
    }
    if (env.isCancelled()) return kWiiuCancelled;
    {
        WiiuKey titleKey{};
        wiiuUnwrapTitleKey(gm.ticket, commonKey, titleKey);
        if (wiiuFstMagicMatches(first, titleKey)) {
            out.keyIndex = -1;
            out.source = "common";
            out.titleKey = titleKey;
            out.hasTitleKey = true;
            wiiuZeroize(titleKey);
            return 0;
        }
        wiiuZeroize(titleKey);
    }
    return kWiiuNoTitleKey;
}

/* Load a GM volume's FST under its matched title key. The trial
 * already proved the FST magic under this key, so a bad-magic here
 * is unreachable and mapped to 32 defensively; a structural failure
 * past the proven magic is corrupt data (34). */
int loadMatchedGm(OpenDisc &disc, GmVolume &gm, const WiiuKey &titleKey) {
    int rc = wiiuLoadFst(disc.image, gm.header, titleKey, gm.fst);
    if (rc == kWiiuBadFstMagic) return kWiiuNoTitleKey;
    return rc;
}

/* ---------------- probe ---------------- */

int probeImpl(int fd, const std::vector<WiiuCandidate> &candidates,
              const WiiuKey &commonKey, const WiiuEnv &env,
              WiiuProbeInfo &out) {
    out = WiiuProbeInfo{};
    /* One image for the whole probe: tier 0 detection, the disc-key
     * trial and the tier 1/2 loads all read through disc.image. On a
     * .wux that also means the sector index is loaded exactly once. */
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
    if (det == WiiuDetect::Corrupt) {
        out.state = "corrupt";
        return 0;
    }
    out.isWiiu = true;

    /* Tier 1: prove a disc key candidate against the partition
     * table (the table's first block is read once for the whole
     * trial; see findDiscKey). */
    std::vector<WiiuPartition> partitions;
    int discIdx = -1;
    int drc = findDiscKey(disc.image, candidates, env, discIdx, &partitions);
    if (drc == kWiiuCancelled) {
        out.probeFailed = true;
        return kWiiuCancelled;
    }
    if (drc == kWiiuIo) {
        out.probeFailed = true;
        return kWiiuIo;
    }
    if (drc == kWiiuCorrupt) {
        out.discKeyIndex = discIdx;
        out.state = "corrupt";
        return 0;
    }
    if (drc != 0) { /* kWiiuDiscKey: no candidate matched */
        out.state = "nodisckey";
        return 0;
    }
    out.discKeyIndex = discIdx;
    for (const auto &p : partitions) out.partitions.push_back(p.name);

    /* Load SI + tickets through the same image, under the key and
     * partition table findDiscKey just proved; failures at this
     * point are corruption, not key problems. */
    int rc = loadProvenDisc(disc, candidates[discIdx].key,
                            std::move(partitions), env);
    if (rc != 0) {
        out.state = "corrupt";
        return 0;
    }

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

    /* Tier 2: match a title key for every GM title (TID-matched
     * title key first, then the common key unwrapping the ticket;
     * each proven by the GM FST magic -- see matchGmTitle). A title
     * with no matching key makes the disc notitlekey; a structural
     * FST failure past a proven key is corrupt. */
    bool anyMissing = false;
    for (size_t gi = 0; gi < disc.gms.size(); gi++) {
        GmVolume &gm = disc.gms[gi];
        GmKeyMatch match;
        int mrc = matchGmTitle(disc, gm, candidates, commonKey, env, match);
        if (mrc == kWiiuCancelled) {
            out.probeFailed = true;
            return kWiiuCancelled;
        }
        if (mrc == kWiiuIo) {
            out.probeFailed = true;
            return kWiiuIo;
        }
        if (mrc == kWiiuCorrupt) {
            out.state = "corrupt";
            return 0;
        }
        if (mrc != 0) { /* kWiiuNoTitleKey */
            anyMissing = true;
            out.titles[gi].keySource = "none";
            out.titles[gi].keyIndex = -1;
            continue;
        }
        out.titles[gi].keySource = match.source;
        out.titles[gi].keyIndex = match.keyIndex;
        int lrc = loadMatchedGm(disc, gm, match.titleKey);
        if (lrc == kWiiuIo) {
            out.probeFailed = true;
            return kWiiuIo;
        }
        if (lrc != 0) {
            out.state = "corrupt";
            return 0;
        }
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

        /* meta/meta.xml is streamed into the WUA verbatim, so a
         * corrupt extract past the proven title key (oversized, or
         * an H0 mismatch on its hashed block) must not report
         * ready: the export would fail mid-run. Only an absent
         * file (rc 0, found=false) means "no name to show". */
        std::vector<uint8_t> metaData;
        bool found = false;
        int erc = wiiuExtractFile(source, gm.fst, "meta/meta.xml",
                                  256 * 1024, env, metaData, found);
        if (erc == kWiiuCancelled) {
            out.probeFailed = true;
            return kWiiuCancelled;
        }
        if (erc == kWiiuIo) {
            out.probeFailed = true;
            return kWiiuIo;
        }
        if (erc != 0) {
            out.state = "corrupt";
            return 0;
        }
        if (found) {
            out.titles[gi].name = wiiuMetaField(metaData, "longname_en");
            out.titles[gi].shortName = wiiuMetaField(metaData, "shortname_en");
            out.titles[gi].publisher = wiiuMetaField(metaData, "publisher_en");
            if (out.titles[gi].name.empty()) {
                out.titles[gi].name = out.titles[gi].shortName;
            }
        }
        /* The icon gets the same treatment: a present-but-corrupt
         * iconTex.tga is corrupt data, an absent one is fine. */
        if (gi == 0) {
            std::vector<uint8_t> iconData;
            bool iconFound = false;
            int irc = wiiuExtractFile(source, gm.fst, "meta/iconTex.tga",
                                      4 * 1024 * 1024, env, iconData,
                                      iconFound);
            if (irc == kWiiuCancelled) {
                out.probeFailed = true;
                return kWiiuCancelled;
            }
            if (irc == kWiiuIo) {
                out.probeFailed = true;
                return kWiiuIo;
            }
            if (irc != 0) {
                out.state = "corrupt";
                return 0;
            }
            if (iconFound) out.icon = std::move(iconData);
        }
    }
    out.dataBytes = totalData;
    out.state = "ready";
    return 0;
}

/* ---------------- WUA export ---------------- */

struct WuaCtx {
    int fd = -1;
    bool error = false;
    CopyOutcome ioOut;
    CopyOptions opts;
    uint64_t windowStart = 0;
    uint64_t windowLen = 0;
};

void wuaNewFile(int32_t partIndex, void *ctx) {
    /* The writer only ever asks for part -1 (the single output). */
    if (partIndex != -1) static_cast<WuaCtx *>(ctx)->error = true;
}

void wuaWrite(const void *data, size_t length, void *ctxPtr) {
    WuaCtx *ctx = static_cast<WuaCtx *>(ctxPtr);
    if (ctx->error) return;
    if (!copy_file_detail::write_all(ctx->fd, (const char *)data, length,
                                     ctx->ioOut, ctx->opts)) {
        ctx->error = true;
        return;
    }
    ctx->windowLen += length;
    if (ctx->windowLen >= kCacheWindow) {
        copy_file_detail::drop_cache_behind(ctx->fd, ctx->windowStart,
                                            kCacheWindow);
        ctx->windowStart += kCacheWindow;
        ctx->windowLen -= kCacheWindow;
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


/* ---------------- WUD -> WUX ---------------- */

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

int processWudToWux(int inFd, int outFd, const WiiuEnv &env) {
    WudImage image;
    WiiuReadStatus st = image.open(inFd);
    if (st == WiiuReadStatus::IoError) return kWiiuIo;
    if (st == WiiuReadStatus::Corrupt) return kWiiuCorrupt;
    std::string product, hint;
    WiiuDetect det = wiiuDetect(image, product, hint);
    if (det == WiiuDetect::NotWiiu) return kWiiuNotWiiu;
    if (det == WiiuDetect::Corrupt) return kWiiuCorrupt;
    if (image.isWux()) return kWiiuNotWiiu;

    /* Writing the index table seeks back over the sector array, so
     * the output must be seekable (a pipe-backed SAF fd is not). */
    errno = 0;
    if (lseek(outFd, 0, SEEK_CUR) < 0) return kWiiuNotSeekable;

    const uint32_t sectorSize = kWuxSectorSize;
    const uint64_t imageSize = image.imageSize();
    const uint64_t count = (imageSize + sectorSize - 1) / sectorSize;
    const uint64_t indexBytes = count * 4;
    const uint64_t rawArrayStart = 0x20 + indexBytes;
    const uint64_t arrayStart =
        (rawArrayStart + sectorSize - 1) / sectorSize * sectorSize;

    uint8_t header[0x20] = {};
    storeU32Le(header + 0, 0x30585557u); /* "WUX0" */
    storeU32Le(header + 4, 0x1099d02eu);
    storeU32Le(header + 8, sectorSize);
    storeU64Le(header + 16, imageSize);
    CopyOutcome ioOut;
    CopyOptions opts = envCopyOptions(env);
    if (!copy_file_detail::pwrite_all(outFd, (const char *)header,
                                      sizeof(header), 0, ioOut)) {
        return (ioOut.error == ESPIPE) ? kWiiuNotSeekable : kWiiuIo;
    }
    /* Zeroed index placeholder (JNUSLib writes the same, then seeks
     * back); the gap up to the sector array reads as zeros. */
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

    /* Dedup on the SHA-256 digest alone, one index per unique hash
     * (JNUSLib's writer does the same): a 256-bit collision is not a
     * realistic corruption mode, and re-reading the just-written
     * sector back from the output fd would cost a flash read for
     * every duplicate sector -- zero runs make those the common
     * case on a full disc. */
    std::unordered_map<Sha256Key, uint32_t, Sha256KeyHash> seen;
    seen.reserve((size_t)std::min<uint64_t>(count, 1ull << 20));
    std::vector<uint32_t> index((size_t)count, 0);
    std::vector<uint8_t> sector(sectorSize);
    uint64_t appended = 0;
    uint64_t outWindowStart = arrayStart;
    uint64_t outWindowLen = 0;
    int lastPercent = -1;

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

        uint64_t done = (i + 1) * sectorSize;
        if (done > imageSize) done = imageSize;
        int pct = imageSize ? (int)(done * 100 / imageSize) : 100;
        if (pct != lastPercent) {
            lastPercent = pct;
            env.post(done, imageSize, "WUX");
        }
    }

    /* Seek back and write the real index table. */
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
    logf(env, "wiiu: WUX written (%llu unique sectors of %llu)",
         (unsigned long long)appended, (unsigned long long)count);
    return 0;
}

/* ---------------- WUX -> WUD ---------------- */

int processWuxToWud(int inFd, int outFd, const WiiuEnv &env) {
    WudImage image;
    WiiuReadStatus st = image.open(inFd);
    if (st == WiiuReadStatus::IoError) return kWiiuIo;
    if (st == WiiuReadStatus::Corrupt) return kWiiuCorrupt;
    if (!image.isWux()) return kWiiuNotWiiu;
    std::string product, hint;
    WiiuDetect det = wiiuDetect(image, product, hint);
    if (det == WiiuDetect::NotWiiu) return kWiiuNotWiiu;
    if (det == WiiuDetect::Corrupt) return kWiiuCorrupt;

    const uint64_t imageSize = image.imageSize();
    std::vector<uint8_t> buf(1024 * 1024);
    CopyOutcome ioOut;
    CopyOptions opts = envCopyOptions(env);
    uint64_t written = 0;
    uint64_t outWindowStart = 0;
    uint64_t outWindowLen = 0;
    int lastPercent = -1;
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
        int pct = imageSize ? (int)(written * 100 / imageSize) : 100;
        if (pct != lastPercent) {
            lastPercent = pct;
            env.post(written, imageSize, "WUD");
        }
    }
    if (!copy_flush_fd(outFd, ioOut)) return kWiiuIo;
    env.post(imageSize, imageSize, "Done");
    logf(env, "wiiu: WUD written (%llu bytes)", (unsigned long long)imageSize);
    return 0;
}

} // namespace

int wiiuPrepareDisc(int inFd,
                    const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env,
                    WiiuPreparedBundle &out) {
    auto discOwned = std::make_unique<OpenDisc>();
    OpenDisc &disc = *discOwned;
    WiiuReadStatus st = disc.image.open(inFd);
    if (st == WiiuReadStatus::IoError) return kWiiuIo;
    if (st == WiiuReadStatus::Corrupt) return kWiiuCorrupt;

    /* Match keys exactly as the probe does, on this one image:
     * detect, prove a disc key candidate (keeping its partition
     * table), then load SI + tickets and a title key for every GM
     * title (32 when any title has none). */
    WiiuDetect det = wiiuDetect(disc.image, disc.productCode,
                                disc.regionHint);
    if (det == WiiuDetect::NotWiiu) return kWiiuNotWiiu;
    if (det == WiiuDetect::Corrupt) return kWiiuCorrupt;

    int discIdx = -1;
    std::vector<WiiuPartition> partitions;
    int rc = findDiscKey(disc.image, candidates, env, discIdx, &partitions);
    if (rc != 0) return rc; /* 31 no disc key, 34 proven-but-malformed */

    rc = loadProvenDisc(disc, candidates[discIdx].key,
                        std::move(partitions), env);
    if (rc != 0) return rc;
    for (size_t gi = 0; gi < disc.gms.size(); gi++) {
        GmVolume &gm = disc.gms[gi];
        GmKeyMatch match;
        int mrc = matchGmTitle(disc, gm, candidates, commonKey, env, match);
        if (mrc != 0) return mrc; /* 32 no key for this title, 13/33/34 */
        int lrc = loadMatchedGm(disc, gm, match.titleKey);
        if (lrc != 0) return lrc;
    }

    /* Prepare every GM title for the one WUA writer. The folder
     * name comes from code/app.xml (title_id/title_version as hex,
     * Cemu TitleInfo.cpp), falling back to TMD then ticket. */
    out.titles.reserve(disc.gms.size());
    for (auto &gm : disc.gms) {
        if (env.isCancelled()) return kWiiuCancelled;
        WiiuPreparedTitle title;
        title.folderId = gm.hasTmd ? gm.tmd.titleId : gm.ticket.titleId;
        title.folderVersion =
            gm.hasTmd ? gm.tmd.version : gm.ticket.version;
        title.dataBytes = wiiuFstDataBytes(gm.fst, nullptr);
        WiiuClusterSource source =
            wiiuDiscClusterSource(disc.image, gm.fst);
        std::vector<uint8_t> appData;
        bool found = false;
        int erc = wiiuExtractFile(source, gm.fst, "code/app.xml",
                                  256 * 1024, env, appData, found);
        if (erc == kWiiuCancelled) return kWiiuCancelled;
        if (erc == 0 && found) {
            WiiuAppXmlIdentity appIds = wiiuParseAppXml(appData);
            if (appIds.hasTitleId) title.folderId = appIds.titleId;
            if (appIds.hasVersion) title.folderVersion = appIds.version;
        }

        /* Each file's stream binds its FST entry here, where the
         * entry is in hand; the writer never searches by path. */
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

    /* The opened disc must outlive every stream callback bound
     * above (each borrows its GmVolume by pointer); the bundle
     * carries it until the write is done. */
    std::shared_ptr<OpenDisc> owned(discOwned.release());
    out.keepAlive.push_back([owned] {});
    return 0;
}


/* The one WUA writer (see wiiu_ops.h): every prepared title under
 * its own `<titleId>_v<version>/` root, files streamed in the
 * title's write order with progress over the total file bytes. */
int wiiuWriteWua(int outFd, std::vector<WiiuPreparedTitle> &titles,
                 const WiiuEnv &env) {
    uint64_t totalData = 0;
    for (const auto &t : titles) totalData += t.dataBytes;

    /* Two titles under one root folder would collide in the
     * archive; refuse instead of writing a corrupt tree. */
    {
        std::vector<std::string> roots;
        for (const auto &t : titles) {
            char buf[64];
            std::snprintf(buf, sizeof(buf), "%016llx_v%u",
                          (unsigned long long)t.folderId, t.folderVersion);
            for (const auto &seen : roots) {
                if (seen == buf) {
                    logf(env, "wiiu: two titles share WUA root %s", buf);
                    return kWiiuCorrupt;
                }
            }
            roots.push_back(buf);
        }
    }

    WuaCtx ctx;
    ctx.fd = outFd;
    ctx.opts = envCopyOptions(env);
    ZArchiveWriter writer(wuaNewFile, wuaWrite, &ctx);

    uint64_t doneBytes = 0;
    int lastPercent = -1;
    std::string lastMsg;
    auto postProgress = [&](const std::string &msg) {
        int pct = totalData ? (int)(doneBytes * 100 / totalData) : 100;
        if (pct != lastPercent || msg != lastMsg) {
            lastPercent = pct;
            lastMsg = msg;
            env.post(doneBytes, totalData, msg);
        }
    };

    for (auto &title : titles) {
        if (env.isCancelled()) return kWiiuCancelled;
        char folderBuf[64];
        std::snprintf(folderBuf, sizeof(folderBuf), "%016llx_v%u",
                      (unsigned long long)title.folderId,
                      title.folderVersion);
        std::string folder(folderBuf);
        if (!writer.MakeDir(folder.c_str(), true)) return kWiiuIo;
        /* Parent dirs already made (the root, the title's own
         * dirs, and each file's parent once) are not re-made per
         * file: MakeDir re-walks every component in the writer. */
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
                    postProgress(archivePath);
                    return true;
                });
            if (src == kWiiuCancelled || env.isCancelled()) {
                return kWiiuCancelled;
            }
            if (src != 0) return src;
        }
    }

    writer.Finalize();
    if (ctx.error) {
        return env.isCancelled() ? kWiiuCancelled : kWiiuIo;
    }
    {
        CopyOutcome flushOut;
        if (!copy_flush_fd(outFd, flushOut)) return kWiiuIo;
    }
    env.post(totalData, totalData, "Done");
    logf(env, "wiiu: WUA archive written (%llu bytes)",
         (unsigned long long)totalData);
    return 0;
}

/* The bundled Wii U common key (see wiiu_ops.h for its public
 * origin). One constant, beside the matching that consumes it. */
const WiiuKey &wiiuBundledCommonKey() {
    static const WiiuKey kWiiuCommonKey = {0xD7,0xB0,0x04,0x02,0x65,0x9B,0xA2,0xAB,0xD2,0xCB,0x0D,0xB2,0x7F,0xA2,0xB6,0x56};
    return kWiiuCommonKey;
}

int wiiuProbe(int fd, const std::vector<WiiuCandidate> &candidates,
              const WiiuKey &commonKey, const WiiuEnv &env,
              WiiuProbeInfo &out) {
    return probeImpl(fd, candidates, commonKey, env, out);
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
    {
        char buf[64];
        std::snprintf(buf, sizeof(buf), "%llu",
                      (unsigned long long)info.fileSize);
        line("fileSize", buf);
        std::snprintf(buf, sizeof(buf), "%llu",
                      (unsigned long long)info.imageSize);
        line("imageSize", buf);
        std::snprintf(buf, sizeof(buf), "%u", info.sectorSize);
        line("sectorSize", buf);
    }
    line("productCode", info.productCode);
    line("regionHint", info.regionHint);
    line("state", info.state);
    {
        char buf[64];
        std::snprintf(buf, sizeof(buf), "%d", info.discKeyIndex);
        line("discKeyIndex", buf);
    }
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
        std::snprintf(buf, sizeof(buf), "%u", t.version);
        line(base + ".version", buf);
        line(base + ".keySource", t.keySource.empty() ? "none" : t.keySource);
        std::snprintf(buf, sizeof(buf), "%d", t.keyIndex);
        line(base + ".keyIndex", buf);
        if (info.state == "ready") {
            line(base + ".name", t.name);
            line(base + ".shortName", t.shortName);
            line(base + ".publisher", t.publisher);
            std::snprintf(buf, sizeof(buf), "%llu",
                          (unsigned long long)t.dataBytes);
            line(base + ".dataBytes", buf);
            std::snprintf(buf, sizeof(buf), "%u", t.fileCount);
            line(base + ".fileCount", buf);
        }
    }
    {
        char buf[64];
        std::snprintf(buf, sizeof(buf), "%llu",
                      (unsigned long long)info.dataBytes);
        line("dataBytes", buf);
    }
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
