/* SPDX-License-Identifier: GPL-3.0-only */

/* DSi modcrypt (GBATEK, "DSi Cartridge Header" / "Modcrypt (AES-CTR)").
 *
 * The regions described at header 0x220..0x22F are XORed with an AES-CTR
 * keystream; the transform is its own inverse, so applying it decrypts
 * the areas. The key
 * is derived from the header itself: for retail titles
 *   Key = ROL42((Key_X XOR Key_Y) + FFFEFB4E295902582A680F5F1A4F3E79)
 * with Key_X = "Nintendo" || gamecode || reversed(gamecode) and
 * Key_Y = header[0x350..0x35F]; debug titles (0x1C bit2 set, or 0x1BF
 * bit7 set) use header[0x00..0x0F] directly. The AES key is derived
 * per title from header fields plus GBATEK's fixed scrambler constant;
 * the only other fixed key is ndstool's HMAC-SHA1 key used for state
 * detection, below. Area 1's IV is header[0x300..0x30F], area 2's is
 * header[0x314..0x323]; the DSi AES engine works on byte-reversed
 * keys and counters, incremented big-endian over the reversed bytes
 * (equivalently little-endian over the header bytes).
 */
#include "nds_modcrypt.h"

#include "io_util.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "mbedtls/aes.h"
#include "mbedtls/md.h"

#define MODCRYPT_FLAG_OFFSET 0x1Cu
#define MODCRYPT_FLAG_ENABLED 0x02u
#define MODCRYPT_FLAG_DEBUG_KEY 0x04u
#define MODCRYPT_DEBUG_FLAG_OFFSET 0x1BFu
#define MODCRYPT_DEBUG_FLAG 0x80u

#define MODCRYPT_AREA1_OFFSET 0x220u
#define MODCRYPT_AREA2_OFFSET 0x228u
#define MODCRYPT_AREA1_IV 0x300u
#define MODCRYPT_KEY_Y 0x350u

#define MODCRYPT_CHUNK 0x8000u

#define SECURE_AREA_OFFSET 0x4000u
#define SECURE_AREA_SIZE 0x4000u

/* 128-bit addition over little-endian bytes (byte 0 is least
 * significant), as in GBATEK's "Key = ((Key_X XOR Key_Y) + const)". */
static void add128_le(uint8_t v[16], const uint8_t c[16]) {
    unsigned int carry = 0;
    for (int i = 0; i < 16; i++) {
        unsigned int s = (unsigned int)v[i] + c[i] + carry;
        v[i] = (uint8_t)s;
        carry = s >> 8;
    }
}

/* Rotate a little-endian 128-bit value left by 42 bits. */
static void rol42_le(uint8_t v[16]) {
    uint8_t out[16];
    const int byte_shift = 42 / 8;   /* 5 */
    const int bit_shift = 42 % 8;    /* 2 */
    for (int i = 0; i < 16; i++) {
        uint8_t lo = v[(i - byte_shift + 16) % 16];
        uint8_t hi = v[(i - byte_shift - 1 + 16) % 16];
        out[i] = (uint8_t)((lo << bit_shift) | (hi >> (8 - bit_shift)));
    }
    memcpy(v, out, 16);
}

static void derive_key(const uint8_t *header, uint8_t key[16]) {
    if ((header[MODCRYPT_FLAG_OFFSET] & MODCRYPT_FLAG_DEBUG_KEY) ||
        (header[MODCRYPT_DEBUG_FLAG_OFFSET] & MODCRYPT_DEBUG_FLAG)) {
        memcpy(key, header, 16);
        return;
    }

    /* FFFEFB4E295902582A680F5F1A4F3E79h, little-endian bytes. */
    static const uint8_t kConstant[16] = {
        0x79, 0x3E, 0x4F, 0x1A, 0x5F, 0x0F, 0x68, 0x2A,
        0x58, 0x02, 0x59, 0x29, 0x4E, 0xFB, 0xFE, 0xFF,
    };
    uint8_t key_x[16];
    memcpy(key_x, "Nintendo", 8);
    memcpy(key_x + 8, header + 0x0C, 4);          /* gamecode, forwards  */
    key_x[12] = header[0x0F];                     /* gamecode, backwards */
    key_x[13] = header[0x0E];
    key_x[14] = header[0x0D];
    key_x[15] = header[0x0C];

    for (int i = 0; i < 16; i++) {
        key[i] = (uint8_t)(key_x[i] ^ header[MODCRYPT_KEY_Y + i]);
    }
    add128_le(key, kConstant);
    rol42_le(key);
}

