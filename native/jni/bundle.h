// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <string>
#include <thread>
#include <unordered_set>
#include <vector>
#include <sys/types.h>
#include <unistd.h>

#include "copy_file.h"
#include "io_util.h"

/* The Azahar ROM-bundle (.bcci/.bcxi/.bcia) tar core: an uncompressed
 * ustar archive read and written exactly the way Azahar's microtar
 * reader expects, so a bundle written here lists, selects and
 * registers there (and vice versa). Header-only and JNI-free like
 * copy_file.h, so the host proofs compile this file directly.
 *
 * Writer flavour (matching microtar's reader): name <= 99 bytes,
 * typeflag '0', mode/uid/gid pinned, mtime 0, octal size up to
 * 8589934591 then GNU base-256, checksum "%06o\0 " over the header
 * with the field as spaces, data zero-padded to a 512 multiple, and
 * two zero end blocks with no record-size padding. The ustar magic
 * is ours alone -- microtar's reader never checks it -- and buys
 * GNU tar/bsdtar/7-Zip compatibility for free; mode 0644 is pinned
 * where microtar writes 0664 (readers ignore the field).
 *
 * Lister rules mirror Azahar's TarArchiveImpl::GetFileList
 * (src/common/tar_file.cpp in the Azahar tree) point for point,
 * with one deliberate widening: only typeflag '0' entries (or the
 * pre-POSIX NUL typeflag, the same regular file in old tars) whose
 * name does not start with '.' are listed, and a bad checksum, an
 * out-of-bounds entry or a duplicate listed name rejects the whole
 * bundle -- but such entries are listed up to the stop below,
 * not just Azahar's first 50 (Azahar stops there when booting;
 * unpacking wants them all).
 * The walk therefore also reports whether there were more than 50
 * Azahar-visible entries (the note the caller shows beside the
 * full list), and lists every entry up to a high explicit cap
 * (BUNDLE_LIST_MAX_ENTRIES): retaining a crafted bundle's entries
 * without bound would grow on a few hundred megabytes of
 * zero-size headers, so past the cap the walk refuses as
 * TOO_MANY with nothing retained -- never a partial list passed
 * off as the whole bundle. The writer keeps bundles within what
 * Azahar's reader lists -- at most 49 entries plus the metadata
 * entry, where the reader stops at 50 -- so bundles this app
 * writes stay within what Azahar reads.
 *
 * Offset contract (the copy_file.h rule): bundle_write_fd reads
 * each entry fd sequentially from its current offset -- the caller
 * positions it at the entry start, and a pipe-backed SAF fd works
 * -- and writes the archive sequentially. bundle_list_fd is the
 * one exception: it preads, so its fd must be seekable, and it
 * leaves the fd offset alone. Neither function closes or flushes
 * an fd; a successful pack is finished by the caller with
 * copy_flush_fd. */

struct BundleListEntry {
    std::string name;
    uint64_t offset = 0;   // data start (header start + 512)
    uint64_t size = 0;
    char type = 0;         // raw typeflag byte
};

/* Return codes shared by the bundle core and the JNI layer. */
enum BundleRc : int {
    BUNDLE_OK = 0,
    BUNDLE_CANCELLED = 13,      // same value as the decrypt/NDS paths
    BUNDLE_NOT_BUNDLE = 30,     // first header does not parse as tar
    BUNDLE_CORRUPT = 31,        // bad checksum / truncated / duplicate names
    BUNDLE_OUT_OF_BOUNDS = 32,  // entry data runs past end of file
    BUNDLE_IO_ERROR = 34,       // read/write failure (see CopyOutcome)
    BUNDLE_BAD_NAME = 35,       // empty / >99 bytes / leading '.' / '/' '\\' / control / "metadata"
    BUNDLE_TOO_MANY = 36,       // writer: entries + metadata > 50;
                                // lister: more than the list cap
};

/* The lister's retained-entry cap (see its contract): far past
 * any bundle Azahar boots, far below an unbounded crafted tail.
 * Each retained entry is a <=99-byte name plus two numbers, so
 * the cap bounds the walk's memory at a few megabytes. */
inline constexpr size_t BUNDLE_LIST_MAX_ENTRIES = 10000;

/* Defined below (after bundle_detail); the detail entry helpers
 * call it, so it is declared here, ahead of the namespace. */
inline bool bundle_build_header(const std::string &name, uint64_t size,
                                uint8_t out[512]);

