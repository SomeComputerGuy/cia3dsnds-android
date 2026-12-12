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
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>

#include "log.h"

#ifndef O_LARGEFILE
#define O_LARGEFILE 0
#endif
#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#ifndef SYNC_FILE_RANGE_WRITE
#define SYNC_FILE_RANGE_WRITE 2
#endif
#ifndef SYNC_FILE_RANGE_WAIT_AFTER
#define SYNC_FILE_RANGE_WAIT_AFTER 4
#endif

/* The one streaming-copy implementation for the JNI layer: both
 * entry points (cia3ds_jni.cpp and nds_jni.cpp) stage and write
 * their files through here, and the .cci rebuild in cia3ds_jni.cpp
 * streams its segments through the range variant. Everything is
 * header-only and JNI-free (the Log sink interface is log.h), so
 * both entry points share this one implementation directly.
 *
 * Offset contract (the same for every caller):
 *  - Whole-file copies read their source sequentially from its
 *    current offset and write their destination sequentially at its
 *    current offset. They never seek either fd and never truncate
 *    the destination: the caller positions the source (Kotlin opens
 *    the input at offset 0 and the pread-based sniffs leave it
 *    there) and opens the output truncated ("rwt"). A pipe-backed
 *    SAF fd therefore works as a source or a destination exactly
 *    like a regular file.
 *  - Range copies are the one exception on the source side: they
 *    pread an explicit [start, start+len) range and leave the
 *    source offset alone, so they need a seekable source. They are
 *    only used on regular files the caller opened itself (the NCSD
 *    being rebuilt and its carved partitions). The destination is
 *    still written sequentially at its current offset.
 *
 * Copies retry EINTR, handle short writes, and verify the byte
 * count: a regular-file source (or a range) that delivers fewer
 * bytes than it holds fails as a read error instead of silently
 * truncating the destination. `flush` in CopyOptions asks for an
 * fdatasync of a regular destination before success is reported, so
 * delayed writeback errors from FUSE/SAF providers (out of space,
 * filesystem file-size limits) surface here instead of at the
 * caller's close; only final-output copies set it -- scratch
 * staging copies in the app cache are deleted when the job ends and
 * must not pay for a multi-gigabyte flush. The same opt-in gates the
 * in-loop destination page-cache drops in copy_loop: a staging copy
 * keeps its destination cached (the next stage re-reads it) and pays
 * no forced writeback, while a flushed final output is dropped as
 * it streams and again whole-file by flush_dest. Destination files
 * opened here are also close-checked (a failed close is a
 * flush-phase error). The helpers never close a caller-owned fd.
 *
 * On failure `error` is the errno that stopped the copy, `phase`
 * says where (open/read/write/flush; a destination close failure
 * counts as flush), and `copied`/`total` say how far it got (total
 * is the source size when the source is a regular file, else the
 * caller's total_hint when one was given, else 0; the hint feeds
 * progress only and is never the expected byte count, so a wrong
 * hint cannot fail a good copy; range copies accumulate into an
 * outcome the caller presets).
 * Callers turn this into the log line and user message with
 * emit_copy_error; the copy helpers themselves stay quiet. */

enum class CopyPhase { None, Open, Read, Write, Flush };

struct CopyOutcome {
    bool ok = false;
    bool cancelled = false;
    int error = 0;
    CopyPhase phase = CopyPhase::None;
    uint64_t copied = 0;
    uint64_t total = 0;
};

/* Optional hooks, all off by default: `flush` fdatasyncs a regular
 * destination at the end and drops its pages behind the stream
 * (final-output copies only), `progress` receives 0..100 over the
 * bytes copied (only when the total is known), `cancelled` aborts
 * the copy between chunks and while a pipe-backed read or write is
 * stalled (the poll slices in copy_loop/write_all). */
struct CopyOptions {
    bool flush = false;
    std::function<void(int)> progress;
    std::function<bool()> cancelled;
};

