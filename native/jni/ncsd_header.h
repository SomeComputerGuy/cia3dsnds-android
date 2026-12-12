/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

#include "io_util.h"

/* The one NCSD header parse, shared by the NCSD sniff
 * (metadata_sniff.cpp) and the partition carve in cia3ds_jni.cpp
 * (the carve stores each partition's offset/size, so the stream
 * rebuild does not parse it again). The header (0x100 bytes at file
 * offset 0x100) carries the "NCSD" magic, the partition table at
 * +0x20 (8 entries of offset/size in media units) and the media-unit
 * exponent at +0x8E; one media unit is 0x200 << exponent bytes.
 *
 * The exponent is a raw byte from the picked file, so it is validated
 * here, once: exponents above 24 are rejected instead of shifting by
 * an unchecked amount (undefined behaviour past the width). Real
 * NCSD media units are far below the limit. JNI-free on purpose:
 * cia3ds_jni.cpp needs only the parse, with no JNI types in the
 * header. */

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

/* Byte extent of one partition: blocks * block_size for its offset
 * and size, checked. With exponent 24 the media unit is 2^33 bytes,
 * so a u32 block count past 2^31 wraps a plain u64 multiply (to 0,
 * or onto the NCSD header) instead of naming a place in the file;
 * the carve and the sniff both go through here and reject a false
 * return instead of copying or reading at the wrapped offset. The
 * offset+size sum is checked too. Bounding the extent against the
 * input file (or sniff window) size stays with the callers, which
 * are the ones holding the fd. */
inline bool ncsd_partition_extent(const NcsdHeader &hdr,
                                  const NcsdPartitionEntry &entry,
                                  uint64_t &off, uint64_t &len) {
    uint64_t block_size = hdr.block_size;
    if (block_size == 0) return false;
    if ((uint64_t)entry.offset_blocks > UINT64_MAX / block_size) return false;
    if ((uint64_t)entry.size_blocks > UINT64_MAX / block_size) return false;
    off = (uint64_t)entry.offset_blocks * block_size;
    len = (uint64_t)entry.size_blocks * block_size;
    return len <= UINT64_MAX - off;
}