namespace bundle_detail {

inline bool bundle_checked_add(uint64_t a, uint64_t b, uint64_t &out) {
    out = a + b;
    return out >= a;
}

inline bool bundle_roundup512_checked(uint64_t n, uint64_t &out) {
    uint64_t rem = n % 512;
    if (rem == 0) {
        out = n;
        return true;
    }
    uint64_t pad = 512 - rem;
    if (n > UINT64_MAX - pad) return false;
    out = n + pad;
    return true;
}

/* The archive size with every addition checked: the writer refuses
 * (BUNDLE_IO_ERROR) instead of wrapping a forged size sum. */
inline bool bundle_archive_size_checked(
        const std::vector<uint64_t> &entry_sizes, uint64_t metadata_size,
        uint64_t &out) {
    uint64_t total = 0;
    auto add_block = [&](uint64_t size) {
        uint64_t padded = 0;
        if (!bundle_roundup512_checked(size, padded)) return false;
        if (!bundle_checked_add(total, 512, total)) return false;
        return bundle_checked_add(total, padded, total);
    };
    if (!add_block(metadata_size)) return false;
    for (uint64_t size : entry_sizes) {
        if (!add_block(size)) return false;
    }
    if (!bundle_checked_add(total, 1024, total)) return false;
    out = total;
    return true;
}

/* microtar's parse_octal, ported: leading spaces, octal digits, then
 * NUL or space; anything else (or an overflow) is unparseable. */
inline bool bundle_parse_octal(const uint8_t *field, size_t len,
                               uint64_t &out) {
    uint64_t value = 0;
    size_t i = 0;
    int digits = 0;
    while (i < len && field[i] == ' ') ++i;
    for (; i < len && field[i] >= '0' && field[i] <= '7'; ++i) {
        if (value > (UINT64_MAX >> 3)) return false;
        value = (value << 3) | (uint64_t)(field[i] - '0');
        ++digits;
    }
    if (!digits || (i < len && field[i] != '\0' && field[i] != ' ')) {
        return false;
    }
    out = value;
    return true;
}

inline uint32_t bundle_header_checksum(const uint8_t raw[512]) {
    uint32_t sum = 0;
    for (int i = 0; i < 512; ++i) {
        sum += (i >= 148 && i < 156) ? (uint32_t)' ' : raw[i];
    }
    return sum;
}

/* The one entry-name rule for the writer (the metadata entry's own
 * name is the one reserved word): 1..99 bytes, no leading '.' --
 * every reader skips dot entries, so the writer must never pack
 * one -- no '/', '\\', control byte or DEL (the path-safety subset
 * of Azahar's sanitise set; the full set, also :*?"<>|, is applied
 * by BundleNames.kt when entry names are built) -- and never
 * "metadata", which the writer itself emits first. */
inline bool bundle_valid_entry_name(const std::string &name) {
    if (name.empty() || name.size() > 99) return false;
    if (name[0] == '.') return false;
    if (name == "metadata") return false;
    for (unsigned char c : name) {
        if (c == '/' || c == '\\' || c < 0x20 || c == 0x7f) return false;
    }
    return true;
}

inline bool bundle_write_zero_pad(int out_fd, uint64_t pad,
                                  CopyOutcome &out,
                                  const CopyOptions &opts) {
    static const uint8_t zeros[512] = {};
    while (pad > 0) {
        size_t chunk = (size_t)std::min<uint64_t>(pad, sizeof(zeros));
        if (!copy_file_detail::write_all(out_fd, (const char *)zeros,
                                         chunk, out, opts)) {
            return false;
        }
        pad -= chunk;
    }
    return true;
}

inline void bundle_post_progress(const CopyOptions &opts,
                                 const CopyOutcome &out) {
    if (opts.progress && out.total > 0) {
        opts.progress((int)(out.copied * 100 / out.total));
    }
}

inline bool bundle_cancelled_now(const CopyOptions &opts,
                                 CopyOutcome &out) {
    if (opts.cancelled && opts.cancelled()) {
        out.cancelled = true;
        out.error = ECANCELED;
        return true;
    }
    return false;
}

/* The zero pad after an entry of `size` data bytes (false only on an
 * overflowing size or a write failure). */
inline bool bundle_write_entry_pad(int out_fd, uint64_t size,
                                   CopyOutcome &out,
                                   const CopyOptions &opts) {
    uint64_t padded = 0;
    if (!bundle_roundup512_checked(size, padded)) return false;
    uint64_t pad = padded - size;
    return pad == 0 || bundle_write_zero_pad(out_fd, pad, out, opts);
}

/* One entry from memory (the metadata entry): header, data, zero
 * pad, progress posted after the header and after the pad -- the
 * exact sequence bundle_write_fd has always written, shared with
 * the session writer below so both stay byte-identical. */
inline bool bundle_write_memory_entry(int out_fd, const std::string &name,
                                      const uint8_t *data,
                                      uint64_t size, CopyOutcome &out,
                                      const CopyOptions &opts) {
    uint8_t hdr[512];
    if (!bundle_build_header(name, size, hdr)) return false;
    if (!copy_file_detail::write_all(out_fd, (const char *)hdr, 512,
                                     out, opts)) {
        return false;
    }
    bundle_post_progress(opts, out);
    if (size > 0
        && !copy_file_detail::write_all(out_fd, (const char *)data,
                                        (size_t)size, out, opts)) {
        return false;
    }
    if (!bundle_write_entry_pad(out_fd, size, out, opts)) return false;
    bundle_post_progress(opts, out);
    return true;
}

/* One entry streamed from an fd (read sequentially from its current
 * offset, exactly `size` bytes): header, data, zero pad, progress
 * posted after the header, the data and the pad -- the exact
 * sequence bundle_write_fd has always written, shared with the
 * session writer below. */
inline bool bundle_write_fd_entry(int out_fd, int in_fd,
                                  const std::string &name, uint64_t size,
                                  CopyOutcome &out,
                                  const CopyOptions &opts) {
    uint8_t hdr[512];
    if (!bundle_build_header(name, size, hdr)) return false;
    if (!copy_file_detail::write_all(out_fd, (const char *)hdr, 512,
                                     out, opts)) {
        return false;
    }
    bundle_post_progress(opts, out);
    if (size > 0
        && !copy_file_detail::copy_loop(in_fd, out_fd, out, opts, size,
                                        false, 0)) {
        return false;
    }
    bundle_post_progress(opts, out);
    if (!bundle_write_entry_pad(out_fd, size, out, opts)) return false;
    bundle_post_progress(opts, out);
    return true;
}

} // namespace bundle_detail

