/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cstdint>
#include <functional>
#include <string>

#include "nds_modcrypt.h"

enum NdsSecureState {
    NDS_SECURE_NONE = 0,
    NDS_SECURE_ENCRYPTED,
    NDS_SECURE_DECRYPTED,
};

struct NdsInfo {
    std::string family;
    std::string title;
    std::string gamecode;
    std::string maker;
    std::string banner_title;
    uint32_t banner_icon[32 * 32] = {};
    bool has_banner_icon = false;
    enum NdsSecureState secure = NDS_SECURE_NONE;
    enum NdsModcryptState modcrypt = NDS_MODCRYPT_STATE_UNCHECKED;
    uint64_t used_size = 0;
    uint64_t file_size = 0;
    uint32_t unitcode = 0;
    uint32_t arm9_rom_offset = 0;
    uint64_t trim_size = 0;
    bool trim_available = false;
    bool dsi_area_missing = false;
    bool truncated = false;
    int io_errno = 0;
    bool header_crc_ok = true;
};

enum NdsSniffWants {
    NDS_SNIFF_WANT_MODCRYPT = 1,
    NDS_SNIFF_WANT_BANNER = 2,
};

int nds_sniff_fd(int fd, NdsInfo &out, int wants,
                 const std::function<bool()> &cancelled = nullptr,
                 const std::function<void(int)> &progress = nullptr);

bool nds_looks_like_rom_header(const uint8_t *hdr, size_t len);

bool nds_info_from_header_banner(const uint8_t *hdr, size_t hdr_len,
                                 const uint8_t *banner, size_t banner_len,
                                 NdsInfo &out);

std::string nds_format_info(const NdsInfo &info);

int nds_check_complete(const NdsInfo &info,
                       const std::function<void(const std::string &)> &log);

const char *nds_secure_state_name(enum NdsSecureState state);
const char *nds_modcrypt_state_name(enum NdsModcryptState state);

int nds_process_staged(const char *path, int ops, const NdsInfo &info,
                       const std::function<void(const std::string &)> &log,
                       const std::function<void(int)> &progress,
                       const std::function<bool()> &cancelled);

enum {
    NDS_OP_SECURE_DECRYPT = 1,
    NDS_OP_MODCRYPT_DECRYPT = 4,
    NDS_OP_TRIM = 16,
};