int nds_modcrypt_areas(const uint8_t *header, struct NdsModcryptArea areas[2]) {
    /* Both slots are defined on every return path, including the
     * disabled one below, so a caller may pass areas[] on to
     * nds_modcrypt_areas_sane without reading uninitialised memory. */
    areas[0].offset = areas[0].size = 0;
    areas[1].offset = areas[1].size = 0;
    if (!(header[MODCRYPT_FLAG_OFFSET] & MODCRYPT_FLAG_ENABLED)) {
        return 0;
    }
    int count = 0;
    for (int i = 0; i < 2; i++) {
        uint32_t off = MODCRYPT_AREA1_OFFSET + (uint32_t)i * 8;
        areas[i].offset = rd_u32_le(header + off);
        areas[i].size = rd_u32_le(header + off + 4);
        if (areas[i].size != 0) {
            count++;
        }
    }
    return count;
}

int nds_modcrypt_areas_sane(const struct NdsModcryptArea areas[2],
                            uint64_t file_size) {
    /* The header (0x0000..0x4000) and the secure area (0x4000..0x8000)
     * are never rewritten by a modcrypt pass; the secure range is
     * refused whether or not this header claims a secure area (see
     * the header file). The two areas may overlap each other
     * (GBATEK, "Modcrypt (AES-CTR)"): applying one then the other XORs
     * their shared bytes with both keystreams, which is the defined
     * transform. */
    const uint64_t secure_begin = SECURE_AREA_OFFSET;
    const uint64_t secure_end = secure_begin + SECURE_AREA_SIZE;
    for (int i = 0; i < 2; i++) {
        if (areas[i].size == 0) continue;
        const uint64_t begin = areas[i].offset;
        const uint64_t end = begin + areas[i].size;
        if (begin < SECURE_AREA_OFFSET || end > file_size) return 0;
        if (begin < secure_end && secure_begin < end) {
            return 0;
        }
    }
    return 1;
}

/* The DSi AES engine takes the key and counter byte-reversed, and the
 * counter increments big-endian over those reversed bytes (i.e.
 * little-endian over the header IV bytes). */
static void reverse16(const uint8_t in[16], uint8_t out[16]) {
    for (int i = 0; i < 16; i++) {
        out[i] = in[15 - i];
    }
}

/* Add a small block count to a byte-reversed (big-endian) counter. */
static void add_be128_u64(uint8_t ctr[16], uint64_t v) {
    unsigned int carry = 0;
    for (int i = 15; i >= 0; i--) {
        unsigned int s = (unsigned int)ctr[i] + (unsigned int)(v & 0xFFu) + carry;
        ctr[i] = (uint8_t)s;
        carry = s >> 8;
        v >>= 8;
    }
}

/* The keystream block of modcrypt area a at block_index within the
 * area, in file byte order: the reversed IV advanced by block_index,
 * encrypted, and the result reversed. This is the one definition of
 * the keystream; both the streaming pass in nds_modcrypt_apply and
 * the segment computation in state detection XOR through it, so the
 * two cannot drift apart. Returns 0, or -1 on a crypto failure. */
