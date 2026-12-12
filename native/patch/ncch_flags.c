/* NcchFlags.other_flag is at file offset 0x18F (NcchCommonHeader base 0x100 + struct offset 0x88 + byte 7).
 * Bit 2 (0x04) = NoEncryption must be set; bits 0 (FixedAesKey) and 5 (SeededAesKeyY) must be clear.
 * Only a file whose NCCH magic sits at 0x100 is an NCCH; anything else
 * (a CIA's manual/data content, say) passes through unmarked. */
#include "ncch_flags.h"

#include <errno.h>
#include <stdio.h>
#include <string.h>

#define NCCH_MAGIC_OFFSET   0x100u
#define NCCH_HEADER_SIZE    0x200u
#define NCCH_FLAGS_OTHER_OFFSET 0x18Fu

#define NCCH_OTHER_FIXED_AES_KEY    0x01u
#define NCCH_OTHER_NO_MOUNT_ROMFS   0x02u
#define NCCH_OTHER_NO_ENCRYPTION    0x04u
#define NCCH_OTHER_SEEDED_AES_KEY   0x20u

int ncch_flags_mark_decrypted(const char *path) {
    if (!path) {
        return EINVAL;
    }

    FILE *f = fopen(path, "rb+");
    if (!f) {
        return errno ? errno : EIO;
    }

    /* Gate on the NCCH header itself: without the magic at 0x100 this
     * is not an NCCH partition (manual/data contents carry no header),
     * so marking it would flip a data byte the rebuild then keeps.
     * Pass through unmarked instead. A file that carries the magic
     * but ends inside the 0x200-byte header is a truncated NCCH --
     * its own error, not a pass-through. */
    unsigned char hdr[NCCH_HEADER_SIZE];
    size_t got = fread(hdr, 1, sizeof(hdr), f);
    if (got < sizeof(hdr) && ferror(f)) {
        int err = errno ? errno : EIO;
        fclose(f);
        return err;
    }
    if (got < NCCH_MAGIC_OFFSET + 4
        || memcmp(hdr + NCCH_MAGIC_OFFSET, "NCCH", 4) != 0) {
        fclose(f);
        return 0;
    }
    if (got < sizeof(hdr)) {
        fclose(f);
        return EIO;
    }

    if (fseek(f, NCCH_FLAGS_OTHER_OFFSET, SEEK_SET) != 0) {
        int err = errno ? errno : EIO;
        fclose(f);
        return err;
    }

    int byte = fgetc(f);
    if (byte == EOF) {
        fclose(f);
        return EIO;
    }

    unsigned char patched = (unsigned char)byte;
    patched &= (unsigned char)~(NCCH_OTHER_FIXED_AES_KEY | NCCH_OTHER_SEEDED_AES_KEY);
    patched |= NCCH_OTHER_NO_ENCRYPTION;

    if ((unsigned char)byte == patched) {
        /* Already marked decrypted. Treat as success. */
        fclose(f);
        return 0;
    }

    if (fseek(f, NCCH_FLAGS_OTHER_OFFSET, SEEK_SET) != 0) {
        int err = errno ? errno : EIO;
        fclose(f);
        return err;
    }

    if (fputc(patched, f) == EOF) {
        int err = errno ? errno : EIO;
        fclose(f);
        return err;
    }

    if (fflush(f) != 0) {
        int err = errno ? errno : EIO;
        fclose(f);
        return err;
    }

    if (fclose(f) != 0) {
        return errno ? errno : EIO;
    }

    return 0;
}
