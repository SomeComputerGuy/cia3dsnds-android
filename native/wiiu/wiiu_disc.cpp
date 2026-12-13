/* SPDX-License-Identifier: GPL-3.0-only */

/* Wii U disc parsing: headers, partition table, partition headers,
 * FST, ticket/TMD, and cluster file reads. Written from RESEARCH.md
 * section 1, verified against Cemu's FST.cpp/ncrypto.cpp (MPL-2.0,
 * reference only) and JNUSLib. Every offset read from the image is
 * bounds-checked before use; malformed discs after a key is proven
 * are corrupt data (34), not undefined behaviour. */

#include "wiiu_disc.h"
#include "wiiu_ops.h"

#include <algorithm>
#include <cstring>
#include <memory>

#include <mbedtls/aes.h>
#include <mbedtls/sha1.h>

namespace {

constexpr uint32_t kDiscSectorSize = 0x8000;
constexpr uint32_t kHeaderBMagic = 0xCC549EB9u;
constexpr uint32_t kPartitionTableMagic = 0xCCA6E67Bu;
constexpr uint32_t kPartitionHeaderMagic = 0xCC93A4F5u;
constexpr uint32_t kFstMagic = 0x46535400u; /* "FST\0" big-endian */
constexpr uint32_t kMaxPartitions = 30;
constexpr uint32_t kMaxClusters = 0x1000;
constexpr size_t kHashedBlockOnDisc = 0x10000;
constexpr size_t kHashedBlockData = 0xFC00;
constexpr size_t kHashedBlockHash = 0x400;

uint32_t be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}
uint16_t be16(const uint8_t *p) {
    return (uint16_t)(((uint16_t)p[0] << 8) | (uint16_t)p[1]);
}
uint64_t be64(const uint8_t *p) {
    return ((uint64_t)be32(p) << 32) | (uint64_t)be32(p + 4);
}

int mapRead(WiiuReadStatus st) {
    switch (st) {
        case WiiuReadStatus::Ok: return 0;
        case WiiuReadStatus::OutOfBounds:
        case WiiuReadStatus::Corrupt: return 34;
        case WiiuReadStatus::IoError: return 33;
    }
    return 33;
}

/* One AES-128-CBC decrypt in place over whole blocks. `data` must
 * already hold the ciphertext; len must be a multiple of 16. */
bool aesCbcDecryptInPlace(uint8_t *data, size_t len, const WiiuKey &key,
                          const uint8_t ivIn[16]) {
    if (len % 16 != 0) return false;
    mbedtls_aes_context ctx;
    mbedtls_aes_init(&ctx);
    int rc = mbedtls_aes_setkey_dec(&ctx, key.data(), 128);
    if (rc == 0) {
        uint8_t iv[16];
        std::memcpy(iv, ivIn, 16);
        rc = mbedtls_aes_crypt_cbc(&ctx, MBEDTLS_AES_DECRYPT, len, iv, data,
                                   data);
    }
    mbedtls_aes_free(&ctx);
    return rc == 0;
}

bool aesCbcDecrypt(const uint8_t *in, uint8_t *out, size_t len,
                   const WiiuKey &key, const uint8_t ivIn[16]) {
    if (len % 16 != 0) return false;
    if (in != out) std::memcpy(out, in, len);
    return aesCbcDecryptInPlace(out, len, key, ivIn);
}


std::string xmlUnescape(const std::string &s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size();) {
        if (s[i] == '&') {
            if (s.compare(i, 5, "&amp;") == 0) { out += '&'; i += 5; continue; }
            if (s.compare(i, 4, "&lt;") == 0) { out += '<'; i += 4; continue; }
            if (s.compare(i, 4, "&gt;") == 0) { out += '>'; i += 4; continue; }
            if (s.compare(i, 6, "&quot;") == 0) { out += '"'; i += 6; continue; }
            if (s.compare(i, 6, "&apos;") == 0) { out += '\''; i += 6; continue; }
        }
        out += s[i++];
    }
    return out;
}

bool nameIsSafe(const std::string &name) {
    if (name.empty() || name == "." || name == "..") return false;
    for (char c : name) {
        if (c == '/' || c == '\\' || c == '\0') return false;
    }
    return true;
}

/* Cluster size is the PLAINTEXT size in 0x8000 sectors, like the
 * cluster offset (measured on a real disc: a hashed cluster's files
 * span past size*0x8000/0x10000*0xFC00 plaintext bytes — its disc
 * bytes — up to size*0x8000, and the next cluster sits exactly
 * ceil(used plaintext / 0xFC00) hashed blocks later). The usable
 * plaintext capacity is therefore sizeSectors * 0x8000 for every
 * hash mode; clusterDiscExtent converts it back to on-disc bytes
 * for the image bounds check. */
