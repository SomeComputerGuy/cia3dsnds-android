/* SPDX-License-Identifier: GPL-3.0-only */

/* Shared NDS/DSi core: header sniffing plus the in-place secure-area
 * decrypt, modcrypt and trim transforms on a staged ROM copy. The
 * secure-area Blowfish work is the vendored devkitPro ndstool code
 * (native/third_party/ndstool, built as ndstool_static); it keeps its
 * file, header and Blowfish state in per-call locals, so concurrent
 * calls on different staged files share no mutable state.
 */
#include "nds_core.h"

#include "nds_modcrypt.h"

#include <fcntl.h>
#include <poll.h>
#include <sys/stat.h>
#include <time.h>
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
    /* Banner: version(2) crc(2) reserved(28) tiles(0x200) palette(0x20),
     * then 6 languages x 128 UTF-16LE code units in the order
     * Japanese, English, French, German, Italian, Spanish (ndstool
     * banner.cpp). The English title is slot 1; its lines are
     * '\n'-separated, last one the publisher; join them below. */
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
        /* Combine a UTF-16 surrogate pair into one code point;
         * unpaired surrogates fall through to '?' in append_utf8. */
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
    /* Keep every non-blank line but the last (the publisher),
     * spaces trimmed, joined with one space; blank lines (e.g. a
     * trailing break) carry no title text. */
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

/* Banner icon (GBATEK "DS Cartridge Icons/Title"): the bitmap at
 * banner+0x20 (0x200 bytes, 32x32 4bpp in 8x8 tiles) with the palette
 * at banner+0x220 (16 x RGB555 -- red in bits 0-4, blue in bits 10-14,
 * the packing ndstool's RGB16(r,g,b) = r | g<<5 | b<<10 uses; colour 0
 * transparent). Decodes into out_argb (32*32 ARGB8888, row-major) and
 * returns true; false when banner_len does not hold the icon whole. */
