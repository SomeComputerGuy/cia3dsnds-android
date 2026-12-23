/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

enum class WiiuReadStatus {
    Ok,
    OutOfBounds,
    IoError,
    Corrupt,
};

class WudImage {
public:
    WiiuReadStatus open(int fd);

    WiiuReadStatus readAt(uint64_t offset, uint8_t *buf, size_t len);

    uint64_t fileSize() const { return fileSize_; }
    uint64_t imageSize() const { return imageSize_; }
    uint32_t sectorSize() const { return sectorSize_; }
    bool isWux() const { return isWux_; }

private:
    WiiuReadStatus preadExact(uint64_t physOffset, uint8_t *buf, size_t len);
    void notePhysRead(uint64_t physOffset, size_t len);

    int fd_ = -1;
    uint64_t fileSize_ = 0;
    uint64_t imageSize_ = 0;
    uint32_t sectorSize_ = 0x8000;
    bool isWux_ = false;
    std::vector<uint32_t> index_;
    uint64_t sectorArrayOffset_ = 0;

    uint64_t windowStart_ = 0;
    uint64_t windowLen_ = 0;
    bool windowActive_ = false;
};