static int modcrypt_stream_block(mbedtls_aes_context *aes,
                                 const uint8_t *header, int a,
                                 uint64_t block_index, uint8_t stream[16]) {
    uint8_t ctr[16];
    uint8_t raw[16];
    reverse16(header + MODCRYPT_AREA1_IV + (a ? 0x14 : 0), ctr);
    add_be128_u64(ctr, block_index);
    if (mbedtls_aes_crypt_ecb(aes, MBEDTLS_AES_ENCRYPT, ctr, raw) != 0) {
        return -1;
    }
    reverse16(raw, stream);
    return 0;
}

/* XORs buf[0..len) with area a's keystream at area-relative offset
 * rel. Returns 0, or -1 on a crypto failure. */
static int modcrypt_xor_segment(mbedtls_aes_context *aes,
                                const uint8_t *header, int a, uint64_t rel,
                                uint8_t *buf, size_t len) {
    size_t done = 0;
    while (done < len) {
        uint8_t stream[16];
        if (modcrypt_stream_block(aes, header, a, (rel + done) / 16,
                                  stream) != 0) {
            return -1;
        }
        size_t intra = (size_t)((rel + done) % 16);
        size_t take = len - done < 16 - intra ? len - done : 16 - intra;
        for (size_t j = 0; j < take; j++) {
            buf[done + j] ^= stream[intra + j];
        }
        done += take;
    }
    return 0;
}

/* Reads exactly want bytes at pos into buf, cancel-aware while the
 * fd stalls: a plain blocking pread on a provider-backed fd (the
 * sniff path's picked file) parks past Stop, because the progress
 * poll at the chunk top is only reached once the read returns. With
 * a progress callback the read therefore runs non-blocking (the
 * fd's flags are restored on every exit; an fd already non-blocking
 * keeps its mode) behind poll() slices of 100 ms -- archive_core.cpp's
 * read_streaming shape, and copy_file.h's write_all guard for the
 * ready-at-once case: a regular-file proxy polls ready at once yet
 * stalls inside pread, so the readiness poll alone would break out
 * into the same blocking read; with O_NONBLOCK set the stalled
 * pread answers EAGAIN and loops back to the slices. The progress
 * token is checked on every poll iteration, ready or not, so a
 * provider that polls ready while pread answers EAGAIN settles as
 * cancelled within one iteration instead of spinning past Stop; the
 * EAGAIN retry also sleeps briefly, so a provider that polls ready
 * at once yet keeps answering EAGAIN is waited on, not busy-spun
 * (the token check still runs on the next poll iteration).
 * percent is the caller's chunk-top percentage, repeated while the
 * chunk is in flight. Returns 0, ECANCELED when progress requested
 * an abort, or -1 on a read failure (errno preserved; 0 on an EOF
 * short read, which has no errno of its own -- a retry iteration's
 * EAGAIN/EINTR must not be reported for it, and a successful read
 * likewise leaves errno 0, so a later non-read failure in the
 * caller inherits the caller's preset 0, not a stale retry errno).
 * With no progress callback there is nobody to cancel, and the
 * plain blocking pread_full keeps its old behaviour. */
static int pread_full_polled(int fd, uint8_t *buf, size_t want,
                             uint64_t pos,
                             int (*progress)(void *ctx, int percent),
                             void *ctx, int percent) {
    if (progress == NULL) {
        return pread_full(fd, buf, want, pos) ? 0 : -1;
    }
    int saved_flags = fcntl(fd, F_GETFL, 0);
    int restore_flags = 0;
    if (saved_flags >= 0 && (saved_flags & O_NONBLOCK) == 0 &&
        fcntl(fd, F_SETFL, saved_flags | O_NONBLOCK) == 0) {
        restore_flags = 1;
    }
    int rc = 0;
    size_t got = 0;
    while (got < want && rc == 0) {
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
            if (progress(ctx, percent) != 0) {
                rc = ECANCELED;
                break;
            }
            if (ready > 0 &&
                (pfd.revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
                break;
            }
        }
        if (rc != 0) break;
        ssize_t n;
        do {
            n = pread(fd, buf + got, want - got, (off_t)(pos + got));
        } while (n < 0 && errno == EINTR);
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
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
        if (n <= 0) {
            if (n == 0) errno = 0;  /* EOF short read: no errno to report */
            rc = -1;
            break;
        }
        got += (size_t)n;
    }
    if (rc == 0) errno = 0;  /* a retry's EAGAIN/EINTR must not outlive the read */
    if (restore_flags) {
        int saved_errno = errno;
        int rc_flags = fcntl(fd, F_SETFL, saved_flags);
        (void)rc_flags;
        errno = saved_errno;
    }
    return rc;
}