namespace copy_file_detail {

/* Waits until fd is ready for `events` or the copy is cancelled,
 * polling in 100 ms slices (archive_core.cpp's read_streaming shape):
 * a plain blocking read/write on a pipe whose SAF provider stalls
 * (no bytes, no EOF) never returns to the loop-top cancel check, so
 * Stop would hang the job with g_process_mutex held and every queued
 * job behind it. True when ready; false with out settled -- cancelled
 * (ECANCELED) when the hook fired, else the poll errno in the phase
 * the caller names. Only called when a cancelled hook exists --
 * without one there is nobody to hear, and the plain blocking call
 * keeps its old behaviour. */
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
        if (ready > 0
            && (pfd.revents & (events | POLLHUP | POLLERR)) != 0) {
            return true;
        }
        if (opts.cancelled && opts.cancelled()) {
            out.cancelled = true;
            out.error = ECANCELED;
            out.phase = phase;
            return false;
        }
    }
}

/* Restores a saved fd flag word on scope exit: O_NONBLOCK lives on
 * the shared open file description, so write_all's temporary
 * non-blocking mode must give the caller's fd its flags back on
 * every exit path, success or failure. */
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
    /* With a cancelled hook the writes must be genuinely
     * non-blocking for their duration, not just preceded by a
     * readiness poll: a pipe write blocks until ALL requested bytes
     * are accepted, so after accepting some of a chunk the kernel
     * parks the writer inside write() and the poll-slice cancel
     * check at the top of this loop (and in wait_ready) never runs
     * again -- Stop would hang the job with the process mutex held.
     * Save the fd's flags, set O_NONBLOCK, and let the loop below
     * poll cancel-aware between slices, handling EAGAIN by polling
     * again; the guard restores the saved flags on every exit. An
     * fd already non-blocking keeps its mode (nothing to restore),
     * and a hookless call keeps the plain blocking loop. Reads need
     * no such guard: a pipe read returns what is available instead
     * of waiting for the full request. */
    FdFlagsGuard flags_guard;
    bool nonblocking = false;
    if (opts.cancelled) {
        int flags = fcntl(fd, F_GETFL, 0);
        if (flags >= 0 && (flags & O_NONBLOCK) != 0) {
            nonblocking = true;
        } else if (flags >= 0
                   && fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0) {
            flags_guard.fd = fd;
            flags_guard.flags = flags;
            flags_guard.active = true;
            nonblocking = true;
        }
    }
    size_t written = 0;
    while (written < size) {
        /* A pipe-backed destination can stall a plain write the same
         * way a pipe-backed source stalls a read: wait cancel-aware
         * (poll slices) when a cancelled hook exists. With
         * O_NONBLOCK set above, that wait is also what an EAGAIN
         * below loops back to, so Stop is always heard within one
         * slice. */
        if (opts.cancelled
            && !wait_ready(fd, POLLOUT, opts, out, CopyPhase::Write)) {
            return false;
        }
        ssize_t n = write(fd, buf + written, size - written);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && nonblocking && opts.cancelled
            && (errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (n == 0) { out.error = EIO; out.phase = CopyPhase::Write; return false; }
        if (n < 0) { out.error = errno; out.phase = CopyPhase::Write; return false; }
        written += (size_t)n;
        out.copied += (uint64_t)n;
    }
    return true;
}

/* Best-effort page-cache hygiene for a streamed range: write back
 * [off, off+len), wait for that writeback, then drop its cache pages,
 * so a multi-gigabyte copy does not leave gigabytes of dirty pages
 * buffered in the page cache (Android's lmkd reacts to the resulting
 * memory pressure by killing other background apps while the job
 * runs). WAIT_AFTER matters: with WRITE alone the writeback is only
 * queued, the pages are still dirty when FADV_DONTNEED runs and so
 * cannot be evicted, and the anchor in copy_loop has already moved
 * past them. sync_file_range goes through the syscall: bionic only
 * declares it from API 26 (minSdk is 24). 32-bit ARM has no
 * __NR_sync_file_range at all -- only __NR_arm_sync_file_range (341),
 * which is sync_file_range2: fd first, then flags, then offset and
 * length. Errors are ignored -- pipes and SAF/FUSE providers may
 * refuse both calls, and a dropped cache page is only ever a
 * performance concern, never correctness. */
