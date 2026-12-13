/* SPDX-License-Identifier: GPL-3.0-only */
#include "nds_core.h"

#include "nds_modcrypt.h"

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <vector>

#include "crc.h"
#include "encryption.h"
#include "io_util.h"

namespace {

std::string ascii_field(const uint8_t *p, size_t n, bool stop_at_nul) {
    std::string out;
    for (size_t i = 0; i < n; i++) {
        uint8_t c = p[i];
        if (stop_at_nul && c == 0) break;
        out.push_back(c >= 0x20 && c < 0x7F ? (char)c : '?');
    }
    if (stop_at_nul) {
        while (!out.empty() && out.back() == ' ') out.pop_back();
    }
    return out;
}

void append_utf8(std::string &out, uint32_t cp) {
    if (cp >= 0xD800 && cp <= 0xDFFF) cp = '?';
    if (cp < 0x80) {
        out.push_back((char)cp);
    } else if (cp < 0x800) {
        out.push_back((char)(0xC0 | (cp >> 6)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
        out.push_back((char)(0xE0 | (cp >> 12)));
        out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    } else {
        out.push_back((char)(0xF0 | (cp >> 18)));
        out.push_back((char)(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    }
}

std::string banner_title(const uint8_t *banner, size_t banner_len) {
    if (banner_len < 0x440) return "";
    const uint8_t *buf = banner + 0x340;
    const size_t buf_len = 0x100;
    std::string out;
    for (size_t i = 0; i + 1 < buf_len; i += 2) {
        uint16_t cu = rd_u16_le(buf + i);
        if (cu == 0x0000) break;
        if (cu == 0x000A || cu == 0x000D) {
            out.push_back('\n');
            continue;
        }
        uint32_t cp = cu;
        if (cu >= 0xD800 && cu <= 0xDBFF && i + 3 < buf_len) {
            uint16_t lo = rd_u16_le(buf + i + 2);
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000u + ((uint32_t)(cu - 0xD800) << 10) +
                     (uint32_t)(lo - 0xDC00);
                i += 2;
            }
        }
        append_utf8(out, cp);
    }
    std::vector<std::string> lines;
    for (size_t pos = 0; pos <= out.size();) {
        size_t nl = out.find('\n', pos);
        size_t end = nl == std::string::npos ? out.size() : nl;
        size_t b = out.find_first_not_of(' ', pos);
        if (b != std::string::npos && b < end) {
            size_t e = out.find_last_not_of(' ', end - 1);
            lines.push_back(out.substr(b, e - b + 1));
        }
        if (nl == std::string::npos) break;
        pos = nl + 1;
    }
    out.clear();
    size_t count = lines.size() > 1 ? lines.size() - 1 : lines.size();
    for (size_t i = 0; i < count; i++) {
        if (!out.empty()) out += ' ';
        out += lines[i];
    }
    return out;
}

bool banner_icon_decode(const uint8_t *banner, size_t banner_len,
                        uint32_t *out_argb) {
    if (banner_len < 0x240) return false;

    auto expand5 = [](uint16_t c) -> uint32_t {
        uint32_t v = c & 0x1F;
        return (v << 3) | (v >> 2);
    };
    uint32_t palette[16];
    palette[0] = 0;
    for (int i = 1; i < 16; i++) {
        uint16_t c = rd_u16_le(banner + 0x220 + i * 2);
        palette[i] = 0xFF000000u | (expand5(c) << 16) |
                     (expand5(c >> 5) << 8) | expand5(c >> 10);
    }
    for (int ty = 0; ty < 4; ty++) {
        for (int tx = 0; tx < 4; tx++) {
            const uint8_t *tile = banner + 0x20 + (ty * 4 + tx) * 32;
            for (int y = 0; y < 8; y++) {
                uint32_t *row = out_argb + (ty * 8 + y) * 32 + tx * 8;
                for (int x = 0; x < 8; x += 2) {
                    uint8_t byte = tile[y * 4 + x / 2];
                    row[x] = palette[byte & 0x0F];
                    row[x + 1] = palette[byte >> 4];
                }
            }
        }
    }
    return true;
}

int sniff_banner(int fd, uint32_t banner_off, uint64_t file_size,
                 const std::function<bool()> &cancelled, NdsInfo &out) {
    if (banner_off == 0 || banner_off >= file_size) return 0;
    if (cancelled && cancelled()) return 13;
    uint8_t banner[0x440];
    uint64_t avail = file_size - banner_off;
    size_t want = avail < sizeof(banner) ? (size_t)avail : sizeof(banner);
    if (!pread_full(fd, banner, want, banner_off)) {
        out.io_errno = errno;
        return 22;
    }
    out.banner_title = banner_title(banner, want);
    out.has_banner_icon = banner_icon_decode(banner, want, out.banner_icon);
    return 0;
}

struct AreaProgress {
    const std::function<bool()> *cancelled;
    const std::function<void(int)> *progress;
    int base;
    int tenths;
};

int area_progress(void *ctx, int percent) {
    auto *m = (AreaProgress *)ctx;
    if (m->cancelled && *m->cancelled && (*m->cancelled)()) return 1;
    if (m->progress && *m->progress)
        (*m->progress)(m->base + percent * m->tenths / 10);
    return 0;
}

bool fix_header_crc(int fd, uint8_t *hdr) {
    uint16_t crc = CalcCrc16(hdr, 0x15E);
    if (crc == rd_u16_le(hdr + 0x15E)) return true;
    uint8_t le[2] = {(uint8_t)crc, (uint8_t)(crc >> 8)};
    if (!pwrite_full(fd, le, sizeof(le), 0x15E)) return false;
    hdr[0x15E] = le[0];
    hdr[0x15F] = le[1];
    return true;
}

}

bool nds_looks_like_rom_header(const uint8_t *hdr, size_t len) {
    if (!hdr || len < 0x160) return false;
    if (CalcCrc16(hdr + 0xC0, 156) != rd_u16_le(hdr + 0x15C)) return false;
    uint32_t unitcode = hdr[0x12];
    return unitcode == 0 || unitcode == 2 || unitcode == 3;
}

bool nds_info_from_header_banner(const uint8_t *hdr, size_t hdr_len,
                                 const uint8_t *banner, size_t banner_len,
                                 NdsInfo &out) {
    out = NdsInfo{};
    if (!nds_looks_like_rom_header(hdr, hdr_len)) return false;
    uint32_t unitcode = hdr[0x12];
    out.unitcode = unitcode;
    out.family = unitcode == 0 ? "nds" : unitcode == 2 ? "dsi-enhanced" : "dsi-only";
    out.title = ascii_field(hdr + 0x00, 12, true);
    out.gamecode = ascii_field(hdr + 0x0C, 4, false);
    out.maker = ascii_field(hdr + 0x10, 2, false);
    if (banner != nullptr && banner_len > 0) {
        out.banner_title = banner_title(banner, banner_len);
        out.has_banner_icon = banner_icon_decode(banner, banner_len,
                                                 out.banner_icon);
    }
    return true;
}

int nds_sniff_fd(int fd, NdsInfo &out, int wants,
                 const std::function<bool()> &cancelled,
                 const std::function<void(int)> &progress) {
    out = NdsInfo{};
    if (fd < 0) return 22;
    struct stat st;
    if (fstat(fd, &st) != 0) { out.io_errno = errno; return 22; }
    if (!S_ISREG(st.st_mode)) return 22;
    out.file_size = (uint64_t)st.st_size;
    if (st.st_size < 0x160) return 20;

    uint8_t hdr[0x4000];
    if (cancelled && cancelled()) return 13;
    if (!pread_full(fd, hdr, 0x160, 0)) { out.io_errno = errno; return 22; }
    if (!nds_looks_like_rom_header(hdr, 0x160)) return 20;

    uint32_t unitcode = hdr[0x12];

    out.header_crc_ok =
        CalcCrc16(hdr, 0x15E) == rd_u16_le(hdr + 0x15E);

    out.unitcode = unitcode;
    out.family = unitcode == 0 ? "nds" : unitcode == 2 ? "dsi-enhanced" : "dsi-only";
    out.title = ascii_field(hdr + 0x00, 12, true);
    out.gamecode = ascii_field(hdr + 0x0C, 4, false);
    out.maker = ascii_field(hdr + 0x10, 2, false);
    out.arm9_rom_offset = rd_u32_le(hdr + 0x20);
    out.used_size = out.file_size;

    if (wants & NDS_SNIFF_WANT_BANNER) {
        int brc = sniff_banner(fd, rd_u32_le(hdr + 0x68), out.file_size,
                               cancelled, out);
        if (brc != 0) return brc;
    }

    if (st.st_size < 0x4000) { out.truncated = true; return 22; }
    if (cancelled && cancelled()) return 13;
    if (!pread_full(fd, hdr + 0x160, 0x4000 - 0x160, 0x160)) {
        out.io_errno = errno; return 22;
    }

    uint32_t nds_used_size = rd_u32_le(hdr + 0x80);
    uint32_t dsi_total_size = rd_u32_le(hdr + 0x210);
    out.dsi_area_missing = unitcode == 2 && dsi_total_size != 0 &&
                           (uint64_t)dsi_total_size > out.file_size &&
                           (uint64_t)nds_used_size <= out.file_size;

    if (out.arm9_rom_offset >= 0x4000) {
        if (st.st_size < 0x4008) { out.truncated = true; return 22; }
        uint8_t words[8];
        if (cancelled && cancelled()) return 13;
        if (!pread_full(fd, words, sizeof(words), 0x4000)) {
            out.io_errno = errno; return 22;
        }
        uint32_t w0 = rd_u32_le(words);
        uint32_t w1 = rd_u32_le(words + 4);
        if (w0 == 0xE7FFDEFF && w1 == 0xE7FFDEFF) {
            out.secure = NDS_SECURE_DECRYPTED;
        } else if (w0 != 0 || w1 != 0) {
            out.secure = NDS_SECURE_ENCRYPTED;
        }
    }

    struct NdsModcryptArea areas[2] = {};
    if (wants & NDS_SNIFF_WANT_MODCRYPT) {
        if ((unitcode & 2) == 0 || nds_modcrypt_areas(hdr, areas) == 0) {
            out.modcrypt = NDS_MODCRYPT_STATE_NONE;
        } else if (out.dsi_area_missing) {
            out.modcrypt = NDS_MODCRYPT_STATE_UNCHECKED;
        } else {
            if (cancelled && cancelled()) return 13;
            enum NdsModcryptState state = NDS_MODCRYPT_STATE_UNKNOWN;
            AreaProgress sp{&cancelled, &progress, 0, 10};
            errno = 0;
            int modcrypt_rc = nds_modcrypt_detect_state(
                fd, hdr, areas, out.file_size, &state, area_progress, &sp);
            if (modcrypt_rc == ECANCELED) return 13;
            if (modcrypt_rc != 0) {
                out.io_errno = errno;
                return 22;
            }
            out.modcrypt = state;
        }
    }

    uint32_t used = nds_used_size;
    if (!out.dsi_area_missing && (unitcode & 2) && dsi_total_size != 0) {
        used = dsi_total_size;
    }
    uint64_t trim_size = used;
    if (used >= 0x4000 && (uint64_t)used + 0x88 <= out.file_size) {
        uint8_t sig[4];
        if (cancelled && cancelled()) return 13;
        if (!pread_full(fd, sig, sizeof(sig), used)) {
            out.io_errno = errno; return 22;
        }
        if (sig[0] == 0x61 && sig[1] == 0x63 && sig[2] == 0x01 &&
            sig[3] == 0x00) {
            trim_size += 0x88;
        }
    }
    out.trim_size = trim_size;
    out.trim_available = used >= 0x4000 && used <= out.file_size;
    out.used_size = used >= 0x4000 ? used : out.file_size;
    return 0;
}

const char *nds_secure_state_name(enum NdsSecureState state) {
    switch (state) {
        case NDS_SECURE_ENCRYPTED: return "encrypted";
        case NDS_SECURE_DECRYPTED: return "decrypted";
        case NDS_SECURE_NONE: return "none";
    }
    return "none";
}

const char *nds_modcrypt_state_name(enum NdsModcryptState state) {
    switch (state) {
        case NDS_MODCRYPT_STATE_ENCRYPTED: return "encrypted";
        case NDS_MODCRYPT_STATE_DECRYPTED: return "decrypted";
        case NDS_MODCRYPT_STATE_UNKNOWN: return "unknown";
        case NDS_MODCRYPT_STATE_NONE: return "none";
        case NDS_MODCRYPT_STATE_UNCHECKED: return "not-checked";
    }
    return "unknown";
}

int nds_check_complete(const NdsInfo &info,
                       const std::function<void(const std::string &)> &log) {
    if (info.truncated) {
        if (log) {
            log("ERR: input is a truncated ROM (shorter than its header)");
        }
        return 23;
    }
    if (info.trim_size <= info.file_size) {
        if (info.dsi_area_missing && log) {
            log("DSi area missing (DS-mode dump); processing as NDS");
        }
        return 0;
    }
    if (log) {
        log("ERR: file is shorter than the used size in its header "
            "(truncated dump?)");
    }
    return 23;
}

std::string nds_format_info(const NdsInfo &info) {
    char sizebuf[64];
    std::string out;
    out += "family=" + info.family;
    out += "\ntitle=" + info.title;
    out += "\ngamecode=" + info.gamecode;
    out += "\nmaker=" + info.maker;
    out += "\nbanner_title=" + info.banner_title;
    out += "\nsecure=";
    out += nds_secure_state_name(info.secure);
    out += "\nmodcrypt=";
    out += nds_modcrypt_state_name(info.modcrypt);
    snprintf(sizebuf, sizeof(sizebuf), "\nused_size=%llu",
             (unsigned long long)info.used_size);
    out += sizebuf;
    snprintf(sizebuf, sizeof(sizebuf), "\nfile_size=%llu",
             (unsigned long long)info.file_size);
    out += sizebuf;
    out += info.trim_available ? "\ntrim_available=1" : "\ntrim_available=0";
    if (info.truncated) out += "\ntruncated=1";
    if (info.dsi_area_missing) out += "\ndsi_area_missing=1";
    return out;
}

int nds_process_staged(const char *path, int ops, const NdsInfo &info,
                       const std::function<void(const std::string &)> &log,
                       const std::function<void(int)> &progress,
                       const std::function<bool()> &cancelled) {
    auto emit = [&](const std::string &s) { if (log) log(s); };
    auto cancelled_now = [&]() -> bool { return cancelled && cancelled(); };

    if (int rc = nds_check_complete(info, log); rc != 0) return rc;

    FdGuard staged_fd;
    staged_fd.fd = open(path, O_RDWR);
    if (staged_fd.fd < 0) {
        int e = errno;
        emit("ERR: cannot open the staged file: " +
             std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
        return 22;
    }
    int fd = staged_fd.fd;

    uint8_t hdr[0x4000];
    struct NdsModcryptArea modcrypt_areas[2] = {};
    if (!pread_full(fd, hdr, sizeof(hdr), 0)) {
        int e = errno;
        emit("ERR: cannot read the staged file header: " +
             std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
        return 22;
    }

    if ((ops & NDS_OP_SECURE_DECRYPT) && info.secure == NDS_SECURE_NONE) {
        emit("ERR: this ROM has no secure area to decrypt");
        return 21;
    }
    if ((ops & NDS_OP_MODCRYPT_DECRYPT) &&
        info.modcrypt == NDS_MODCRYPT_STATE_NONE) {
        emit("ERR: this ROM has no modcrypt areas");
        return 21;
    }
    if ((ops & NDS_OP_MODCRYPT_DECRYPT) && info.dsi_area_missing) {
        emit("ERR: DSi area missing (DS-mode dump); the modcrypt areas "
             "are not in this file");
        return 21;
    }
    if ((ops & NDS_OP_MODCRYPT_DECRYPT) &&
        info.modcrypt == NDS_MODCRYPT_STATE_UNKNOWN) {
        emit("ERR: modcrypt state cannot be verified for this ROM "
             "(header digests match neither form); refusing to "
             "decrypt the modcrypt areas");
        return 21;
    }

    if (ops & NDS_OP_MODCRYPT_DECRYPT) {
        nds_modcrypt_areas(hdr, modcrypt_areas);
    }

    if (cancelled_now()) return 13;

    if (ops & NDS_OP_SECURE_DECRYPT) {
        if (info.secure == NDS_SECURE_DECRYPTED) {
            emit("secure area already decrypted; nothing to do");
        } else {
            emit("decrypting secure area");
            if (cancelled_now()) return 13;
            if (progress) progress(10);
            int src = DecryptSecureArea(path);
            if (src == 1) {
                emit("ERR: secure-area decryption failed verification "
                     "(bad or corrupt secure area)");
                return 23;
            }
            if (src != 0) {
                emit("ERR: secure-area decryption failed (IO error)");
                return 22;
            }
            if ((info.unitcode & 2) &&
                !pwrite_full(fd, hdr + 0x200, 0x3E00, 0x200)) {
                emit("ERR: restoring the DSi header extension failed");
                return 22;
            }
            if (progress) progress(20);
            emit("secure area decrypted");
        }
    }
    if (cancelled_now()) return 13;

    if (!info.header_crc_ok && ops != 0) {
        emit("WARNING: header CRC mismatch; the ROM will still be "
             "processed and the header CRC recomputed in the output");
        if (!fix_header_crc(fd, hdr)) {
            emit("ERR: fixing the header CRC failed");
            return 22;
        }
        emit("header CRC fixed");
    }

    if (ops & NDS_OP_MODCRYPT_DECRYPT) {
        if (info.modcrypt == NDS_MODCRYPT_STATE_DECRYPTED) {
            emit("modcrypt areas already decrypted; clearing the "
                 "modcrypt header flag");
        } else {
            emit("decrypting modcrypt areas");
            AreaProgress mp{&progress, &cancelled, 30, 4};
            int mrc = nds_modcrypt_apply(fd, hdr, modcrypt_areas,
                                         area_progress, &mp);
            if (mrc == ECANCELED) return 13;
            if (mrc != 0) {
                emit("ERR: modcrypt pass failed (IO error)");
                return 22;
            }
        }
        if (hdr[0x1C] & 0x02) {
            uint8_t flags = hdr[0x1C] & ~0x02;
            if (!pwrite_full(fd, &flags, sizeof(flags), 0x1C)) {
                emit("ERR: clearing the modcrypt header flag failed");
                return 22;
            }
            hdr[0x1C] = flags;
            if (!fix_header_crc(fd, hdr)) {
                emit("ERR: fixing the header CRC failed");
                return 22;
            }
        }
        emit("modcrypt areas done");
    }

    if (cancelled_now()) return 13;

    if (ops & NDS_OP_TRIM) {
        if (!info.trim_available) {
            emit("trim size in header not usable; leaving file untrimmed");
        } else {
            emit("trimming to the used size");
            if (progress) progress(80);
            if (ftruncate(fd, (off_t)info.trim_size) != 0) {
                emit("ERR: trimming the staged file failed");
                return 22;
            }
        }
    }

    if (progress) progress(100);
    return 0;
}
