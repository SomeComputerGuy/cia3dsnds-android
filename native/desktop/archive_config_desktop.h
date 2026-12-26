/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include "archive_config.h"

#undef HAVE_LINUX_FS_H
#undef HAVE_LINUX_MAGIC_H
#undef HAVE_LINUX_TYPES_H
#undef HAVE_SYS_STATFS_H
#undef HAVE_SYS_VFS_H
#undef HAVE_READDIR_R

#ifdef __linux__
#include <features.h>
#if !__GLIBC_PREREQ(2, 36)
#undef HAVE_ARC4RANDOM_BUF
#endif
#endif

#ifdef _WIN32
#undef HAVE_CHOWN
#undef HAVE_CHROOT
#undef HAVE_CTIME_R
#undef HAVE_DIRFD
#undef HAVE_DLFCN_H
#undef HAVE_FCHDIR
#undef HAVE_FCHMOD
#undef HAVE_FCHOWN
#undef HAVE_FCNTL
#undef HAVE_FDOPENDIR
#undef HAVE_FLISTXATTR
#undef HAVE_FORK
#undef HAVE_FSTATAT
#undef HAVE_FSTATFS
#undef HAVE_GETEUID
#undef HAVE_GETPWNAM_R
#undef HAVE_GETPWUID_R
#undef HAVE_GMTIME_R
#undef HAVE_GRP_H
#undef HAVE_LCHOWN
#undef HAVE_LINK
#undef HAVE_LOCALTIME_R
#undef HAVE_LSTAT
#undef HAVE_MKFIFO
#undef HAVE_MKNOD
#undef HAVE_OPENAT
#undef HAVE_PATHS_H
#undef HAVE_PIPE
#undef HAVE_POLL
#undef HAVE_POLL_H
#undef HAVE_PTHREAD_H
#undef HAVE_PWD_H
#undef HAVE_READLINK
#undef HAVE_READLINKAT
#undef HAVE_REGEX_H
#undef HAVE_SELECT
#undef HAVE_SETENV
#undef HAVE_SIGACTION
#undef HAVE_STATFS
#undef HAVE_STATVFS
#undef HAVE_STRERROR_R
#undef HAVE_DECL_STRERROR_R
#undef HAVE_STRUCT_STAT_ST_BLKSIZE
#undef HAVE_STRUCT_TM_TM_GMTOFF
#undef HAVE_SYMLINK
#undef HAVE_SYS_CDEFS_H
#undef HAVE_SYS_IOCTL_H
#undef HAVE_SYS_MOUNT_H
#undef HAVE_SYS_POLL_H
#undef HAVE_SYS_SELECT_H
#undef HAVE_SYS_STATVFS_H
#undef HAVE_SYS_UTSNAME_H
#undef HAVE_SYS_WAIT_H
#undef HAVE_TIMEGM
#undef HAVE_TZSET
#undef HAVE_UNSETENV
#undef HAVE_UTIMENSAT
#undef HAVE_UTIMES
#undef HAVE_FUTIMENS
#undef HAVE_VFORK
#undef HAVE_WCTOMB
#undef MAJOR_IN_SYSMACROS
#undef HAVE_NL_LANGINFO
#undef HAVE_LANGINFO_H
#undef HAVE_ARC4RANDOM_BUF
#undef SIZEOF_WCHAR_T
#define SIZEOF_WCHAR_T 2
typedef int gid_t;
typedef int uid_t;
#endif
