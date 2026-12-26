/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <chrono>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "wiiu_disc.h"

constexpr int kWiiuOpCiso = 4;

constexpr int kWiiuOk = 0;
constexpr int kWiiuCancelled = 13;
constexpr int kWiiuNotWiiu = 30;
constexpr int kWiiuDiscKey = 31;
constexpr int kWiiuNoTitleKey = 32;
constexpr int kWiiuIo = 33;
constexpr int kWiiuCorrupt = 34;
constexpr int kWiiuNotSeekable = 35;
constexpr int kWiiuAppXmlMismatch = 37;

struct WiiuCandidate {
    WiiuKey key{};
    uint64_t titleId = 0;
};

struct WiiuTitleProbe {
    uint64_t titleId = 0;
    uint32_t version = 0;
    std::string keySource;
    int keyIndex = -1;
    std::string name;
    std::string shortName;
    std::string publisher;
    uint64_t dataBytes = 0;
    uint32_t fileCount = 0;
    bool lockedTicket = false;
    bool wiiDisc = false;
};

struct WiiuProbeInfo {
    bool probeFailed = false;
    bool isWiiu = false;
    bool isWux = false;
    std::string container;
    uint64_t fileSize = 0;
    uint64_t imageSize = 0;
    uint32_t sectorSize = 0x8000;
    std::string productCode;
    std::string regionHint;
    std::string state;
    int discKeyIndex = -1;
    std::vector<std::string> partitions;
    std::vector<WiiuTitleProbe> titles;
    uint64_t dataBytes = 0;
    std::vector<uint8_t> icon;
};

inline bool wiiuProbeFatal(WiiuProbeInfo &out, int rc) {
    if (rc == kWiiuCancelled || rc == kWiiuIo) {
        out.probeFailed = true;
        return true;
    }
    return false;
}

inline std::optional<int> wiiuProbeBail(WiiuProbeInfo &out, int rc) {
    if (wiiuProbeFatal(out, rc)) return rc;
    if (rc != 0) {
        out.state = "corrupt";
        return 0;
    }
    return std::nullopt;
}

const WiiuKey &wiiuBundledCommonKey();

int wiiuProbe(int fd, const std::vector<WiiuCandidate> &candidates,
              const WiiuKey &commonKey, const WiiuEnv &env,
              WiiuProbeInfo &out);

std::string wiiuProbeText(const WiiuProbeInfo &info);

int wiiuFillProbeMeta(const WiiuClusterSource &source, const WiiuFst &fst,
                      const WiiuEnv &env, WiiuTitleProbe &title);
int wiiuFillProbeIcon(const WiiuClusterSource &source, const WiiuFst &fst,
                      const WiiuEnv &env, WiiuProbeInfo &out);

int wiiuProcess(int inFd, int outFd, int op,
                const std::vector<WiiuCandidate> &candidates,
                const WiiuKey &commonKey, const WiiuEnv &env);

struct WiiuPreparedFile {
    std::string path;
    std::function<int(const WiiuEnv &env,
                      const std::function<bool(const uint8_t *, size_t)> &sink)>
        stream;
};

struct WiiuPreparedTitle {
    uint64_t folderId = 0;
    uint32_t folderVersion = 0;
    uint64_t dataBytes = 0;
    std::string keySource;
    bool fromDisc = false;
    uint32_t checkedContents = 0;
    std::vector<std::string> dirs;
    std::vector<WiiuPreparedFile> files;
};

struct WiiuJobLog {
    const Log *log = nullptr;
    std::string inputLine;
    std::string outputName;
    std::chrono::steady_clock::time_point started;
    int lastDecile = 0;
    uint64_t totalFiles = 0;
    bool begun = false;

    WiiuJobLog(const Log *logIn, std::string input, std::string output);
    void begin();
    void titles(const std::vector<WiiuPreparedTitle> &titles);
    void progress(uint64_t doneBytes, uint64_t totalBytes, uint64_t doneFiles);
    void finishing();
    void done(uint64_t sizeBytes);
};

int wiiuWriteWua(int outFd, std::vector<WiiuPreparedTitle> &titles,
                 const WiiuEnv &env);

struct WiiuPreparedBundle {
    std::vector<std::function<void()>> keepAlive;
    std::vector<WiiuPreparedTitle> titles;
};

int wiiuPrepareDisc(int inFd, const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env,
                    WiiuPreparedBundle &out);
