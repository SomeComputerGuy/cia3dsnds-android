/* SPDX-License-Identifier: GPL-3.0-only */

#ifndef CIA3DS_NDS_MODCRYPT_H
#define CIA3DS_NDS_MODCRYPT_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

struct NdsModcryptArea {
    uint32_t offset;
    uint32_t size;
};

int nds_modcrypt_areas(const uint8_t *header, struct NdsModcryptArea areas[2]);

int nds_modcrypt_areas_sane(const struct NdsModcryptArea areas[2],
                            uint64_t file_size, int secure_present);

int nds_modcrypt_apply(int fd, const uint8_t *header,
                       const struct NdsModcryptArea areas[2],
                       int (*progress)(void *ctx, int percent), void *ctx);

enum NdsModcryptState {
    NDS_MODCRYPT_STATE_NONE = 0,
    NDS_MODCRYPT_STATE_DECRYPTED,
    NDS_MODCRYPT_STATE_ENCRYPTED,
    NDS_MODCRYPT_STATE_UNKNOWN,
    NDS_MODCRYPT_STATE_UNCHECKED,
};

int nds_modcrypt_detect_state(int fd, const uint8_t *header,
                              const struct NdsModcryptArea areas[2],
                              uint64_t file_size,
                              enum NdsModcryptState *state_out,
                              int (*progress)(void *ctx, int percent),
                              void *ctx);

#ifdef __cplusplus
}
#endif

#endif
