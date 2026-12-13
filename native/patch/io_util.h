/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <errno.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <unistd.h>

/* pread/pwrite loops, little-endian loads and (C++ only) FdGuard,
 * shared by the patch layer (nds_core.cpp, nds_modcrypt.c) and
 * metadata_sniff.cpp: each transfer
 * retries on EINTR and the helpers report whether the full count
 * moved. Header-only so both the C and C++ callers can share one copy
 * instead of restating the loop (each restatement is one more place a
 * retry or short-transfer fix gets missed). */

static inline bool pread_full(int fd, void *buf, size_t n, uint64_t off) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < n) {
        ssize_t r = pread(fd, p + got, n - got, (off_t)(off + got));
        if (r < 0 && errno == EINTR) continue;
        /* EOF short read: no errno to report (a retried EINTR must
         * not stand in for one); callers harvesting errno on failure
         * are promised 0 here. */
        if (r == 0) { errno = 0; return false; }
        if (r < 0) return false;
        got += (size_t)r;
    }
    return true;
}

static inline bool pwrite_full(int fd, const void *buf, size_t n,
                               uint64_t off) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t done = 0;
    while (done < n) {
        ssize_t r = pwrite(fd, p + done, n - done, (off_t)(off + done));
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return false;
        done += (size_t)r;
    }
    return true;
}

static inline uint16_t rd_u16_le(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static inline uint32_t rd_u32_le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

#ifdef __cplusplus
/* Closes an fd the caller opened itself on scope exit, so every
 * return path releases it. */
struct FdGuard {
    /* The destructor closes fd, so a copy would close it twice (the
     * second close landing on whatever open since reused the number)
     * and a move would do the same from the moved-from shell; every
     * caller parks a dup in a fixed-scope local and assigns .fd, so
     * both are deleted, as for Argv and StdoutCapture. */
    FdGuard() = default;
    FdGuard(const FdGuard &) = delete;
    FdGuard &operator=(const FdGuard &) = delete;
    FdGuard(FdGuard &&) = delete;
    FdGuard &operator=(FdGuard &&) = delete;

    int fd = -1;
    ~FdGuard() { if (fd >= 0) close(fd); }
};
#endif
