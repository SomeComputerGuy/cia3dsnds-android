/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <functional>
#include <memory>
#include <poll.h>
#include <string>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <thread>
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
 * truncating the destination, as does a non-regular source whose
 * caller supplied its reported size as the expected count
 * (copy_fd_to_path's `expected`). The *_to_path staging copies are
 * additionally capped at the destination volume's measured free
 * space (near the reported size when one is known), so a
 * non-regular source that streams past every known size stops at
 * the cap instead of filling the volume. `flush` in CopyOptions asks for an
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
 * caller's total_hint when one was given, else 0; total_hint is
 * only the progress denominator -- the count a non-regular source
 * is verified against is copy_fd_to_path's separate `expected`,
 * which the stage-then-trust callers pass as that same reported
 * size; range copies accumulate into an outcome the caller
 * presets).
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
 * stalled (the poll slices in copy_loop/write_all), and
 * `has_max_bytes` caps how many bytes this copy may write: a chunk
 * that would take the copy past `max_bytes` is refused before it is
 * written, so a non-regular source that streams past every size its
 * caller knows stops at the cap instead of filling the destination
 * volume. The refusal's shape follows where the cap came from
 * (`max_bytes_from_reported`): a cap brought down to near the
 * reported source size (below the measured free space) refuses as
 * an EIO read error -- the source streamed past the size it
 * reported, the same verdict copy_loop's end-of-stream count check
 * gives a shorter overrun -- while a free-space or caller-set cap
 * refuses as an ENOSPC write error. The *_to_path staging helpers
 * set the cap themselves (see staging_cap_bytes below); max_bytes is
 * counted over this copy's own bytes, exactly like copy_loop's
 * expected count, so a caller that already wrote a prefix passes the
 * remaining allowance. */