/* n rounded up to a 512 multiple. Saturates at UINT64_MAX on
 * overflow; bundle_write_fd uses the checked form internally and
 * refuses before any arithmetic can wrap. */
inline uint64_t bundle_roundup512(uint64_t n) {
    uint64_t out = 0;
    return bundle_detail::bundle_roundup512_checked(n, out) ? out
                                                           : UINT64_MAX;
}

/* Exact archive size: metadata block + one block per entry + the
 * two zero end blocks. Saturates at UINT64_MAX on overflow (the
 * writer's checked sum refuses first). */
inline uint64_t bundle_archive_size(
        const std::vector<uint64_t> &entry_sizes, uint64_t metadata_size) {
    uint64_t out = 0;
    return bundle_detail::bundle_archive_size_checked(entry_sizes,
                                                       metadata_size, out)
        ? out : UINT64_MAX;
}

/* Builds one 512-byte ustar header. False iff the name does not fit
 * (empty, over 99 bytes, or carrying a NUL byte, which a reader
 * would silently truncate at). */
inline bool bundle_build_header(const std::string &name, uint64_t size,
                                uint8_t out[512]) {
    if (name.empty() || name.size() > 99) return false;
    if (name.find('\0') != std::string::npos) return false;
    memset(out, 0, 512);
    memcpy(out, name.data(), name.size());
    memcpy(out + 100, "0000644", 7);
    memcpy(out + 108, "0000000", 7);
    memcpy(out + 116, "0000000", 7);
    if (size > 8589934591ULL) {
        /* microtar's base-256 branch: marker byte, then the size
         * big-endian in the remaining 11 bytes. */
        out[124] = 0x80;
        uint64_t v = size;
        for (int i = 11; i >= 1; --i) {
            out[124 + i] = (uint8_t)(v & 0xFF);
            v >>= 8;
        }
    } else {
        char buf[16];
        snprintf(buf, sizeof(buf), "%011llo", (unsigned long long)size);
        memcpy(out + 124, buf, 11);
    }
    memcpy(out + 136, "00000000000", 11);
    out[156] = '0';
    memcpy(out + 257, "ustar", 5);   // byte 262 stays NUL
    memcpy(out + 263, "00", 2);
    memset(out + 148, ' ', 8);
    uint32_t sum = bundle_detail::bundle_header_checksum(out);
    char cbuf[16];
    snprintf(cbuf, sizeof(cbuf), "%06o", sum);
    memcpy(out + 148, cbuf, 6);
    out[154] = '\0';
    out[155] = ' ';
    return true;
}