int nds_modcrypt_apply(int fd, const uint8_t *header,
                       const struct NdsModcryptArea areas[2],
                       int (*progress)(void *ctx, int percent), void *ctx) {
    if (fd < 0 || header == NULL || areas == NULL) {
        return EINVAL;
    }
    uint64_t total = 0;
    for (int i = 0; i < 2; i++) {
        total += areas[i].size;
    }
    if (total == 0) {
        return EINVAL;
    }

    uint8_t key[16];
    derive_key(header, key);
    uint8_t key_rev[16];
    reverse16(key, key_rev);

    mbedtls_aes_context aes;
    mbedtls_aes_init(&aes);
    int rc = mbedtls_aes_setkey_enc(&aes, key_rev, 128);
    if (rc != 0) {
        mbedtls_aes_free(&aes);
        return EIO;
    }

    uint8_t buf[MODCRYPT_CHUNK];
    uint64_t done = 0;
    for (int a = 0; a < 2 && rc == 0; a++) {
        if (areas[a].size == 0) {
            continue;
        }
        uint32_t remaining = areas[a].size;
        uint64_t pos = areas[a].offset;
        while (remaining > 0) {
            if (progress != NULL && total > 0 &&
                progress(ctx, (int)(done * 100 / total)) != 0) {
                rc = ECANCELED;
                break;
            }
            size_t want = remaining < MODCRYPT_CHUNK ? remaining : MODCRYPT_CHUNK;
            int prc = pread_full_polled(fd, buf, want, pos, progress, ctx,
                                        (int)(done * 100 / total));
            if (prc == ECANCELED) {
                rc = ECANCELED;
                break;
            }
            if (prc != 0 ||
                modcrypt_xor_segment(&aes, header, a, pos - areas[a].offset,
                                     buf, want) != 0 ||
                !pwrite_full(fd, buf, want, pos)) {
                rc = EIO;
                break;
            }
            pos += want;
            done += want;
            remaining -= (uint32_t)want;
        }
    }
    if (rc == 0 && progress != NULL && progress(ctx, 100) != 0) {
        rc = ECANCELED;
    }
    mbedtls_aes_free(&aes);
    return rc;
}

/* ------------------------------------------------------------------ */
/* Modcrypt state detection.
 *
 * The DSi header stores SHA1-HMAC digests of the decrypted ARM9i
 * (0x350) and ARM7i (0x364) binaries (digests cover the binaries at
 * 0x1C0/0x1CC and 0x1D0/0x1DC). The key and the HMAC construction are
 * devkitPro ndstool's (source/ndscreate.cpp:43-75, GPL-3.0, the same
 * project the secure-area code is vendored from; also used at
 * ndscreate.cpp:783-784). Comparing the digests against the stored
 * bytes and against the modcrypt-decrypted bytes tells which state
 * the areas are in; homebrew with zeroed or garbage digests matches
 * neither form and reports UNKNOWN. Both forms are streamed in one
 * pass over each binary (ARM9i can be megabytes), so nothing here
 * loads a whole region. */

#define HEADER_ARM9I_OFFSET 0x1C0u
#define HEADER_ARM9I_SIZE 0x1CCu
#define HEADER_ARM7I_OFFSET 0x1D0u
#define HEADER_ARM7I_SIZE 0x1DCu
#define HEADER_HMAC_ARM9I 0x350u
#define HEADER_HMAC_ARM7I 0x364u

#define HMAC_CHUNK 8192u