struct CopyOptions {
    bool flush = false;
    std::function<void(int)> progress;
    std::function<bool()> cancelled;
    bool has_max_bytes = false;
    uint64_t max_bytes = 0;
    /* True when max_bytes was brought down to near a reported
     * source size by staging_cap_bytes (strictly below the measured
     * free space), so a refusal at the cap blames the source stream,
     * not the destination volume. Caller-set caps leave it false. */
    bool max_bytes_from_reported = false;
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
        /* Poll the cancel token on every iteration, ready or not:
         * a provider that persistently polls ready while read() or
         * write() answers EAGAIN loops straight back here
         * (copy_loop's and write_all's EAGAIN retries), so checking
         * the token only on a timeout slice would busy-spin past
         * Stop forever with the process mutex held. Checking before
         * the ready return settles such a retry as cancelled within
         * one iteration. */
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
            && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            /* A ready-at-once fd (a FUSE proxy polls ready while
             * write answers EAGAIN) loops straight back to
             * wait_ready, which returns at once -- sleep briefly
             * so the retry cannot busy-spin a core under
             * g_process_mutex until bytes move or the user
             * cancels (Stop is still heard within one slice). */
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
            continue;
        }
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
    /* A copy with a cancel hook polls cancel-aware between chunks
     * below, so its source runs non-blocking for the copy's duration
     * (the guard restores the flags on every exit, write_all's dest
     * pattern): a plain blocking pread or read on an appfuse proxy
     * fd -- S_ISREG, so it reaches this code -- parks past Stop
     * under g_process_mutex, and the loop-top check above is only
     * reached once a read returns. The sequential branch's poll
     * alone does not save it: poll on a proxy-regular fd returns
     * ready at once (regular-file semantics), so the blocking read
     * after it is the one that parks in the daemon; non-blocking,
     * that read answers EAGAIN and the branch loops back to its
     * cancel-aware wait. Regular files ignore O_NONBLOCK and read
     * straight through; an fd already non-blocking keeps its mode. */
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
        if (use_pread && opts.cancelled) {
            /* Poll-sliced pread (the sequential branch's shape): wait
             * cancel-aware, then one pread; an EAGAIN after a ready
             * poll (a spurious ready on a FUSE fd) loops back to the
             * wait instead of failing the copy. Without a cancel hook
             * the plain blocking pread below keeps its old behaviour. */
            for (;;) {
                if (!wait_ready(in_fd, POLLIN, opts, out, CopyPhase::Read)) {
                    return false;
                }
                do {
                    n = pread(in_fd, buf.get(), want,
                              (off_t)(range_start + range_off));
                } while (n < 0 && errno == EINTR);
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                    /* Ready-at-once spin guard, as in write_all:
                     * sleep briefly before looping back to the
                     * (immediately satisfied) wait. */
                    std::this_thread::sleep_for(
                        std::chrono::milliseconds(10));
                    continue;
                }
                break;
            }
        } else if (use_pread) {
            do {
                n = pread(in_fd, buf.get(), want,
                          (off_t)(range_start + range_off));
            } while (n < 0 && errno == EINTR);
        } else if (opts.cancelled) {
            /* Sequential read: wait cancel-aware so a stalled pipe
             * provider (no bytes, no EOF) cannot hold the job past
             * Stop -- the loop-top check above is only reached once
             * a read returns. (Range copies poll-slice the same way
             * above.) A non-blocking source (or a spurious POLLIN
             * on a FUSE fd) can still answer EAGAIN after the wait
             * said ready; loop back to the wait instead of failing
             * the copy, mirroring write_all's EAGAIN handling. */
            for (;;) {
                if (!wait_ready(in_fd, POLLIN, opts, out, CopyPhase::Read)) {
                    return false;
                }
                do {
                    n = read(in_fd, buf.get(), want);
                } while (n < 0 && errno == EINTR);
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                    /* Ready-at-once spin guard, as in write_all. */
                    std::this_thread::sleep_for(
                        std::chrono::milliseconds(10));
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
        if (opts.has_max_bytes) {
            /* Refuse the chunk that crosses the cap before writing
             * it: a write past the measured free space would fail
             * ENOSPC inside write_all anyway, and a source streaming
             * past its reported size stops here, at the cap, instead
             * of after the volume filled. Which cap bound the copy
             * decides the blame: a reported-size cap (below the
             * measured free space) means the source streamed past
             * the size it reported, so the refusal takes the same
             * EIO/read shape as the end-of-stream count mismatch
             * below -- the remedy is re-picking the input, not
             * freeing space that is not short; only a free-space (or
             * caller-set) cap is a write-side ENOSPC. The subtraction
             * form keeps the comparison overflow-free at any copied
             * count. */
            uint64_t already = out.copied - start_copied;
            if (already > opts.max_bytes
                || (uint64_t)n > opts.max_bytes - already) {
                if (opts.max_bytes_from_reported) {
                    out.error = EIO;
                    out.phase = CopyPhase::Read;
                } else {
                    out.error = ENOSPC;
                    out.phase = CopyPhase::Write;
                }
                return false;
            }
        }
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

/* Free bytes on the volume holding path (f_bavail blocks, so an
 * unprivileged app's own share), walking up to the nearest existing
 * ancestor when path itself does not exist yet -- the staging
 * helpers measure before creating the destination file, whose parent
 * work dir always exists. 0 when no ancestor stats: unmeasured, and
 * the caller then sets no cap, leaving the write's own ENOSPC as the
 * backstop (the destinations here are app-cache files, where statvfs
 * on the parent cannot realistically fail). */
inline uint64_t path_free_bytes(const std::string &path) {
    std::string p = path;
    for (;;) {
        struct statvfs vfs;
        if (statvfs(p.c_str(), &vfs) == 0) {
            uint64_t block = (uint64_t)vfs.f_frsize;
            uint64_t blocks = (uint64_t)vfs.f_bavail;
            if (block != 0 && blocks > UINT64_MAX / block) return UINT64_MAX;
            return blocks * block;
        }
        std::string::size_type slash = p.find_last_of('/');
        if (slash == std::string::npos) return 0;
        if (slash == 0) {
            if (p.size() == 1) return 0;
            p = "/";
        } else p.resize(slash);
    }
}

/* The byte cap for a staging copy to path: the volume's measured
 * free bytes, brought down to near the reported source size (plus
 * 1 MiB of slack for a report that rounds or stales a little) when
 * one is known -- a provider that reports 1 KiB and streams
 * gigabytes then refuses after ~1 MiB instead of filling the cache
 * volume, where an unreported size keeps the whole free-space cap.
 * Mirrors copyArchiveStage's capBytes (util/Archives.kt). 0 (no cap)
 * when the free space could not be measured. *from_reported says
 * whether the returned cap is that near-reported bound (strictly
 * below the measured free space), which is what copy_loop's cap
 * refusal uses to blame the source stream instead of the volume;
 * at an exact tie the free-space bound is reported, since the
 * crossing chunk exhausts either measure. */
inline uint64_t staging_cap_bytes(const std::string &path, uint64_t reported,
                                  bool &from_reported) {
    from_reported = false;
    uint64_t free_bytes = path_free_bytes(path);
    if (free_bytes == 0) return 0;
    if (reported == 0) return free_bytes;
    constexpr uint64_t kSlack = 1024 * 1024;
    uint64_t near_reported = reported > UINT64_MAX - kSlack
                                 ? UINT64_MAX
                                 : reported + kSlack;
    if (near_reported < free_bytes) {
        from_reported = true;
        return near_reported;
    }
    return free_bytes;
}

/* Sets the staging cap on opts unless the caller already set one:
 * the caller's explicit cap wins, the measured one is the default. */
inline void apply_staging_cap(const std::string &path, uint64_t reported,
                              CopyOptions &opts) {
    if (opts.has_max_bytes) return;
    bool from_reported = false;
    uint64_t cap = staging_cap_bytes(path, reported, from_reported);
    if (cap != 0) {
        opts.has_max_bytes = true;
        opts.max_bytes = cap;
        opts.max_bytes_from_reported = from_reported;
    }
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
    /* An EINTR close has already released the fd on Linux: the copy
     * completed and the descriptor is gone whatever the signal did,
     * and retrying close could close an unrelated fd that reused
     * the number. Not a flush failure. */
    if (errno == EINTR) return ok;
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
 * regular size, so progress has a denominator. `expected` is that
 * same reported size passed as the count copy_loop verifies the
 * streamed bytes against when the source is not a regular file --
 * the stage-then-trust callers (nds_jni.cpp's pipe staging) hand it
 * over so a provider that ends its stream early fails as a read
 * error instead of staging a truncated file under a success verdict;
 * callers with no trustworthy reported size leave it 0 and keep the
 * old unverified behaviour, the progress percentage clamped at 100
 * in copy_loop in case the hint undershoots. A regular source always
 * verifies against its fstat size, whatever either argument says.
 * Either way the copy is capped at the destination volume's measured
 * free space, brought down to near the reported/expected size when
 * one is known (staging_cap_bytes), unless opts already carries a
 * cap: these *_to_path copies stage into the app cache, where an
 * endless non-regular stream must stop at the cap, not at ENOSPC
 * with the volume full. */
inline bool copy_fd_to_path(int fd, const std::string &path, CopyOutcome &out,
                            const CopyOptions &opts = {},
                            uint64_t total_hint = 0, uint64_t expected = 0) {
    out = CopyOutcome{};
    if (fd < 0) { out.error = EBADF; return false; }
    uint64_t regular = copy_file_detail::regular_size(fd);
    uint64_t want = regular != 0 ? regular : expected;
    out.total = want != 0 ? want : total_hint;
    CopyOptions local_opts = opts;
    copy_file_detail::apply_staging_cap(path, want != 0 ? want : total_hint,
                                        local_opts);
    int dest = copy_file_detail::open_dest(path, out);
    if (dest < 0) return false;
    bool ok = copy_file_detail::copy_loop(fd, dest, out, local_opts, want,
                                          false, 0);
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
 * stays 0, there is no progress total and no expected-count
 * verification (copy_loop only verifies a non-zero expected count),
 * and out.copied counts the prefix plus the rest of the fd. The
 * staged-file sniff downstream is what validates the result. The
 * copy is still capped (opts' cap when the caller set one, else the
 * destination volume's measured free space), the prefix counting
 * against it, so an endless provider stream stops at the cap instead
 * of filling the cache volume. */
inline bool copy_prefix_then_fd_to_path(int fd, const uint8_t *prefix,
                                        size_t prefix_len,
                                        const std::string &path,
                                        CopyOutcome &out,
                                        const CopyOptions &opts = {}) {
    out = CopyOutcome{};
    if (fd < 0) { out.error = EBADF; return false; }
    CopyOptions local_opts = opts;
    if (!local_opts.has_max_bytes) {
        copy_file_detail::apply_staging_cap(path, 0, local_opts);
    }
    if (local_opts.has_max_bytes
        && (uint64_t)prefix_len > local_opts.max_bytes) {
        out.error = ENOSPC;
        out.phase = CopyPhase::Write;
        return false;
    }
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
        /* The loop counts only its own bytes against the cap, so it
         * gets what is left of the allowance after the prefix. */
        if (local_opts.has_max_bytes) {
            local_opts.max_bytes -= (uint64_t)prefix_len;
        }
        ok = copy_file_detail::copy_loop(fd, dest, out, local_opts, 0,
                                         false, 0);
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