bool banner_icon_decode(const uint8_t *banner, size_t banner_len,
                        uint32_t *out_argb) {
    if (banner_len < 0x240) return false;

    auto expand5 = [](uint16_t c) -> uint32_t {
        uint32_t v = c & 0x1F;
        return (v << 3) | (v >> 2);
    };
    uint32_t palette[16];
    palette[0] = 0;   // colour 0 is transparent, whatever its value
    for (int i = 1; i < 16; i++) {
        uint16_t c = rd_u16_le(banner + 0x220 + i * 2);
        palette[i] = 0xFF000000u | (expand5(c) << 16) |
                     (expand5(c >> 5) << 8) | expand5(c >> 10);
    }
    /* 4x4 tiles of 8x8 4bpp pixels, row-major; each tile byte holds
     * two pixels, the left one in the low nibble (ndstool banner.cpp
     * writes (right << 4) | left). */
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

/* Reads exactly n bytes at off into buf, cancel-aware while the fd
 * stalls: a plain blocking pread on a provider-backed fd (the sniff
 * path's picked file) parks past Stop under g_process_mutex, because
 * the only cancel poll in nds_sniff_fd sat in the modcrypt detect
 * pass, after every header read the sniff makes. With a cancel hook
 * the read therefore runs non-blocking (the fd's flags are restored
 * on every exit; an fd already non-blocking keeps its mode) behind
 * poll() slices of 100 ms -- nds_modcrypt.c's pread_full_polled
 * shape, and copy_file.h's range-pread guard: a regular-file proxy
 * polls ready at once yet stalls inside pread, so the readiness
 * poll alone would break out into the same blocking read; with
 * O_NONBLOCK set the stalled pread answers EAGAIN and loops back to
 * the slices. The token is checked on every poll iteration, ready
 * or not, so a provider that polls ready while pread answers EAGAIN
 * settles as cancelled within one iteration instead of spinning
 * past Stop; the EAGAIN retry also sleeps briefly, so a provider
 * that polls ready at once yet keeps answering EAGAIN is waited on,
 * not busy-spun (the token check still runs on the next poll
 * iteration). Returns 1 on success, 0 when cancelled (nothing past
 * the cancel point is claimed read) and -1 on a read failure (errno
 * preserved; 0 on an EOF short read, which has no errno of its own
 * -- a retry iteration's EAGAIN/EINTR must not be reported for it,
 * and a successful read likewise leaves errno 0, so a later
 * non-read failure in the caller inherits the caller's preset 0,
 * not a stale retry errno). With no cancel hook there is nobody to
 * cancel, and the plain blocking pread_full keeps its old
 * behaviour. */
int pread_full_polled(int fd, uint8_t *buf, size_t n, uint64_t off,
                      const std::function<bool()> &cancelled) {
    if (!cancelled) return pread_full(fd, buf, n, off) ? 1 : -1;
    int saved_flags = fcntl(fd, F_GETFL, 0);
    int restore_flags = 0;
    if (saved_flags >= 0 && (saved_flags & O_NONBLOCK) == 0 &&
        fcntl(fd, F_SETFL, saved_flags | O_NONBLOCK) == 0) {
        restore_flags = 1;
    }
    int rc = 1;
    size_t got = 0;
    while (got < n && rc == 1) {
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLIN;
        for (;;) {
            pfd.revents = 0;
            int ready;
            do {
                ready = poll(&pfd, 1, 100);
            } while (ready < 0 && errno == EINTR);
            if (ready < 0) {
                rc = -1;
                break;
            }
            if (ready > 0 && (pfd.revents & POLLNVAL) != 0) {
                errno = EBADF;
                rc = -1;
                break;
            }
            if (cancelled()) {
                rc = 0;
                break;
            }
            if (ready > 0 &&
                (pfd.revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
                break;
            }
        }
        if (rc != 1) break;
        ssize_t r;
        do {
            r = pread(fd, buf + got, n - got, (off_t)(off + got));
        } while (r < 0 && errno == EINTR);
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            /* Poll said ready at once, so looping straight back
             * would re-poll and re-read in a busy-spin; sleep
             * briefly (resuming after EINTR, as the poll/pread
             * retries above do, so a signal cannot resurrect the
             * spin), then let the poll loop re-check the token. */
            struct timespec pause = {0, 10 * 1000 * 1000};
            struct timespec rem;
            while (nanosleep(&pause, &rem) != 0 && errno == EINTR) {
                pause = rem;
            }
            continue;
        }
        if (r <= 0) {
            if (r == 0) errno = 0;  /* EOF short read: no errno to report */
            rc = -1;
            break;
        }
        got += (size_t)r;
    }
    if (rc == 1) errno = 0;  /* a retry's EAGAIN/EINTR must not outlive the read */
    if (restore_flags) {
        int saved_errno = errno;
        int rc_flags = fcntl(fd, F_SETFL, saved_flags);
        (void)rc_flags;
        errno = saved_errno;
    }
    return rc;
}

/* Reads the banner block (header offset 0x68) once -- bounded by the
 * file size, so a banner cut short by EOF decodes what is whole --
 * and fills out's banner_title and banner_icon from that one read.
 * Returns the sniff's own codes: 0 when the banner was read (or
 * there is none to read), 13 when cancelled during the read (out
 * holds whatever was filled before it), 22 -- with out.io_errno set
 * -- when the read itself fails, like every other sniff read; the
 * caller stops the sniff with that code instead of reporting a ROM
 * with a blank banner. */
int sniff_banner(int fd, uint32_t banner_off, uint64_t file_size,
                 const std::function<bool()> &cancelled, NdsInfo &out) {
    if (banner_off == 0 || banner_off >= file_size) return 0;
    uint8_t banner[0x440];
    uint64_t avail = file_size - banner_off;
    size_t want = avail < sizeof(banner) ? (size_t)avail : sizeof(banner);
    errno = 0;
    int prc = pread_full_polled(fd, banner, want, banner_off, cancelled);
    if (prc == 0) return 13;
    if (prc < 0) {
        out.io_errno = errno;
        return 22;
    }
    out.banner_title = banner_title(banner, want);
    out.has_banner_icon = banner_icon_decode(banner, want, out.banner_icon);
    return 0;
}

struct ModcryptProgress {
    const std::function<void(int)> *progress;
    const std::function<bool()> *cancelled;
};

int modcrypt_progress(void *ctx, int percent) {
    auto *m = (ModcryptProgress *)ctx;
    if (m->cancelled && *m->cancelled && (*m->cancelled)()) return 1;
    if (m->progress && *m->progress) (*m->progress)(30 + percent * 4 / 10);
    return 0;
}

/* The sniff detect pass's progress adapter: the same contract as
 * modcrypt_progress (nonzero return aborts), but the percentage is
 * the detect pass's own 0..100, unmapped -- the sniff's caller owns
 * the bar the percentage lands on, or passes no progress at all. */
struct SniffProgress {
    const std::function<bool()> *cancelled;
    const std::function<void(int)> *progress;
};

int sniff_progress(void *ctx, int percent) {
    auto *m = (SniffProgress *)ctx;
    if (m->cancelled && *m->cancelled && (*m->cancelled)()) return 1;
    if (m->progress && *m->progress) (*m->progress)(percent);
    return 0;
}

/* Recomputes the stored header CRC (0x15E) over hdr when it does not
 * check out and writes it at 0x15E through fd; a no-op when it
 * already matches. hdr is the caller's snapshot of the file header
 * and is updated in place, so the snapshot stays in step with the
 * file. */
bool fix_header_crc(int fd, uint8_t *hdr) {
    uint16_t crc = CalcCrc16(hdr, 0x15E);
    if (crc == rd_u16_le(hdr + 0x15E)) return true;
    uint8_t le[2] = {(uint8_t)crc, (uint8_t)(crc >> 8)};
    if (!pwrite_full(fd, le, sizeof(le), 0x15E)) return false;
    hdr[0x15E] = le[0];
    hdr[0x15F] = le[1];
    return true;
}

} // namespace

