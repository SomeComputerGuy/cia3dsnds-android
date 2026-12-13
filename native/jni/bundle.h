// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <unordered_set>
#include <vector>
#include <sys/types.h>
#include <unistd.h>

#include "copy_file.h"
#include "io_util.h"

struct BundleListEntry {
    std::string name;
    uint64_t offset = 0;
    uint64_t size = 0;
    char type = 0;
};

enum BundleRc : int {
    BUNDLE_OK = 0,
    BUNDLE_CANCELLED = 13,
    BUNDLE_NOT_BUNDLE = 30,
    BUNDLE_CORRUPT = 31,
    BUNDLE_OUT_OF_BOUNDS = 32,
    BUNDLE_IO_ERROR = 34,
    BUNDLE_BAD_NAME = 35,
    BUNDLE_TOO_MANY = 36,
};

inline uint64_t bundle_roundup512(uint64_t n) {
    return (n + 511) & ~uint64_t(511);
}

inline bool bundle_build_header(const std::string &name, uint64_t size,
                                uint8_t out[512]);

namespace bundle_detail {

inline bool bundle_parse_octal(const uint8_t *field, size_t len,
                               uint64_t &out) {
    uint64_t value = 0;
    size_t i = 0;
    int digits = 0;
    while (i < len && field[i] == ' ') ++i;
    for (; i < len && field[i] >= '0' && field[i] <= '7'; ++i) {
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

inline bool bundle_write_entry_pad(int out_fd, uint64_t size,
                                   CopyOutcome &out,
                                   const CopyOptions &opts) {
    uint64_t pad = bundle_roundup512(size) - size;
    return pad == 0 || bundle_write_zero_pad(out_fd, pad, out, opts);
}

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

}

inline bool bundle_build_header(const std::string &name, uint64_t size,
                                uint8_t out[512]) {
    if (name.empty() || name.size() > 99) return false;
    memset(out, 0, 512);
    memcpy(out, name.data(), name.size());
    memcpy(out + 100, "0000644", 7);
    memcpy(out + 108, "0000000", 7);
    memcpy(out + 116, "0000000", 7);
    if (size > 8589934591ULL) {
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
    memcpy(out + 257, "ustar", 5);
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

inline int bundle_list_fd(int fd, uint64_t file_size,
                          std::vector<BundleListEntry> &listed,
                          bool &more_than_50,
                          const std::function<bool()> &cancelled = nullptr) {
    listed.clear();
    more_than_50 = false;
    if (fd < 0) return BUNDLE_IO_ERROR;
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
            listed.clear();
            return first ? BUNDLE_NOT_BUNDLE : BUNDLE_CORRUPT;
        }
        uint8_t raw[512];
        if (!pread_full(fd, raw, sizeof(raw), offset)) {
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
        }
        uint64_t padded = bundle_roundup512(entry.size);
        if (padded > file_size - data_start) {
            listed.clear();
            return BUNDLE_CORRUPT;
        }
        offset = data_start + padded;
    }
    more_than_50 = listed.size() > 50;
    return BUNDLE_OK;
}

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

inline int bundle_patch_header_fd(int out_fd, uint64_t header_offset,
                                  const std::string &name,
                                  uint64_t size) {
    if (out_fd < 0) return BUNDLE_IO_ERROR;
    if (!bundle_detail::bundle_valid_entry_name(name)) {
        return BUNDLE_BAD_NAME;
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
