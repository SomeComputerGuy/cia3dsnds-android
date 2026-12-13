/* SPDX-License-Identifier: GPL-3.0-only */

#include "wud_image.h"

#include <algorithm>
#include <cstring>
#include <sys/stat.h>
#include <unistd.h>

#include "../jni/copy_file.h"

namespace {

uint32_t loadU32Le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

uint64_t loadU64Le(const uint8_t *p) {
    return (uint64_t)loadU32Le(p) | ((uint64_t)loadU32Le(p + 4) << 32);
}

constexpr uint64_t kWuxHeaderSize = 0x20;
constexpr uint32_t kWuxMagic0 = 0x30585557u;
constexpr uint32_t kWuxMagic1 = 0x1099d02eu;
constexpr uint64_t kCacheWindow = 64ull * 1024 * 1024;

}

WiiuReadStatus WudImage::open(int fd) {
    fd_ = fd;
    isWux_ = false;
    sectorSize_ = 0x8000;
    index_.clear();
    windowActive_ = false;
    windowLen_ = 0;

    struct stat st;
    if (fstat(fd, &st) != 0) return WiiuReadStatus::IoError;
    if (st.st_size < 0) return WiiuReadStatus::IoError;
    fileSize_ = (uint64_t)st.st_size;
    imageSize_ = fileSize_;

    if (fileSize_ < kWuxHeaderSize) return WiiuReadStatus::Ok;

    uint8_t header[kWuxHeaderSize];
    if (preadExact(0, header, sizeof(header)) != WiiuReadStatus::Ok) {
        return WiiuReadStatus::IoError;
    }
    if (loadU32Le(header) != kWuxMagic0 || loadU32Le(header + 4) != kWuxMagic1) {
        return WiiuReadStatus::Ok;
    }

    uint32_t sectorSize = loadU32Le(header + 8);
    uint64_t uncompressedSize = loadU64Le(header + 16);
    if (sectorSize < 0x100 || sectorSize >= 0x10000000u) {
        return WiiuReadStatus::Corrupt;
    }
    if (uncompressedSize == 0) return WiiuReadStatus::Corrupt;

    if (uncompressedSize > UINT64_MAX - (sectorSize - 1)) {
        return WiiuReadStatus::Corrupt;
    }
    uint64_t count = (uncompressedSize + sectorSize - 1) / sectorSize;
    if (count > 0xFFFFFFFFull) return WiiuReadStatus::Corrupt;
    constexpr uint64_t kMaxIndexEntries = 1ull << 24;
    if (count > kMaxIndexEntries) return WiiuReadStatus::Corrupt;
    if (count > (UINT64_MAX - kWuxHeaderSize) / 4) {
        return WiiuReadStatus::Corrupt;
    }
    uint64_t indexBytes = count * 4;
    if (kWuxHeaderSize + indexBytes > fileSize_) {
        return WiiuReadStatus::Corrupt;
    }
    uint64_t rawArrayStart = kWuxHeaderSize + indexBytes;
    if (rawArrayStart > UINT64_MAX - (sectorSize - 1)) {
        return WiiuReadStatus::Corrupt;
    }
    uint64_t arrayStart = (rawArrayStart + sectorSize - 1) /
                          sectorSize * sectorSize;
    if (arrayStart > fileSize_) return WiiuReadStatus::Corrupt;

    index_.resize((size_t)count);
    {
        std::vector<uint8_t> chunk(
            (size_t)std::min<uint64_t>(indexBytes, 256 * 1024));
        for (uint64_t at = 0; at < indexBytes;) {
            size_t n = (size_t)std::min<uint64_t>(chunk.size(),
                                                  indexBytes - at);
            WiiuReadStatus rc =
                preadExact(kWuxHeaderSize + at, chunk.data(), n);
            if (rc != WiiuReadStatus::Ok) return rc;
            for (size_t k = 0; k < n; k += 4) {
                index_[(size_t)((at + k) / 4)] = loadU32Le(chunk.data() + k);
            }
            at += n;
        }
    }

    isWux_ = true;
    sectorSize_ = sectorSize;
    imageSize_ = uncompressedSize;
    sectorArrayOffset_ = arrayStart;
    return WiiuReadStatus::Ok;
}

WiiuReadStatus WudImage::preadExact(uint64_t physOffset, uint8_t *buf, size_t len) {
    CopyOutcome out;
    bool ok = copy_file_detail::pread_all(fd_, (char *)buf, len, physOffset, out);
    return ok ? WiiuReadStatus::Ok : WiiuReadStatus::IoError;
}

void WudImage::notePhysRead(uint64_t physOffset, size_t len) {
    if (!windowActive_ || physOffset != windowStart_ + windowLen_) {
        windowStart_ = physOffset;
        windowLen_ = len;
        windowActive_ = true;
    } else {
        windowLen_ += len;
    }
    while (windowLen_ >= kCacheWindow) {
        copy_file_detail::drop_cache_behind(fd_, windowStart_, kCacheWindow);
        windowStart_ += kCacheWindow;
        windowLen_ -= kCacheWindow;
    }
}

WiiuReadStatus WudImage::readAt(uint64_t offset, uint8_t *buf, size_t len) {
    if (len == 0) return WiiuReadStatus::Ok;
    if (offset > imageSize_ || len > imageSize_ - offset) {
        return WiiuReadStatus::OutOfBounds;
    }
    if (!isWux_) {
        WiiuReadStatus rc = preadExact(offset, buf, len);
        if (rc == WiiuReadStatus::Ok) notePhysRead(offset, len);
        return rc;
    }
    uint64_t storedSectors = 0;
    if (fileSize_ > sectorArrayOffset_) {
        storedSectors = (fileSize_ - sectorArrayOffset_ + sectorSize_ - 1) /
                        sectorSize_;
    }
    size_t done = 0;
    while (done < len) {
        uint64_t cur = offset + done;
        uint32_t sectorIdx = (uint32_t)(cur / sectorSize_);
        uint32_t within = (uint32_t)(cur % sectorSize_);
        if (sectorIdx >= index_.size()) return WiiuReadStatus::Corrupt;
        uint32_t physIdx = index_[sectorIdx];
        size_t chunk = std::min<size_t>(len - done, sectorSize_ - within);
        if (physIdx == 0xFFFFFFFFu) {
            std::memset(buf + done, 0, chunk);
            done += chunk;
            continue;
        }
        if (physIdx >= storedSectors) return WiiuReadStatus::Corrupt;
        uint64_t phys = sectorArrayOffset_ + (uint64_t)physIdx * sectorSize_ + within;
        if (phys + chunk > fileSize_) return WiiuReadStatus::Corrupt;
        WiiuReadStatus rc = preadExact(phys, buf + done, chunk);
        if (rc != WiiuReadStatus::Ok) return rc;
        notePhysRead(phys, chunk);
        done += chunk;
    }
    return WiiuReadStatus::Ok;
}
