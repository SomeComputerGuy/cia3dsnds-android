/* WUD/WUX random-access reader. Format facts (verified in Cemu
 * Cafe/Filesystem/WUD/wud.cpp and JNUSLib WUDImageCompressedInfo):
 * the .wux header is 0x20 little-endian bytes ("WUX0", 0x1099d02e,
 * sector size, zeros, uncompressed size at +0x10), followed by one
 * u32 LE sector index per disc sector; the stored sector array
 * starts at the header+index size aligned up to the sector size.
 * Cemu accepts sector sizes in [0x100, 0x10000000); we mirror that. */

#include "wud_image.h"

#include <algorithm>
#include <cerrno>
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
constexpr uint32_t kWuxMagic0 = 0x30585557u; /* "WUX0" as u32 LE */
constexpr uint32_t kWuxMagic1 = 0x1099d02eu;
constexpr uint64_t kCacheWindow = 64ull * 1024 * 1024;

} // namespace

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
    size_t got = 0;
    while (got < sizeof(header)) {
        ssize_t n = pread(fd, header + got, sizeof(header) - got, (off_t)got);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return WiiuReadStatus::IoError;
        got += (size_t)n;
    }
    if (loadU32Le(header) != kWuxMagic0 || loadU32Le(header + 4) != kWuxMagic1) {
        return WiiuReadStatus::Ok; /* plain .wud (or not a disc at all) */
    }

    uint32_t sectorSize = loadU32Le(header + 8);
    uint64_t uncompressedSize = loadU64Le(header + 16);
    if (sectorSize < 0x100 || sectorSize >= 0x10000000u) {
        return WiiuReadStatus::Corrupt;
    }
    if (uncompressedSize == 0) return WiiuReadStatus::Corrupt;

    uint64_t count = (uncompressedSize + sectorSize - 1) / sectorSize;
    if (count > 0xFFFFFFFFull) return WiiuReadStatus::Corrupt;
    if (count > (UINT64_MAX - kWuxHeaderSize) / 4) {
        return WiiuReadStatus::Corrupt;
    }
    uint64_t indexBytes = count * 4;
    if (kWuxHeaderSize + indexBytes > fileSize_) {
        return WiiuReadStatus::Corrupt; /* truncated index table */
    }
    uint64_t rawArrayStart = kWuxHeaderSize + indexBytes;
    uint64_t arrayStart = (rawArrayStart + sectorSize - 1) /
                          sectorSize * sectorSize;
    if (arrayStart > fileSize_) return WiiuReadStatus::Corrupt;

    index_.resize((size_t)count);
    uint8_t le[4];
    for (uint64_t i = 0; i < count; i++) {
        uint64_t off = kWuxHeaderSize + i * 4;
        size_t g = 0;
        while (g < 4) {
            ssize_t n = pread(fd, le + g, 4 - g, (off_t)(off + g));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return WiiuReadStatus::IoError;
            g += (size_t)n;
        }
        index_[(size_t)i] = loadU32Le(le);
    }

    isWux_ = true;
    sectorSize_ = sectorSize;
    imageSize_ = uncompressedSize;
    sectorArrayOffset_ = arrayStart;
    return WiiuReadStatus::Ok;
}

WiiuReadStatus WudImage::preadExact(uint64_t physOffset, uint8_t *buf, size_t len) {
    size_t done = 0;
    while (done < len) {
        ssize_t n = pread(fd_, buf + done, len - done, (off_t)(physOffset + done));
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return WiiuReadStatus::IoError;
        if (n == 0) return WiiuReadStatus::IoError; /* unexpected EOF */
        done += (size_t)n;
    }
    return WiiuReadStatus::Ok;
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
        // index_ covers every logical sector by construction.
        uint32_t physIdx = index_[sectorIdx];
        if (physIdx >= storedSectors) return WiiuReadStatus::Corrupt;
        size_t chunk = std::min<size_t>(len - done, sectorSize_ - within);
        uint64_t phys = sectorArrayOffset_ + (uint64_t)physIdx * sectorSize_ + within;
        if (phys + chunk > fileSize_) return WiiuReadStatus::Corrupt;
        WiiuReadStatus rc = preadExact(phys, buf + done, chunk);
        if (rc != WiiuReadStatus::Ok) return rc;
        notePhysRead(phys, chunk);
        done += chunk;
    }
    return WiiuReadStatus::Ok;
}