uint64_t clusterCapacity(const WiiuCluster &cluster) {
    return (uint64_t)cluster.sizeSectors * kDiscSectorSize;
}

uint64_t clusterDiscExtent(const WiiuCluster &cluster) {
    uint64_t plain = clusterCapacity(cluster);
    if (cluster.hashMode == 2) {
        return ((plain + kHashedBlockData - 1) / kHashedBlockData) *
               kHashedBlockOnDisc;
    }
    return plain;
}

/* Resolve a file entry to its start offset inside its cluster and
 * the cluster itself: 34 when the entry is a directory or names a
 * cluster the FST does not have. The caller checks its own length
 * (and start) against clusterCapacity. */
int fileRange(const WiiuFst &fst, const WiiuFileEntry &entry,
              uint64_t &absStartOut, const WiiuCluster *&clusterOut) {
    if (entry.isDir) return 34;
    if (entry.clusterIndex >= fst.clusters.size()) return 34;
    clusterOut = &fst.clusters[entry.clusterIndex];
    /* Both factors are u32, so the product fits in u64. Cemu
     * computes the same product in u64 with no cap. */
    absStartOut = (uint64_t)entry.offset * fst.offsetFactor;
    return 0;
}

/* The CBC IV for one raw-cluster disc sector read on its own: block
 * 0 uses the cluster-index IV, later blocks chain from the previous
 * sector's last ciphertext block (one 16-byte read). Sequential
 * readers call this once for their first block and then carry the
 * tail captured by decryptRawSector. */
int rawSectorIv(const WiiuClusterSource &source, uint32_t clusterIndex,
                uint32_t blockIndex, uint8_t ivOut[16]) {
    if (blockIndex == 0) {
        std::memset(ivOut, 0, 16);
        ivOut[0] = (uint8_t)(clusterIndex >> 8);
        ivOut[1] = (uint8_t)(clusterIndex & 0xFF);
        return 0;
    }
    uint64_t at = (uint64_t)(blockIndex - 1) * kDiscSectorSize +
                  (kDiscSectorSize - 16);
    return mapRead(source.readCluster(clusterIndex, at, ivOut, 16));
}

/* Decrypt one 0x8000 raw sector in place in `scratch` (the caller
 * owns the kDiscSectorSize buffer, so sequential readers reuse it).
 * `iv` is this sector's CBC IV; when `nextIvOut` is non-null it
 * receives this sector's last ciphertext block, the next sector's
 * IV, captured before the in-place decrypt overwrites scratch. */
int decryptRawSector(const WiiuClusterSource &source, const WiiuFst &fst,
                     uint32_t clusterIndex, uint32_t blockIndex,
                     const uint8_t iv[16], uint8_t *scratch,
                     uint8_t *nextIvOut) {
    uint64_t at = (uint64_t)blockIndex * kDiscSectorSize;
    int rc = mapRead(source.readCluster(clusterIndex, at, scratch,
                                        kDiscSectorSize));
    if (rc != 0) return rc;
    if (nextIvOut) {
        std::memcpy(nextIvOut, scratch + kDiscSectorSize - 16, 16);
    }
    if (!aesCbcDecryptInPlace(scratch, kDiscSectorSize, fst.key, iv)) return 33;
    return 0;
}

/* Decrypt and H0-verify one 0x10000 hashed disc block in place in
 * `block` (the caller owns the kHashedBlockOnDisc buffer); the
 * 0xFC00 plaintext data bytes end up at block + kHashedBlockHash. */
int decryptHashedBlock(const WiiuClusterSource &source, const WiiuFst &fst,
                       uint32_t clusterIndex, uint64_t blockIndex,
                       uint8_t *block) {
    uint64_t at = blockIndex * kHashedBlockOnDisc;
    int rc = mapRead(source.readCluster(clusterIndex, at, block,
                                        kHashedBlockOnDisc));
    if (rc != 0) return rc;

    uint8_t zeroIv[16] = {};
    if (!aesCbcDecryptInPlace(block, kHashedBlockHash, fst.key, zeroIv)) {
        return 33;
    }
    const uint8_t *h0 = block + (blockIndex % 16) * 20;
    uint8_t iv[16];
    std::memcpy(iv, h0, 16);
    uint8_t *data = block + kHashedBlockHash;
    if (!aesCbcDecryptInPlace(data, kHashedBlockData, fst.key, iv)) return 33;

    uint8_t digest[20];
    mbedtls_sha1(data, kHashedBlockData, digest);
    if (std::memcmp(digest, h0, 20) != 0) return 34;
    return 0;
}

} // namespace

