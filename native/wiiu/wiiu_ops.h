#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "wiiu_disc.h"

/* Process return codes (RESEARCH.md 6.1): 0 ok, 13 cancelled,
 * 30 not a Wii U image / wrong container for the op, 31 disc key
 * missing or wrong, 32 common key missing or wrong, 33 read/write
 * failure, 34 corrupt data, 35 output not seekable (WUX writing). */
constexpr int kWiiuOk = 0;
constexpr int kWiiuCancelled = 13;
constexpr int kWiiuNotWiiu = 30;
constexpr int kWiiuDiscKey = 31;
constexpr int kWiiuCommonKey = 32;
constexpr int kWiiuIo = 33;
constexpr int kWiiuCorrupt = 34;
constexpr int kWiiuNotSeekable = 35;

struct WiiuTitleProbe {
    uint64_t titleId = 0;
    uint32_t version = 0;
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
    /* notwiiu | nodisckey | nocommonkey | ready | corrupt */
    std::string state;
    int discKeyIndex = -1;
    int commonKeyIndex = -1;
    std::vector<std::string> partitions;
    std::vector<WiiuTitleProbe> titles;
    uint64_t dataBytes = 0; /* total over all GM titles, tier 2 only */
    std::vector<uint8_t> icon; /* first GM title's meta/iconTex.tga */
};

/* Probe tiers 0/1/2 (RESEARCH.md 5): tier 0 needs no keys, tier 1 a
 * disc key proven against the partition table, tier 2 additionally a
 * common key proven by a GM FST decrypting. Candidate keys are tried
 * in order as both roles; the matching indices are reported.
 * Returns 0 with `out` filled (state says how far it got), or a
 * process-style code (13/33) when the sniff could not settle. */
int wiiuProbe(int fd, const std::vector<WiiuKey> &candidates,
              const WiiuEnv &env, WiiuProbeInfo &out);

/* The stable key=value probe text (RESEARCH.md 6.1). */
std::string wiiuProbeText(const WiiuProbeInfo &info);

/* Process ops: 1 = WUA export (needs both keys), 2 = WUD -> WUX,
 * 3 = WUX -> WUD. Keys are copied into native memory for the call
 * and wiped before it returns; log lines never contain key bytes. */
int wiiuProcess(int inFd, int outFd, int op, const WiiuKey *discKey,
                const WiiuKey *commonKey, const WiiuEnv &env);
