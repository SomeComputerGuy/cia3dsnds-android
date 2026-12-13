/* SPDX-License-Identifier: GPL-3.0-only */

#ifndef CIA3DS_NDS_MODCRYPT_H
#define CIA3DS_NDS_MODCRYPT_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* One modcrypt region from the DSi header descriptors at 0x220..0x22F. */
struct NdsModcryptArea {
    uint32_t offset;
    uint32_t size;
};

/* Reports whether modcrypt is enabled in this header (flag bit 0x1C.1)
 * and fills areas[] with the regions that have a nonzero size.
 * areas[] is zeroed first, so it is defined on every return path
 * (both slots zero when modcrypt is disabled). header must point to
 * at least 0x360 bytes. Returns the number of areas (0, 1 or 2). */
int nds_modcrypt_areas(const uint8_t *header, struct NdsModcryptArea areas[2]);

/* Reports whether a pair of modcrypt descriptors describes regions
 * that are safe to transform: every area with a nonzero size must lie
 * inside the file, at or after the 0x4000-byte header, and clear of
 * the secure area at 0x4000..0x8000. The secure range is refused
 * unconditionally: whether a secure area is present cannot be told
 * from the header's own fields (a crafted ARM9 offset below 0x4000
 * would otherwise wave an area at 0x4000 through to be XORed). The two
 * areas may overlap each other (GBATEK, "Modcrypt (AES-CTR)"); applying
 * both XORs their shared bytes with both keystreams. Size-0 descriptors
 * are unused and skipped. Returns 1 when sane, 0 otherwise. */
int nds_modcrypt_areas_sane(const struct NdsModcryptArea areas[2],
                            uint64_t file_size);

/* XORs every region in areas[] in place in the file behind fd with
 * its AES-CTR keystream (the transform is its own inverse, so this
 * decrypts the areas). fd must be open O_RDWR (the fd position is
 * left alone); header is the file's 0x4000-byte cartridge header
 * (only the first 0x360 bytes are read, for the key and IVs) and
 * areas[] must already have passed nds_modcrypt_areas and
 * nds_modcrypt_areas_sane for this file -- apply does not recompute
 * or revalidate the descriptors, so a caller sharing one validation
 * between steps pays for it once. progress, when non-NULL, is called
 * with a percentage 0..100 across both regions and may return
 * nonzero to abort. Returns 0 on success, EINVAL when no area has a
 * nonzero size or an argument is NULL, EIO on read/write failure,
 * and ECANCELED when progress requested an abort. */
int nds_modcrypt_apply(int fd, const uint8_t *header,
                       const struct NdsModcryptArea areas[2],
                       int (*progress)(void *ctx, int percent), void *ctx);

/* Modcrypt area state, from the header's SHA1-HMAC digests of the
 * decrypted ARM9i/ARM7i binaries (header 0x350 / 0x364). */
enum NdsModcryptState {
    NDS_MODCRYPT_STATE_NONE = 0,     /* modcrypt disabled or no areas */
    NDS_MODCRYPT_STATE_DECRYPTED,    /* stored bytes match the digests */
    NDS_MODCRYPT_STATE_ENCRYPTED,    /* only modcrypt-decrypted bytes match */
    NDS_MODCRYPT_STATE_UNKNOWN,      /* neither form matches */
    /* The state was not checked at all (the sniff skipped the detect
     * pass, or a truncated/IO-error stop came first): no finding,
     * unlike NONE, which is a checked "no areas". */
    NDS_MODCRYPT_STATE_UNCHECKED,
};

/* Detects the modcrypt state of the ROM behind fd (read only; the fd
 * position is left alone). header must point to at least 0x4000 bytes
 * and areas[] is the pair nds_modcrypt_areas derived from it (both
 * sizes zero reports NONE). The ARM9i digest is checked
 * over the ARM9i binary (header 0x1C0 / 0x1CC) and the ARM7i digest
 * over the ARM7i binary (0x1D0 / 0x1DC); the decrypted form XORs
 * every byte with the keystream of each modcrypt area overlapping
 * it, mirroring nds_modcrypt_apply. A binary with size 0, one lying
 * outside file_size, one overlapped by no modcrypt area (its stored
 * and decrypted forms are then identical), or one whose digests
 * match neither form gives no evidence. A DECRYPTED or ENCRYPTED
 * verdict requires evidence covering every nonzero area: each such
 * area must be spanned by the union of the binaries whose digest
 * matched that form, and no checked binary overlapping it may have
 * matched neither form (such an overlap contests the area), so an
 * area the matched binaries do not fully span reports UNKNOWN
 * rather than riding on another binary's verdict. The one
 * exception is the trailing padding of an area's final AES block:
 * an area size is the binary size rounded up to a multiple of 16
 * (GBATEK, "DSi Cartridge Header"), so when the matched binary
 * ending at the covered prefix starts at the area offset and its
 * size rounded up to a multiple of 16 equals the area size, the
 * fewer-than-16 bytes past its end count as covered even though no
 * digest covers them; a tail that reaches the same length without
 * that exact correspondence reports UNKNOWN. progress, when non-NULL, is
 * called with a percentage 0..100 across the examined binaries
 * and may return nonzero to abort. Returns 0 with *state_out set
 * (UNKNOWN when the digests match neither form, or the evidence
 * does not cover every nonzero area), ECANCELED when progress
 * requested an abort, EIO on any read or crypto failure (the state
 * could not be checked), EINVAL for NULL arguments. */
int nds_modcrypt_detect_state(int fd, const uint8_t *header,
                              const struct NdsModcryptArea areas[2],
                              uint64_t file_size,
                              enum NdsModcryptState *state_out,
                              int (*progress)(void *ctx, int percent),
                              void *ctx);

#ifdef __cplusplus
}
#endif

#endif /* CIA3DS_NDS_MODCRYPT_H */