bool wiiuAesCbcDecryptInPlace(uint8_t *data, size_t len, const WiiuKey &key,
                              const uint8_t iv[16]) {
    return aesCbcDecryptInPlace(data, len, key, iv);
}

WiiuDetect wiiuDetect(WudImage &image, std::string &productCode,
                      std::string &regionHint) {
    productCode.clear();
    regionHint.clear();
    if (image.imageSize() < 0x10004) return WiiuDetect::NotWiiu;

    uint8_t code[22] = {};
    if (image.readAt(0, code, sizeof(code)) == WiiuReadStatus::Ok) {
        size_t n = 0;
        while (n < sizeof(code) && code[n] != 0) n++;
        /* Printable ASCII only: a garbage header shows as empty. */
        bool printable = true;
        for (size_t i = 0; i < n; i++) {
            if (code[i] < 0x20 || code[i] > 0x7E) printable = false;
        }
        if (printable) {
            /* Header A is a 22-byte product code field. On a real
             * disc it holds the full string ("WUP-P-BCZE-00-310USA-0"
             * measured on a Wind Waker HD dump): the product code is
             * the leading "WUP-<x>-<4-char game code>" and the region
             * hint is the game code's last letter. A header holding
             * only that short form keeps the same reading, and any
             * other printable header is shown whole with the region
             * taken from its last character. */
            std::string raw((const char *)code, n);
            bool shortForm = raw.size() >= 10 && raw.compare(0, 4, "WUP-") == 0 &&
                             raw[5] == '-';
            productCode = shortForm ? raw.substr(0, 10) : raw;
            if (!productCode.empty()) {
                char region = shortForm ? productCode.back() : raw.back();
                if (region == 'E') regionHint = "USA";
                else if (region == 'P') regionHint = "EUR";
                else if (region == 'J') regionHint = "JPN";
            }
        }
    }

    uint8_t magic[4];
    WiiuReadStatus st = image.readAt(0x10000, magic, 4);
    if (st == WiiuReadStatus::OutOfBounds) return WiiuDetect::NotWiiu;
    if (st != WiiuReadStatus::Ok) return WiiuDetect::Corrupt;
    if (be32(magic) != kHeaderBMagic) return WiiuDetect::NotWiiu;
    return WiiuDetect::Wiiu;
}

int wiiuTryDiscKey(WudImage &image, const WiiuKey &candidate,
                   std::vector<WiiuPartition> *partitionsOut) {
    if (partitionsOut) partitionsOut->clear();
    if (image.imageSize() < 0x18000 + 16) return 34;

    /* One read of the whole table sector: the magic/block-size check
     * on the decrypted head is the wrong-key test (31), everything
     * structural past it is corrupt (34). */
    std::vector<uint8_t> sector(kDiscSectorSize);
    int rc = mapRead(image.readAt(0x18000, sector.data(), sector.size()));
    if (rc != 0) return rc;
    uint8_t zeroIv[16] = {};
    if (!aesCbcDecryptInPlace(sector.data(), sector.size(), candidate, zeroIv)) {
        return 33;
    }
    if (be32(sector.data()) != kPartitionTableMagic ||
        be32(sector.data() + 4) != kDiscSectorSize) {
        return 31; /* wrong key (or this sector is not a table) */
    }
    uint32_t count = be32(sector.data() + 0x1C);
    if (count > kMaxPartitions) return 34;
    /* Entries live at +0x800, so the count must fit the sector too. */
    if (0x800ull + (uint64_t)count * 0x80 > kDiscSectorSize) return 34;
    /* Optional cross-check from the format: SHA-1 of bytes
     * 0x800..0x8000 of the decrypted sector is stored at +0x08
     * (Cemu does not verify it on read; do not reject on it). */

    std::vector<WiiuPartition> parts;
    for (uint32_t i = 0; i < count; i++) {
        const uint8_t *e = sector.data() + 0x800 + i * 0x80;
        if (e[0x1F] != 1) return 34; /* exactly one address supported */
        WiiuPartition p;
        size_t n = 0;
        while (n < 31 && e[n] != 0) n++;
        p.name.assign((const char *)e, n);
        if (p.name.empty()) return 34;
        p.sector = be32(e + 0x20);
        uint64_t off = (uint64_t)p.sector * kDiscSectorSize;
        if (off == 0 || off >= image.imageSize()) return 34;
        p.byteOffset = off;
        parts.push_back(std::move(p));
    }
    if (partitionsOut) *partitionsOut = std::move(parts);
    return 0;
}

