/* SPDX-License-Identifier: GPL-3.0-only */

#include "nds_modcrypt.h"

#include "io_util.h"

#include <errno.h>
#include <string.h>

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

static void add128_le(uint8_t v[16], const uint8_t c[16]) {
    unsigned int carry = 0;
    for (int i = 0; i < 16; i++) {
        unsigned int s = (unsigned int)v[i] + c[i] + carry;
        v[i] = (uint8_t)s;
        carry = s >> 8;
    }
}

static void rol42_le(uint8_t v[16]) {
    uint8_t out[16];
    const int byte_shift = 42 / 8;
    const int bit_shift = 42 % 8;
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

    static const uint8_t kConstant[16] = {
        0x79, 0x3E, 0x4F, 0x1A, 0x5F, 0x0F, 0x68, 0x2A,
        0x58, 0x02, 0x59, 0x29, 0x4E, 0xFB, 0xFE, 0xFF,
    };
    uint8_t key_x[16];
    memcpy(key_x, "Nintendo", 8);
    memcpy(key_x + 8, header + 0x0C, 4);
    key_x[12] = header[0x0F];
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
                            uint64_t file_size, int secure_present) {
    const uint64_t secure_begin = SECURE_AREA_OFFSET;
    const uint64_t secure_end = secure_begin + SECURE_AREA_SIZE;
    for (int i = 0; i < 2; i++) {
        if (areas[i].size == 0) continue;
        const uint64_t begin = areas[i].offset;
        const uint64_t end = begin + areas[i].size;
        if (begin < SECURE_AREA_OFFSET || end > file_size) return 0;
        if (secure_present && begin < secure_end && secure_begin < end) {
            return 0;
        }
    }
    return 1;
}

static void reverse16(const uint8_t in[16], uint8_t out[16]) {
    for (int i = 0; i < 16; i++) {
        out[i] = in[15 - i];
    }
}

static void add_be128_u64(uint8_t ctr[16], uint64_t v) {
    unsigned int carry = 0;
    for (int i = 15; i >= 0; i--) {
        unsigned int s = (unsigned int)ctr[i] + (unsigned int)(v & 0xFFu) + carry;
        ctr[i] = (uint8_t)s;
        carry = s >> 8;
        v >>= 8;
    }
}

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
            if (!pread_full(fd, buf, want, pos) ||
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

#define HEADER_ARM9I_OFFSET 0x1C0u
#define HEADER_ARM9I_SIZE 0x1CCu
#define HEADER_ARM7I_OFFSET 0x1D0u
#define HEADER_ARM7I_SIZE 0x1DCu
#define HEADER_HMAC_ARM9I 0x350u
#define HEADER_HMAC_ARM7I 0x364u

#define HMAC_CHUNK 8192u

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
        if (!pread_full(fd, buf, want, pos)) {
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
    uint32_t region_offs[2] = {0, 0};
    uint32_t region_sizes[2] = {0, 0};
    int overlaps[2] = {0, 0};
    uint64_t total_bytes = 0;
    for (int i = 0; i < 2; i++) {
        uint32_t region_off = rd_u32_le(header + binaries[i].offset_field);
        uint32_t region_size = rd_u32_le(header + binaries[i].size_field);
        if (region_size == 0 ||
            (uint64_t)region_off + region_size > file_size) {
            continue;
        }
        int any_overlap = 0;
        for (int a = 0; a < 2; a++) {
            if (areas[a].size == 0) continue;
            uint64_t area_begin = areas[a].offset;
            uint64_t area_end = area_begin + areas[a].size;
            if (area_begin < (uint64_t)region_off + region_size &&
                (uint64_t)region_off < area_end) {
                any_overlap = 1;
            }
        }
        if (!any_overlap) {
            continue;
        }
        region_offs[i] = region_off;
        region_sizes[i] = region_size;
        overlaps[i] = 1;
        total_bytes += region_size;
    }

    int decrypted_evidence = 0;
    int encrypted_evidence = 0;
    uint64_t done = 0;
    for (int i = 0; i < 2; i++) {
        if (!overlaps[i]) continue;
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
            mbedtls_aes_free(&aes);
            return EIO;
        }
        if (stored_match) {
            decrypted_evidence = 1;
        } else if (decrypted_match) {
            encrypted_evidence = 1;
        }
    }
    int cancelled_final = progress != NULL && total_bytes > 0 &&
                          progress(ctx, 100) != 0;
    mbedtls_aes_free(&aes);
    if (cancelled_final) return ECANCELED;

    if (decrypted_evidence && !encrypted_evidence) {
        *state_out = NDS_MODCRYPT_STATE_DECRYPTED;
    } else if (encrypted_evidence && !decrypted_evidence) {
        *state_out = NDS_MODCRYPT_STATE_ENCRYPTED;
    }
    return 0;
}