/* hmac_sha1_key from devkitPro ndstool source/ndscreate.cpp:43-50. */
static const uint8_t kHmacSha1Key[64] = {
    0x21, 0x06, 0xC0, 0xDE, 0xBA, 0x98, 0xCE, 0x3F,
    0xA6, 0x92, 0xE3, 0x9D, 0x46, 0xF2, 0xED, 0x01,
    0x76, 0xE3, 0xCC, 0x08, 0x56, 0x23, 0x63, 0xFA,
    0xCA, 0xD4, 0xEC, 0xDF, 0x9A, 0x62, 0x78, 0x34,
    0x8F, 0x6D, 0x63, 0x3C, 0xFE, 0x22, 0xCA, 0x92,
    0x20, 0x88, 0x97, 0x23, 0xD2, 0xCF, 0xAE, 0xC2,
    0x32, 0x67, 0x8D, 0xFE, 0xCA, 0x83, 0x64, 0x98,
    0xAC, 0xFD, 0x3E, 0x37, 0x87, 0x46, 0x58, 0x24,
};

/* The HMAC-SHA1 runs through mbedtls_md_hmac_* (the 64-byte key above
 * is exactly the SHA1 block size); only the key itself is ndstool's. */

/* Streams the binary at [region_off, region_off+region_size) once,
 * feeding the stored form to one HMAC and the decrypted form (every
 * byte XORed with the keystream of each modcrypt area overlapping it,
 * composing keystreams exactly as nds_modcrypt_apply applies the
 * areas in turn, through the same modcrypt_xor_segment) to another.
 * Sets *stored_match / *decrypted_match when a form's digest equals
 * the 20 bytes at header+digest_off. progress, when non-NULL, is
 * polled at the top of every chunk (mirroring nds_modcrypt_apply)
 * with the percentage of total bytes streamed so far (*done_io,
 * advanced here by each chunk), and again inside each chunk's read
 * while the fd stalls (pread_full_polled); a nonzero answer aborts.
 * Returns 0,
 * ECANCELED when progress requested an abort, or -1 on a
 * read/crypto failure (caller fails the whole detect with EIO; no
 * verdict is drawn from partial evidence). */