/* Parses + checksum-verifies one header. is_end=true iff the
 * record ends the walk (checksum field starting with NUL, microtar's
 * ENULLRECORD). False on bad checksum or unparseable size. `out`
 * carries the name (bytes 0..99 up to the first NUL; a 100-byte name
 * with no NUL is used whole), the size and the raw typeflag; its
 * offset is set relative to this header (512, the data start) --
 * bundle_list_fd rewrites it to the absolute data start. */
inline bool bundle_parse_header(const uint8_t raw[512],
                                BundleListEntry &out, bool &is_end) {
    is_end = false;
    out = BundleListEntry{};
    if (raw[148] == '\0') {
        is_end = true;
        return true;
    }
    uint64_t stored = 0;
    if (!bundle_detail::bundle_parse_octal(raw + 148, 8, stored)) {
        return false;
    }
    if (stored != bundle_detail::bundle_header_checksum(raw)) {
        return false;
    }
    uint64_t size = 0;
    if (raw[124] & 0x80) {
        /* The 12-byte field holds 95 value bits (7 + 11x8); a
         * uint64_t keeps the low 64, so any value bit above them
         * (the first four field bytes) is unparseable rather than
         * silently wrapping, mirroring bundle_parse_octal. */
        if ((raw[124] & 0x7F) != 0 || raw[125] != 0 || raw[126] != 0
            || raw[127] != 0) {
            return false;
        }
        size = raw[124] & 0x7F;
        for (int i = 1; i < 12; ++i) {
            size = (size << 8) | raw[124 + i];
        }
    } else if (!bundle_detail::bundle_parse_octal(raw + 124, 12, size)) {
        return false;
    }
    size_t name_len = 0;
    while (name_len < 100 && raw[name_len] != '\0') ++name_len;
    out.name.assign((const char *)raw, name_len);
    out.offset = 512;
    out.size = size;
    out.type = (char)raw[156];
    return true;
}

/* Azahar GetFileList rules: walk headers from offset 0 with pread;
 * the first header unreadable, bad-checksum or an end record means
 * this is not a bundle at all (Azahar's Open/is-good test is the
 * first mtar_read_header succeeding); a bad checksum or a non-zero
 * trailing fragment later rejects the whole bundle as corrupt; an
 * entry whose data runs past file_size rejects it as out of bounds;
 * duplicate listed names reject it as corrupt. Only typeflag '0'
 * (or NUL, the pre-POSIX regular-file flag) entries not starting
 * with '.' are listed (skipped entries still
 * advance the walk), and every one of them is listed; on success
 * *more_than_50 reports whether there were more than 50 of them
 * (the number Azahar would stop at). The walk stops the moment
 * entry is listed, up to BUNDLE_LIST_MAX_ENTRIES: past the cap
 * the walk refuses TOO_MANY (list cleared) instead of retaining
 * an unbounded crafted tail or returning a partial list as
 * clean -- the whole tail is validated either way, so a corrupt
 * header past the 50th entry still rejects the bundle. The
 * walk ends OK only at a
 * checksum-NUL end record (microtar's ENULLRECORD: any block whose
 * checksum field starts with NUL, whatever the other bytes): EOF
 * (or a short trailing fragment) before one is a failed header
 * read in Azahar (mtar_read_header short-reads) and rejects the
 * bundle as corrupt. On any error `listed` is cleared,
 * as Azahar's Fail() clears its list. *fd must be seekable.
 * A header read that fails outright is the one exception to
 * the short-read verdicts above: pread_full leaves errno set
 * on a genuine read failure and 0 on a clean EOF, so an
 * errno-set failure rejects as BUNDLE_IO_ERROR however far
 * the walk got -- bytes that could not be got at all settle
 * nothing about the bundle, and the layers above must not
 * read a dead provider as a corrupt or not-a-bundle file.
 * `cancelled`, when given, stops the walk with BUNDLE_CANCELLED
 * (listed cleared) whenever it fires: polled at every walk step
 * and inside each header read, which runs poll-sliced over a
 * non-blocking fd (flags restored on every exit) so a stalled
 * provider cannot park the walk past Stop under the caller's
 * process mutex; without a token the plain blocking pread keeps
 * its old behaviour. */
