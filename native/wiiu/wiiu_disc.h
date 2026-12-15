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

using WiiuKey = std::array<uint8_t, 16>;

inline void wiiuZeroize(void *p, size_t n) {
    volatile uint8_t *v = static_cast<volatile uint8_t *>(p);
    for (size_t i = 0; i < n; i++) v[i] = 0;
}
inline void wiiuZeroize(WiiuKey &k) { wiiuZeroize(k.data(), k.size()); }

constexpr size_t kWiiuMetaMaxBytes = 256 * 1024;
constexpr size_t kWiiuIconMaxBytes = 4 * 1024 * 1024;
constexpr uint64_t kWiiuFstMaxBytes = 64ull * 1024 * 1024;

struct WiiuWipedBuffer {
    WiiuWipedBuffer() = default;
    std::vector<uint8_t> bytes;
    ~WiiuWipedBuffer() {
        if (!bytes.empty()) wiiuZeroize(bytes.data(), bytes.size());
    }
    WiiuWipedBuffer(const WiiuWipedBuffer &) = delete;
    WiiuWipedBuffer &operator=(const WiiuWipedBuffer &) = delete;
};

constexpr int kWiiuBadFstMagic = 36;

struct WiiuJobLog;

struct WiiuEnv {
    const Log *log = nullptr;
    WiiuJobLog *jobLog = nullptr;
    std::function<bool()> cancelled;
    std::function<void(uint64_t done, uint64_t total, const std::string &msg)> progress;

    bool isCancelled() const { return cancelled && cancelled(); }
    void post(uint64_t done, uint64_t total, const std::string &msg) const {
        if (progress) progress(done, total, msg);
    }
};

inline CopyOptions wiiuEnvCopyOptions(const WiiuEnv &env) {
    CopyOptions opts;
    if (env.cancelled) {
        opts.cancelled = [&env]() { return env.isCancelled(); };
    }
    return opts;
}

struct WiiuPartition {
    std::string name;
    uint32_t sector = 0;
    uint64_t byteOffset = 0;
};

struct WiiuPartitionHeader {
    uint32_t fstSize = 0;
    uint32_t fstSector = 0;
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
    uint16_t type = 0;
    uint64_t size = 0;
    uint8_t hash[32] = {};
};

struct WiiuTmd {
    uint64_t titleId = 0;
    uint16_t version = 0;
    uint16_t contentCount = 0;
    std::vector<WiiuTmdContent> contents;
};

struct WiiuCluster {
    uint32_t offsetSectors = 0;
    uint32_t sizeSectors = 0;
    uint8_t hashMode = 0;
};

struct WiiuFileEntry {
    uint32_t index = 0;
    bool isDir = false;
    bool isLink = false;
    std::string path;
    uint32_t offset = 0;
    uint32_t size = 0;
    uint16_t clusterIndex = 0;
};

struct WiiuFst {
    uint32_t offsetFactor = 0;
    uint64_t partitionByteOffset = 0;
    std::vector<WiiuCluster> clusters;
    std::vector<WiiuFileEntry> entries;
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
    IoError,
};

WiiuDetect wiiuDetect(WudImage &image, std::string &productCode,
                      std::string &regionHint);

int wiiuTryDiscKey(WudImage &image, const WiiuKey &candidate,
                   std::vector<WiiuPartition> *partitionsOut);

bool wiiuDiscKeyMatches(const uint8_t cipherBlock[16],
                        const WiiuKey &candidate);
bool wiiuFstMagicMatches(const uint8_t cipherBlock[16], const WiiuKey &key);

int wiiuReadPartitionHeader(WudImage &image, const WiiuPartition &part,
                            WiiuPartitionHeader &out);

int wiiuLoadFst(WudImage &image, const WiiuPartitionHeader &header,
                const WiiuKey &key, WiiuFst &out);

int wiiuParseFstBytes(const uint8_t *data, size_t fstSize,
                      const WiiuKey &key,
                      const std::function<bool(uint32_t clusterIndex,
                                               const WiiuCluster &cluster)> &clusterOk,
                      uint64_t partitionByteOffset, WiiuFst &out);

bool wiiuParseTicket(const uint8_t *data, size_t len, WiiuTicket &out);
bool wiiuParseTmd(const uint8_t *data, size_t len, WiiuTmd &out);

void wiiuUnwrapTitleKey(const WiiuTicket &ticket, const WiiuKey &commonKey,
                        WiiuKey &titleKeyOut);
void wiiuUnwrapTitleKeyBytes(uint64_t titleId, const uint8_t encrypted[16],
                             const WiiuKey &commonKey,
                             WiiuKey &titleKeyOut);

struct WiiuClusterSource {
    std::function<WiiuReadStatus(uint32_t clusterIndex,
                                 uint64_t offsetInCluster, uint8_t *buf,
                                 size_t len)> readCluster;
};

WiiuClusterSource wiiuDiscClusterSource(WudImage &image,
                                        const WiiuFst &fst);

int wiiuClusterFirstBlock(const WiiuClusterSource &source,
                          uint32_t clusterIndex, uint8_t hashMode,
                          const WiiuKey &key, uint8_t plain[16]);
bool wiiuFstPlainIsMagic(const uint8_t plain[16]);

bool wiiuAesCbcDecryptInPlace(uint8_t *data, size_t len, const WiiuKey &key,
                              const uint8_t iv[16]);

int wiiuReadFileAt(const WiiuClusterSource &source, const WiiuFst &fst,
                   const WiiuFileEntry &entry, uint64_t offset,
                   uint8_t *buf, size_t len);

int wiiuStreamFile(const WiiuClusterSource &source, const WiiuFst &fst,
                   const WiiuFileEntry &entry, const WiiuEnv &env,
                   const std::function<bool(const uint8_t *, size_t)> &sink);

int wiiuExtractFile(const WiiuClusterSource &source, const WiiuFst &fst,
                    const std::string &path, size_t maxBytes,
                    const WiiuEnv &env, std::vector<uint8_t> &out,
                    bool &found);

bool wiiuXmlTag(const std::string &xml, const char *tag, std::string &out);

bool wiiuParseHexU64(const std::string &text, uint64_t &out);
bool wiiuParseHexExact(const char *data, size_t len, uint64_t &out);

uint64_t wiiuFstDataBytes(const WiiuFst &fst, uint32_t *fileCountOut);

std::vector<const WiiuFileEntry *> wiiuSortedFiles(const WiiuFst &fst);

std::string wiiuMetaField(const std::vector<uint8_t> &xmlData,
                          const char *tag);

struct WiiuAppXmlIdentity {
    bool hasTitleId = false;
    bool hasVersion = false;
    uint64_t titleId = 0;
    uint32_t version = 0;
};
WiiuAppXmlIdentity wiiuParseAppXml(const std::vector<uint8_t> &appXml);

int wiiuResolveAppXmlIdentity(const WiiuClusterSource &source,
                              const WiiuFst &fst, const WiiuEnv &env,
                              uint64_t &folderId, uint32_t &folderVersion);
