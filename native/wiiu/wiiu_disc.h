/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <array>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

#include "../jni/copy_file.h"
#include "../jni/log.h"
#include "wud_image.h"

/* Disc parsing for WUD/WUX images, written from the format spec
 * (RESEARCH.md section 1; verified against Cemu's FST.cpp/ncrypto.cpp
 * and JNUSLib). Cemu is MPL-2.0 and its code is reference only here.
 *
 * Return codes from this layer are the process return codes of
 * RESEARCH.md 6.1 (13 cancelled, 30 not a Wii U image, 31 disc key,
 * 32 no title key, 33 I/O, 34 corrupt), plus two internal values the
 * probe maps onto them: a disc key that decrypts the partition table
 * head correctly but whose table is malformed is 34, and an FST
 * whose magic does not decrypt is reported as its own value so the
 * title-key trial can tell "wrong key" (32) from structural damage
 * past a proven key (34). */

using WiiuKey = std::array<uint8_t, 16>;

inline void wiiuZeroize(void *p, size_t n) {
    volatile uint8_t *v = static_cast<volatile uint8_t *>(p);
    for (size_t i = 0; i < n; i++) v[i] = 0;
}
inline void wiiuZeroize(WiiuKey &k) { wiiuZeroize(k.data(), k.size()); }

/* Shared size caps for the small documents and tables every input
 * kind reads whole (disc, NUS, installed folder, .wua): one place to
 * retune, instead of a restated literal per file. */
constexpr size_t kWiiuMetaMaxBytes = 256 * 1024;
constexpr size_t kWiiuIconMaxBytes = 4 * 1024 * 1024;
constexpr uint64_t kWiiuFstMaxBytes = 64ull * 1024 * 1024;

/* A byte buffer holding key material (staged candidate keys, ticket
 * bytes) that wipes itself on destruction, so no exit path -- a
 * failure return or an escaping exception -- frees it unwiped. */
struct WiiuWipedBuffer {
    WiiuWipedBuffer() = default;
    std::vector<uint8_t> bytes;
    ~WiiuWipedBuffer() {
        if (!bytes.empty()) wiiuZeroize(bytes.data(), bytes.size());
    }
    WiiuWipedBuffer(const WiiuWipedBuffer &) = delete;
    WiiuWipedBuffer &operator=(const WiiuWipedBuffer &) = delete;
};

/* Internal-only result: the FST header magic did not decrypt to
 * "FST\0" under the key that was tried. */
constexpr int kWiiuBadFstMagic = 36;

struct WiiuEnv {
    const Log *log = nullptr;
    std::function<bool()> cancelled;
    /* done/total are byte counts of the work the caller is doing. */
    std::function<void(uint64_t done, uint64_t total, const std::string &msg)> progress;

    bool isCancelled() const { return cancelled && cancelled(); }
    void post(uint64_t done, uint64_t total, const std::string &msg) const {
        if (progress) progress(done, total, msg);
    }
};

/* CopyOptions whose cancelled hook polls the env's cancel flag, so a
 * stalled pipe-backed SAF stream cannot park a read or write past
 * Stop (copy_file.h's wait_ready). The env must outlive the options;
 * every caller keeps it in scope for the whole operation. */
inline CopyOptions wiiuEnvCopyOptions(const WiiuEnv &env) {
    CopyOptions opts;
    if (env.cancelled) {
        opts.cancelled = [&env]() { return env.isCancelled(); };
    }
    return opts;
}

struct WiiuPartition {
    std::string name; /* up to first NUL in the 31-byte field */
    uint32_t sector = 0; /* start in 0x8000 sectors from image start */
    uint64_t byteOffset = 0;
};

struct WiiuPartitionHeader {
    uint32_t fstSize = 0;
    uint32_t fstSector = 0; /* relative to partition start, 0x8000 units */
    uint64_t partitionByteOffset = 0;
};

struct WiiuTicket {
    uint64_t titleId = 0;
    uint16_t version = 0;
    bool personalized = false;
    uint8_t encryptedTitleKey[16] = {};
};

