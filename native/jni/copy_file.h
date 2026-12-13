/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <functional>
#include <memory>
#include <poll.h>
#include <string>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#include "log.h"

#ifndef O_LARGEFILE
#define O_LARGEFILE 0
#endif
#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif

enum class CopyPhase { None, Open, Read, Write, Flush };

struct CopyOutcome {
    bool ok = false;
    bool cancelled = false;
    int error = 0;
    CopyPhase phase = CopyPhase::None;
    uint64_t copied = 0;
    uint64_t total = 0;
};

struct CopyOptions {
    bool flush = false;
    std::function<void(int)> progress;
    std::function<bool()> cancelled;
};

namespace copy_file_detail {

inline bool wait_ready(int fd, short events, const CopyOptions &opts,
                       CopyOutcome &out, CopyPhase phase) {
    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = events;
    for (;;) {
        pfd.revents = 0;
        int ready;
        do {
            ready = poll(&pfd, 1, 100);
        } while (ready < 0 && errno == EINTR);
        if (ready < 0) {
            out.error = errno;
            out.phase = phase;
            return false;
        }
        if (ready > 0 && (pfd.revents & POLLNVAL) != 0) {
            out.error = EBADF;
            out.phase = phase;
            return false;
        }
        if (opts.cancelled && opts.cancelled()) {
            out.cancelled = true;
            out.error = ECANCELED;
            out.phase = phase;
            return false;
        }
        if (ready > 0
            && (pfd.revents & (events | POLLHUP | POLLERR)) != 0) {
            return true;
        }
    }
}

struct FdFlagsGuard {
    int fd = -1;
    int flags = 0;
    bool active = false;
    ~FdFlagsGuard() {
        if (active) {
            int rc = fcntl(fd, F_SETFL, flags);
            (void)rc;
        }
    }
};

inline bool write_all(int fd, const char *buf, size_t size, CopyOutcome &out,
                      const CopyOptions &opts = {}) {
    FdFlagsGuard flags_guard;
    if (opts.cancelled) {
        int flags = fcntl(fd, F_GETFL, 0);
        if (flags >= 0 && (flags & O_NONBLOCK) == 0
            && fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0) {
            flags_guard.fd = fd;
            flags_guard.flags = flags;
            flags_guard.active = true;
        }
    }
    size_t written = 0;
    while (written < size) {
        if (opts.cancelled
            && !wait_ready(fd, POLLOUT, opts, out, CopyPhase::Write)) {
            return false;
        }
        ssize_t n = write(fd, buf + written, size - written);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && opts.cancelled
            && (errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (n == 0) { out.error = EIO; out.phase = CopyPhase::Write; return false; }
        if (n < 0) { out.error = errno; out.phase = CopyPhase::Write; return false; }
        written += (size_t)n;
        out.copied += (uint64_t)n;
    }
    return true;
}

inline bool pwrite_all(int fd, const char *buf, size_t size, uint64_t off,
                       CopyOutcome &out) {
    size_t written = 0;
    while (written < size) {
        ssize_t n = pwrite(fd, buf + written, size - written,
                           (off_t)(off + written));
        if (n < 0 && errno == EINTR) continue;
        if (n == 0) { out.error = EIO; out.phase = CopyPhase::Write; return false; }
        if (n < 0) { out.error = errno; out.phase = CopyPhase::Write; return false; }
        written += (size_t)n;
    }
    return true;
}

inline bool pread_all(int fd, char *buf, size_t size, uint64_t off,
                      CopyOutcome &out) {
    size_t read = 0;
    while (read < size) {
        ssize_t n = pread(fd, buf + read, size - read, (off_t)(off + read));
        if (n < 0 && errno == EINTR) continue;
        if (n == 0) { out.error = EIO; out.phase = CopyPhase::Read; return false; }
        if (n < 0) { out.error = errno; out.phase = CopyPhase::Read; return false; }
        read += (size_t)n;
    }
    return true;
}

inline void drop_cache_behind(int fd, uint64_t off, uint64_t len) {
#if defined(__arm__) && defined(__NR_arm_sync_file_range)
    ::syscall(__NR_arm_sync_file_range, fd,
              SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER,
              (uint32_t)off, (uint32_t)(off >> 32),
              (uint32_t)len, (uint32_t)(len >> 32));
#elif defined(SYS_sync_file_range)
    ::syscall(SYS_sync_file_range, fd, (off_t)off, (off_t)len,
              SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER);
#endif
    posix_fadvise(fd, (off_t)off, (off_t)len, POSIX_FADV_DONTNEED);
}

inline bool flush_dest(int fd, CopyOutcome &out) {
    struct stat st;
    while (fstat(fd, &st) != 0) {
        if (errno == EINTR) continue;
        return true;
    }
    if (!S_ISREG(st.st_mode)) return true;
    while (fdatasync(fd) != 0) {
        if (errno == EINTR) continue;
        if (errno == EINVAL || errno == EOPNOTSUPP || errno == ENOSYS) return true;
        out.error = errno;
        out.phase = CopyPhase::Flush;
        return false;
    }
    return true;
}

inline bool copy_loop(int in_fd, int out_fd, CopyOutcome &out,
                      const CopyOptions &opts, uint64_t expected,
                      bool use_pread, uint64_t range_start) {
    constexpr size_t kBuf = 256 * 1024;
    std::unique_ptr<char[]> buf(new char[kBuf]);
    FdFlagsGuard flags_guard;
    if (opts.cancelled) {
        int flags = fcntl(in_fd, F_GETFL, 0);
        if (flags >= 0 && (flags & O_NONBLOCK) == 0
            && fcntl(in_fd, F_SETFL, flags | O_NONBLOCK) == 0) {
            flags_guard.fd = in_fd;
            flags_guard.flags = flags;
            flags_guard.active = true;
        }
    }
    const uint64_t start_copied = out.copied;
    for (;;) {
        if (opts.cancelled && opts.cancelled()) {
            out.cancelled = true;
            out.error = ECANCELED;
            out.phase = CopyPhase::Read;
            return false;
        }
        size_t want = kBuf;
        uint64_t range_off = out.copied - start_copied;
        if (use_pread) {
            if (range_off >= expected) break;
            want = (size_t)std::min<uint64_t>(kBuf, expected - range_off);
        }
        ssize_t n;
        for (;;) {
            if (opts.cancelled
                && !wait_ready(in_fd, POLLIN, opts, out, CopyPhase::Read)) {
                return false;
            }
            if (use_pread) {
                do {
                    n = pread(in_fd, buf.get(), want,
                              (off_t)(range_start + range_off));
                } while (n < 0 && errno == EINTR);
            } else {
                do {
                    n = read(in_fd, buf.get(), want);
                } while (n < 0 && errno == EINTR);
            }
            if (n < 0 && opts.cancelled
                && (errno == EAGAIN || errno == EWOULDBLOCK)) continue;
            break;
        }
        if (n < 0) { out.error = errno; out.phase = CopyPhase::Read; return false; }
        if (n == 0) break;
        if (!write_all(out_fd, buf.get(), (size_t)n, out, opts)) return false;
        if (opts.progress && out.total > 0) {
            uint64_t pct = out.copied * 100 / out.total;
            opts.progress(pct > 100 ? 100 : (int)pct);
        }
    }
    if (expected > 0 && out.copied - start_copied != expected) {
        out.error = EIO;
        out.phase = CopyPhase::Read;
        return false;
    }
    return true;
}

inline uint64_t regular_size(int fd) {
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) return 0;
    return (uint64_t)st.st_size;
}

inline int open_dest(const std::string &path, CopyOutcome &out) {
    int dest = open(path.c_str(),
                    O_WRONLY | O_CREAT | O_TRUNC | O_LARGEFILE | O_CLOEXEC, 0600);
    if (dest < 0) { out.error = errno; out.phase = CopyPhase::Open; }
    return dest;
}

inline bool close_dest_checked(int dest, bool ok, CopyOutcome &out) {
    if (close(dest) == 0) return ok;
    if (errno == EINTR) return ok;
    if (ok) {
        out.error = errno;
        out.phase = CopyPhase::Flush;
        return false;
    }
    return false;
}

}