inline int bundle_list_fd(int fd, uint64_t file_size,
                          std::vector<BundleListEntry> &listed,
                          bool &more_than_50,
                          const std::function<bool()> &cancelled = nullptr) {
    listed.clear();
    more_than_50 = false;
    if (fd < 0) return BUNDLE_IO_ERROR;
    /* With a token the header reads below must be genuinely
     * non-blocking for the walk's duration (copy_file.h's
     * copy_loop guard shape): the sliced preads are otherwise
     * plain blocking calls that park past Stop in the provider.
     * The guard restores the fd's flags on every exit; regular
     * files ignore O_NONBLOCK, and an fd already non-blocking
     * keeps its mode. */
    copy_file_detail::FdFlagsGuard flags_guard;
    if (cancelled) {
        int flags = fcntl(fd, F_GETFL, 0);
        if (flags >= 0 && (flags & O_NONBLOCK) == 0
            && fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0) {
            flags_guard.fd = fd;
            flags_guard.flags = flags;
            flags_guard.active = true;
        }
    }
    std::unordered_set<std::string> seen;
    uint64_t offset = 0;
    bool first = true;
    for (;;) {
        if (cancelled && cancelled()) {
            listed.clear();
            return BUNDLE_CANCELLED;
        }
        if (offset > file_size) {
            listed.clear();
            return BUNDLE_OUT_OF_BOUNDS;
        }
        uint64_t remaining = file_size - offset;
        if (remaining < 512) {
            if (first) {
                /* No complete first header: not a tar at all. */
                listed.clear();
                return BUNDLE_NOT_BUNDLE;
            }
            /* EOF or a short fragment before an end record: Azahar's
             * header read short-reads and its GetFileList fails, so
             * the bundle is corrupt however clean the fragment. */
            listed.clear();
            return BUNDLE_CORRUPT;
        }
        uint8_t raw[512];
        if (cancelled) {
            /* Poll-sliced header read (copy_file.h's copy_loop
             * shape): a plain blocking pread parks past Stop
             * inside one header on a stalled proxy-regular fd
             * under the caller's process mutex, however often the
             * loop top polls. wait_ready polls the token on every
             * iteration; an EAGAIN after its ready answer sleeps
             * briefly so a ready-at-once fd cannot busy-spin here
             * (copy_file.h's EAGAIN backoff). A fired token settles
             * BUNDLE_CANCELLED; a genuine read failure settles
             * BUNDLE_IO_ERROR (the contract exception above); a
             * clean EOF short read keeps the plain pread_full
             * failure shape below. */
            CopyOptions wait_opts;
            wait_opts.cancelled = cancelled;
            size_t got = 0;
            bool header_cancelled = false;
            bool header_failed = false;
            /* The failure's own errno word, captured where the
             * read fails (wait_ready's poll errno, or pread's --
             * 0 on a clean EOF): anything else can overwrite
             * errno before the settle below reads it. */
            int header_errno = 0;
            while (got < sizeof(raw)) {
                if (cancelled()) {
                    header_cancelled = true;
                    break;
                }
                CopyOutcome wait_out;
                if (!copy_file_detail::wait_ready(fd, POLLIN, wait_opts,
                                                  wait_out,
                                                  CopyPhase::Read)) {
                    header_cancelled = wait_out.cancelled;
                    header_failed = !header_cancelled;
                    if (header_failed) header_errno = wait_out.error;
                    break;
                }
                ssize_t r = pread(fd, raw + got, sizeof(raw) - got,
                                  (off_t)(offset + got));
                if (r < 0 && errno == EINTR) continue;
                if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                    std::this_thread::sleep_for(
                        std::chrono::milliseconds(10));
                    continue;
                }
                if (r <= 0) {
                    header_failed = true;
                    /* A genuine failure's errno; a clean EOF
                     * (r == 0) reports none, as pread_full's
                     * short read does. */
                    header_errno = r < 0 ? errno : 0;
                    break;
                }
                got += (size_t)r;
            }
            if (header_cancelled) {
                listed.clear();
                return BUNDLE_CANCELLED;
            }
            if (header_failed || got < sizeof(raw)) {
                listed.clear();
                if (header_errno != 0) {
                    return BUNDLE_IO_ERROR;
                }
                return first ? BUNDLE_NOT_BUNDLE : BUNDLE_CORRUPT;
            }
        } else if (!pread_full(fd, raw, sizeof(raw), offset)) {
            /* Errno is pread_full's own failure word (set on a
             * genuine read failure, cleared on a clean EOF
             * short read): capture it before anything else
             * can overwrite it. */
            const int read_errno = errno;
            listed.clear();
            if (read_errno != 0) {
                return BUNDLE_IO_ERROR;
            }
            return first ? BUNDLE_NOT_BUNDLE : BUNDLE_CORRUPT;
        }
        BundleListEntry entry;
        bool is_end = false;
        if (!bundle_parse_header(raw, entry, is_end)) {
            listed.clear();
            return first ? BUNDLE_NOT_BUNDLE : BUNDLE_CORRUPT;
        }
        if (is_end) {
            /* An end record before any entry is an empty archive,
             * which Azahar's Open test (first read succeeds) also
             * refuses as a bundle. */
            if (first) {
                listed.clear();
                return BUNDLE_NOT_BUNDLE;
            }
            break;
        }
        first = false;
        uint64_t data_start = offset + 512;
        if (entry.size > file_size - data_start) {
            listed.clear();
            return BUNDLE_OUT_OF_BOUNDS;
        }
        bool listed_entry = (entry.type == '0' || entry.type == '\0')
            && (entry.name.empty() || entry.name[0] != '.');
        if (listed_entry) {
            if (!seen.insert(entry.name).second) {
                listed.clear();
                return BUNDLE_CORRUPT;
            }
            entry.offset = data_start;
            listed.push_back(entry);
            if (listed.size() > BUNDLE_LIST_MAX_ENTRIES) {
                /* Past the list cap (see the contract above):
                 * refuse the whole list, never a partial one. */
                listed.clear();
                return BUNDLE_TOO_MANY;
            }
        }
        uint64_t padded = 0;
        if (!bundle_detail::bundle_roundup512_checked(entry.size, padded)) {
            listed.clear();
            return BUNDLE_OUT_OF_BOUNDS;
        }
        if (padded > file_size - data_start) {
            /* The data fits but its zero padding runs past EOF:
             * the next header read would fail, so Azahar rejects
             * the whole list here too. */
            listed.clear();
            return BUNDLE_CORRUPT;
        }
        offset = data_start + padded;
    }
    more_than_50 = listed.size() > 50;
    return BUNDLE_OK;
}

