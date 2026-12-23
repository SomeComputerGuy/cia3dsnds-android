/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <direct.h>
#include <fcntl.h>
#include <io.h>
#include <stdint.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#ifdef __cplusplus
extern "C" {
#endif

ssize_t cia3ds_pread(int fd, void *buf, size_t n, int64_t off);
ssize_t cia3ds_pwrite(int fd, const void *buf, size_t n, int64_t off);
long cia3ds_sysconf(int name);

static inline int cia3ds_fcntl(int fd, int cmd, int arg) {
    (void)fd;
    (void)cmd;
    (void)arg;
    return -1;
}

#ifdef __cplusplus
}
#endif

#define pread cia3ds_pread
#define pwrite cia3ds_pwrite
#define fcntl cia3ds_fcntl
#define sysconf cia3ds_sysconf
#define fdatasync(fd) _commit(fd)
#define posix_fadvise(fd, off, len, advice) ((void)(fd), (void)(off), (void)(len), 0)

#define F_GETFL 3
#define F_SETFL 4
#define O_NONBLOCK 0x4000000
#define POSIX_FADV_SEQUENTIAL 2
#define POSIX_FADV_WILLNEED 3
#define POSIX_FADV_DONTNEED 4
#define _SC_PHYS_PAGES 1
#define _SC_PAGE_SIZE 2
