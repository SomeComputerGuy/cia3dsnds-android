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
    /* Open the .app file of one content ID (fd, or -1 on failure). */
    std::function<int(uint32_t contentId)> openContent;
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
    /* Fallback identity when neither app.xml nor meta.xml carries
     * one (titleId 0 = none supplied). `version` is -1 when the
     * caller supplied none: 0 is a legitimate title version, so it
     * cannot double as the not-supplied marker (a supplied title
     * ID alone must still let meta.xml supply the version). */
    uint64_t titleId = 0;
    int32_t version = -1;
};

using WiiuFolderTitle = std::variant<WiiuNusTitle, WiiuPlainTitle>;

/* Probe one title folder with the same key=value contract (and the
 * same candidate/common-key matching) as a disc:
 * container=nus|folder, state=notwiiu|notitlekey|ready|corrupt for
 * NUS (a folder whose TMD/ticket do not parse is corrupt) and
 * notwiiu|ready|corrupt for installed folders. Returns 0 with
 * `out` filled, or 13/33 when the probe could not settle. */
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