struct BundleWriteEntry {
    std::string name;
    uint64_t size = 0;
    int fd = -1;   // positioned at entry start; read sequentially
};

/* Validates everything before writing a byte (1..49 entries so the
 * metadata entry keeps the total within what Azahar's reader
 * lists, the name rules above, no duplicate names, every entry fd
 * open, no size-sum overflow),
 * then writes the metadata entry ("metadata", metadata_size bytes
 * from the caller's buffer, empty only when metadata_size is 0),
 * each entry streamed from its fd with copy_loop (which fails
 * unless exactly `size` bytes arrive -- a 0-byte entry writes no
 * data), the zero padding, and two zero end blocks. Cancel is
 * polled inside every write (header, data, pad, finish -- the
 * pipe-backed ones through copy_file.h's poll slices) and between
 * entries here.
 * out.total must be preset to bundle_archive_size(sizes,
 * metadata_size); out.copied accumulates header+data+pad bytes so
 * progress is exact. opts.flush is the caller's business (the JNI
 * layer calls copy_flush_fd after success); this function never
 * flushes or closes an fd. */
inline int bundle_write_fd(int out_fd, const uint8_t *metadata,
                           size_t metadata_size,
                           const std::vector<BundleWriteEntry> &entries,
                           CopyOutcome &out, const CopyOptions &opts) {
    if (out_fd < 0 || (metadata_size > 0 && !metadata)) {
        return BUNDLE_IO_ERROR;
    }
    if (entries.empty() || entries.size() > 49) return BUNDLE_TOO_MANY;
    {
        std::unordered_set<std::string> seen;
        for (const BundleWriteEntry &e : entries) {
            if (e.fd < 0) return BUNDLE_IO_ERROR;
            if (!bundle_detail::bundle_valid_entry_name(e.name)) {
                return BUNDLE_BAD_NAME;
            }
            if (!seen.insert(e.name).second) return BUNDLE_BAD_NAME;
        }
    }
    {
        std::vector<uint64_t> sizes;
        sizes.reserve(entries.size());
        for (const BundleWriteEntry &e : entries) sizes.push_back(e.size);
        uint64_t total = 0;
        if (!bundle_detail::bundle_archive_size_checked(sizes,
                                                        metadata_size,
                                                        total)) {
            return BUNDLE_IO_ERROR;
        }
    }
    auto fail_copy = [&]() -> int {
        return out.cancelled ? BUNDLE_CANCELLED : BUNDLE_IO_ERROR;
    };
    if (bundle_detail::bundle_cancelled_now(opts, out)) {
        return BUNDLE_CANCELLED;
    }
    /* The metadata entry first, like Azahar's CreateTarFile. */
    if (!bundle_detail::bundle_write_memory_entry(
            out_fd, "metadata", metadata, metadata_size, out, opts)) {
        return fail_copy();
    }
    for (const BundleWriteEntry &e : entries) {
        if (bundle_detail::bundle_cancelled_now(opts, out)) {
            return BUNDLE_CANCELLED;
        }
        if (!bundle_detail::bundle_write_fd_entry(out_fd, e.fd, e.name,
                                                  e.size, out, opts)) {
            return fail_copy();
        }
    }
    if (bundle_detail::bundle_cancelled_now(opts, out)) {
        return BUNDLE_CANCELLED;
    }
    static const uint8_t zeros[1024] = {};
    if (!copy_file_detail::write_all(out_fd, (const char *)zeros,
                                     sizeof(zeros), out, opts)) {
        return fail_copy();
    }
    bundle_detail::bundle_post_progress(opts, out);
    out.ok = true;
    return BUNDLE_OK;
}

