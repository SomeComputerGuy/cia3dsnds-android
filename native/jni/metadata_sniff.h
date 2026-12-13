/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <functional>
#include <string>

inline bool is_twl_title_id(uint64_t title_id) {
    return ((title_id >> 47) & 1) == 1;
}

inline bool is_twl_title_id_hex(const std::string &title_id_hex) {
    if (title_id_hex.size() < 16) return false;
    return is_twl_title_id(strtoull(title_id_hex.c_str(), nullptr, 16));
}

enum class CiaKind {
    Game = 0,
    Demo = 1,
    System = 2,
    DLC = 3,
    Patch = 4,
    TWL = 5,
    Unknown = 6,
};

CiaKind classify_kind(const std::string &title_id_hex);
const char *kind_to_suffix(CiaKind k);

struct SniffedMetadata {
    std::string title_id;
    std::string title_version;
    bool already_decrypted = false;
    bool valid = false;
    bool is_twl_cia = false;
    std::string content0_sha256;
    int needs_seed = -1;
    std::string container;
    uint16_t ncch_version = 0;
    uint64_t content_size = 0;
    uint64_t claimed_size = 0;
};

bool sniff_metadata_from_fd(int fd, SniffedMetadata &out,
                            bool want_needs_seed = true,
                            const std::function<bool()> *cancelled = nullptr);

bool sniff_metadata_at_offset(int fd, uint64_t base_offset,
                              uint64_t length, SniffedMetadata &out,
                              bool want_needs_seed = true,
                              const std::function<bool()> *cancelled = nullptr);

bool sniff_cia_twl_fd(int fd, SniffedMetadata &out,
                      const std::function<bool()> *cancelled = nullptr);

int sniff_cia_twl_prefix(const uint8_t *data, size_t len);

bool sniff_tile_prefix(const uint8_t *data, size_t len, SniffedMetadata &out);
