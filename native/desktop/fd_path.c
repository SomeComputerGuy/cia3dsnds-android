/* SPDX-License-Identifier: GPL-3.0-only */

#include "fd_path.h"

#include <stdio.h>

#if defined(_WIN32)
#include <io.h>
#include <string.h>
#include <windows.h>

bool cia3ds_fd_path(int fd, char *out, size_t size) {
    HANDLE handle = (HANDLE)_get_osfhandle(fd);
    if (handle == INVALID_HANDLE_VALUE) return false;
    wchar_t wide[4096];
    DWORD n = GetFinalPathNameByHandleW(handle, wide, 4096, 0);
    if (n == 0 || n >= 4096) return false;
    const wchar_t *path = wide;
    if (wcsncmp(path, L"\\\\?\\UNC\\", 8) == 0) {
        wide[6] = L'\\';
        path = wide + 6;
    } else if (wcsncmp(path, L"\\\\?\\", 4) == 0) {
        path = wide + 4;
    }
    return WideCharToMultiByte(CP_UTF8, 0, path, -1, out, (int)size, NULL,
                               NULL) > 0;
}
#elif defined(__APPLE__)
#include <fcntl.h>
#include <sys/param.h>

bool cia3ds_fd_path(int fd, char *out, size_t size) {
    return size >= MAXPATHLEN && fcntl(fd, F_GETPATH, out) != -1;
}
#else
bool cia3ds_fd_path(int fd, char *out, size_t size) {
    int n = snprintf(out, size, "/proc/self/fd/%d", fd);
    return n > 0 && (size_t)n < size;
}
#endif
