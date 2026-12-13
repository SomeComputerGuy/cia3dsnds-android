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

bool entry_is_encrypted(struct archive_entry *entry) {
    return archive_entry_is_encrypted(entry) ||
           archive_entry_is_data_encrypted(entry) ||
           archive_entry_is_metadata_encrypted(entry);
}

std::string entry_name(struct archive_entry *entry, bool rawFormat) {
    if (rawFormat) return std::string();
    const char *utf8 = archive_entry_pathname_utf8(entry);
    const char *name = utf8 != nullptr && utf8[0] != '\0'
        ? utf8
        : archive_entry_pathname(entry);
    if (name == nullptr) return std::string();
    return std::string(name);
}

template <typename Outcome>
void finish_into(OpenedArchive &opened, Outcome &out) {
    uint64_t needed = 0, limit = 0;
    if (opened.source.cancelled) {
        out.message = "cancelled";
        out.status = ArchiveStatus::CANCELLED;
    } else if (opened.source.ioError) {
        out.message = "read failed";
        out.status = ArchiveStatus::IO_ERROR;
    } else {
        out.message = error_text(opened.a);
        limit = cia3ds_archive_memlimit_bytes();
        out.status = map_libarchive_error(opened.a, out.message, needed);
    }
    out.neededBytes = needed;
    out.limitBytes = limit;
}

struct ArchiveGuard {
    OpenedArchive &opened;
    explicit ArchiveGuard(OpenedArchive &o) : opened(o) {}
    ~ArchiveGuard() { close_archive(opened); }
};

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

void capture_format(OpenedArchive &opened, std::string &format) {
    const char *fmt = archive_format_name(opened.a);
    if (fmt != nullptr) format = fmt;
}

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

}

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
    Poller poller{cb};
    ArchiveGuard guard(opened);
    if (!prepare_open(fd, fd_seekable(fd), poller, opened, out)) return out;

    std::vector<char> chunk(64 * 1024);
    std::vector<ArchiveEntryInfo> entries;
    std::vector<std::string> droppedNames;
    uint64_t headersSeen = 0;
    uint64_t retainedPrefixBytes = 0;
    uint64_t totalCounted = 0;
    for (;;) {
        struct archive_entry *entry = nullptr;
        int r = archive_read_next_header(opened.a, &entry);
        capture_format(opened, out.format);
        if (r == ARCHIVE_EOF) break;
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
            if (entry_is_dropped(entry)) {
                std::string name = leaf_tail_255(
                    entry_name(entry, out.format == "raw"));
                if (!name.empty()) droppedNames.push_back(std::move(name));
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
        bool sizeSet = archive_entry_size_is_set(entry) != 0;
        int64_t declared = sizeSet ? (int64_t)archive_entry_size(entry) : -1;
        if (declared >= 0 && (uint64_t)declared > limits.maxEntryBytes) {
            out.status = ArchiveStatus::ENTRY_TOO_LARGE;
            return out;
        }
        int wantPrefix = cb.prefixBytesFor(info.name);
        if (wantPrefix < 0) wantPrefix = 0;
        uint64_t remainingPrefix =
            limits.maxRetainedPrefixBytes > retainedPrefixBytes
                ? limits.maxRetainedPrefixBytes - retainedPrefixBytes
                : 0;
        size_t wantKept = (uint64_t)wantPrefix <= remainingPrefix
                              ? (size_t)wantPrefix
                              : 0;
        bool counting = !sizeSet;
        if (wantKept > 0) info.hasPrefix = true;
        bool transientHead = wantPrefix > 0 && wantKept == 0;
        std::vector<uint8_t> head;
        if (wantKept > 0 || counting || transientHead) {
            info.prefix.reserve(std::min<size_t>(wantKept, 1 << 20));
            uint64_t counted = 0;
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
                        && (uint64_t)win.second <= remaining) {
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
        }
        if (transientHead) {
            cb.entryHead(info.name, head, (int64_t)entries.size(),
                         declared);
        }
        retainedPrefixBytes += info.prefix.size() + info.tileWindow.size();
        info.size = declared;
        entries.push_back(std::move(info));
    }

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
    Poller poller{cb};
    ArchiveGuard guard(opened);
    if (!prepare_open(fd, fd_seekable(fd), poller, opened, out)) return out;

    int64_t index = 0;
    uint64_t headersSeen = 0;
    bool found = false;
    bool declaredSet = false;
    int64_t declared = -1;
    std::string format;
    for (;;) {
        struct archive_entry *entry = nullptr;
        int r = archive_read_next_header(opened.a, &entry);
        capture_format(opened, format);
        if (r == ARCHIVE_EOF) break;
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
        if (!entry_is_counted(entry)) continue;
        if (entry_is_encrypted(entry)) {
            out.status = ArchiveStatus::ENCRYPTED; out.message = "encrypted entry";
            return out;
        }
        if (index++ != entryIndex) continue;
        found = true;
        out.entryName = entry_name(entry, format == "raw");
        declared = (int64_t)archive_entry_size(entry);
        declaredSet = archive_entry_size_is_set(entry) != 0 && declared >= 0;
        break;
    }
    if (!found) {
        out.status = ArchiveStatus::CORRUPT; out.message = "entry index out of range";
        return out;
    }
    if (declaredSet && (uint64_t)declared > limits.maxEntryBytes) {
        out.status = ArchiveStatus::ENTRY_TOO_LARGE;
        return out;
    }

    CopyOutcome copyOut;
    std::vector<char> chunk(256 * 1024);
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
