#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "wiiu_disc.h"

/* Process return codes (RESEARCH.md 6.1): 0 ok, 13 cancelled,
 * 30 not a Wii U image / wrong container for the op, 31 disc key
 * missing or wrong, 32 no title key for a GM title (neither a
 * TID-matched title key nor a common key unwrapping its ticket),
 * 33 read/write failure, 34 corrupt data, 35 output not seekable
 * (WUX writing). */
constexpr int kWiiuOk = 0;
constexpr int kWiiuCancelled = 13;
constexpr int kWiiuNotWiiu = 30;
constexpr int kWiiuDiscKey = 31;
constexpr int kWiiuNoTitleKey = 32;
constexpr int kWiiuIo = 33;
constexpr int kWiiuCorrupt = 34;
constexpr int kWiiuNotSeekable = 35;

/* One key-database row as the trial sees it: the key bytes plus the
 * title ID the row is labelled with (0 when the row carries none --
 * disc-key lines and the otp.bin common key). A row whose titleId
 * equals a GM title's ID is tried directly as that title's already-
 * decrypted title key before any common-key unwrapping (RESEARCH.md
 * section 9). */
struct WiiuCandidate {
    WiiuKey key{};
    uint64_t titleId = 0;
};

struct WiiuTitleProbe {
    uint64_t titleId = 0;
    uint32_t version = 0;
    /* How this title's key was found: "titlekey" (a TID-matched
     * candidate used directly), "common" (a candidate unwrapping
     * the ticket), or "none". keyIndex is the candidate index, -1
     * when keySource is "none". */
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

/* Probe tiers 0/1/2 (RESEARCH.md 5): tier 0 needs no keys, tier 1 a
 * disc key proven against the partition table, tier 2 additionally
 * a title key for every GM title -- a TID-matched candidate used
 * directly, or any candidate as the common key unwrapping the
 * ticket, each proven by the GM FST magic. The matching below is
 * shared with the WUA process path, so probe and process cannot
 * disagree about which key a title uses. Returns 0 with `out`
 * filled (state says how far it got), or a process-style code
 * (13/33) when the sniff could not settle. */
int wiiuProbe(int fd, const std::vector<WiiuCandidate> &candidates,
              const WiiuEnv &env, WiiuProbeInfo &out);

/* The stable key=value probe text (RESEARCH.md 6.1 + section 9). */
std::string wiiuProbeText(const WiiuProbeInfo &info);

/* Process ops: 1 = WUA export (needs the disc key and a title key
 * for every GM title, matched from `candidates` exactly as the
 * probe matches them), 2 = WUD -> WUX, 3 = WUX -> WUD. Candidate
 * key copies are wiped before the call returns; log lines never
 * contain key bytes. */
int wiiuProcess(int inFd, int outFd, int op,
                const std::vector<WiiuCandidate> &candidates,
                const WiiuEnv &env);