struct WiiuTmdContent {
    uint32_t contentId = 0;
    uint16_t index = 0;
    /* TMD type bits (Cemu ncrypto.h TMDContentFlags; JNUSLib
     * Content.java): 0x0002 hashed (.app uses hashed format),
     * 0x2000 the content hash is SHA-1 (otherwise SHA-256). */
    uint16_t type = 0;
    uint64_t size = 0; /* plaintext size in bytes */
    uint8_t hash[32] = {}; /* +0x10: SHA-1 (first 20) or SHA-256 */
};

struct WiiuTmd {
    uint64_t titleId = 0;
    uint16_t version = 0;
    uint16_t contentCount = 0;
    std::vector<WiiuTmdContent> contents;
};

struct WiiuCluster {
    uint32_t offsetSectors = 0; /* relative to partition start */
    uint32_t sizeSectors = 0;   /* plaintext size, in 0x8000 sectors like offsetSectors */
    uint8_t hashMode = 0; /* 0 raw, 1 raw stream, 2 hashed interleaved */
};

struct WiiuFileEntry {
    uint32_t index = 0;
    bool isDir = false;
    bool isLink = false;
    std::string path; /* full path from the root, dirs without trailing '/' */
    uint32_t offset = 0; /* files: in offsetFactor units; dirs: parent index */
    uint32_t size = 0;   /* files: bytes; dirs: end index */
    uint16_t clusterIndex = 0;
};

struct WiiuFst {
    uint32_t offsetFactor = 0;
    uint64_t partitionByteOffset = 0;
    std::vector<WiiuCluster> clusters;
    std::vector<WiiuFileEntry> entries;
    /* The partition key this volume was opened with. Wiped by the
     * destructor; moved-from volumes are wiped too (std::array move
     * copies, the source copy is then zeroed, the destination keeps
     * its own). */
    WiiuKey key{};
    bool hasKey = false;

    WiiuFst() = default;
    WiiuFst(const WiiuFst &) = delete;
    WiiuFst &operator=(const WiiuFst &) = delete;
    WiiuFst(WiiuFst &&other) noexcept { moveFrom(other); }
    WiiuFst &operator=(WiiuFst &&other) noexcept {
        if (this != &other) {
            wipe();
            moveFrom(other);
        }
        return *this;
    }
    ~WiiuFst() { wipe(); }

    void wipe() {
        if (hasKey) wiiuZeroize(key);
        hasKey = false;
    }

    const WiiuFileEntry *find(const std::string &path) const {
        for (const auto &e : entries) {
            if (!e.isDir && e.path == path) return &e;
        }
        return nullptr;
    }

private:
    void moveFrom(WiiuFst &other) {
        offsetFactor = other.offsetFactor;
        partitionByteOffset = other.partitionByteOffset;
        clusters = std::move(other.clusters);
        entries = std::move(other.entries);
        key = other.key;
        hasKey = other.hasKey;
        other.wipe();
    }
};

enum class WiiuDetect {
    NotWiiu,
    Wiiu,
    Corrupt,
};

/* Tier-0 detection: header B magic at 0x10000 through the image
 * reader (so a .wux is read via its index). Fills the plaintext
 * product code and its region hint when a Wii U image is found. */
WiiuDetect wiiuDetect(WudImage &image, std::string &productCode,
                      std::string &regionHint);

/* Try one disc-key candidate: decrypt the partition-table sector
 * (IV 0) and require the table magic + block size, then parse the
 * decrypted sector. Returns 0 when the key is proven
 * (partitions filled), 31 when it is simply wrong, 34 when the key
 * is right but the table is malformed, 33 on I/O failure. */
int wiiuTryDiscKey(WudImage &image, const WiiuKey &candidate,
                   std::vector<WiiuPartition> *partitionsOut);

/* Cheap one-block key tests for the candidate trial (RESEARCH.md
 * section 9: ~5400 candidates must stay cheap, so the caller reads
 * the encrypted block once and tests every candidate against that
 * copy). `cipherBlock` is 16 ciphertext bytes; each decrypts just
 * those bytes (IV 0) and checks the proof words. A false pass is
 * cryptographically negligible, and the winner is always re-proven
 * by the full parse (wiiuTryDiscKey / wiiuLoadFst) before use. */