/* The session writer: the same archive written one step per call so
 * the caller can interleave the entries' production with the write
 * -- decrypt (or stage) part 1, append it, delete its temp, then
 * part 2 -- instead of decrypting every part into a standing temp
 * first. The caller owns the output fd across the whole session
 * (opened once, truncated by the caller), writes sequentially from
 * its current offset, and calls, in order: bundle_begin_fd (the
 * metadata entry), then per entry either bundle_append_fd_entry
 * (header + data streamed from an fd + pad; the entry is already
 * produced) or, on a seekable output, the placeholder trio --
 * bundle_write_placeholder_header, the entry's bytes written
 * straight to the fd at the offset right after it (by the decrypt
 * pipeline's own sequential copy-out, or by any sequential writer),
 * bundle_patch_header_fd over the placeholder with the measured
 * size, bundle_write_entry_pad_fd -- and finally bundle_finish_fd
 * (the two zero end blocks). Every step writes byte-identical
 * tar to bundle_write_fd over the same entries-metadata data in
 * the same order. Nothing here flushes or closes an fd; a
 * successful session is finished by the caller with
 * copy_flush_fd, exactly like bundle_write_fd. out.total must be
 * preset by the caller (the whole archive size, as for
 * bundle_write_fd) when progress is wanted; out.copied accumulates
 * across the steps of one session, so progress stays exact. */

/* Writes the metadata entry ("metadata", metadata_size bytes from
 * the caller's buffer, empty only when metadata_size is 0). */
inline int bundle_begin_fd(int out_fd, const uint8_t *metadata,
                           size_t metadata_size, CopyOutcome &out,
                           const CopyOptions &opts) {
    if (out_fd < 0 || (metadata_size > 0 && !metadata)) {
        return BUNDLE_IO_ERROR;
    }
    if (bundle_detail::bundle_cancelled_now(opts, out)) {
        return BUNDLE_CANCELLED;
    }
    if (!bundle_detail::bundle_write_memory_entry(
            out_fd, "metadata", metadata, metadata_size, out, opts)) {
        return out.cancelled ? BUNDLE_CANCELLED : BUNDLE_IO_ERROR;
    }
    return BUNDLE_OK;
}

/* Appends one entry whose bytes are already produced: header,
 * `size` bytes streamed from in_fd (read sequentially from its
 * current offset; a short read fails), zero pad. */
inline int bundle_append_fd_entry(int out_fd, int in_fd,
                                  const std::string &name, uint64_t size,
                                  CopyOutcome &out,
                                  const CopyOptions &opts) {
    if (out_fd < 0 || in_fd < 0) return BUNDLE_IO_ERROR;
    if (!bundle_detail::bundle_valid_entry_name(name)) {
        return BUNDLE_BAD_NAME;
    }
    if (bundle_detail::bundle_cancelled_now(opts, out)) {
        return BUNDLE_CANCELLED;
    }
    if (!bundle_detail::bundle_write_fd_entry(out_fd, in_fd, name, size,
                                              out, opts)) {
        return out.cancelled ? BUNDLE_CANCELLED : BUNDLE_IO_ERROR;
    }
    return BUNDLE_OK;
}