bool wiiuDiscKeyMatches(const uint8_t cipherBlock[16],
                        const WiiuKey &candidate) {
    uint8_t zeroIv[16] = {};
    uint8_t plain[16];
    if (!aesCbcDecrypt(cipherBlock, plain, 16, candidate, zeroIv)) {
        return false;
    }
    return be32(plain) == kPartitionTableMagic &&
           be32(plain + 4) == kDiscSectorSize;
}

bool wiiuFstMagicMatches(const uint8_t cipherBlock[16], const WiiuKey &key) {
    uint8_t zeroIv[16] = {};
    uint8_t plain[16];
    if (!aesCbcDecrypt(cipherBlock, plain, 16, key, zeroIv)) return false;
    return be32(plain) == kFstMagic;
}

int wiiuReadPartitionHeader(WudImage &image, const WiiuPartition &part,
                            WiiuPartitionHeader &out) {
    out = WiiuPartitionHeader{};
    uint8_t raw[0x60];
    int rc = mapRead(image.readAt(part.byteOffset, raw, sizeof(raw)));
    if (rc != 0) return rc;
    /* Cemu accepts magic OR sector size (its && is a bug noted in
     * RESEARCH.md 1.1); we require both. Neither value is stored:
     * no caller consumes them past this check. */
    if (be32(raw) != kPartitionHeaderMagic) return 34;
    if (be32(raw + 0x04) != kDiscSectorSize) return 34;
    out.fstSize = be32(raw + 0x14);
    out.fstSector = be32(raw + 0x18);
    out.partitionByteOffset = part.byteOffset;
    if (out.fstSize < 0x20) return 34;
    uint64_t fstAt = part.byteOffset + (uint64_t)out.fstSector * kDiscSectorSize;
    uint64_t fstPadded = ((uint64_t)out.fstSize + 15) & ~15ull;
    if (fstAt > image.imageSize() || fstPadded > image.imageSize() - fstAt) {
        return 34;
    }
    return 0;
}

int wiiuLoadFst(WudImage &image, const WiiuPartitionHeader &header,
                const WiiuKey &key, WiiuFst &out) {
    out.wipe();
    out = WiiuFst{};
    uint64_t fstAt = header.partitionByteOffset +
                     (uint64_t)header.fstSector * kDiscSectorSize;
    size_t fstPadded = (size_t)(((uint64_t)header.fstSize + 15) & ~15ull);
    /* A real FST is a few MiB at most; refuse absurd sizes rather
     * than allocating whatever a corrupt header claims. */
    if (fstPadded > kWiiuFstMaxBytes) return 34;

    std::vector<uint8_t> data(fstPadded);
    int rc = mapRead(image.readAt(fstAt, data.data(), data.size()));
    if (rc != 0) return rc;
    uint8_t zeroIv[16] = {};
    if (!aesCbcDecryptInPlace(data.data(), data.size(), key, zeroIv)) return 33;

    return wiiuParseFstBytes(data.data(), header.fstSize, key,
                             [&](uint32_t /*clusterIndex*/,
                                 const WiiuCluster &cl) {
                                 uint64_t at = header.partitionByteOffset +
                                     (uint64_t)cl.offsetSectors *
                                         kDiscSectorSize;
                                 return at <= image.imageSize() &&
                                        clusterDiscExtent(cl) <=
                                            image.imageSize() - at;
                             },
                             header.partitionByteOffset, out);
}