bool wiiuDiscKeyMatches(const uint8_t cipherBlock[16],
                        const WiiuKey &candidate);
bool wiiuFstMagicMatches(const uint8_t cipherBlock[16], const WiiuKey &key);

int wiiuReadPartitionHeader(WudImage &image, const WiiuPartition &part,
                            WiiuPartitionHeader &out);

/* Read, decrypt (IV 0) and parse one partition's FST under `key`.
 * Returns 0, 33 (I/O), 34 (malformed past the header), or
 * kWiiuBadFstMagic when the FST magic did not decrypt. */
int wiiuLoadFst(WudImage &image, const WiiuPartitionHeader &header,
                const WiiuKey &key, WiiuFst &out);

/* Parse an already-decrypted FST plaintext of `fstSize` bytes (the
 * buffer may hold padding past it). `clusterOk` bounds-checks each
 * cluster against its backing store: disc volumes check the image,
 * NUS volumes check the per-content .app files. Returns 0,
 * kWiiuBadFstMagic, or 34. */
int wiiuParseFstBytes(const uint8_t *data, size_t fstSize,
                      const WiiuKey &key,
                      const std::function<bool(uint32_t clusterIndex,
                                               const WiiuCluster &cluster)> &clusterOk,
                      uint64_t partitionByteOffset, WiiuFst &out);

bool wiiuParseTicket(const uint8_t *data, size_t len, WiiuTicket &out);
bool wiiuParseTmd(const uint8_t *data, size_t len, WiiuTmd &out);

/* AES-128-CBC unwrap of a ticket's title key under a common-key
 * candidate (IV = title ID big-endian + 8 zero bytes). */
void wiiuUnwrapTitleKey(const WiiuTicket &ticket, const WiiuKey &commonKey,
                        WiiuKey &titleKeyOut);

/* Encrypted bytes of one FST cluster, by index: the single seam
 * between the cluster decryption below and where the bytes live.
 * A disc volume reads at partition base + the cluster's sector
 * offset inside its image; a NUS volume reads inside the .app file
 * of the content with that index. `offsetInCluster` is a disc-byte
 * offset inside the cluster's stored data (0x8000 raw sectors,
 * 0x10000 hashed blocks); the image/.app readers bound every read
 * themselves. */
struct WiiuClusterSource {
    std::function<WiiuReadStatus(uint32_t clusterIndex,
                                 uint64_t offsetInCluster, uint8_t *buf,
                                 size_t len)> readCluster;
};

/* The disc image as a cluster source for one loaded volume. The
 * cluster sector offsets are copied, so the source stays valid and
 * correct even if the volume object moves afterwards. */
WiiuClusterSource wiiuDiscClusterSource(WudImage &image,
                                        const WiiuFst &fst);

/* Decrypt (without H0 verification) the first plaintext block of a
 * cluster under `key`, for title-key trials: a raw cluster is one
 * CBC block under the cluster-index IV (zeros for cluster 0, which
 * is the NUS FST content), a hashed cluster is its first data
 * block (hash area under IV 0, data under H0[0] as IV). Returns 0,
 * 33 (I/O), or 34 (the stored bytes could not be read). */
int wiiuClusterFirstBlock(const WiiuClusterSource &source,
                          uint32_t clusterIndex, uint8_t hashMode,
                          const WiiuKey &key, uint8_t plain[16]);
bool wiiuFstPlainIsMagic(const uint8_t plain[16]);

/* AES-128-CBC decrypt in place over whole blocks (len multiple of
 * 16), exposed for the NUS .h3 check in wiiu_folders.cpp, which
 * decrypts hashed-block hash areas outside a cluster read. */
bool wiiuAesCbcDecryptInPlace(uint8_t *data, size_t len, const WiiuKey &key,
                              const uint8_t iv[16]);

