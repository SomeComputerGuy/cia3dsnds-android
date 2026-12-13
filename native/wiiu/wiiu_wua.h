/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "wiiu_ops.h"

/* Reading .wua archives (ZArchive) back: listing their titles,
 * preparing one title as a WUA source, and unpacking one title
 * into its own single-title .wua. The fd is borrowed (the engine
 * dups it for the reader and never closes the caller's). */

struct WiiuWuaTitleInfo {
    /* The archive root folder, `<tid:016x>_v<version>`. */
    std::string root;
    uint64_t titleId = 0;
    uint32_t version = 0;
    /* code/app.xml identity when the file carries it (the ID the
     * engine packs this title under, which may disagree with the
     * root folder's -- the caller refuses that mismatch). */
    bool hasAppTitleId = false;
    uint64_t appTitleId = 0;
    bool hasAppVersion = false;
    uint32_t appVersion = 0;
    /* meta/meta.xml long/short names (empty when absent). */
    std::string name;
    std::string shortName;
    uint64_t dataBytes = 0;
    uint32_t fileCount = 0;
};

/* List the title roots one Cemu-parseable folder at a time (the
 * `<16 hex>_v<decimal>` rule of Cemu's ParseWuaTitleFolderName).
 * Returns 0 with `out` filled (possibly empty), 30 when the file
 * is no ZArchive, 13/33/34 on cancel/IO/corrupt. */
int wiiuListWua(int fd, std::vector<WiiuWuaTitleInfo> &out,
                const WiiuEnv &env);

/* Prepare the one title under `root` for the WUA writer. An empty
 * root means the archive must hold exactly one title (the Bundle
 * slot rule); more than one is 30. The reader rides in
 * out.keepAlive. Returns 0, or 13/30/33/34. */
int wiiuPrepareWuaTitle(int fd, const std::string &root,
                        const WiiuEnv &env, WiiuPreparedBundle &out);

/* Write the title under `root` as its own single-title .wua (the
 * unpack shape): prepare, then the one WUA writer. */
int wiiuUnpackWuaTitle(int inFd, int outFd, const std::string &root,
                       const WiiuEnv &env);