inline void drop_cache_behind(int fd, uint64_t off, uint64_t len) {
#if defined(__arm__) && defined(__NR_arm_sync_file_range)
    /* 32-bit halves, not 64-bit values: a 64-bit argument to the
     * variadic syscall() is padded to an even register and pushed on
     * the stack (AAPCS), and bionic's syscall() shifts its arguments
     * down one register, so the kernel would read the padding and
     * off_lo as the offset. Halves land in registers/stack in the
     * order the kernel's sync_file_range2 (fd, flags, offset, length)
     * expects, like musl's __SYSCALL_LL_O split. */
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

/* Regular destination fds get an fdatasync so delayed errors surface
 * here. Pipes and other non-regular fds have nothing to flush. A
 * provider that cannot fdatasync a regular file has nothing to
 * flush either; real delayed errors (ENOSPC, EFBIG, EIO) still fail.
 * A destination whose fstat fails is an error, not a skip: the copy
 * itself succeeded through this fd, so a failed stat means the fd
 * is broken in a way the caller must hear about here.
 *
 * After a successful sync the pages are clean, so the whole file's
 * cache can go too (len 0 advises to EOF): the caller is done with a
 * flushed destination. */
inline bool flush_dest(int fd, CopyOutcome &out) {
    struct stat st;
    while (fstat(fd, &st) != 0) {
        if (errno == EINTR) continue;
        out.error = errno;
        out.phase = CopyPhase::Flush;
        return false;
    }
    if (!S_ISREG(st.st_mode)) return true;
    while (fdatasync(fd) != 0) {
        if (errno == EINTR) continue;
        if (errno == EINVAL || errno == EOPNOTSUPP || errno == ENOSYS) return true;
        out.error = errno;
        out.phase = CopyPhase::Flush;
        return false;
    }
    posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    return true;
}

/* Appends to out.copied. With use_pread, reads exactly `expected`
 * bytes from range_start on; otherwise reads to EOF and, when
 * expected (the caller's recorded source size) is non-zero, checks
 * that many bytes arrived. */
inline bool copy_loop(int in_fd, int out_fd, CopyOutcome &out,
                      const CopyOptions &opts, uint64_t expected,
                      bool use_pread, uint64_t range_start) {
    constexpr size_t kBuf = 256 * 1024;
    /* Drop page cache behind the streamed ranges every 64 MiB (see
     * drop_cache_behind): bounds dirty-page accumulation on
     * multi-gigabyte copies to roughly one stride. Anchors are the
     * next not-yet-dropped offsets on each side; a side that is not a
     * regular file (pipe, SAF fd) skips its drops, and the
     * destination side additionally requires opts.flush -- a scratch
     * staging destination is re-read by the next stage of the same
     * job, so dropping it would only force writeback and a cold
     * re-read; a flushed final output still gets the whole-file drop
     * in flush_dest. */
    constexpr uint64_t kDropStride = 64 * 1024 * 1024;
    std::unique_ptr<char[]> buf(new char[kBuf]);
    const uint64_t start_copied = out.copied;
    uint64_t src_anchor = 0, dst_anchor = 0, dropped = 0;
    bool src_drops = false, dst_drops = false;
    {
        struct stat st;
        if (fstat(in_fd, &st) == 0 && S_ISREG(st.st_mode)) {
            off_t cur = use_pread ? (off_t)range_start
                                  : lseek(in_fd, 0, SEEK_CUR);
            if (cur >= 0) { src_anchor = (uint64_t)cur; src_drops = true; }
        }
        if (opts.flush && fstat(out_fd, &st) == 0 && S_ISREG(st.st_mode)) {
            off_t cur = lseek(out_fd, 0, SEEK_CUR);
            if (cur >= 0) { dst_anchor = (uint64_t)cur; dst_drops = true; }
        }
    }
    for (;;) {
        if (opts.cancelled && opts.cancelled()) {
            out.cancelled = true;
            out.error = ECANCELED;
            return false;
        }
        size_t want = kBuf;
        uint64_t range_off = out.copied - start_copied;
        if (use_pread) {
            if (range_off >= expected) break;
            want = (size_t)std::min<uint64_t>(kBuf, expected - range_off);
        }
        ssize_t n;
        if (use_pread) {
            do {
                n = pread(in_fd, buf.get(), want,
                          (off_t)(range_start + range_off));
            } while (n < 0 && errno == EINTR);
        } else if (opts.cancelled) {
            /* Sequential read: wait cancel-aware so a stalled pipe
             * provider (no bytes, no EOF) cannot hold the job past
             * Stop -- the loop-top check above is only reached once
             * a read returns. Range (pread) copies read regular
             * files only, where a stalled provider cannot park the
             * read the same way, and keep the plain call. A
             * non-blocking source (or a spurious POLLIN on a FUSE
             * fd) can still answer EAGAIN after the wait said
             * ready; loop back to the wait instead of failing the
             * copy, mirroring write_all's EAGAIN handling. */
            for (;;) {
                if (!wait_ready(in_fd, POLLIN, opts, out, CopyPhase::Read)) {
                    return false;
                }
                do {
                    n = read(in_fd, buf.get(), want);
                } while (n < 0 && errno == EINTR);
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                    continue;
                }
                break;
            }
        } else {
            do {
                n = read(in_fd, buf.get(), want);
            } while (n < 0 && errno == EINTR);
        }
        if (n < 0) { out.error = errno; out.phase = CopyPhase::Read; return false; }
        if (n == 0) break;
        if (!write_all(out_fd, buf.get(), (size_t)n, out, opts)) return false;
        if ((src_drops || dst_drops)
            && out.copied - start_copied - dropped >= kDropStride) {
            uint64_t len = out.copied - start_copied - dropped;
            if (src_drops) drop_cache_behind(in_fd, src_anchor, len);
            if (dst_drops) drop_cache_behind(out_fd, dst_anchor, len);
            src_anchor += len;
            dst_anchor += len;
            dropped += len;
        }
        if (opts.progress && out.total > 0) {
            /* Clamped: a total_hint that undershoots the real stream
             * (a provider-reported size) must not post past 100. */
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

/* Closes a destination file opened here; a close failure after a
 * clean copy is a flush-phase error (buffered writeback can fail
 * there). An earlier copy failure keeps its own error. */
inline bool close_dest_checked(int dest, bool ok, CopyOutcome &out) {
    if (close(dest) == 0) return ok;
    if (ok) {
        out.error = errno;
        out.phase = CopyPhase::Flush;
        return false;
    }
    return false;
}

} // namespace copy_file_detail

/* total_hint is the caller's best-known source size for a
 * non-regular source (a pipe-backed SAF fd whose provider reported
 * its size to Kotlin): it becomes out.total when fstat gives no
 * regular size, so progress (and only progress) has a denominator.
 * It is not passed to copy_loop as the expected count -- how many
 * bytes actually arrive stays unverified, exactly as for any
 * non-regular source, and the progress percentage is clamped at
 * 100 in copy_loop in case the hint undershoots. 0 (the default,
 * unknown) keeps the old behaviour: total 0, no progress posts. */
inline bool copy_fd_to_path(int fd, const std::string &path, CopyOutcome &out,
                            const CopyOptions &opts = {},
                            uint64_t total_hint = 0) {
    out = CopyOutcome{};
    if (fd < 0) { out.error = EBADF; return false; }
    uint64_t regular = copy_file_detail::regular_size(fd);
    out.total = regular != 0 ? regular : total_hint;
    int dest = copy_file_detail::open_dest(path, out);
    if (dest < 0) return false;
    bool ok = copy_file_detail::copy_loop(fd, dest, out, opts, regular, false, 0);
    if (ok && opts.flush) ok = copy_file_detail::flush_dest(dest, out);
    out.ok = copy_file_detail::close_dest_checked(dest, ok, out);
    return out.ok;
}

/* copy_fd_to_path for a caller that already read a leading prefix
 * from fd (the fd offset sits just past it) to settle whether the
 * whole input is worth staging: writes the prefix first, then the
 * rest of fd. Written for the one caller that exists -- the
 * pipe-backed sniff staging in nds_jni.cpp, whose fd is not a
 * regular file -- so the input's total size is unknown: out.total
 * stays 0, there is no progress total and no byte-count verification
 * (copy_loop only posts progress and only verifies when the expected
 * count is non-zero), and out.copied counts the prefix plus the rest
 * of the fd. The staged-file sniff downstream is what validates the
 * result. */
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
        ok = copy_file_detail::copy_loop(fd, dest, out, opts, 0,
                                         false, 0);
    }
    if (ok && opts.flush) ok = copy_file_detail::flush_dest(dest, out);
    out.ok = copy_file_detail::close_dest_checked(dest, ok, out);
    return out.ok;
}