/* Writes the 512 zero bytes a later bundle_patch_header_fd
 * overwrites with the real header, once the produced size is
 * known. The caller then writes the entry's data sequentially
 * right after it (the fd offset sits at the data start) -- e.g. by
 * running the decrypt pipeline with this fd as its output. Needs
 * a seekable output fd (bundle_patch_header_fd pwrites); on a
 * non-seekable fd use bundle_append_fd_entry instead. */
inline int bundle_write_placeholder_header(int out_fd, CopyOutcome &out,
                                           const CopyOptions &opts) {
    if (out_fd < 0) return BUNDLE_IO_ERROR;
    if (bundle_detail::bundle_cancelled_now(opts, out)) {
        return BUNDLE_CANCELLED;
    }
    if (!bundle_detail::bundle_write_zero_pad(out_fd, 512, out, opts)) {
        return out.cancelled ? BUNDLE_CANCELLED : BUNDLE_IO_ERROR;
    }
    return BUNDLE_OK;
}

/* Overwrites the placeholder at header_offset with the real entry
 * header for `size` produced bytes (the exact bytes
 * bundle_build_header makes; bundle_write_fd writes them before
 * the data instead). Refuses (BUNDLE_IO_ERROR) unless the fd
 * already holds the placeholder -- file size at least
 * header_offset + 512 -- so a patched archive can never gain a
 * hole; an invalid entry name refuses as BUNDLE_BAD_NAME, the
 * append path's verdict (bundle_append_fd_entry), so the caller
 * surfaces the name refusal instead of a generic IO error.
 * pwrite leaves the fd offset untouched, so the caller keeps
 * writing sequentially right after the data. */
inline int bundle_patch_header_fd(int out_fd, uint64_t header_offset,
                                  const std::string &name,
                                  uint64_t size) {
    if (out_fd < 0) return BUNDLE_IO_ERROR;
    if (!bundle_detail::bundle_valid_entry_name(name)) {
        return BUNDLE_BAD_NAME;
    }
    struct stat st;
    if (fstat(out_fd, &st) != 0 || st.st_size < 0
        || (uint64_t)st.st_size < header_offset + 512) {
        return BUNDLE_IO_ERROR;
    }
    uint8_t hdr[512];
    if (!bundle_build_header(name, size, hdr)) return BUNDLE_BAD_NAME;
    size_t done = 0;
    while (done < sizeof(hdr)) {
        ssize_t n = pwrite(out_fd, hdr + done, sizeof(hdr) - done,
                           (off_t)(header_offset + done));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return BUNDLE_IO_ERROR;
        done += (size_t)n;
    }
    return BUNDLE_OK;
}

/* The zero pad after an entry of `size` data bytes written
 * straight to the fd (the placeholder trio's last step; the
 * append path pads inside bundle_append_fd_entry instead). */
inline int bundle_write_entry_pad_fd(int out_fd, uint64_t size,
                                     CopyOutcome &out,
                                     const CopyOptions &opts) {
    if (out_fd < 0) return BUNDLE_IO_ERROR;
    if (bundle_detail::bundle_cancelled_now(opts, out)) {
        return BUNDLE_CANCELLED;
    }
    if (!bundle_detail::bundle_write_entry_pad(out_fd, size, out, opts)) {
        return out.cancelled ? BUNDLE_CANCELLED : BUNDLE_IO_ERROR;
    }
    bundle_detail::bundle_post_progress(opts, out);
    return BUNDLE_OK;
}

/* The two zero end blocks that close the archive. */
inline int bundle_finish_fd(int out_fd, CopyOutcome &out,
                            const CopyOptions &opts) {
    if (out_fd < 0) return BUNDLE_IO_ERROR;
    if (bundle_detail::bundle_cancelled_now(opts, out)) {
        return BUNDLE_CANCELLED;
    }
    static const uint8_t zeros[1024] = {};
    if (!copy_file_detail::write_all(out_fd, (const char *)zeros,
                                     sizeof(zeros), out, opts)) {
        return out.cancelled ? BUNDLE_CANCELLED : BUNDLE_IO_ERROR;
    }
    bundle_detail::bundle_post_progress(opts, out);
    out.ok = true;
    return BUNDLE_OK;
}