static int binary_digest_matches(int fd, const uint8_t *header,
                                 uint32_t region_off, uint32_t region_size,
                                 const struct NdsModcryptArea areas[2],
                                 uint32_t digest_off,
                                 mbedtls_aes_context *aes,
                                 int *stored_match, int *decrypted_match,
                                 int (*progress)(void *ctx, int percent),
                                 void *ctx, uint64_t *done_io,
                                 uint64_t total_bytes) {
    mbedtls_md_context_t stored;
    mbedtls_md_context_t decrypted;
    uint8_t buf[HMAC_CHUNK];
    uint8_t dec[HMAC_CHUNK];
    uint8_t out[20];
    int rc = 0;

    *stored_match = 0;
    *decrypted_match = 0;
    mbedtls_md_init(&stored);
    mbedtls_md_init(&decrypted);
    const mbedtls_md_info_t *md_info =
        mbedtls_md_info_from_type(MBEDTLS_MD_SHA1);
    if (md_info == NULL ||
        mbedtls_md_setup(&stored, md_info, 1) != 0 ||
        mbedtls_md_setup(&decrypted, md_info, 1) != 0 ||
        mbedtls_md_hmac_starts(&stored, kHmacSha1Key,
                                sizeof(kHmacSha1Key)) != 0 ||
        mbedtls_md_hmac_starts(&decrypted, kHmacSha1Key,
                                sizeof(kHmacSha1Key)) != 0) {
        mbedtls_md_free(&stored);
        mbedtls_md_free(&decrypted);
        return -1;
    }

    uint64_t pos = region_off;
    uint32_t remaining = region_size;
    while (remaining > 0 && rc == 0) {
        if (progress != NULL && total_bytes > 0 &&
            progress(ctx, (int)(*done_io * 100 / total_bytes)) != 0) {
            mbedtls_md_free(&stored);
            mbedtls_md_free(&decrypted);
            return ECANCELED;
        }
        size_t want = remaining < HMAC_CHUNK ? remaining : HMAC_CHUNK;
        /* Cancel-aware read: on the sniff path fd is the picked
         * provider's, and a plain blocking pread_full here would
         * park past Stop for as long as the provider stalls -- the
         * chunk-top poll above is only reached once it returns. */
        int prc = pread_full_polled(fd, buf, want, pos, progress, ctx,
                                    total_bytes > 0
                                        ? (int)(*done_io * 100 / total_bytes)
                                        : 0);
        if (prc == ECANCELED) {
            mbedtls_md_free(&stored);
            mbedtls_md_free(&decrypted);
            return ECANCELED;
        }
        if (prc != 0) {
            rc = -1;
            break;
        }
        memcpy(dec, buf, want);
        for (int a = 0; a < 2; a++) {
            if (areas[a].size == 0) continue;
            uint64_t area_begin = areas[a].offset;
            uint64_t area_end = area_begin + areas[a].size;
            uint64_t seg = pos > area_begin ? pos : area_begin;
            uint64_t seg_end = pos + want < area_end ? pos + want : area_end;
            if (seg < seg_end) {
                if (modcrypt_xor_segment(aes, header, a, seg - area_begin,
                                         dec + (seg - pos),
                                         (size_t)(seg_end - seg)) != 0) {
                    mbedtls_md_free(&stored);
                    mbedtls_md_free(&decrypted);
                    return -1;
                }
            }
        }
        if (mbedtls_md_hmac_update(&stored, buf, want) != 0 ||
            mbedtls_md_hmac_update(&decrypted, dec, want) != 0) {
            rc = -1;
            break;
        }
        *done_io += want;
        pos += want;
        remaining -= (uint32_t)want;
    }
    if (rc != 0) {
        mbedtls_md_free(&stored);
        mbedtls_md_free(&decrypted);
        return -1;
    }
    /* Both digests are finished (and both contexts freed) even when
     * the first finish fails. */
    int stored_ok = mbedtls_md_hmac_finish(&stored, out) == 0;
    mbedtls_md_free(&stored);
    if (stored_ok && memcmp(out, header + digest_off, 20) == 0) {
        *stored_match = 1;
    }
    int decrypted_ok = mbedtls_md_hmac_finish(&decrypted, out) == 0;
    mbedtls_md_free(&decrypted);
    if (decrypted_ok && memcmp(out, header + digest_off, 20) == 0) {
        *decrypted_match = 1;
    }
    return (stored_ok && decrypted_ok) ? 0 : -1;
}

/* Whether the union of the checked binaries that matched one form
 * (the stored form when use_stored, the decrypted form otherwise)
 * spans every byte of area. At most two binaries are checked, so the
 * union test is a short sweep: repeatedly extend the covered prefix
 * with any matching binary that starts at or before it. The last
 * bytes of an area need no binary of their own when they are the
 * trailing padding of the final AES block: a modcrypt area size is
 * the binary size rounded up to a multiple of 16 (GBATEK, "DSi
 * Cartridge Header": usually min(4000h,ARM9iSize+Fh AND not Fh)), so
 * a retail area can end up to 15 bytes past its binary, inside the
 * block the binary's last bytes already vouched for. That padding
 * counts as covered only under that exact correspondence: the
 * matched binary that ends at the covered prefix must start at the
 * area offset and its size rounded up to a multiple of 16 must
 * equal the area size. Checking only the tail length would credit
 * up to 15 in-area bytes past a binary that merely ends near the
 * area end -- one starting before the area, or a second binary
 * extending the union -- none of which is the retail padding the
 * correspondence describes, so those settle UNKNOWN. A whole extra
 * block (16 or more uncovered bytes) or an interior gap still
 * fails. */
