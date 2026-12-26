/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <variant>
#include <vector>

#include "wiiu_ops.h"

struct WiiuNusTitle {
    std::vector<uint8_t> tmd;
    std::vector<uint8_t> ticket;
    std::function<int(uint32_t contentId)> openContent;
    std::function<int(uint32_t contentId)> openH3;
    std::function<uint64_t(uint32_t contentId)> contentOffset;
    std::function<uint64_t(uint32_t contentId)> contentSize;
    std::function<uint64_t(uint32_t contentId)> h3Offset;
    std::function<uint64_t(uint32_t contentId)> h3Size;
};

struct WiiuPlainFile {
    std::string path;
    uint64_t size = UINT64_MAX;
};

struct WiiuPlainTitle {
    std::vector<WiiuPlainFile> files;
    std::vector<std::string> dirs;
    std::function<int(size_t fileIndex)> openFile;
    std::function<uint64_t(size_t fileIndex)> fileOffset;
    uint64_t titleId = 0;
    int32_t version = -1;
};

using WiiuFolderTitle = std::variant<WiiuNusTitle, WiiuPlainTitle>;

int wiiuProbeFolder(const WiiuFolderTitle &title,
                    const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env,
                    WiiuProbeInfo &out);

int wiiuProcessFolders(int outFd, int op,
                       const std::vector<WiiuFolderTitle> &titles,
                       const std::vector<WiiuCandidate> &candidates,
                       const WiiuKey &commonKey, const WiiuEnv &env);

struct WiiuDiscTitle {
    int fd = -1;
};

struct WiiuWuaTitle {
    int fd = -1;
};

using WiiuTitleSource =
    std::variant<WiiuDiscTitle, WiiuFolderTitle, WiiuWuaTitle>;

int wiiuBundleToWua(int outFd,
                    const std::vector<WiiuTitleSource> &sources,
                    const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env);