int wiiuParseFstBytes(const uint8_t *data, size_t fstSize,
                      const WiiuKey &key,
                      const std::function<bool(uint32_t,
                                               const WiiuCluster &)>
                          &clusterOk,
                      uint64_t partitionByteOffset, WiiuFst &out) {
    if (be32(data) != kFstMagic) return kWiiuBadFstMagic;
    uint32_t offsetFactor = be32(data + 0x04);
    uint32_t numClusters = be32(data + 0x08);
    if (numClusters >= kMaxClusters) return 34;
    if (0x20ull + (uint64_t)numClusters * 0x20 > fstSize) return 34;

    std::vector<WiiuCluster> clusters(numClusters);
    for (uint32_t i = 0; i < numClusters; i++) {
        const uint8_t *c = data + 0x20 + i * 0x20;
        WiiuCluster &cl = clusters[i];
        cl.offsetSectors = be32(c);
        cl.sizeSectors = be32(c + 4);
        cl.hashMode = c[0x14];
        if (cl.hashMode > 2) return 34;
        if (!clusterOk(i, cl)) return 34;
    }

    const uint8_t *fileTable = data + 0x20 + (size_t)numClusters * 0x20;
    size_t fileTableBytes = fstSize - (0x20 + (size_t)numClusters * 0x20);
    if (fileTableBytes < 0x10) return 34;
    uint32_t firstWord = be32(fileTable);
    if (((firstWord >> 24) & 0x01) != 0x01) return 34; /* root must be a dir */
    uint32_t numEntries = be32(fileTable + 0x08);
    if (numEntries == 0) return 34;
    if ((uint64_t)numEntries * 0x10 > fileTableBytes) return 34;
    size_t nameTableAt = 0x20 + (size_t)numClusters * 0x20 + (size_t)numEntries * 0x10;
    if (nameTableAt >= fstSize) return 34;
    const uint8_t *nameTable = data + nameTableAt;
    size_t nameTableSize = fstSize - nameTableAt;

    WiiuFst volume;
    volume.offsetFactor = offsetFactor;
    volume.partitionByteOffset = partitionByteOffset;
    volume.key = key;
    volume.hasKey = true;
    volume.clusters = std::move(clusters);
    volume.entries.reserve(numEntries);

    /* Directory hierarchy walk (the ProcessFST checklist in Cemu's
     * FST.cpp): a stack of open directories bounds every entry, and
     * each directory's declared parent/end indices must agree. */
    struct Frame {
        uint32_t parentIndex;
        uint32_t endIndex;
        std::string prefix; /* path prefix for children, "" at root */
    };
    std::vector<Frame> stack;
    stack.push_back(Frame{0, numEntries, ""});

    for (uint32_t i = 0; i < numEntries; i++) {
        while (!stack.empty() && i >= stack.back().endIndex) stack.pop_back();
        if (stack.empty()) return 34;
        const uint8_t *e = fileTable + (size_t)i * 0x10;
        uint32_t typeAndName = be32(e);
        uint8_t typeByte = (uint8_t)(typeAndName >> 24);
        bool isDir = (typeByte & 0x01) != 0;
        bool isLink = (typeByte & 0x80) != 0;
        if ((typeByte & ~0x83u) != 0) {
            /* Unknown type bits (Cemu asserts on these): treat the
             * volume as corrupt rather than guessing a meaning. */
            return 34;
        }
        uint32_t nameOff = typeAndName & 0xFFFFFFu;
        if (nameOff >= nameTableSize) return 34;
        size_t nameLen = 0;
        while (nameOff + nameLen < nameTableSize && nameTable[nameOff + nameLen] != 0) {
            nameLen++;
        }
        if (nameOff + nameLen >= nameTableSize) return 34; /* unterminated */
        std::string name((const char *)nameTable + nameOff, nameLen);

        WiiuFileEntry entry;
        entry.index = i;
        entry.isDir = isDir;
        entry.isLink = isLink;
        entry.offset = be32(e + 4);
        entry.size = be32(e + 8);
        entry.clusterIndex = be16(e + 0x0E);

        if (i == 0) {
            if (!isDir || entry.size != numEntries || entry.offset != 0) return 34;
            entry.path = "";
        } else {
            if (!nameIsSafe(name)) return 34;
            entry.path = stack.back().prefix + name;
            if (!isDir) {
                if (entry.clusterIndex >= volume.clusters.size()) return 34;
            } else {
                uint32_t endIndex = entry.size;
                uint32_t parentIndex = entry.offset;
                if (endIndex < i || endIndex > stack.back().endIndex) return 34;
                if (endIndex == i) return 34; /* empty dir range is invalid */
                if (parentIndex != stack.back().parentIndex) return 34;
                stack.push_back(Frame{i, endIndex, entry.path + "/"});
            }
        }
        volume.entries.push_back(std::move(entry));
    }
    while (!stack.empty()) stack.pop_back();
    /* The root frame must have been consumed exactly at numEntries;
     * the loop's pops already guarantee no entry escaped it. */

    out = std::move(volume);
    return 0;
}

bool wiiuParseTicket(const uint8_t *data, size_t len, WiiuTicket &out) {
    /* Fields used: encrypted title key +0x1BF, deviceId +0x1D8,
     * title ID +0x1DC, version +0x1E6 (Cemu ncrypto.h). */
    if (!data || len < 0x1E8) return false;
    out = WiiuTicket{};
    std::memcpy(out.encryptedTitleKey, data + 0x1BF, 16);
    uint32_t deviceId = be32(data + 0x1D8);
    out.personalized = deviceId != 0;
    out.titleId = be64(data + 0x1DC);
    out.version = be16(data + 0x1E6);
    return true;
}