static int area_spanned(int use_stored, const struct NdsModcryptArea *area,
                        const uint32_t region_offs[2],
                        const uint32_t region_sizes[2],
                        const int bin_stored[2],
                        const int bin_decrypted[2]) {
    uint64_t end = (uint64_t)area->offset + area->size;
    uint64_t covered = area->offset;
    int covered_by = -1;
    for (int iter = 0; iter < 2; iter++) {
        uint64_t best = covered;
        int best_by = covered_by;
        for (int i = 0; i < 2; i++) {
            if (use_stored ? !bin_stored[i] : !bin_decrypted[i]) continue;
            uint64_t begin = region_offs[i];
            uint64_t bin_end = begin + region_sizes[i];
            if (begin <= covered && bin_end > best) {
                best = bin_end;
                best_by = i;
            }
        }
        if (best == covered) break;
        covered = best;
        covered_by = best_by;
    }
    if (covered >= end) return 1;
    /* end - covered < 16 means the covered prefix reaches into the
     * area's final 16-byte block (and, area->size being a nonzero
     * multiple of 16 here, at least one byte of that block is
     * covered): the uncovered tail can only be that block's padding
     * when the binary ending at covered is the area's own binary --
     * it starts at the area offset and the area size is its size
     * rounded up to a multiple of 16. Anything else leaves the tail
     * unverified and reports UNKNOWN. */
    if (area->size % 16 != 0 || end - covered >= 16 || covered_by < 0) {
        return 0;
    }
    uint64_t rounded =
        ((uint64_t)region_sizes[covered_by] + 15) & ~(uint64_t)15;
    return region_offs[covered_by] == area->offset &&
           rounded == area->size;
}

