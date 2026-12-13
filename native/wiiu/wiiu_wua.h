/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "wiiu_ops.h"

struct WiiuWuaTitleInfo {
    std::string root;
    uint64_t titleId = 0;
    uint32_t version = 0;
    bool hasAppTitleId = false;
    uint64_t appTitleId = 0;
    bool hasAppVersion = false;
    uint32_t appVersion = 0;
    std::string name;
    std::string shortName;
    uint64_t dataBytes = 0;
    uint32_t fileCount = 0;
};

int wiiuListWua(int fd, std::vector<WiiuWuaTitleInfo> &out,
                const WiiuEnv &env);

int wiiuPrepareWuaTitle(int fd, const std::string &root,
                        const WiiuEnv &env, WiiuPreparedBundle &out);

int wiiuUnpackWuaTitle(int inFd, int outFd, const std::string &root,
                       const WiiuEnv &env);