inline bool copy_fd_to_path(int fd, const std::string &path, CopyOutcome &out,
                            const CopyOptions &opts = {},
                            uint64_t total_hint = 0, uint64_t expected = 0) {
    out = CopyOutcome{};
    if (fd < 0) { out.error = EBADF; return false; }
    uint64_t regular = copy_file_detail::regular_size(fd);
    uint64_t want = regular != 0 ? regular : expected;
    out.total = want != 0 ? want : total_hint;
    int dest = copy_file_detail::open_dest(path, out);
    if (dest < 0) return false;
    bool ok = copy_file_detail::copy_loop(fd, dest, out, opts, want, false, 0);
    if (ok && opts.flush) ok = copy_file_detail::flush_dest(dest, out);
    out.ok = copy_file_detail::close_dest_checked(dest, ok, out);
    return out.ok;
}

inline bool copy_prefix_then_fd_to_path(int fd, const uint8_t *prefix,
                                        size_t prefix_len,
                                        const std::string &path,
                                        CopyOutcome &out,
                                        const CopyOptions &opts = {}) {
    out = CopyOutcome{};
    if (fd < 0) { out.error = EBADF; return false; }
    int dest = copy_file_detail::open_dest(path, out);
    if (dest < 0) return false;
    bool ok = true;
    if (opts.cancelled && opts.cancelled()) {
        out.cancelled = true;
        out.error = ECANCELED;
        ok = false;
    } else if (prefix_len > 0) {
        ok = copy_file_detail::write_all(dest, (const char *)prefix,
                                         prefix_len, out, opts);
    }
    if (ok) {
        ok = copy_file_detail::copy_loop(fd, dest, out, opts, 0, false, 0);
    }
    if (ok && opts.flush) ok = copy_file_detail::flush_dest(dest, out);
    out.ok = copy_file_detail::close_dest_checked(dest, ok, out);
    return out.ok;
}