int nds_modcrypt_detect_state(int fd, const uint8_t *header,
                              const struct NdsModcryptArea areas[2],
                              uint64_t file_size,
                              enum NdsModcryptState *state_out,
                              int (*progress)(void *ctx, int percent),
                              void *ctx) {
    if (fd < 0 || header == NULL || areas == NULL || state_out == NULL) return EINVAL;
    *state_out = NDS_MODCRYPT_STATE_UNKNOWN;
    if (areas[0].size == 0 && areas[1].size == 0) {
        *state_out = NDS_MODCRYPT_STATE_NONE;
        return 0;
    }

    uint8_t key[16];
    derive_key(header, key);
    uint8_t key_rev[16];
    reverse16(key, key_rev);
    mbedtls_aes_context aes;
    mbedtls_aes_init(&aes);
    if (mbedtls_aes_setkey_enc(&aes, key_rev, 128) != 0) {
        mbedtls_aes_free(&aes);
        return EIO;
    }

    static const struct {
        uint32_t offset_field;
        uint32_t size_field;
        uint32_t digest_off;
    } binaries[2] = {
        {HEADER_ARM9I_OFFSET, HEADER_ARM9I_SIZE, HEADER_HMAC_ARM9I},
        {HEADER_ARM7I_OFFSET, HEADER_ARM7I_SIZE, HEADER_HMAC_ARM7I},
    };
    /* The binaries worth streaming (in file, nonzero, overlapping a
     * modcrypt area), worked out before any HMAC runs so the progress
     * percentage has its total. overlaps_mask[i] says which areas
     * binary i overlaps, for the coverage check below. */
    uint32_t region_offs[2] = {0, 0};
    uint32_t region_sizes[2] = {0, 0};
    unsigned int overlaps_mask[2] = {0, 0};
    uint64_t total_bytes = 0;
    for (int i = 0; i < 2; i++) {
        uint32_t region_off = rd_u32_le(header + binaries[i].offset_field);
        uint32_t region_size = rd_u32_le(header + binaries[i].size_field);
        if (region_size == 0 ||
            (uint64_t)region_off + region_size > file_size) {
            continue;   /* no evidence from this binary */
        }
        /* A binary overlapped by no modcrypt area has identical stored
         * and decrypted forms, so its digest match (e.g. a plain ARM7i
         * when only part of ARM9i is modcrypted) says nothing about the
         * areas' state. Any overlap, even partial, still gets the
         * binary streamed; whether its verdict covers an area is the
         * spanning check below, not the overlap. */
        unsigned int mask = 0;
        for (int a = 0; a < 2; a++) {
            if (areas[a].size == 0) continue;
            uint64_t area_begin = areas[a].offset;
            uint64_t area_end = area_begin + areas[a].size;
            if (area_begin < (uint64_t)region_off + region_size &&
                (uint64_t)region_off < area_end) {
                mask |= 1u << a;
            }
        }
        if (mask == 0) {
            continue;   /* no evidence from this binary */
        }
        region_offs[i] = region_off;
        region_sizes[i] = region_size;
        overlaps_mask[i] = mask;
        total_bytes += region_size;
    }

    int decrypted_evidence = 0;
    int encrypted_evidence = 0;
    /* Which form each checked binary matched (both zero for a binary
     * excluded above or matching neither form), for the coverage
     * check below. */
    int bin_stored[2] = {0, 0};
    int bin_decrypted[2] = {0, 0};
    uint64_t done = 0;
    for (int i = 0; i < 2; i++) {
        if (overlaps_mask[i] == 0) continue;
        int stored_match = 0;
        int decrypted_match = 0;
        int drc = binary_digest_matches(fd, header, region_offs[i],
                                        region_sizes[i], areas,
                                        binaries[i].digest_off, &aes,
                                        &stored_match, &decrypted_match,
                                        progress, ctx, &done, total_bytes);
        if (drc == ECANCELED) {
            mbedtls_aes_free(&aes);
            return ECANCELED;
        }
        if (drc != 0) {
            /* A failed read/HMAC is no verdict at all: fail the
             * detect with EIO rather than let the other binary's
             * evidence alone decide the state. */
            mbedtls_aes_free(&aes);
            return EIO;
        }
        if (stored_match) {
            bin_stored[i] = 1;
            decrypted_evidence = 1;
        } else if (decrypted_match) {
            bin_decrypted[i] = 1;
            encrypted_evidence = 1;
        }
        /* Matched neither form: no evidence; the coverage check
         * below treats this binary as contesting every area it
         * overlaps. */
    }
    int cancelled_final = progress != NULL && total_bytes > 0 &&
                          progress(ctx, 100) != 0;
    mbedtls_aes_free(&aes);
    if (cancelled_final) return ECANCELED;

    /* Coverage is spanning, not overlap: an area is covered for a
     * form only when the binaries that matched that form together
     * span it (areas may run past the binaries into data no digest
     * vouches for, beyond the final AES block's padding -- see
     * area_spanned), and a checked binary overlapping the area but
     * matching neither form contests it -- its bytes in the overlap
     * are neither the stored nor the decrypted form, so no other
     * binary's match vouches for them. Either failure reports
     * UNKNOWN rather than letting one binary's verdict ride over
     * bytes it never vouched for. */
    int all_stored = 1;
    int all_decrypted = 1;
    int contested = 0;
    for (int a = 0; a < 2; a++) {
        if (areas[a].size == 0) continue;
        for (int i = 0; i < 2; i++) {
            if ((overlaps_mask[i] & (1u << a)) && !bin_stored[i] &&
                !bin_decrypted[i]) {
                contested = 1;
            }
        }
        if (!area_spanned(1, &areas[a], region_offs, region_sizes,
                          bin_stored, bin_decrypted)) {
            all_stored = 0;
        }
        if (!area_spanned(0, &areas[a], region_offs, region_sizes,
                          bin_stored, bin_decrypted)) {
            all_decrypted = 0;
        }
    }
    if (!contested && all_stored && !encrypted_evidence) {
        *state_out = NDS_MODCRYPT_STATE_DECRYPTED;
    } else if (!contested && all_decrypted && !decrypted_evidence) {
        *state_out = NDS_MODCRYPT_STATE_ENCRYPTED;
    }
    return 0;
}
