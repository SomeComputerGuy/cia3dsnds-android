/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <variant>
#include <vector>

#include "wiiu_ops.h"

/* Title folders as WUA inputs (RESEARCH.md section 10): an
 * encrypted NUS folder (TMD + ticket + one .app per content) or an
 * installed/decrypted folder (a code/ content/ meta/ file list).
 * Files are reached through opener callbacks that hand out one fd
 * at a time; native owns the fd from the moment the opener returns
 * it and closes it after use, so no caller file is ever held open
 * longer than one read. The JNI layer backs the openers with the
 * Kotlin WiiuFolderAccess callback; the host tests back them with
 * plain files. */

struct WiiuNusTitle {
    std::vector<uint8_t> tmd;    /* title.tmd bytes */
    std::vector<uint8_t> ticket; /* title.tik/cetk bytes; empty = none */
    /* Open the .app file of one content ID (fd, -1 when the file
     * is absent, -2 on a provider failure). */
    std::function<int(uint32_t contentId)> openContent;
    /* Open the .h3 file of one content ID the same way; empty when
     * the caller cannot supply .h3 files, which the Bundle
     * verification then refuses for hashed contents. */
    std::function<int(uint32_t contentId)> openH3;
    std::function<uint64_t(uint32_t contentId)> contentOffset;
    std::function<uint64_t(uint32_t contentId)> contentSize;
    std::function<uint64_t(uint32_t contentId)> h3Offset;
    std::function<uint64_t(uint32_t contentId)> h3Size;
};

struct WiiuPlainFile {
    std::string path; /* relative, '/'-separated, under code/ content/ meta/ */
    uint64_t size = UINT64_MAX; /* UINT64_MAX = unknown */
};

struct WiiuPlainTitle {
    std::vector<WiiuPlainFile> files;
    /* Relative directories to preserve in the WUA (empty ones have
     * no files to derive them from). */
    std::vector<std::string> dirs;
    /* Open the file at a files[] index (fd, or -1 on failure). */
    std::function<int(size_t fileIndex)> openFile;
    std::function<uint64_t(size_t fileIndex)> fileOffset;
    /* Fallback identity when neither app.xml nor meta.xml carries
     * one (titleId 0 = none supplied). `version` is -1 when the
     * caller supplied none: 0 is a legitimate title version, so it
     * cannot double as the not-supplied marker (a supplied title
     * ID alone must still let meta.xml supply the version). */
    uint64_t titleId = 0;
    int32_t version = -1;
};

using WiiuFolderTitle = std::variant<WiiuNusTitle, WiiuPlainTitle>;

/* Probe one NUS title folder with the same key=value contract (and
 * the same candidate/common-key matching) as a disc:
 * container=nus, state=notwiiu|notitlekey|ready|corrupt (a folder
 * whose TMD/ticket do not parse is corrupt). Installed (plain)
 * folders are probed in Kotlin only -- a shallow read of their
 * three identity files, no whole-tree walk (RESEARCH.md 10.4, one
 * path) -- so a plain title settles here as notwiiu and is never
 * probed natively. Returns 0 with `out` filled, or 13/33 when the
 * probe could not settle. */
int wiiuProbeFolder(const WiiuFolderTitle &title,
                    const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env,
                    WiiuProbeInfo &out);

/* Write one WUA holding every folder title (the Pack shape: a NUS
 * base, its update, an installed DLC folder, side by side).
 * Returns 0, or 13/30/32/33/34 as documented in wiiu_ops.h. */
int wiiuFoldersToWua(int outFd, const std::vector<WiiuFolderTitle> &titles,
                     const std::vector<WiiuCandidate> &candidates,
                     const WiiuKey &commonKey, const WiiuEnv &env);

/* One Bundle title source (Pack mode): a disc image (its GM
 * title), one title folder, or a .wua holding exactly one title.
 * The fd of the disc/.wua kinds is borrowed: the engine never
 * closes it. */
struct WiiuDiscTitle {
    int fd = -1;
};

struct WiiuWuaTitle {
    int fd = -1;
};

using WiiuTitleSource =
    std::variant<WiiuDiscTitle, WiiuFolderTitle, WiiuWuaTitle>;

/* Write one WUA holding every title source, in list order, each
 * under its own root folder (the Bundle shape: base, update, DLC).
 * NUS folder contents are verified against their TMD before a
 * byte is written (see wiiu_folders.cpp). Returns 0, or
 * 13/30/31/32/33/34 as documented in wiiu_ops.h. */
int wiiuBundleToWua(int outFd,
                    const std::vector<WiiuTitleSource> &sources,
                    const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env);