inline bool copy_path_to_fd(const std::string &path, int fd, CopyOutcome &out,
                            const CopyOptions &opts = {}) {
    out = CopyOutcome{};
    if (fd < 0) { out.error = EBADF; return false; }
    int in = open(path.c_str(), O_RDONLY | O_LARGEFILE | O_CLOEXEC);
    if (in < 0) { out.error = errno; out.phase = CopyPhase::Open; return false; }
    out.total = copy_file_detail::regular_size(in);
    bool ok = copy_file_detail::copy_loop(in, fd, out, opts, out.total, false, 0);
    if (ok && opts.flush) ok = copy_file_detail::flush_dest(fd, out);
    close(in);
    out.ok = ok;
    return ok;
}

inline bool copy_range_to_fd(int src_fd, uint64_t start, uint64_t len,
                             int out_fd, CopyOutcome &out,
                             const CopyOptions &opts = {}) {
    if (src_fd < 0 || out_fd < 0) { out.error = EBADF; return false; }
    return copy_file_detail::copy_loop(src_fd, out_fd, out, opts, len, true, start);
}

inline bool copy_range_to_path(int src_fd, uint64_t start, uint64_t len,
                               const std::string &path, CopyOutcome &out,
                               const CopyOptions &opts = {}) {
    out = CopyOutcome{};
    if (src_fd < 0) { out.error = EBADF; return false; }
    out.total = len;
    int dest = copy_file_detail::open_dest(path, out);
    if (dest < 0) return false;
    bool ok = copy_file_detail::copy_loop(src_fd, dest, out, opts, len, true, start);
    if (ok && opts.flush) ok = copy_file_detail::flush_dest(dest, out);
    out.ok = copy_file_detail::close_dest_checked(dest, ok, out);
    return out.ok;
}

inline bool copy_flush_fd(int fd, CopyOutcome &out) {
    if (fd < 0) { out.error = EBADF; out.phase = CopyPhase::Flush; return false; }
    out.ok = copy_file_detail::flush_dest(fd, out);
    return out.ok;
}

inline void emit_copy_error(const Log &sink, const char *what, const CopyOutcome &out,
                     bool dest_is_output) {
    const char *phase = "copy";
    switch (out.phase) {
        case CopyPhase::Open: phase = "open"; break;
        case CopyPhase::Read: phase = "read"; break;
        case CopyPhase::Write: phase = "write"; break;
        case CopyPhase::Flush: phase = "flush"; break;
        case CopyPhase::None: break;
    }
    if (out.total > 0) {
        sink.emitf("ERR: %s failed during %s after %lld of %lld bytes: %s (errno %d).",
                   what, phase, (long long)out.copied, (long long)out.total,
                   strerror(out.error), out.error);
    } else {
        sink.emitf("ERR: %s failed during %s after %lld bytes: %s (errno %d).",
                   what, phase, (long long)out.copied,
                   strerror(out.error), out.error);
    }
    if (out.phase == CopyPhase::Read) {
        sink.emit("The source could not be read in full (it changed, was "
                  "truncated, or became unreachable). Re-pick the input "
                  "file and try again.");
        return;
    }
    const std::string dest = dest_is_output
        ? "The output you picked"
        : "The app's internal storage (the working copy kept there)";
    if (out.error == ENOSPC) {
        sink.emit(dest + " ran out of free storage. Free up space" +
                  std::string(dest_is_output
                      ? ", or pick an output on a drive with more room."
                      : " on internal storage (or clear the app cache) "
                        "and try again. The output you picked was not "
                        "written to yet."));
    } else if (out.error == EFBIG && dest_is_output) {
        sink.emit(dest + " refused the file size (FAT32 cards cannot "
                         "hold files of 4 GiB or more). Pick internal storage "
                         "or an exFAT card instead.");
    } else {
        sink.emit(dest + " could not complete the copy. Try again.");
    }
}