bool wiiuParseTmd(const uint8_t *data, size_t len, WiiuTmd &out) {
    /* Title ID +0x18C, version +0x1DC, content count +0x1DE; content
     * entries (0x30 each) start at 0xB04. Only the header fields are
     * used for display, but a TMD too short for its own content list
     * is not a TMD. */
    if (!data || len < 0x204 + 64 * 36) return false;
    out = WiiuTmd{};
    out.titleId = be64(data + 0x18C);
    out.version = be16(data + 0x1DC);
    out.contentCount = be16(data + 0x1DE);
    uint64_t need = 0xB04ull + (uint64_t)out.contentCount * 0x30;
    if (need > len) return false;
    out.contents.clear();
    out.contents.reserve(out.contentCount);
    for (uint32_t i = 0; i < out.contentCount; i++) {
        const uint8_t *e = data + 0xB04 + (size_t)i * 0x30;
        WiiuTmdContent c;
        c.contentId = be32(e);
        c.index = be16(e + 0x04);
        c.type = be16(e + 0x06);
        c.size = be64(e + 0x08);
        std::memcpy(c.hash, e + 0x10, sizeof(c.hash));
        out.contents.push_back(c);
    }
    return true;
}

void wiiuUnwrapTitleKey(const WiiuTicket &ticket, const WiiuKey &commonKey,
                        WiiuKey &titleKeyOut) {
    uint8_t iv[16] = {};
    for (int i = 0; i < 8; i++) {
        iv[i] = (uint8_t)(ticket.titleId >> (56 - 8 * i));
    }
    aesCbcDecrypt(ticket.encryptedTitleKey, titleKeyOut.data(), 16, commonKey, iv);
}

WiiuClusterSource wiiuDiscClusterSource(WudImage &image,
                                        const WiiuFst &fst) {
    auto offsets = std::make_shared<std::vector<uint32_t>>();
    offsets->reserve(fst.clusters.size());
    for (const auto &cl : fst.clusters) offsets->push_back(cl.offsetSectors);
    const uint64_t base = fst.partitionByteOffset;
    WiiuClusterSource source;
    source.readCluster = [&image, base, offsets](
                             uint32_t clusterIndex, uint64_t offsetInCluster,
                             uint8_t *buf, size_t len) -> WiiuReadStatus {
        if (clusterIndex >= offsets->size()) return WiiuReadStatus::Corrupt;
        uint64_t at = base + (uint64_t)(*offsets)[clusterIndex] *
                                 kDiscSectorSize +
                      offsetInCluster;
        return image.readAt(at, buf, len);
    };
    return source;
}

int wiiuClusterFirstBlock(const WiiuClusterSource &source,
                          uint32_t clusterIndex, uint8_t hashMode,
                          const WiiuKey &key, uint8_t plain[16]) {
    if (hashMode == 2) {
        /* First hashed block: decrypt the 0x400 hash area (IV 0)
         * and the first data block under H0[0] as IV. No H0
         * verification: a wrong key must read as "no magic", not
         * as corrupt data. */
        std::vector<uint8_t> block(kHashedBlockHash + 16);
        int rc = mapRead(source.readCluster(clusterIndex, 0, block.data(),
                                            block.size()));
        if (rc != 0) return rc;
        uint8_t zeroIv[16] = {};
        if (!aesCbcDecryptInPlace(block.data(), kHashedBlockHash, key,
                                  zeroIv)) {
            return 33;
        }
        if (!aesCbcDecrypt(block.data() + kHashedBlockHash, plain, 16, key,
                           block.data())) {
            return 33;
        }
        return 0;
    }
    uint8_t cipher[16];
    int rc = mapRead(source.readCluster(clusterIndex, 0, cipher, 16));
    if (rc != 0) return rc;
    uint8_t iv[16];
    rc = rawSectorIv(source, clusterIndex, 0, iv);
    if (rc != 0) return rc;
    if (!aesCbcDecrypt(cipher, plain, 16, key, iv)) return 33;
    return 0;
}

bool wiiuFstPlainIsMagic(const uint8_t plain[16]) {
    return be32(plain) == kFstMagic;
}

/* The one cluster walker behind both file readers below: walk
 * [rangeStart, rangeStart+len) of one file disc-block by
 * disc-block in order. Each hashed or raw block is read, decrypted
 * (and H0-verified) exactly once into a reused buffer and sliced
 * to the sink; the raw CBC IV is carried across sectors
 * in-stream instead of re-reading the previous sector's tail per
 * block. (This used to exist twice -- once per reader -- and the
 * copies drifted: chunking one by 64 KiB against the 0xFC00
 * hashed-block size re-decrypted most blocks twice.) When `env`
 * is non-null the cancel flag is polled between blocks; the sink
 * returns false to abort on a write failure (reported as 33). */