/* Read [offset, offset+len) of one file (len already clamped to the
 * file size by the caller), decrypting raw or hashed clusters and
 * verifying each hashed block's H0 (SHA-1) as it is read: a mismatch
 * is corrupt data (34), never silently returned plaintext. */
int wiiuReadFileAt(const WiiuClusterSource &source, const WiiuFst &fst,
                   const WiiuFileEntry &entry, uint64_t offset,
                   uint8_t *buf, size_t len);

/* Stream one whole file cluster-block by cluster-block (each
 * hashed/raw block decrypted and verified exactly once, in cluster
 * order), polling the cancel flag between blocks. The sink receives
 * slices of the current plaintext block and must consume them before
 * returning; it returns false to abort on a write failure
 * (reported as 33). */
int wiiuStreamFile(const WiiuClusterSource &source, const WiiuFst &fst,
                   const WiiuFileEntry &entry, const WiiuEnv &env,
                   const std::function<bool(const uint8_t *, size_t)> &sink);

/* Read a whole (small) file into memory. found=false when the path
 * is absent; otherwise rc is 0/13/33/34 from the read itself. */
int wiiuExtractFile(const WiiuClusterSource &source, const WiiuFst &fst,
                    const std::string &path, size_t maxBytes,
                    const WiiuEnv &env, std::vector<uint8_t> &out,
                    bool &found);

/* "<name ...>".." </name>" content of the first occurrence, for the flat
 * meta.xml/app.xml documents Cemu parses with an XML parser (real
 * discs put attributes on the tags); values are taken verbatim (no
 * entity decoding beyond the five standard ones); false when the tag
 * is absent or unterminated. */
bool wiiuXmlTag(const std::string &xml, const char *tag, std::string &out);

/* Hex parse for app.xml title_id/title_version (both hex there). */
bool wiiuParseHexU64(const std::string &text, uint64_t &out);

/* Total plaintext bytes and count of a volume's regular files
 * (dirs and links excluded) -- the probe/space-charge sum. */
uint64_t wiiuFstDataBytes(const WiiuFst &fst, uint32_t *fileCountOut);

/* A volume's regular files in disc order (cluster, then offset,
 * then entry index), so reads stay sequential down the clusters. */
std::vector<const WiiuFileEntry *> wiiuSortedFiles(const WiiuFst &fst);

/* One meta.xml/app.xml tag value with CR/LF/TAB flattened to
 * spaces (probe display fields); "" when absent. */
std::string wiiuMetaField(const std::vector<uint8_t> &xmlData,
                          const char *tag);

/* Title identity parsed from code/app.xml (title_id and
 * title_version as hex, Cemu TitleInfo.cpp; the version is a
 * u16 on every other source, so it is masked to 16 bits). Each
 * field reports whether app.xml actually supplied it. */
struct WiiuAppXmlIdentity {
    bool hasTitleId = false;
    bool hasVersion = false;
    uint64_t titleId = 0;
    uint32_t version = 0;
};
WiiuAppXmlIdentity wiiuParseAppXml(const std::vector<uint8_t> &appXml);

/* Resolve one FST volume's WUA folder identity from its
 * code/app.xml: extract the file (bounded by kWiiuMetaMaxBytes) and,
 * when it is present and carries a field, override the caller's
 * folderId/folderVersion with it. An absent app.xml (rc 0, not
 * found) keeps the caller's identity; any other extract result --
 * cancelled, I/O, or corrupt (oversize, H0 mismatch) -- propagates
 * as-is, so a corrupt app.xml refuses at prepare, before the writer
 * streams the same block mid-export. An app.xml title_id that
 * differs from the caller's folderId (the TMD/ticket identity)
 * refuses kWiiuAppXmlMismatch instead of overriding it: the
 * title would pack under the wrong slot's identity. The one
 * resolution policy the disc and NUS prepare paths share. */
int wiiuResolveAppXmlIdentity(const WiiuClusterSource &source,
                              const WiiuFst &fst, const WiiuEnv &env,
                              uint64_t &folderId, uint32_t &folderVersion);
