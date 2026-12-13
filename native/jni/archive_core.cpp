// SPDX-License-Identifier: GPL-3.0-only
#include "archive_core.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <memory>
#include <time.h>

#include <fcntl.h>
#include <poll.h>
#include <sys/stat.h>
#include <unistd.h>

#include "archive.h"
#include "archive_entry.h"
#include "copy_file.h"

extern "C" uint64_t cia3ds_archive_memlimit_bytes(void);

uint64_t archive_default_mem_limit() {
    long pages = sysconf(_SC_PHYS_PAGES);
    long pageSize = sysconf(_SC_PAGE_SIZE);
    if (pages <= 0 || pageSize <= 0) return uint64_t(128) * 1024 * 1024;
    uint64_t bytes = (uint64_t)pages * (uint64_t)pageSize / 4;
    const uint64_t cap = uint64_t(512) * 1024 * 1024;
    if (bytes > cap) bytes = cap;
    return bytes;
}

namespace {

bool contains(const std::string &text, const char *needle) {
    return text.find(needle) != std::string::npos;
}

std::string lowered(const std::string &text) {
    std::string out = text;
    for (char &c : out) {
        if (c >= 'A' && c <= 'Z') c = char(c - 'A' + 'a');
    }
    return out;
}

struct Poller {
    ArchiveCallbacks &cb;
    int64_t total = 0;
    int64_t sincePoll = 0;
    bool add(int64_t n) {
        total += n;
        sincePoll += n;
        if (sincePoll >= 1024 * 1024) {
            sincePoll = 0;
            if (!cb.keepGoing(total)) return false;
        }
        return true;
    }
    bool poll() { return cb.keepGoing(total); }
};

ssize_t read_streaming(int fd, char *buf, size_t request,
                       Poller *poller) {
    copy_file_detail::FdFlagsGuard flags_guard;
    if (poller != nullptr) {
        int flags = fcntl(fd, F_GETFL, 0);
        if (flags >= 0 && (flags & O_NONBLOCK) == 0
            && fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0) {
            flags_guard.fd = fd;
            flags_guard.flags = flags;
            flags_guard.active = true;
        }
    }
    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = POLLIN;
    for (;;) {
        pfd.revents = 0;
        int ready;
        do {
            ready = poll(&pfd, 1, poller != nullptr ? 100 : -1);
        } while (ready < 0 && errno == EINTR);
        if (ready < 0) return -1;
        if (ready > 0 && (pfd.revents & POLLNVAL) != 0) {
            errno = EBADF;
            return -1;
        }
        if (poller != nullptr && !poller->poll()) return -2;
        if (ready > 0 &&
            (pfd.revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            ssize_t n = read(fd, buf,
                             std::min<size_t>(request, 64 * 1024));
            if (n < 0 && (errno == EINTR || errno == EAGAIN ||
                          errno == EWOULDBLOCK)) {
                if (errno != EINTR) {
                    struct timespec nap{0, 1000000L};
                    nanosleep(&nap, nullptr);
                }
                continue;
            }
            return n;
        }
    }
}

struct FdSource {
    int fd = -1;
    bool seekable = false;
    std::vector<uint8_t> pushback;
    size_t pushbackPos = 0;
    std::unique_ptr<char[]> buffer;
    int64_t fdOffset = 0;
    int64_t advisedOffset = 0;
    int64_t startOffset = 0;
    Poller *poller = nullptr;
    bool cancelled = false;
    bool ioError = false;

    void advise_behind() {
        if (!seekable) return;
        const int64_t stride = int64_t(64) * 1024 * 1024;
        if (fdOffset - advisedOffset >= stride) {
            int64_t len = fdOffset - advisedOffset;
            posix_fadvise(fd, (off_t)advisedOffset, (off_t)len,
                          POSIX_FADV_DONTNEED);
            advisedOffset = fdOffset;
        }
    }
};

la_ssize_t source_read(struct archive *a, void *clientData,
                       const void **outBuffer) {
    FdSource *src = (FdSource *)clientData;
    if (src->pushbackPos < src->pushback.size()) {
        size_t remain = src->pushback.size() - src->pushbackPos;
        *outBuffer = src->pushback.data() + src->pushbackPos;
        src->pushbackPos = src->pushback.size();
        if (src->poller != nullptr &&
            !src->poller->add((int64_t)remain)) {
            src->cancelled = true;
            archive_set_error(a, ECANCELED, "cancelled");
            return -1;
        }
        return (la_ssize_t)remain;
    }
    ssize_t n;
    n = read_streaming(src->fd, src->buffer.get(), 1024 * 1024,
                       src->poller);
    if (n == -2) {
        src->cancelled = true;
        archive_set_error(a, ECANCELED, "cancelled");
        return -1;
    }
    if (n < 0) {
        src->ioError = true;
        archive_set_error(a, errno, "read failed");
        return -1;
    }
    src->fdOffset += n;
    src->advise_behind();
    if (n > 0 && src->poller != nullptr && !src->poller->add(n)) {
        src->cancelled = true;
        archive_set_error(a, ECANCELED, "cancelled");
        return -1;
    }
    *outBuffer = src->buffer.get();
    return (la_ssize_t)n;
}

off_t do_lseek(FdSource *src, la_int64_t offset, int whence) {
    off_t pos;
    do {
        pos = lseek(src->fd, (off_t)offset, whence);
    } while (pos < 0 && errno == EINTR);
    if (pos >= 0) src->fdOffset = (int64_t)pos;
    return pos;
}

la_int64_t source_seek(struct archive *, void *clientData, la_int64_t offset,
                       int whence) {
    FdSource *src = (FdSource *)clientData;
    off_t pos;
    switch (whence) {
        case SEEK_SET:
            pos = do_lseek(src, src->startOffset + offset, SEEK_SET);
            break;
        case SEEK_END:
            pos = do_lseek(src, offset, SEEK_END);
            break;
        default:
            return (la_int64_t)ARCHIVE_FAILED;
    }
    if (pos < 0) return (la_int64_t)ARCHIVE_FAILED;
    if (src->advisedOffset > (int64_t)pos) src->advisedOffset = (int64_t)pos;
    return (la_int64_t)pos - src->startOffset;
}

la_int64_t source_skip(struct archive *, void *clientData,
                       la_int64_t request) {
    FdSource *src = (FdSource *)clientData;
    if (!src->seekable) return 0;
    if (do_lseek(src, request, SEEK_CUR) < 0) return 0;
    return request;
}

int source_close(struct archive *, void *) { return ARCHIVE_OK; }

struct Peek {
    std::vector<uint8_t> bytes;
    bool seekable = false;
    int64_t startOffset = 0;
    bool ioError = false;
    bool cancelled = false;
};

bool is7zSignature(const uint8_t *p, size_t n) {
    static const uint8_t sig[6] = {0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C};
    return n >= 6 && std::memcmp(p, sig, 6) == 0;
}

bool isRarSignature(const uint8_t *p, size_t n, bool rar5) {
    static const uint8_t sig4[7] = {0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00};
    static const uint8_t sig5[8] = {0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00};
    if (rar5) return n >= 8 && std::memcmp(p, sig5, 8) == 0;
    return n >= 7 && std::memcmp(p, sig4, 7) == 0;
}

bool append_read(int fd, std::vector<uint8_t> &out, size_t want,
                 Poller *poller, bool &cancelled) {
    cancelled = false;
    char buf[1024];
    while (out.size() < want) {
        size_t req = std::min(want - out.size(), sizeof(buf));
        ssize_t n = read_streaming(fd, buf, req, poller);
        if (n == -2) {
            cancelled = true;
            return false;
        }
        if (n < 0) return false;
        if (n == 0) break;
        out.insert(out.end(), (const uint8_t *)buf,
                   (const uint8_t *)buf + n);
    }
    return true;
}

Peek peek_fd(int fd, bool seekable, Poller *poller) {
    Peek peek;
    peek.seekable = seekable;
    if (seekable) {
        off_t cur;
        do {
            cur = lseek(fd, 0, SEEK_CUR);
        } while (cur < 0 && errno == EINTR);
        if (cur >= 0) {
            peek.startOffset = (int64_t)cur;
            if (!append_read(fd, peek.bytes, 1024, poller,
                             peek.cancelled)) {
                peek.ioError = true;
            }
            off_t back;
            do {
                back = lseek(fd, cur, SEEK_SET);
            } while (back < 0 && errno == EINTR);
            if (back != cur) {
                peek.seekable = false;
                if (back >= 0) peek.ioError = true;
            }
            return peek;
        }
        peek.seekable = false;
    }
    if (!append_read(fd, peek.bytes, 6, poller,
                     peek.cancelled)) {
        peek.ioError = true;
        peek.bytes.clear();
        return peek;
    }
    if (is7zSignature(peek.bytes.data(), peek.bytes.size())) {
        return peek;
    }
    if (!append_read(fd, peek.bytes, 1024, poller,
                     peek.cancelled)) {
        peek.ioError = true;
        peek.bytes.clear();
    }
    return peek;
}

bool rar_varint(const uint8_t *p, size_t n, size_t &pos, uint64_t &value) {
    value = 0;
    unsigned shift = 0;
    for (int i = 0; i < 10; i++) {
        if (pos >= n) return false;
        uint8_t b = p[pos++];
        if (shift < 64) value |= uint64_t(b & 0x7F) << shift;
        if ((b & 0x80) == 0) return true;
        shift += 7;
    }
    return false;
}

bool rarIsMultiVolume(const uint8_t *p, size_t n) {
    if (isRarSignature(p, n, false)) {
        if (n < 14) return false;
        if (p[9] != 0x73) return false;
        unsigned flags = (unsigned)p[10] | ((unsigned)p[11] << 8);
        return (flags & 0x0001) != 0;
    }
    if (isRarSignature(p, n, true)) {
        size_t pos = 8 + 4;
        uint64_t headerSize = 0, type = 0, headerFlags = 0, archiveFlags = 0;
        if (!rar_varint(p, n, pos, headerSize)) return false;
        if (!rar_varint(p, n, pos, type)) return false;
        if (!rar_varint(p, n, pos, headerFlags)) return false;
        uint64_t extraSize = 0;
        if ((headerFlags & 0x0001) != 0 &&
            !rar_varint(p, n, pos, extraSize)) {
            return false;
        }
        uint64_t dataAreaSize = 0;
        if ((headerFlags & 0x0002) != 0 &&
            !rar_varint(p, n, pos, dataAreaSize)) {
            return false;
        }
        if (type != 1) return false;
        if (!rar_varint(p, n, pos, archiveFlags)) return false;
        return (archiveFlags & 0x0001) != 0;
    }
    return false;
}

ArchiveStatus map_libarchive_error(struct archive *a,
                                   const std::string &message,
                                   uint64_t &neededBytes) {
    neededBytes = 0;
    if (a != nullptr && archive_read_has_encrypted_entries(a) > 0)
        return ArchiveStatus::ENCRYPTED;
    const std::string prefix = "cia3ds-dict-too-large:";
    size_t at = message.find(prefix);
    if (at != std::string::npos) {
        neededBytes = std::strtoull(message.c_str() + at + prefix.size(),
                                    nullptr, 10);
        return ArchiveStatus::DICT_TOO_LARGE;
    }
    if (contains(message, "Lzma library error: Out of memory") ||
        contains(message, "Frame requires too much memory") ||
        contains(message, "Declared dictionary size is not supported")) {
        return ArchiveStatus::DICT_TOO_LARGE;
    }
    std::string low = lowered(message);
    if (contains(low, "not supported") || contains(low, "unsupported")) {
        return ArchiveStatus::UNSUPPORTED;
    }
    return ArchiveStatus::CORRUPT;
}

std::string error_text(struct archive *a) {
    if (a == nullptr) return std::string();
    const char *s = archive_error_string(a);
    return s != nullptr ? std::string(s) : std::string();
}

struct OpenedArchive {
    struct archive *a = nullptr;
    FdSource source;
};

bool open_archive(OpenedArchive &opened, const Peek &peek) {
    opened.source.buffer.reset(new char[1024 * 1024]);
    opened.source.seekable = peek.seekable;
    if (peek.seekable) {
        opened.source.startOffset = peek.startOffset;
        opened.source.advisedOffset = peek.startOffset;
        opened.source.fdOffset = peek.startOffset;
    }
    if (!peek.seekable && !peek.ioError)
        opened.source.pushback = peek.bytes;
    opened.a = archive_read_new();
    if (opened.a == nullptr) return false;
    archive_read_support_filter_gzip(opened.a);
    archive_read_support_filter_bzip2(opened.a);
    archive_read_support_filter_xz(opened.a);
    archive_read_support_filter_lzma(opened.a);
    archive_read_support_filter_zstd(opened.a);
    archive_read_support_format_7zip(opened.a);
    archive_read_support_format_rar(opened.a);
    archive_read_support_format_rar5(opened.a);
    archive_read_support_format_tar(opened.a);
    archive_read_support_format_raw(opened.a);
    archive_read_set_read_callback(opened.a, source_read);
    archive_read_set_close_callback(opened.a, source_close);
    if (opened.source.seekable) {
        archive_read_set_seek_callback(opened.a, source_seek);
    }
    archive_read_set_skip_callback(opened.a, source_skip);
    archive_read_set_callback_data(opened.a, &opened.source);
    return archive_read_open1(opened.a) == ARCHIVE_OK;
}

void close_archive(OpenedArchive &opened) {
    if (opened.a != nullptr) {
        archive_read_close(opened.a);
        archive_read_free(opened.a);
        opened.a = nullptr;
    }
}

bool entry_is_counted(struct archive_entry *entry) {
    if (archive_entry_filetype(entry) != AE_IFREG) return false;
    const char *hardlink = archive_entry_hardlink(entry);
    return hardlink == nullptr || hardlink[0] == '\0';
}

bool entry_is_dropped(struct archive_entry *entry) {
    mode_t type = archive_entry_filetype(entry);
    if (type == AE_IFREG) return !entry_is_counted(entry);
    return type == AE_IFLNK || type == AE_IFIFO || type == AE_IFCHR ||
           type == AE_IFBLK || type == AE_IFSOCK;
}

std::string leaf_tail_255(const std::string &name) {
    size_t slash = name.find_last_of("/\\");
    std::string tail = slash == std::string::npos
                           ? name
                           : name.substr(slash + 1);
    if (tail.size() > 255) {
        tail.erase(0, tail.size() - 255);
        size_t start = 0;
        while (start < tail.size() &&
               (tail[start] & 0xC0) == 0x80)
            ++start;
        if (start > 0) tail.erase(0, start);
    }
    return tail;
}

std::string leaf_trimmed_end(const std::string &leaf) {
    size_t end = leaf.size();
    while (end > 0 && (leaf[end - 1] == '.' || leaf[end - 1] == ' '))
        --end;
    return leaf.substr(0, end);
}

 * does: a cut can land inside an interior dot/space run. */
std::string leaf_capped_255(const std::string &name) {
    size_t slash = name.find_last_of("/\\");
    std::string stripped = leaf_stripped_unsafe(
        slash == std::string::npos ? name : name.substr(slash + 1));
    std::string leaf = leaf_trimmed_end(stripped);
    /* A leaf of only dots and spaces trims to nothing: keep the
     * stripped leaf instead, so the caller's sanitiser sees the
     * dots/spaces and falls back itself. An empty name crossing
     * JNI reads as the raw format's sentinel there, which would
     * name this entry from the archive instead and disagree
     * with the extracted name's fallback. */
    if (leaf.empty()) return stripped;
    if (leaf.size() <= 255) return leaf;
    auto unsplit = [](std::string part) {
        size_t i = part.size();
        while (i > 0 && ((unsigned char)part[i - 1] & 0xC0) == 0x80)
            --i;
        if (i == 0) return std::string();
        unsigned char lead = (unsigned char)part[i - 1];
        size_t want = (lead & 0x80) == 0 ? 1
                      : (lead & 0xE0) == 0xC0 ? 2
                      : (lead & 0xF0) == 0xE0 ? 3
                      : (lead & 0xF8) == 0xF0 ? 4 : 1;
        if (i - 1 + want > part.size()) part.resize(i - 1);
        return part;
    };
    size_t dot = leaf.rfind('.');
    if (dot != std::string::npos && dot > 0) {
        std::string ext = leaf.substr(dot);
        if (ext.size() < 255) {
            std::string stem = leaf.substr(0, dot);
            if (stem.size() > 255 - ext.size())
                stem.resize(255 - ext.size());
            stem = unsplit(std::move(stem));
            /* Mirror the sanitiser: the cut can land right after
             * an embedded copy of the extension (247 a's + ".cia"
             * + 50 b's + ".cia" caps the stem at exactly the
             * embedded ".cia"): strip again after the cut, in a
             * loop, or the appended ext doubles it. */
            while (!ext.empty() && ends_with_ext_ci(stem, ext))
                stem.resize(stem.size() - ext.size());
            return leaf_trimmed_end(stem + ext);
        }
    }
    leaf.resize(255);
    return leaf_trimmed_end(unsplit(std::move(leaf)));
}

bool entry_is_encrypted(struct archive_entry *entry) {
    return archive_entry_is_encrypted(entry) ||
           archive_entry_is_data_encrypted(entry) ||
           archive_entry_is_metadata_encrypted(entry);
}

std::string entry_name(struct archive_entry *entry, bool rawFormat) {
    if (rawFormat) return std::string();
    /* pathname_utf8 is null (or empty) when libarchive could not
     * convert the name into the process locale; the raw pathname
     * bytes are then the best name there is (tar stores raw bytes). */
    const char *utf8 = archive_entry_pathname_utf8(entry);
    const char *name = utf8 != nullptr && utf8[0] != '\0'
        ? utf8
        : archive_entry_pathname(entry);
    if (name == nullptr) return std::string();
    /* Copy only the last 4096 bytes (strlen scans without
     * allocating): a crafted pax pathname could otherwise force an
     * unbounded allocation here, and the scan keeps only that tail
     * in any case (see archive_scan_fd). */
    size_t len = std::strlen(name);
    if (len > 4096) name += len - 4096;
    return std::string(name);
}

ArchiveStatus finish_with_error(struct archive *a, const FdSource &source,
                                std::string &message, uint64_t &needed, uint64_t &limit) {
    if (source.cancelled) {
        message = "cancelled";
        needed = 0;
        limit = 0;
        return ArchiveStatus::CANCELLED;
    }
    if (source.ioError) {
        message = "read failed";
        needed = 0;
        limit = 0;
        return ArchiveStatus::IO_ERROR;
    }
    message = error_text(a);
    limit = cia3ds_archive_memlimit_bytes();
    ArchiveStatus status = map_libarchive_error(a, message, needed);
    return status;
}

template <typename Outcome>
void finish_into(OpenedArchive &opened, Outcome &out) {
    uint64_t needed = 0, limit = 0;
    out.status = finish_with_error(opened.a, opened.source, out.message,
                                   needed, limit);
    out.neededBytes = needed;
    out.limitBytes = limit;
}

/* Closes the archive on scope exit, so error paths are one return. */
struct ArchiveGuard {
    OpenedArchive &opened;
    explicit ArchiveGuard(OpenedArchive &o) : opened(o) {}
    ~ArchiveGuard() { close_archive(opened); }
};

/* Shared front half of scan and extract: peek, 7z-on-pipe and
 * multi-volume refusals, then open. On failure returns false with
 * out.status (and error fields) set. */
template <typename Outcome>
bool prepare_open(int fd, bool seekable, Poller &poller,
                  OpenedArchive &opened, Outcome &out) {
    Peek peek = peek_fd(fd, seekable, &poller);
    if (peek.cancelled) {
        out.status = ArchiveStatus::CANCELLED;
        return false;
    }
    if (peek.ioError) {
        out.status = ArchiveStatus::IO_ERROR;
        return false;
    }
    if (is7zSignature(peek.bytes.data(), peek.bytes.size()) &&
        !peek.seekable) {
        out.status = ArchiveStatus::NEEDS_SEEK;
        return false;
    }
    if (rarIsMultiVolume(peek.bytes.data(), peek.bytes.size())) {
        out.status = ArchiveStatus::MULTI_VOLUME;
        return false;
    }
    if (peek.bytes.empty()) {
        out.status = ArchiveStatus::NOT_ARCHIVE;
        return false;
    }
    opened.source.fd = fd;
    opened.source.poller = &poller;
    if (!open_archive(opened, peek)) {
        finish_into(opened, out);
        return false;
    }
    return true;
}

/* The format libarchive bid, remembered across headers (it is
 * already known when the first header read reports end-of-archive,
 * which is the empty-archive case). */
void capture_format(OpenedArchive &opened, std::string &format) {
    const char *fmt = archive_format_name(opened.a);
    if (fmt != nullptr) format = fmt;
}

/* The bid both scan and extract accept, checked as soon as a
 * header names the format: raw is a plain file unless a compression
 * filter sits behind it, and the zip reader is never registered
 * here, so a zip bids as raw with no filter and is refused the
 * same way. On refusal returns false with out.status set. */
template <typename Outcome>
bool check_bid(OpenedArchive &opened, const std::string &format,
               Outcome &out) {
    if (format == "raw" && archive_filter_count(opened.a) <= 1) {
        out.status = ArchiveStatus::NOT_ARCHIVE;
        return false;
    }
    return true;
}

bool fd_seekable(int fd) {
    struct stat st;
    return fstat(fd, &st) == 0 && S_ISREG(st.st_mode) != 0;
}

/* Whether advancing past a sized entry's unread remainder must
 * inflate it: on a stacked filter or a non-seekable source
 * libarchive cannot seek past the data, and the 7zip and RAR5
 * format readers decode-and-discard the remainder inside the
 * reader itself (7zip's skip_stream past folder 0, RAR5's solid
 * skip extracting to dispose) whatever the source -- an
 * unfiltered seekable skip in any other format is a bare seek
 * and charges nothing. The scan charges the declared remainder
 * where this holds, before the advance inflates it. */
bool remainder_must_be_inflated(OpenedArchive &opened,
                                const std::string &format) {
    return archive_filter_count(opened.a) > 1 ||
           !opened.source.seekable || format == "7-Zip" ||
           format == "RAR5";
}

}  // namespace

ArchiveScanOutcome archive_scan_fd(int fd, ArchiveCallbacks &cb,
                                   const ArchiveLimits &limits) {
    ArchiveMemBudgetGuard memBudgetGuard;
    ArchiveScanOutcome out;
    out.limitBytes = cia3ds_archive_memlimit_bytes();
    if (fd < 0) {
        out.status = ArchiveStatus::IO_ERROR;
        return out;
    }
    OpenedArchive opened;
    /* Poller declared before the guard (destroyed last): closing
     * the archive on an early return can still read through
     * source.poller, which must outlive the guard. */
    Poller poller{cb};
    ArchiveGuard guard(opened);
    if (!prepare_open(fd, fd_seekable(fd), poller, opened, out)) return out;

    std::vector<char> chunk(64 * 1024);
    std::vector<ArchiveEntryInfo> entries;
    std::vector<std::string> droppedNames;
    uint64_t headersSeen = 0;
    uint64_t retainedPrefixBytes = 0;
    uint64_t retainedNameBytes = 0;
    uint64_t totalCounted = 0;
    for (;;) {
        struct archive_entry *entry = nullptr;
        int r = archive_read_next_header(opened.a, &entry);
        capture_format(opened, out.format);
        if (r == ARCHIVE_EOF) break;
        /* Every header counts against the cap and polls: counted
         * entries, directories, links, null entries and retries
         * alike, so header spam can neither spin uncounted nor
         * starve the cancel check. */
        if (++headersSeen >
            (uint64_t)std::max<int64_t>(limits.maxEntries, 0)) {
            out.status = ArchiveStatus::TOO_MANY_ENTRIES;
            return out;
        }
        if (!poller.poll()) {
            out.status = ArchiveStatus::CANCELLED;
            return out;
        }
        if (r == ARCHIVE_RETRY) continue;
        if (r < ARCHIVE_WARN) {
            finish_into(opened, out);
            return out;
        }
        if (!check_bid(opened, out.format, out)) return out;
        if (entry == nullptr) continue;
        if (!entry_is_counted(entry)) {
            /* Hardlinks and symlink/other non-regular entries are
             * not counted (extract indexes counted entries only,
             * so the indexes stay aligned), but their names are
             * retained -- leaf tail only -- so the caller can
             * name them as skipped instead of listing fewer
             * files than the archive holds. A nameless drop
             * names nothing. */
            if (entry_is_dropped(entry)) {
                std::string name = leaf_tail_255(
                    entry_name(entry, out.format == "raw"));
                if (!name.empty()) droppedNames.push_back(std::move(name));
            }
            /* A dropped entry carrying a payload the next-header
             * advance must inflate through (see
             * remainder_must_be_inflated: a stacked filter, a
             * non-seekable source, or the 7zip/RAR5 readers) is
             * read through here and charged to the same
             * aggregate budget, chunk by chunk: entries with no
             * payload (the ordinary link/directory shapes) read
             * 0 at once and charge nothing. A sizeless entry
             * reads through the same way -- its payload inflates
             * on the advance exactly as a sized one's does, so
             * only the read-through itself can charge it. A
             * size-set entry whose declared size cast negative
             * (a forged u64 past INT64_MAX) is sizeless for this
             * purpose: its payload is real, only the declared
             * count is unusable, so it reads through too (the
             * != 0 test below, where 0 alone is no payload). */
            bool droppedSizeless =
                archive_entry_size_is_set(entry) == 0;
            int64_t droppedDeclared = droppedSizeless
                ? -1 : (int64_t)archive_entry_size(entry);
            if ((droppedSizeless || droppedDeclared != 0) &&
                remainder_must_be_inflated(opened, out.format)) {
                for (;;) {
                    la_ssize_t n = archive_read_data(
                        opened.a, chunk.data(), chunk.size());
                    if (n < 0) { finish_into(opened, out); return out; }
                    if (n == 0) break;
                    if (!poller.poll()) {
                        out.status = ArchiveStatus::CANCELLED; return out;
                    }
                    if ((uint64_t)n >
                        limits.maxTotalBytes - totalCounted) {
                        out.status = ArchiveStatus::ENTRY_TOO_LARGE;
                        return out;
                    }
                    totalCounted += (uint64_t)n;
                }
            }
            continue;
        }
        if (entry_is_encrypted(entry)) {
            out.status = ArchiveStatus::ENCRYPTED; out.message = "encrypted entry";
            return out;
        }
        bool rawFormat = out.format == "raw";
        ArchiveEntryInfo info;
        info.name = entry_name(entry, rawFormat);
        /* Keep only the name's last 4096 bytes, as the Kotlin
         * sanitiser does with the leaf (util/FileNames.kt): only the
         * leaf is ever used, and the tail keeps its extension. */
        if (info.name.size() > 4096)
            info.name.erase(0, info.name.size() - 4096);
        /* Aggregate retention budget for names, mirroring the prefix
         * budget below: an entry keeps its whole name only when it
         * fits what remains of maxRetainedNameBytes across the
         * scan; past that it keeps only its leaf capped at 255
         * bytes in the caller's sanitiser form (see
         * leaf_capped_255: stem first bytes plus extension, as the
         * sanitiser caps the extracted full name, so the scanned
         * and extracted names agree), enough for the extension
         * and the caller's 255-byte sanitised leaf, so ordinary
         * archives keep exact names while a hostile index (10,000
         * entries with ~4 KiB pax names) cannot hold ~40 MiB of
         * names here, to be copied again across JNI before the
         * caller cuts each to 255 bytes. */
        {
            uint64_t remainingName =
                limits.maxRetainedNameBytes > retainedNameBytes
                    ? limits.maxRetainedNameBytes - retainedNameBytes
                    : 0;
            if ((uint64_t)info.name.size() > remainingName) {
                info.name = leaf_capped_255(info.name);
            }
            retainedNameBytes += info.name.size();
        }
        bool sizeSet = archive_entry_size_is_set(entry) != 0;
        int64_t declared = sizeSet ? (int64_t)archive_entry_size(entry) : -1;
        if (declared >= 0 && (uint64_t)declared > limits.maxEntryBytes) {
            out.status = ArchiveStatus::ENTRY_TOO_LARGE;
            return out;
        }
        int wantPrefix = cb.prefixBytesFor(info.name);
        if (wantPrefix < 0) wantPrefix = 0;
        /* Aggregate retention budget: keep at most
         * maxRetainedPrefixBytes of prefixes across the whole scan,
         * and only whole asks -- an entry whose full ask no longer
         * fits keeps no prefix at all (no partial), like the zip
         * readers. It is still listed either way. */
        uint64_t remainingPrefix =
            limits.maxRetainedPrefixBytes > retainedPrefixBytes
                ? limits.maxRetainedPrefixBytes - retainedPrefixBytes
                : 0;
        size_t wantKept = (uint64_t)wantPrefix <= remainingPrefix
                              ? (size_t)wantPrefix
                              : 0;
        /* An entry with no header size is always counted by
         * reading through (discarding when no prefix is kept):
         * the alternative lists it at size -1, and the caller's
         * space charge then under-reserves the entry until
         * extraction runs into ENOSPC mid-entry. Reading through
         * is capped at maxEntryBytes and polls per chunk, like
         * the raw format always was. A size-set entry whose
         * declared size cast negative (a forged u64 past
         * INT64_MAX) counts the same way: no usable declared
         * size, real payload. */
        bool counting = !sizeSet || declared < 0;
        if (wantKept > 0) info.hasPrefix = true;
        /* Past the retained budget the prefix is not kept, but
         * the ask (wantPrefix) can still settle this entry:
         * collect it transiently in this read of the entry and
         * offer it to the caller below (entryHead), instead of
         * leaving the caller to re-read the archive from its
         * start per entry for a header question. */
        bool transientHead = wantPrefix > 0 && wantKept == 0;
        std::vector<uint8_t> head;
        uint64_t countedThisEntry = 0;
        if (wantKept > 0 || counting || transientHead) {
            info.prefix.reserve(std::min<size_t>(wantKept, 1 << 20));
            uint64_t counted = 0;
            /* The tile window, asked once the retained prefix is in
             * hand (the prefix locates it) and collected from the
             * chunks this loop reads anyway: winOff < 0 until asked
             * or refused, winEnd the exclusive entry offset to read
             * to. A window whose length busts the remaining aggregate
             * budget (prefix bytes already held included) is refused
             * whole, like a prefix ask. */
            bool askedWindow = false;
            int64_t winOff = -1;
            uint64_t winEnd = 0;
            for (;;) {
                la_ssize_t n = archive_read_data(
                    opened.a, chunk.data(), chunk.size());
                if (n < 0) { finish_into(opened, out); return out; }
                if (n == 0) break;
                if (!poller.poll()) {
                    out.status = ArchiveStatus::CANCELLED; return out;
                }
                uint64_t chunkStart = counted;
                counted += (uint64_t)n;
                if (counted > limits.maxEntryBytes) {
                    out.status = ArchiveStatus::ENTRY_TOO_LARGE; return out;
                }
                /* The aggregate twin of the per-entry cap above:
                 * every byte this loop reads through (counted
                 * entries and kept prefixes alike) charges the
                 * scan total, so many under-cap entries cannot
                 * inflate unbounded in aggregate. */
                totalCounted += (uint64_t)n;
                if (totalCounted > limits.maxTotalBytes) {
                    out.status = ArchiveStatus::ENTRY_TOO_LARGE; return out;
                }
                if (info.prefix.size() < wantKept) {
                    size_t take = std::min<size_t>((size_t)n,
                        wantKept - info.prefix.size());
                    const uint8_t *base = (const uint8_t *)chunk.data();
                    info.prefix.insert(info.prefix.end(), base, base + take);
                }
                if (transientHead &&
                    head.size() < (size_t)wantPrefix) {
                    size_t take = std::min<size_t>((size_t)n,
                        (size_t)wantPrefix - head.size());
                    const uint8_t *base = (const uint8_t *)chunk.data();
                    head.insert(head.end(), base, base + take);
                }
                if (!askedWindow && wantKept > 0
                    && info.prefix.size() >= wantKept) {
                    askedWindow = true;
                    auto win = cb.tileWindowFor(info.name, info.prefix);
                    uint64_t remaining = limits.maxRetainedPrefixBytes
                        > retainedPrefixBytes ? limits.maxRetainedPrefixBytes
                            - retainedPrefixBytes : 0;
                    remaining = remaining > info.prefix.size()
                        ? remaining - info.prefix.size() : 0;
                    if (win.first >= 0 && win.second > 0
                        && (uint64_t)win.second <= remaining
                        && (uint64_t)win.first
                            <= UINT64_MAX - (uint64_t)win.second) {
                        winOff = win.first;
                        winEnd = (uint64_t)win.first + (uint64_t)win.second;
                        info.hasTileWindow = true;
                        info.tileWindow.reserve(
                            std::min<uint64_t>((uint64_t)win.second,
                                               1 << 20));
                    }
                }
                if (winOff >= 0 && counted > (uint64_t)winOff
                    && chunkStart < winEnd) {
                    uint64_t from = std::max<uint64_t>(chunkStart,
                                                       (uint64_t)winOff);
                    uint64_t to = std::min<uint64_t>(counted, winEnd);
                    const uint8_t *base = (const uint8_t *)chunk.data()
                        + (from - chunkStart);
                    info.tileWindow.insert(info.tileWindow.end(), base,
                                           base + (to - from));
                }
                if (!counting && info.prefix.size() >= wantKept &&
                    (!transientHead || head.size() >= (size_t)wantPrefix) &&
                    (winOff < 0 || counted >= winEnd))
                    break;
            }
            if (counting) declared = (int64_t)counted;
            countedThisEntry = counted;
        }
        /* Charge the part of this entry the scan skips over
         * without reading: where the next-header advance must
         * inflate the remainder (see remainder_must_be_inflated:
         * a stacked filter, a non-seekable source, or the
         * 7zip/RAR5 format readers, whose solid skips decode
         * inside the reader), charging the declared remainder
         * here, before that advance, bounds the inflated total
         * by the budget exactly as the counted reads above do;
         * the crossing entry is refused before libarchive
         * inflates it at all. An unfiltered seekable skip in any
         * other format is a bare seek and charges nothing, as
         * before, and a sizeless entry was counted whole above
         * (remainder 0). totalCounted never passes the budget
         * (every charge refuses first), so the subtraction form
         * cannot underflow. */
        if (sizeSet && declared >= 0 &&
            remainder_must_be_inflated(opened, out.format)) {
            uint64_t remainder =
                (uint64_t)declared > countedThisEntry
                    ? (uint64_t)declared - countedThisEntry
                    : 0;
            if (remainder > limits.maxTotalBytes - totalCounted) {
                out.status = ArchiveStatus::ENTRY_TOO_LARGE;
                return out;
            }
            totalCounted += remainder;
        }
        if (transientHead) {
            cb.entryHead(info.name, head, (int64_t)entries.size(),
                         declared);
        }
        retainedPrefixBytes += info.prefix.size() + info.tileWindow.size();
        info.size = declared;
        entries.push_back(std::move(info));
    }

    /* No format ever named (and so no entries): not an archive. An
     * empty archive with a named format legitimately reaches here
     * with 0 entries and scans OK. */
    if (out.format.empty() && entries.empty()) {
        out.status = ArchiveStatus::NOT_ARCHIVE;
        return out;
    }
    if (opened.source.ioError) {
        out.status = ArchiveStatus::IO_ERROR;
        return out;
    }
    out.status = ArchiveStatus::OK;
    out.entries = std::move(entries);
    out.droppedNames = std::move(droppedNames);
    return out;
}

ArchiveExtractOutcome archive_extract_fd(int fd, int entryIndex, int64_t expectedSize,
                                         int outFd, ArchiveCallbacks &cb,
                                         const ArchiveLimits &limits,
                                         int64_t maxOutputBytes) {
    ArchiveMemBudgetGuard memBudgetGuard;
    ArchiveExtractOutcome out;
    out.limitBytes = cia3ds_archive_memlimit_bytes();
    if (fd < 0 || outFd < 0 || entryIndex < 0) {
        out.status = ArchiveStatus::IO_ERROR;
        return out;
    }
    OpenedArchive opened;
    /* Poller before the guard, as in the scan (see there). */
    Poller poller{cb};
    ArchiveGuard guard(opened);
    if (!prepare_open(fd, fd_seekable(fd), poller, opened, out)) return out;

    int64_t index = 0;
    uint64_t headersSeen = 0;
    bool found = false;
    bool declaredSet = false;
    int64_t declared = -1;
    std::string format;
    /* The run-up aggregate: a skipped entry's declared remainder
     * charges here before the next-header advance inflates it,
     * on the same remainder_must_be_inflated predicate the scan
     * charges on -- a solid or stacked-filter archive with the
     * target late otherwise inflates every skipped remainder in
     * full with no total at all. A maxTotalBytes of 0 (a caller
     * that sets no aggregate) charges nothing, as before. A
     * sizeless skipped entry (or one whose declared size cast
     * negative) has no usable declared remainder to charge:
     * it is read through here chunk by chunk on the same
     * predicate, charging what it actually inflates, exactly as
     * the scan's dropped-entry path does. Returns 1 when the
     * skip may proceed, 0 past the aggregate (the caller refuses
     * EntryTooLarge), -1 when the read-through failed (out is
     * settled -- cancelled or the read's own error). */
    uint64_t skippedTotal = 0;
    std::vector<char> skipChunk(64 * 1024);
    auto charge_skipped = [&](struct archive_entry *entry) -> int {
        if (entry == nullptr) return 1;
        if (!remainder_must_be_inflated(opened, format)) return 1;
        int64_t skipDeclared = (int64_t)archive_entry_size(entry);
        /* A sizeless skip -- and a size-set skip whose declared
         * size cast negative (a forged u64 past INT64_MAX: real
         * payload, unusable count) -- read through here, charged
         * chunk by chunk like the scan's dropped path. */
        if (archive_entry_size_is_set(entry) == 0 || skipDeclared < 0) {
            if (limits.maxTotalBytes == 0) return 1;
            for (;;) {
                la_ssize_t n = archive_read_data(
                    opened.a, skipChunk.data(), skipChunk.size());
                if (n < 0) {
                    finish_into(opened, out);
                    return -1;
                }
                if (n == 0) break;
                if (!poller.poll()) {
                    out.status = ArchiveStatus::CANCELLED;
                    return -1;
                }
                if ((uint64_t)n >
                    limits.maxTotalBytes - skippedTotal) {
                    return 0;
                }
                skippedTotal += (uint64_t)n;
            }
            return 1;
        }
        if (skipDeclared == 0 || limits.maxTotalBytes == 0) return 1;
        if ((uint64_t)skipDeclared > limits.maxTotalBytes - skippedTotal) {
            return 0;
        }
        skippedTotal += (uint64_t)skipDeclared;
        return 1;
    };
    for (;;) {
        struct archive_entry *entry = nullptr;
        int r = archive_read_next_header(opened.a, &entry);
        capture_format(opened, format);
        if (r == ARCHIVE_EOF) break;
        /* Same header cap and per-header poll as scan: the run up
         * to the target (skipped entries included) is bounded and
         * cancellable, not only the counted entries. */
        if (++headersSeen >
            (uint64_t)std::max<int64_t>(limits.maxEntries, 0)) {
            out.status = ArchiveStatus::TOO_MANY_ENTRIES;
            return out;
        }
        if (!poller.poll()) {
            out.status = ArchiveStatus::CANCELLED;
            return out;
        }
        if (r == ARCHIVE_RETRY) continue;
        if (r < ARCHIVE_WARN) { finish_into(opened, out); return out; }
        if (!check_bid(opened, format, out)) return out;
        if (entry == nullptr) continue;
        if (!entry_is_counted(entry)) {
            int charged = charge_skipped(entry);
            if (charged < 0) return out;
            if (charged == 0) {
                out.status = ArchiveStatus::ENTRY_TOO_LARGE;
                return out;
            }
            continue;
        }
        if (entry_is_encrypted(entry)) {
            out.status = ArchiveStatus::ENCRYPTED; out.message = "encrypted entry";
            return out;
        }
        if (index++ != entryIndex) {
            int charged = charge_skipped(entry);
            if (charged < 0) return out;
            if (charged == 0) {
                out.status = ArchiveStatus::ENTRY_TOO_LARGE;
                return out;
            }
            continue;
        }
        found = true;
        /* The entry's own name, returned so the caller can verify
         * it against the scanned name this index was counted
         * under (the zip readers' expectedName guard): an archive
         * changed since the scan must not extract a different
         * entry under the scanned one's name. */
        out.entryName = entry_name(entry, format == "raw");
        declared = (int64_t)archive_entry_size(entry);
        declaredSet = archive_entry_size_is_set(entry) != 0 && declared >= 0;
        break;
    }
    if (!found) {
        out.status = ArchiveStatus::CORRUPT; out.message = "entry index out of range";
        return out;
    }
    /* Mirror scan: a declared size over the cap is refused before
     * a single byte is written, without trusting the caller to have
     * scanned first. */
    if (declaredSet && (uint64_t)declared > limits.maxEntryBytes) {
        out.status = ArchiveStatus::ENTRY_TOO_LARGE;
        return out;
    }

    CopyOutcome copyOut;
    std::vector<char> chunk(256 * 1024);
    /* No destination page-cache drops here: the destination is a
     * scratch temp the next stage of the same job immediately
     * re-reads, which is copy_file.h's no-flush case (the input
     * side still advises behind in FdSource). */
    /* A bounded head (maxOutputBytes >= 0) stops the copy at the
     * cap and returns OK with the head written: short of the
     * expected/declared size is then the head asked for, not
     * corruption (the zip readers' head stop). The equality
     * checks below still bind when the entry ends before the cap
     * is reached. A zero cap writes nothing. */
    if (maxOutputBytes == 0) {
        out.status = ArchiveStatus::OK;
        return out;
    }
    for (;;) {
        la_ssize_t n = archive_read_data(opened.a, chunk.data(), chunk.size());
        if (n < 0) {
            finish_into(opened, out); return out;
        }
        if (n == 0) break;
        uint64_t take = (uint64_t)n;
        if (maxOutputBytes >= 0) {
            uint64_t remaining =
                (uint64_t)maxOutputBytes - copyOut.copied;
            if (take > remaining) take = remaining;
        }
        if (expectedSize >= 0 &&
            copyOut.copied + take > (uint64_t)expectedSize) {
            out.status = ArchiveStatus::CORRUPT; out.message = "entry larger than expected";
            return out;
        }
        /* The header's own size binds even when the caller passes
         * none: a stream cut mid-entry can end without a libarchive
         * error, and short data is corrupt data. */
        if (declaredSet &&
            copyOut.copied + take > (uint64_t)declared) {
            out.status = ArchiveStatus::CORRUPT; out.message = "entry larger than declared";
            return out;
        }
        if (copyOut.copied + take > limits.maxEntryBytes) {
            out.status = ArchiveStatus::ENTRY_TOO_LARGE; return out;
        }
        if (!copy_file_detail::write_all(outFd, chunk.data(), (size_t)take,
                                         copyOut)) {
            /* A volume filling mid-write is its own refusal
             * (write_all leaves the errno in copyOut.error), so
             * the caller can tell the user to free space instead
             * of re-picking an unreadable archive. */
            out.status = copyOut.error == ENOSPC
                             ? ArchiveStatus::NOT_ENOUGH_SPACE
                             : ArchiveStatus::IO_ERROR;
            return out;
        }
        if (!poller.poll()) {
            out.status = ArchiveStatus::CANCELLED; return out;
        }
        if (maxOutputBytes >= 0 &&
            copyOut.copied >= (uint64_t)maxOutputBytes) {
            out.status = ArchiveStatus::OK;
            return out;
        }
    }
    if (expectedSize >= 0 && copyOut.copied != (uint64_t)expectedSize) {
        out.status = ArchiveStatus::CORRUPT; out.message = "entry shorter than expected";
        return out;
    }
    if (declaredSet && copyOut.copied != (uint64_t)declared) {
        out.status = ArchiveStatus::CORRUPT; out.message = "entry shorter than declared";
        return out;
    }
    out.status = ArchiveStatus::OK;
    return out;
}
