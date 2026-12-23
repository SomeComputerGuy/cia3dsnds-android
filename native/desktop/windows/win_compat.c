/* SPDX-License-Identifier: GPL-3.0-only */

#include "win_compat.h"

#include <errno.h>
#include <locale.h>
#include <stdlib.h>
#include <windows.h>

static int64_t positioned(int fd, void *rbuf, const void *wbuf, size_t n,
                          int64_t off) {
    HANDLE handle = (HANDLE)_get_osfhandle(fd);
    if (handle == INVALID_HANDLE_VALUE) {
        errno = EBADF;
        return -1;
    }
    LARGE_INTEGER zero = {0};
    LARGE_INTEGER saved;
    if (!SetFilePointerEx(handle, zero, &saved, FILE_CURRENT)) {
        errno = ESPIPE;
        return -1;
    }
    OVERLAPPED at = {0};
    at.Offset = (DWORD)((uint64_t)off & 0xFFFFFFFFu);
    at.OffsetHigh = (DWORD)((uint64_t)off >> 32);
    DWORD len = n > 0x40000000u ? 0x40000000u : (DWORD)n;
    DWORD done = 0;
    BOOL ok = rbuf ? ReadFile(handle, rbuf, len, &done, &at)
                   : WriteFile(handle, wbuf, len, &done, &at);
    DWORD error = ok ? ERROR_SUCCESS : GetLastError();
    SetFilePointerEx(handle, saved, NULL, FILE_BEGIN);
    if (ok) return (int64_t)done;
    if (rbuf && error == ERROR_HANDLE_EOF) return 0;
    if (error == ERROR_DISK_FULL || error == ERROR_HANDLE_DISK_FULL) {
        errno = ENOSPC;
    } else if (error == ERROR_ACCESS_DENIED) {
        errno = EACCES;
    } else {
        errno = EIO;
    }
    return -1;
}

ssize_t cia3ds_pread(int fd, void *buf, size_t n, int64_t off) {
    return (ssize_t)positioned(fd, buf, NULL, n, off);
}

ssize_t cia3ds_pwrite(int fd, const void *buf, size_t n, int64_t off) {
    return (ssize_t)positioned(fd, NULL, buf, n, off);
}

long cia3ds_sysconf(int name) {
    if (name == _SC_PAGE_SIZE) return 4096;
    MEMORYSTATUSEX status;
    status.dwLength = sizeof(status);
    if (!GlobalMemoryStatusEx(&status)) return -1;
    uint64_t pages = status.ullTotalPhys / 4096;
    return pages > 0x7FFFFFFF ? 0x7FFFFFFF : (long)pages;
}

__attribute__((constructor)) static void cia3ds_windows_init(void) {
    _set_fmode(_O_BINARY);
    setlocale(LC_CTYPE, ".UTF-8");
}
