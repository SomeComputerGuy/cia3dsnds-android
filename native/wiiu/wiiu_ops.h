/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "wiiu_disc.h"

/* Process return codes (RESEARCH.md 6.1): 0 ok, 13 cancelled,
 * 30 not a Wii U image / wrong container for the op, 31 disc key
 * missing or wrong, 32 no title key for a GM title (neither a
 * TID-matched title key nor the bundled common key unwrapping its
 * ticket), 33 read/write failure, 34 corrupt data, 35 output not
 * seekable (WUX writing), 37 code/app.xml title_id differs from
 * the TMD/ticket title ID (mislabelled title). */
constexpr int kWiiuOk = 0;
constexpr int kWiiuCancelled = 13;
constexpr int kWiiuNotWiiu = 30;
constexpr int kWiiuDiscKey = 31;
constexpr int kWiiuNoTitleKey = 32;
constexpr int kWiiuIo = 33;
constexpr int kWiiuCorrupt = 34;
constexpr int kWiiuNotSeekable = 35;
constexpr int kWiiuAppXmlMismatch = 37;

/* One key-database row as the trial sees it: the key bytes plus the
 * title ID the row is labelled with (0 when the row carries none).
 * Stored keys are tried as disc keys, and a row whose titleId
 * equals a GM title's ID is additionally tried directly as that
 * title's already-decrypted title key before the bundled common
 * key unwraps its ticket (RESEARCH.md section 9). */
struct WiiuCandidate {
    WiiuKey key{};
    uint64_t titleId = 0;
};

struct WiiuTitleProbe {
    uint64_t titleId = 0;
    uint32_t version = 0;
    /* How this title's key was found: "titlekey" (a TID-matched
     * candidate used directly), "common" (the bundled common key
     * unwrapping the ticket), or "none". keyIndex is the candidate
     * index for "titlekey", -1 otherwise. */
    std::string keySource;
    int keyIndex = -1;
    std::string name;
    std::string shortName;
    std::string publisher;
    uint64_t dataBytes = 0;
    uint32_t fileCount = 0;
};

struct WiiuProbeInfo {
    bool probeFailed = false; /* the sniff itself failed (I/O) */
    bool isWiiu = false;
    bool isWux = false;
    /* Explicit container for folder probes ("nus" / "folder");
     * empty on the disc path, where wiiuProbeText derives
     * "wud"/"wux" from isWux/isWiiu as before. */
    std::string container;
    uint64_t fileSize = 0;
    uint64_t imageSize = 0;
    uint32_t sectorSize = 0x8000;
    std::string productCode;
    std::string regionHint;
    /* notwiiu | nodisckey | notitlekey | ready | corrupt */
    std::string state;
    int discKeyIndex = -1;
    std::vector<std::string> partitions;
    std::vector<WiiuTitleProbe> titles;
    uint64_t dataBytes = 0; /* total over all GM titles, tier 2 only */
    std::vector<uint8_t> icon; /* first GM title's meta/iconTex.tga */
};

/* The Wii U common key bundled with the app, the one public
 * console-wide key: Cemu src/Cemu/ncrypto/ncrypto.cpp (MPL-2.0),
 * wiiubrew eFuse "Wii U common key". Like the inherited 3DS key
 * data it ships in the binary so users need only supply disc keys.
 * The engine takes the common key as a parameter so the host
 * tests can pass their own random fixture key instead; the JNI
 * layer passes this bundled one. */
const WiiuKey &wiiuBundledCommonKey();

/* Probe tiers 0/1/2 (RESEARCH.md 5): tier 0 needs no keys, tier 1 a
 * disc key proven against the partition table, tier 2 additionally
 * a title key for every GM title -- a TID-matched candidate used
 * directly, or `commonKey` unwrapping the ticket, each proven by
 * the GM FST magic. The matching below is shared with the WUA
 * process path, so probe and process cannot disagree about which
 * key a title uses. Returns 0 with `out` filled (state says how
 * far it got), or a process-style code (13/33) when the sniff
 * could not settle. */
int wiiuProbe(int fd, const std::vector<WiiuCandidate> &candidates,
              const WiiuKey &commonKey, const WiiuEnv &env,
              WiiuProbeInfo &out);

/* The stable key=value probe text (RESEARCH.md 6.1 + section 9). */
std::string wiiuProbeText(const WiiuProbeInfo &info);

/* Process ops: 1 = WUA export (needs the disc key and a title key
 * for every GM title, matched from `candidates` exactly as the
 * probe matches them, with `commonKey` in the same role), 2 = WUD
 * -> WUX, 3 = WUX -> WUD. Candidate key copies are wiped before
 * the call returns; log lines never contain key bytes. */
int wiiuProcess(int inFd, int outFd, int op,
                const std::vector<WiiuCandidate> &candidates,
                const WiiuKey &commonKey, const WiiuEnv &env);

/* One title fully prepared for WUA writing (RESEARCH.md 10.4): the
 * `<titleId>_v<version>` root folder, the extra relative
 * directories to create under it (installed folders may hold empty
 * ones; disc/NUS volumes leave this empty and the writer derives
 * parents from the file paths), and the files in write order, each
 * with its stream bound at prepare time (the FST entry pointer for
 * disc/NUS volumes, the enumerated index for installed folders) --
 * the writer never re-derives an entry by path lookup. The stream
 * callback keeps its own volume alive for the duration of the
 * wiiuWriteWua call. */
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
    std::vector<std::string> dirs;
    std::vector<WiiuPreparedFile> files;
};

/* Write one WUA holding every prepared title, each under its own
 * root folder. This is the one WUA writer: the disc export and the
 * folder export (including a multi-title archive) both end here.
 * Returns 0, 13/33/34 as the streams and the writer fail. */
int wiiuWriteWua(int outFd, std::vector<WiiuPreparedTitle> &titles,
                 const WiiuEnv &env);

/* Prepared titles plus the owners their stream callbacks borrow
 * (an opened disc, NUS volumes, a WUA reader): destroying the
 * bundle destroys the owners, so a bundle is written before it
 * goes out of scope. wiiuWriteWua itself owns nothing. */
struct WiiuPreparedBundle {
    std::vector<std::function<void()>> keepAlive;
    std::vector<WiiuPreparedTitle> titles;
};

/* Open the disc on `inFd` (detected, disc key proven, every GM
 * title's key matched and loaded, exactly as the disc WUA export
 * matched them) and prepare its GM titles into `out`. The fd stays
 * the caller's; the opened disc rides in out.keepAlive. Returns 0,
 * or 13/30/31/32/33/34 as the disc and key matching fail. */
int wiiuPrepareDisc(int inFd, const std::vector<WiiuCandidate> &candidates,
                    const WiiuKey &commonKey, const WiiuEnv &env,
                    WiiuPreparedBundle &out);
