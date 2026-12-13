/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

#include "io_util.h"

struct NcsdPartitionEntry {
    uint32_t offset_blocks;
    uint32_t size_blocks;
};

struct NcsdHeader {
    uint64_t block_size = 0;
    NcsdPartitionEntry partitions[8] = {};
};

inline bool parse_ncsd_header(const uint8_t *hdr, NcsdHeader &out) {
    if (!hdr || memcmp(hdr, "NCSD", 4) != 0) return false;
    uint8_t exponent = hdr[0x8E];
    if (exponent > 24) return false;
    out.block_size = (uint64_t)0x200u << exponent;
    for (int i = 0; i < 8; ++i) {
        out.partitions[i].offset_blocks = rd_u32_le(hdr + 0x20 + i * 8);
        out.partitions[i].size_blocks = rd_u32_le(hdr + 0x20 + i * 8 + 4);
    }
    return true;
}