static int streamFileRange(const WiiuClusterSource &source, const WiiuFst &fst,
                    const WiiuFileEntry &entry, uint64_t rangeStart,
                    uint64_t len, const WiiuEnv *env,
                    const std::function<bool(const uint8_t *, size_t)> &sink) {
    if (len == 0) return 0;
    const WiiuCluster *clusterPtr;
    uint64_t absStart;
    int rc = fileRange(fst, entry, absStart, clusterPtr);
    if (rc != 0) return rc;
    const WiiuCluster &cluster = *clusterPtr;
    uint64_t capacity = clusterCapacity(cluster);
    uint64_t pos = absStart + rangeStart;
    if (pos > capacity || len > capacity - pos) return 34;
    uint64_t left = len;

    if (cluster.hashMode == 2) {
        std::vector<uint8_t> block(kHashedBlockOnDisc);
        while (left > 0) {
            if (env && env->isCancelled()) return 13;
            uint64_t blockIndex = pos / kHashedBlockData;
            uint32_t within = (uint32_t)(pos % kHashedBlockData);
            rc = decryptHashedBlock(source, fst, entry.clusterIndex,
                                    blockIndex, block.data());
            if (rc != 0) return rc;
            size_t chunk = (size_t)std::min<uint64_t>(left,
                                                      kHashedBlockData - within);
            if (sink && !sink(block.data() + kHashedBlockHash + within, chunk)) {
                return 33;
            }
            pos += chunk;
            left -= chunk;
        }
        return 0;
    }

    std::vector<uint8_t> scratch(kDiscSectorSize);
    uint8_t iv[16];
    rc = rawSectorIv(source, entry.clusterIndex,
                     (uint32_t)(pos / kDiscSectorSize), iv);
    if (rc != 0) return rc;
    while (left > 0) {
        if (env && env->isCancelled()) return 13;
        uint64_t blockIndex = pos / kDiscSectorSize;
        uint32_t within = (uint32_t)(pos % kDiscSectorSize);
        uint8_t nextIv[16];
        rc = decryptRawSector(source, fst, entry.clusterIndex,
                              (uint32_t)blockIndex, iv, scratch.data(), nextIv);
        if (rc != 0) return rc;
        std::memcpy(iv, nextIv, 16);
        size_t chunk = (size_t)std::min<uint64_t>(left,
                                                  kDiscSectorSize - within);
        if (sink && !sink(scratch.data() + within, chunk)) return 33;
        pos += chunk;
        left -= chunk;
    }
    return 0;
}

int wiiuReadFileAt(const WiiuClusterSource &source, const WiiuFst &fst,
                   const WiiuFileEntry &entry, uint64_t offset,
                   uint8_t *buf, size_t len) {
    size_t done = 0;
    return streamFileRange(source, fst, entry, offset, len, nullptr,
                           [&](const uint8_t *data, size_t n) {
                               std::memcpy(buf + done, data, n);
                               done += n;
                               return true;
                           });
}

int wiiuStreamFile(const WiiuClusterSource &source, const WiiuFst &fst,
                   const WiiuFileEntry &entry, const WiiuEnv &env,
                   const std::function<bool(const uint8_t *, size_t)> &sink) {
    if (entry.size == 0) return 0;
    return streamFileRange(source, fst, entry, 0, entry.size, &env, sink);
}

int wiiuExtractFile(const WiiuClusterSource &source, const WiiuFst &fst,
                    const std::string &path, size_t maxBytes,
                    const WiiuEnv &env, std::vector<uint8_t> &out,
                    bool &found) {
    found = false;
    out.clear();
    const WiiuFileEntry *entry = fst.find(path);
    if (!entry) return 0;
    found = true;
    if (entry->size > maxBytes) return 34;
    out.resize(entry->size);
    if (entry->size == 0) return 0;
    if (env.isCancelled()) return 13;
    return wiiuReadFileAt(source, fst, *entry, 0, out.data(), out.size());
}

bool wiiuXmlTag(const std::string &xml, const char *tag, std::string &out) {
    /* Real meta.xml/app.xml tags carry attributes
     * (<product_code type="string" length="32">..</product_code> on
     * a real disc), so the open tag is "<tag" followed by '>' or
     * whitespace, up to the closing '>'. */
    std::string open = std::string("<") + tag;
    size_t a = 0;
    while (true) {
        a = xml.find(open, a);
        if (a == std::string::npos) return false;
        size_t after = a + open.size();
        if (after < xml.size() &&
            (xml[after] == '>' || xml[after] == ' ' || xml[after] == '\t' ||
             xml[after] == '\r' || xml[after] == '\n')) {
            a = xml.find('>', after);
            if (a == std::string::npos) return false;
            a++;
            break;
        }
        a = after;
    }
    std::string close = std::string("</") + tag + ">";
    size_t b = xml.find(close, a);
    if (b == std::string::npos) return false;
    out = xmlUnescape(xml.substr(a, b - a));
    return true;
}