bool nds_looks_like_rom_header(const uint8_t *hdr, size_t len) {
    if (!hdr || len < 0x160) return false;
    /* Logo CRC sanity: a ROM whose logo does not check out is not an
     * NDS/DSi ROM (GBATEK: the stored value is always 0xCF56). */
    if (CalcCrc16(hdr + 0xC0, 156) != rd_u16_le(hdr + 0x15C)) return false;
    uint32_t unitcode = hdr[0x12];
    return unitcode == 0 || unitcode == 2 || unitcode == 3;
}

bool nds_info_from_header_banner(const uint8_t *hdr, size_t hdr_len,
                                 const uint8_t *banner, size_t banner_len,
                                 NdsInfo &out) {
    out = NdsInfo{};
    if (!nds_looks_like_rom_header(hdr, hdr_len)) return false;
    /* The same first-0x160 field fills as nds_sniff_fd, minus its
     * file-size and area passes (see nds_core.h: display only). */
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

/* wants gates the two optional passes below: a caller that will
 * not read a field (a process entry: no banner consumer, and no
 * modcrypt consumer without the modcrypt op) skips its read and the
 * field stays at its default (empty banner, UNCHECKED modcrypt). */
int nds_sniff_fd(int fd, NdsInfo &out, int wants,
                 const std::function<bool()> &cancelled,
                 const std::function<void(int)> &progress) {
    out = NdsInfo{};
    if (fd < 0) return 22;
    struct stat st;
    if (fstat(fd, &st) != 0) { out.io_errno = errno; return 22; }
    if (st.st_size < 0) return 22;
    /* Only a regular file has a size to sniff by; a pipe/socket
     * reports 0 here and would be mislabelled "not a ROM" (20)
     * instead of the IO error it is. */
    if (!S_ISREG(st.st_mode)) return 22;
    out.file_size = (uint64_t)st.st_size;
    if (st.st_size < 0x160) return 20;

    uint8_t hdr[0x4000];
    errno = 0;
    int prc = pread_full_polled(fd, hdr, 0x160, 0, cancelled);
    if (prc == 0) return 13;
    if (prc < 0) { out.io_errno = errno; return 22; }
    if (!nds_looks_like_rom_header(hdr, 0x160)) return 20;

    uint32_t unitcode = hdr[0x12];

    /* Fill everything that lives in the first 0x160 bytes before the
     * truncation check, so a truncated ROM with a valid header still
     * reports what was found; secure stays at its NONE default and
     * modcrypt at UNCHECKED for such files. */
    /* Header CRC (0x15E, over 0x000..0x15D): recorded for process,
     * which warns and recomputes it in the output. Unlike the logo
     * CRC it is not a rejection sanity check: ndstool reports a bad
     * header CRC as INVALID but still decrypts the ROM (its
     * ShowHeaderInfo only prints the verdict, and
     * DecryptSecureArea never compares it), so dumps with a bad
     * stored CRC must stay processable. */
    out.header_crc_ok =
        CalcCrc16(hdr, 0x15E) == rd_u16_le(hdr + 0x15E);

    out.unitcode = unitcode;
    out.family = unitcode == 0 ? "nds" : unitcode == 2 ? "dsi-enhanced" : "dsi-only";
    out.title = ascii_field(hdr + 0x00, 12, true);
    out.gamecode = ascii_field(hdr + 0x0C, 4, false);
    out.maker = ascii_field(hdr + 0x10, 2, false);
    out.arm9_rom_offset = rd_u32_le(hdr + 0x20);
    out.used_size = out.file_size;   // trim size unknown until 0x4000 is read

    /* When wanted, the banner (title + icon) is read here, before
     * the truncation check below, so a truncated ROM still reports
     * what was found; one bounded read decodes both. */
    if (wants & NDS_SNIFF_WANT_BANNER) {
        int brc = sniff_banner(fd, rd_u32_le(hdr + 0x68), out.file_size,
                               cancelled, out);
        if (brc != 0) return brc;
    }

    if (st.st_size < 0x4000) { out.truncated = true; return 22; }  // valid header, truncated ROM
    errno = 0;
    prc = pread_full_polled(fd, hdr + 0x160, 0x4000 - 0x160, 0x160,
                            cancelled);
    if (prc == 0) return 13;
    if (prc < 0) { out.io_errno = errno; return 22; }

    /* A DS-mode dump of a DSi-enhanced cart ends at the 0x80 NDS used
     * size: the 0x210 total size (NDS + DSi areas) runs past the end of
     * the file while the 0x80 size fits, and the DSi area is simply not
     * in this file. Such a dump is processed as NDS at the 0x80 size
     * (used below): no modcrypt detect can run on areas the file does
     * not hold, and the secure area it does hold still decrypts.
     * Unitcode 3 keeps the truncated-dump refusal, as does a file
     * shorter than even the 0x80 size. */
    uint32_t nds_used_size = rd_u32_le(hdr + 0x80);
    uint32_t dsi_total_size = rd_u32_le(hdr + 0x210);
    out.dsi_area_missing = unitcode == 2 && dsi_total_size != 0 &&
                           (uint64_t)dsi_total_size > out.file_size &&
                           (uint64_t)nds_used_size <= out.file_size;

    if (out.arm9_rom_offset >= 0x4000) {
        if (st.st_size < 0x4008) { out.truncated = true; return 22; }
        uint8_t words[8];
        errno = 0;
        prc = pread_full_polled(fd, words, sizeof(words), 0x4000, cancelled);
        if (prc == 0) return 13;
        if (prc < 0) { out.io_errno = errno; return 22; }
        uint32_t w0 = rd_u32_le(words);
        uint32_t w1 = rd_u32_le(words + 4);
        if (w0 == 0xE7FFDEFF && w1 == 0xE7FFDEFF) {
            out.secure = NDS_SECURE_DECRYPTED;
        } else if (w0 != 0 || w1 != 0) {
            out.secure = NDS_SECURE_ENCRYPTED;
        }
        // Both words zero is a multiboot stub: secure stays NONE; a
        // homebrew layout (arm9 offset below 0x4000) never enters here.
    }

    struct NdsModcryptArea areas[2] = {};
    if (wants & NDS_SNIFF_WANT_MODCRYPT) {
        if ((unitcode & 2) == 0 || nds_modcrypt_areas(hdr, areas) == 0) {
            /* Checked: a non-DSi ROM, or a DSi one with no areas --
             * header 0x1C bit1 clear, or set with both descriptors at
             * 0x220 zero. This verdict comes from the header alone
             * (already read in full above), so it stands even on a
             * DS-mode dump. */
            out.modcrypt = NDS_MODCRYPT_STATE_NONE;
        } else if (out.dsi_area_missing) {
            /* DS-mode dump with areas in its header: those areas lie
             * in the DSi area this file does not hold, so no detect
             * ran and there is no state to report. Leave modcrypt at
             * its UNCHECKED default (not NONE, which means a checked
             * "no areas"); the dsi_area_missing=1 info line tells
             * callers why. */
            out.modcrypt = NDS_MODCRYPT_STATE_UNCHECKED;
        } else {
            /* The header's SHA1-HMAC digests of the decrypted ARM9i/ARM7i
             * binaries say which state the areas are in; digests matching
             * neither form (homebrew) report unknown. A failed read or
             * HMAC is an IO error (22), not an unknown verdict: the state
             * could not be checked at all. A cancelled detect is 13
             * with modcrypt still UNCHECKED: no state was checked. */
            if (cancelled && cancelled()) return 13;
            enum NdsModcryptState state = NDS_MODCRYPT_STATE_UNKNOWN;
            SniffProgress sp{&cancelled, &progress};
            errno = 0;
            int modcrypt_rc = nds_modcrypt_detect_state(
                fd, hdr, areas, out.file_size, &state, sniff_progress, &sp);
            if (modcrypt_rc == ECANCELED) return 13;
            if (modcrypt_rc != 0) {
                /* The detect's own rc is always EIO; report the failed
                 * read's errno instead (0 when none is available: a
                 * short read at EOF, or a crypto failure). */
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
    /* A retail dump carries the 0x88-byte Download Play RSA signature
     * ("ac" + 0x0001) right past the used size; trimming to the used
     * size alone would drop it, and single-card Download Play needs
     * it. Keep the block when it is there in full; used_size below
     * still reports the header value. */
    uint64_t trim_size = used;
    if (used >= 0x4000 && (uint64_t)used + 0x88 <= out.file_size) {
        uint8_t sig[4];
        errno = 0;
        prc = pread_full_polled(fd, sig, sizeof(sig), used, cancelled);
        if (prc == 0) return 13;
        if (prc < 0) { out.io_errno = errno; return 22; }
        if (sig[0] == 0x61 && sig[1] == 0x63 && sig[2] == 0x01 &&
            sig[3] == 0x00) {
            trim_size += 0x88;
        }
    }
    out.trim_size = trim_size;
    /* The header is 0x4000 bytes, so a used size below that would trim
     * the ROM to a non-ROM; like a zero used size it means trim is
     * unavailable, and used_size then reports the file size (a used
     * size past the end of the file is kept raw for the truncated-dump
     * check in nds_process_staged). */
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
        /* The one finding a complete file can still carry: a DS-mode
         * dump processed at its 0x80 NDS used size. The staged
         * process runs this check exactly once, so the note is
         * logged here. */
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
    /* Only truncated ROMs carry the key, so a complete ROM's info
     * text is unchanged. */
    if (info.truncated) out += "\ntruncated=1";
    /* Likewise only a DS-mode dump carries this key (its modcrypt
     * was not checked for want of areas in the file, or was checked
     * from the header alone and found none). */
    if (info.dsi_area_missing) out += "\ndsi_area_missing=1";
    return out;
}

int nds_process_staged(const char *path, int ops, const NdsInfo &info,
                       const std::function<void(const std::string &)> &log,
                       const std::function<void(int)> &progress,
                       const std::function<bool()> &cancelled) {
    auto emit = [&](const std::string &s) { if (log) log(s); };
    auto cancelled_now = [&]() -> bool { return cancelled && cancelled(); };

    /* Validate the flag combination before anything file-dependent:
     * an invalid combination is 21 even on a short file, so the
     * caller can tell a programming error from a truncated dump.
     * Bits 2 and 8 are invalid: there is no re-encryption. */
    if ((ops & ~(NDS_OP_SECURE_DECRYPT | NDS_OP_MODCRYPT_DECRYPT |
                 NDS_OP_TRIM)) != 0) {
        emit("ERR: invalid operation combination");
        return 21;
    }

    /* The truncated-dump check reads only info, so it runs before
     * the staged file is opened: a truncated info, and a file
     * shorter than the used size its header claims, are refused
     * (23) for every op set -- including a plain copy (ops 0),
     * which must not succeed silently on a file its own header says
     * is incomplete. It is the only truncation refusal that reads only
     * the sniff info; the secure-area length refusal below stays with
     * the staged file it checks. */
    if (int rc = nds_check_complete(info, log); rc != 0) return rc;

    /* The staged file is opened once, O_RDWR, and every step below
     * works through this fd and the header snapshot taken from it;
     * the only other open is inside the vendored
     * DecryptSecureArea, which keeps its path argument. The caller's
     * info is trusted as its sniff of this same file, but only after
     * one fstat of the staged fd confirms it: a staged size that
     * differs from info.file_size is an IO error (22), so a source
     * that shrank between sniff and staging copy can never be
     * trusted -- in particular a TRIM ftruncate must not extend a
     * short staged file with zeros up to the sniffed trim size. */
    FdGuard staged_fd;
    staged_fd.fd = open(path, O_RDWR);
    if (staged_fd.fd < 0) {
        int e = errno;
        emit("ERR: cannot open the staged file: " +
             std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
        return 22;
    }
    int fd = staged_fd.fd;

    struct stat st;
    if (fstat(fd, &st) != 0) {
        int e = errno;
        emit("ERR: cannot stat the staged file: " +
             std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
        return 22;
    }
    if (!S_ISREG(st.st_mode) || st.st_size < 0) {
        emit("ERR: staged file is not a regular file");
        return 22;
    }
    uint64_t file_size = (uint64_t)st.st_size;
    if (file_size != info.file_size) {
        emit("ERR: staged file size does not match the sniffed input");
        return 22;
    }

    uint8_t hdr[0x4000];
    struct NdsModcryptArea modcrypt_areas[2] = {};
    if (!pread_full(fd, hdr, sizeof(hdr), 0)) {
        int e = errno;
        emit("ERR: cannot read the staged file header: " +
             std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
        return 22;
    }

    /* Validate the rest before mutating anything. */
    if ((ops & NDS_OP_SECURE_DECRYPT) && info.secure == NDS_SECURE_NONE) {
        emit("ERR: this ROM has no secure area to decrypt");
        return 21;
    }
    if ((ops & NDS_OP_SECURE_DECRYPT) && file_size < 0x8000) {
        emit("ERR: file is truncated inside the secure area");
        return 23;
    }
    if ((ops & NDS_OP_MODCRYPT_DECRYPT) &&
        info.modcrypt == NDS_MODCRYPT_STATE_NONE) {
        emit("ERR: this ROM has no modcrypt areas");
        return 21;
    }
    if ((ops & NDS_OP_MODCRYPT_DECRYPT) && info.dsi_area_missing) {
        /* A DS-mode dump holds no DSi area, so the modcrypt areas are
         * not in this file to toggle (the sniff left the state
         * UNCHECKED for exactly that reason; a header-proven
         * no-areas ROM was already refused above): 21, like the
         * other op-not-applicable refusals here, rather than the
         * not-checked refusal below. */
        emit("ERR: DSi area missing (DS-mode dump); the modcrypt areas "
             "are not in this file");
        return 21;
    }
    if ((ops & NDS_OP_MODCRYPT_DECRYPT) &&
        info.modcrypt == NDS_MODCRYPT_STATE_UNCHECKED) {
        /* The sniff never checked the state (the caller skipped the
         * detect pass): answering with the "no modcrypt areas" NONE
         * verdict would misreport a caller error as a ROM property.
         * 21, like the invalid-ops refusal above. */
        emit("ERR: modcrypt state was not checked for this input");
        return 21;
    }
    if ((ops & NDS_OP_MODCRYPT_DECRYPT) &&
        info.modcrypt == NDS_MODCRYPT_STATE_UNKNOWN) {
        /* The header digests match neither the stored nor the decrypted
         * ARM9i/ARM7i bytes (e.g. homebrew with zeroed digests), so
         * toggling the areas could as easily encrypt plain binaries as
         * decrypt encrypted ones. Refuse rather than guess. */
        emit("ERR: modcrypt state cannot be verified for this ROM "
             "(header digests match neither form); refusing to "
             "decrypt the modcrypt areas");
        return 21;
    }
    /* An unusable trim size (trim_available false without the file
     * being shorter than the header claims) is not an error: the trim
     * below is skipped and the file is left untrimmed, so Trimmed
     * output formats still produce a copy. */

    /* The modcrypt areas are sanity-checked once, here, against the
     * pair parsed from the header snapshot and the staged file's own
     * size. A ROM with no areas already returned 21 above (modcrypt
     * NONE), so only sanity remains besides the count check against
     * the sniffed state; descriptors that cannot be applied to this
     * ROM are 21 (op not applicable), not an IO error. */
    if (ops & NDS_OP_MODCRYPT_DECRYPT) {
        int area_count = nds_modcrypt_areas(hdr, modcrypt_areas);
        if (area_count == 0 &&
            (info.modcrypt == NDS_MODCRYPT_STATE_DECRYPTED ||
             info.modcrypt == NDS_MODCRYPT_STATE_ENCRYPTED)) {
            /* A checked state implies areas in the sniffed header;
             * the staged header describing none is not the file the
             * sniff judged. */
            emit("ERR: staged modcrypt areas do not match the "
                 "sniffed input");
            return 22;
        }
        if (!nds_modcrypt_areas_sane(modcrypt_areas, file_size,
                                     info.arm9_rom_offset >= 0x4000)) {
            emit("ERR: a modcrypt area overlaps the header or the "
                 "secure area, or lies outside the file");
            return 21;
        }
    }

    if (cancelled_now()) return 13;

    /* Secure area, via the vendored ndstool code. Decrypting zeroes
     * the static area, exactly as ndstool -sd does, except on DSi
     * titles: ndstool zeroes 0x200..0x4000 as part of the NDS static
     * area, which on a DSi ROM holds the DSi header extension
     * (modcrypt descriptors, HMACs, RSA signature). The hdr snapshot
     * above still holds those bytes (DecryptSecureArea works
     * through its own FILE*, and fix_header_crc below touches only
     * 0x15E/0x15F), so they are restored from it after the op; see
     * the extended-header layout in ndstool's header.h. Modcrypt
     * below reads the preserved fields. */
    bool save_dsi_ext = (info.unitcode & 2) &&
                        (ops & NDS_OP_SECURE_DECRYPT) &&
                        info.secure != NDS_SECURE_DECRYPTED;
    auto restore_dsi_ext = [&]() -> bool {
        if (!save_dsi_ext) return true;
        return pwrite_full(fd, hdr + 0x200, 0x3E00, 0x200);
    };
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
            if (!restore_dsi_ext()) {
                emit("ERR: restoring the DSi header extension failed");
                return 22;
            }
            if (progress) progress(20);
            emit("secure area decrypted");
        }
    }
    if (cancelled_now()) return 13;

    /* Header CRC: a bad stored value never refuses the ROM (ndstool
     * decrypts regardless and preserves it on decrypt, leaving the
     * output's header CRC wrong). Recompute it here when an op was
     * requested and the sniff found it bad, so a successful process
     * writes a header CRC that checks out. A plain copy (ops 0) is
     * the one case that must stay byte-faithful: it was not asked to
     * fix anything, so it copies the bad value as-is. */
    if (!info.header_crc_ok && ops != 0) {
        emit("WARNING: header CRC mismatch; the ROM will still be "
             "processed and the header CRC recomputed in the output");
        if (!fix_header_crc(fd, hdr)) {
            emit("ERR: fixing the header CRC failed");
            return 22;
        }
        emit("header CRC fixed");
    }

    /* Modcrypt: AES-CTR, so the transform is its own inverse. The
     * state detected from the header digests (see nds_sniff_fd) makes
     * an already-decrypted request skip the area XOR: its areas are
     * plain already, and XORing them would encrypt them. An
     * unverifiable (unknown) state was refused above, before
     * anything mutated. Both states then run the same header tail:
     * DECRYPTED is only reachable with header 0x1C bit1 set
     * (nds_modcrypt_areas gates on it), so plain areas under a set
     * bit -- a pre-bit-clear output of this app, or another tool's
     * decrypt that left the bit -- must have the bit cleared and the
     * header CRC recomputed exactly as after a fresh decrypt.
     * Readers key the modcrypt decrypt off that bit alone (melonDS's
     * DSi direct boot and nds-bootstrap decrypt the areas whenever
     * it is set, with no state check), so leaving it set would have
     * them re-encrypt the plain areas. The area descriptors at
     * 0x220..0x22F stay as they are: with bit1 clear no reader uses
     * them. The header fields the pass reads (0x300, 0x314, 0x350)
     * sit in the preserved DSi extension. */
    if (ops & NDS_OP_MODCRYPT_DECRYPT) {
        if (info.modcrypt == NDS_MODCRYPT_STATE_DECRYPTED) {
            emit("modcrypt areas already decrypted; clearing the "
                 "modcrypt header flag");
        } else {
            emit("decrypting modcrypt areas");
            ModcryptProgress mp{&progress, &cancelled};
            int mrc = nds_modcrypt_apply(fd, hdr, modcrypt_areas,
                                         modcrypt_progress, &mp);
            if (mrc == ECANCELED) return 13;
            if (mrc != 0) {
                emit("ERR: modcrypt pass failed (IO error)");
                return 22;
            }
        }
        /* The areas are decrypted now (or already were), so clear
         * header 0x1C bit1 ("Modcrypted", GBATEK) in the staged file
         * and in the hdr snapshot when it is set, then recompute the
         * header CRC over the changed header (0x1C lies in its
         * 0x000..0x15D range). */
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