inline bool copy_fd_to_fd(int in_fd, int out_fd, CopyOutcome &out,
                          const CopyOptions &opts = {}) {
    out = CopyOutcome{};
    if (in_fd < 0 || out_fd < 0) { out.error = EBADF; return false; }
    out.total = copy_file_detail::regular_size(in_fd);
    bool ok = copy_file_detail::copy_loop(in_fd, out_fd, out, opts, out.total,
                                          false, 0);
    if (ok && opts.flush) ok = copy_file_detail::flush_dest(out_fd, out);
    out.ok = ok;
    return ok;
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

/* Appends [start, start+len) of src_fd (pread; the source offset is
 * left alone) to out_fd sequentially. Accumulates into `out` instead
 * of resetting it: the caller zeroes it, presets out.total for
 * progress and the final byte count, calls this once per segment,
 * and finishes a regular final output with copy_flush_fd. Never
 * flushes itself. */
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

/* Flushes a finished final-output fd: fdatasync on a regular file,
 * nothing to do for a pipe. */
inline bool copy_flush_fd(int fd, CopyOutcome &out) {
    if (fd < 0) { out.error = EBADF; out.phase = CopyPhase::Flush; return false; }
    out.ok = copy_file_detail::flush_dest(fd, out);
    return out.ok;
}

/* One accurate line for a failed copy -- what stopped it, in which
 * phase, how far it got -- plus the remedy that matches that errno
 * in that phase. `dest_is_output` says whether the destination was
 * the caller's picked output (true) or a scratch staging file in
 * the app cache (false); read failures always blame the source,
 * never the destination. `sink` is the log.h Log interface. When
 * the total is unknown (0, a non-regular source) the line says how
 * many bytes were copied without an "of <total>" clause. */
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
    /* A flush failure with a full-disk errno is the same remedy as a
     * write failure with it: delayed allocation commonly surfaces
     * ENOSPC (or EFBIG on the picked output) only at fdatasync/close,
     * after every write succeeded into page cache. Other flush
     * errnos keep the generic flush text. */
    if (out.phase == CopyPhase::Flush &&
        !(out.error == ENOSPC ||
          (out.error == EFBIG && dest_is_output))) {
        sink.emit("The data was copied but could not be flushed to the "
                  "destination, so it may not have reached the storage.");
        return;
    }
    switch (out.error) {
        case ENOSPC:
            sink.emit(dest + " ran out of free storage. Free up space" +
                      std::string(dest_is_output
                          ? ", or pick an output on a drive with more room."
                          : " on internal storage (or clear the app cache) "
                            "and try again. The output you picked was not "
                            "written to yet."));
            break;
        case EFBIG:
            if (dest_is_output) {
                sink.emit(dest + " refused the file size (FAT32 cards cannot "
                        "hold files of 4 GiB or more). Pick internal storage "
                        "or an exFAT card instead.");
            } else {
                sink.emit(dest + " refused the file size. Try again.");
            }
            break;
        case EACCES:
        case EPERM:
            sink.emit(dest + " is no longer writable. " +
                      std::string(dest_is_output
                          ? "Pick the output again and allow write access."
                          : "Try again; if it keeps failing, clear the app "
                            "cache from Android settings and retry."));
            break;
        case EIO:
            sink.emit(dest + " reported an I/O error. Try again.");
            break;
        default:
            sink.emit(dest + " could not complete the copy. Try again.");
            break;
    }
}