bool wiiuParseHexU64(const std::string &text, uint64_t &out) {
    size_t begin = 0;
    size_t end = text.size();
    while (begin < end && (text[begin] == ' ' || text[begin] == '\t' ||
                           text[begin] == '\n' || text[begin] == '\r')) {
        begin++;
    }
    while (end > begin && (text[end - 1] == ' ' || text[end - 1] == '\t' ||
                           text[end - 1] == '\n' || text[end - 1] == '\r')) {
        end--;
    }
    if (begin == end || end - begin > 16) return false;
    uint64_t v = 0;
    for (size_t i = begin; i < end; i++) {
        char c = text[i];
        v <<= 4;
        if (c >= '0' && c <= '9') v |= (uint64_t)(c - '0');
        else if (c >= 'a' && c <= 'f') v |= (uint64_t)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') v |= (uint64_t)(c - 'A' + 10);
        else return false;
    }
    out = v;
    return true;
}

uint64_t wiiuFstDataBytes(const WiiuFst &fst, uint32_t *fileCountOut) {
    uint64_t total = 0;
    uint32_t count = 0;
    for (const auto &e : fst.entries) {
        if (!e.isDir && !e.isLink) {
            total += e.size;
            count++;
        }
    }
    if (fileCountOut) *fileCountOut = count;
    return total;
}

std::vector<const WiiuFileEntry *> wiiuSortedFiles(const WiiuFst &fst) {
    std::vector<const WiiuFileEntry *> files;
    for (const auto &e : fst.entries) {
        if (!e.isDir && !e.isLink) files.push_back(&e);
    }
    /* Disc order: reads stay sequential down the clusters. */
    std::sort(files.begin(), files.end(),
              [](const WiiuFileEntry *a, const WiiuFileEntry *b) {
                  if (a->clusterIndex != b->clusterIndex) {
                      return a->clusterIndex < b->clusterIndex;
                  }
                  if (a->offset != b->offset) return a->offset < b->offset;
                  return a->index < b->index;
              });
    return files;
}

std::string wiiuMetaField(const std::vector<uint8_t> &xmlData,
                          const char *tag) {
    if (xmlData.empty()) return "";
    std::string xml((const char *)xmlData.data(), xmlData.size());
    std::string value;
    if (!wiiuXmlTag(xml, tag, value)) return "";
    for (char &c : value) {
        if (c == '\r' || c == '\n' || c == '\t') c = ' ';
    }
    return value;
}

WiiuAppXmlIdentity wiiuParseAppXml(const std::vector<uint8_t> &appXml) {
    WiiuAppXmlIdentity out;
    if (appXml.empty()) return out;
    std::string xml((const char *)appXml.data(), appXml.size());
    std::string text;
    uint64_t parsed = 0;
    if (wiiuXmlTag(xml, "title_id", text) &&
        wiiuParseHexU64(text, parsed) && parsed != 0) {
        out.hasTitleId = true;
        out.titleId = parsed;
    }
    if (wiiuXmlTag(xml, "title_version", text) &&
        wiiuParseHexU64(text, parsed)) {
        out.hasVersion = true;
        out.version = (uint32_t)(parsed & 0xFFFF);
    }
    return out;
}

int wiiuResolveAppXmlIdentity(const WiiuClusterSource &source,
                              const WiiuFst &fst, const WiiuEnv &env,
                              uint64_t &folderId, uint32_t &folderVersion) {
    std::vector<uint8_t> appData;
    bool found = false;
    int rc = wiiuExtractFile(source, fst, "code/app.xml", kWiiuMetaMaxBytes,
                             env, appData, found);
    if (rc != 0) return rc;
    if (found) {
        WiiuAppXmlIdentity appIds = wiiuParseAppXml(appData);
        /* Cemu mounts by app.xml identity, so a title whose
         * app.xml names a different title than its TMD/ticket
         * would pack under the wrong slot's identity: refuse
         * instead of overriding the caller's (TMD/ticket)
         * folderId with it. One check for the disc and NUS
         * prepare paths, which both resolve identity here. */
        if (appIds.hasTitleId && folderId != 0 &&
            appIds.titleId != folderId) {
            if (env.log) {
                env.log->emitf("wiiu: code/app.xml title_id %016llx differs "
                               "from TMD/ticket title ID %016llx",
                               (unsigned long long)appIds.titleId,
                               (unsigned long long)folderId);
            }
            return kWiiuAppXmlMismatch;
        }
        if (appIds.hasTitleId) folderId = appIds.titleId;
        if (appIds.hasVersion) folderVersion = appIds.version;
    }
    return 0;
}
