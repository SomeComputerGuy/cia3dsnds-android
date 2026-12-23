/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <unistd.h>

#define POSIX_FADV_SEQUENTIAL 2
#define POSIX_FADV_WILLNEED 3
#define POSIX_FADV_DONTNEED 4
#define posix_fadvise(fd, off, len, advice) ((void)(fd), (void)(off), (void)(len), 0)
#define fdatasync(fd) fsync(fd)
