#pragma once

#include <cstdint>
#include <vector>

/* Random-access reader over a Wii U disc image fd: a raw .wud, or a
 * .wux whose sector table is loaded at open. All I/O is pread, so the
 * fd offset is never touched and the reader is safe to share between
 * the sequential passes in wiiu_ops.cpp.
 *
 * Read status distinguishes the failures the ops layer maps to
 * different return codes: a range outside the (logical) image is a
 * structural problem the caller created, a short physical read is an
 * I/O error, and a .wux sector index pointing past the stored sectors
 * is corrupt data. */

enum class WiiuReadStatus {
    Ok,
    OutOfBounds,
    IoError,
    Corrupt,
};

class WudImage {
public:
    /* fstat the fd and, for a .wux, validate the header and load the
     * index table. A plain file of any size opens fine here; whether
     * it is a Wii U image at all is the caller's detection step.
     * Corrupt means the .wux header claimed a layout the file cannot
     * hold (bad sector size, truncated index table). */
    WiiuReadStatus open(int fd);

    WiiuReadStatus readAt(uint64_t offset, uint8_t *buf, size_t len);
    WiiuReadStatus readExactAt(uint64_t offset, uint8_t *buf, size_t len) {
        return readAt(offset, buf, len);
    }

    int fd() const { return fd_; }
    uint64_t fileSize() const { return fileSize_; }
    uint64_t imageSize() const { return imageSize_; }
    uint32_t sectorSize() const { return sectorSize_; }
    bool isWux() const { return isWux_; }
    bool opened() const { return fd_ >= 0; }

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

    /* Contiguous physical-read window for page-cache hygiene: once a
     * full 64 MiB has been consumed in order, that range is dropped
     * from the cache (copy_file.h's drop_cache_behind). A jump resets
     * the window without dropping, so scattered reads (a .wux's
     * deduped sectors, FST random access) never advise wrong ranges. */
    uint64_t windowStart_ = 0;
    uint64_t windowLen_ = 0;
    bool windowActive_ = false;
};
