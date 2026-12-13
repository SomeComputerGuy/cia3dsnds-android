/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cstdint>
#include <functional>
#include <string>

#include "nds_modcrypt.h"

/* Shared NDS/DSi core: header sniffing and in-place transforms on a
 * staged copy of the ROM. Used by the JNI layer (nds_jni.cpp);
 * contains no JNI. Operation bits and return
 * codes (0 ok, 13 cancelled, 20 not an NDS/DSi ROM,
 * 21 op not applicable, 22 IO error, 23 secure-area verification
 * failed or truncated ROM). */

/* Secure-area state, from the first two words at 0x4000. */
enum NdsSecureState {
    NDS_SECURE_NONE = 0,     /* no secure area (homebrew/multiboot) */
    NDS_SECURE_ENCRYPTED,
    NDS_SECURE_DECRYPTED,
};

struct NdsInfo {
    std::string family;        // "nds" | "dsi-enhanced" | "dsi-only"
    std::string title;         // header 0x00, trimmed ASCII
    std::string gamecode;      // header 0x0C
    std::string maker;         // header 0x10
    std::string banner_title;  // English banner title, lines but the last
    /* Decoded banner icon (32x32 ARGB8888, row-major) when the sniff
     * found one wholly inside the file; the sniff decodes it from the
     * same single banner read as banner_title (see nds_core.cpp). */
    uint32_t banner_icon[32 * 32] = {};
    bool has_banner_icon = false;
    enum NdsSecureState secure = NDS_SECURE_NONE;
    /* Modcrypt state, or UNCHECKED when the sniff did not run the
     * detect pass (not wanted, a cancelled detect, or a
     * truncated/IO-error stop came first): no finding, unlike NONE
     * (checked: modcrypt disabled or no areas). UNKNOWN is checked
     * too (header HMAC digests match neither the stored nor the
     * decrypted ARM9i/ARM7i bytes), so the states are told apart by
     * this field alone. */
    enum NdsModcryptState modcrypt = NDS_MODCRYPT_STATE_UNCHECKED;
    uint64_t used_size = 0;    // header used size (0x210 or 0x80 rule;
                               // file_size only when the header used
                               // size is below 0x4000 -- the raw header
                               // value is kept otherwise, even past
                               // the end of a truncated dump)
    uint64_t file_size = 0;
    uint32_t unitcode = 0;
    uint32_t arm9_rom_offset = 0;
    uint64_t trim_size = 0;    // where trim cuts: the used size, plus
                               // the 0x88 Download Play signature block
                               // when one follows it
    bool trim_available = false;
    /* True for a DS-mode dump of a DSi-enhanced (unitcode 2) cart: the
     * 0x210 total size runs past the end of the file while the 0x80 NDS
     * used size fits, so the DSi area (ARM9i/ARM7i -- the modcrypt
     * areas) is not in this file at all. The sniff then folds used_size
     * and trim_size back to the 0x80 size (plus the Download Play
     * signature block when present) and leaves modcrypt UNCHECKED when
     * the header describes areas (a checked "no areas" verdict, NONE,
     * comes first when the header alone proves there are none: 0x1C
     * bit1 clear, or set with both descriptors zero); no detect ran
     * on areas this file does not hold. Process logs the fallback and
     * refuses a modcrypt op on such a dump. */
    bool dsi_area_missing = false;
    /* True when the sniff stopped before judging the secure/modcrypt
     * areas because the file is shorter than they need (the 0x4000
     * header, or the secure words at 0x4000 when the ARM9 offset is
     * at or past 0x4000): secure still holds its NONE default and
     * modcrypt its UNCHECKED default, and neither is a finding
     * (the info text reports truncated=1 so callers map them to
     * unknown instead).
     * A failed read of a big-enough file leaves this false: that is
     * an IO error, not a truncation. */
    bool truncated = false;
    /* Errno of the failed read that stopped the sniff with an IO
     * error (22), so the caller can log the real cause; 0 when no
     * errno is available (a short read at EOF, or a non-regular fd)
     * -- the caller then says plainly that the read failed. */
    int io_errno = 0;
    bool header_crc_ok = true;   // stored header CRC (0x15E) matches the
                                 // computed one; process warns and
                                 // recomputes it in the output when an
                                 // op was requested and it does not
                                 // (info never rejects on it)
};

/* What a sniff should spend input reads on, beyond the header
 * fields it always fills. A caller passes only the bits for fields
 * it will read, so it pays no AES+SHA1 pass (or, on a SAF/cloud fd,
 * no banner pread) for a finding nobody consumes. */
enum NdsSniffWants {
    NDS_SNIFF_WANT_MODCRYPT = 1,  /* detect out.modcrypt */
    NDS_SNIFF_WANT_BANNER = 2,    /* read banner_title/banner_icon */
};

/* Sniffs an open fd (read from offset 0 via pread; the fd position is
 * left alone). Returns 0 and fills out when the fd is an NDS/DSi ROM,
 * 13 when cancelled during the sniff (a header read below, or the
 * modcrypt detect pass), 20 when it is
 * not (logo CRC / unitcode sanity fails), 22 on IO error
 * or a truncated ROM with a valid header. A truncated-22 out holds
 * the fields readable from the first 0x160 bytes plus the banner
 * fields when the banner was wanted and lies inside the file
 * (secure at its NONE default, modcrypt at UNCHECKED); an IO-error
 * 22 out holds whatever was filled before the failing read, with
 * io_errno set to that read's errno (0 when none is available). A
 * unitcode-2 ROM whose 0x210 total size runs past the file while its
 * 0x80 NDS used size fits is a DS-mode dump: the sniff returns it
 * complete at the 0x80 size with dsi_area_missing set (and modcrypt
 * UNCHECKED when wanted and the header describes areas, or the
 * checked NONE when the header alone proves there are none; see the
 * field). The info previews pass both
 * wants; a process entry passes NDS_SNIFF_WANT_MODCRYPT only with
 * the modcrypt ops bit, so a job that will not toggle the areas pays
 * no AES+SHA1 pass (and no banner read) and out.modcrypt stays
 * UNCHECKED (not a finding). cancelled, when given, is polled
 * before and during every header read this sniff makes (the reads
 * run poll-sliced behind O_NONBLOCK, so a stalled provider fd
 * settles as cancelled instead of parking the sniff past Stop) and
 * during that detect pass (per chunk, as in the apply pass), and
 * progress, when given, is reported 0..100 across it; a cancelled
 * header read returns 13 with whatever fields were filled before
 * it, and a cancelled detect returns 13 with out.modcrypt at its
 * UNCHECKED default --
 * no state was checked. Both default to none, for callers with no
 * job behind the sniff. */
int nds_sniff_fd(int fd, NdsInfo &out, int wants,
                 const std::function<bool()> &cancelled = nullptr,
                 const std::function<void(int)> &progress = nullptr);

/* The header-only half of the sniff's ROM test, for callers holding
 * just a file prefix (the UI's save-as naming check): true when the
 * first 0x160 bytes pass the logo-CRC and unitcode sanity checks
 * nds_sniff_fd applies before it fills the family. Needs at least
 * 0x160 bytes; shorter input is false. */
bool nds_looks_like_rom_header(const uint8_t *hdr, size_t len);

/* Display-only tile info from a ROM's retained header bytes plus its
 * banner window (the 0x440 bytes at the header's banner offset, or
 * null/empty when no banner was captured): fills the same header and
 * banner fields nds_sniff_fd fills (family, title, gamecode, maker,
 * banner_title, banner icon) from the two buffers alone, so an
 * archive scan can build a per-entry tile from the bytes it already
 * kept. The area fields are NOT judged -- secure stays at its NONE
 * default and modcrypt at UNCHECKED -- so callers must never feed
 * this info to a process decision (ops, already-decrypted): the full
 * sniff of the extracted ROM decides those. Returns false when the
 * header bytes fail nds_looks_like_rom_header. */
bool nds_info_from_header_banner(const uint8_t *hdr, size_t hdr_len,
                                 const uint8_t *banner, size_t banner_len,
                                 NdsInfo &out);

/* The "key=value" lines nativeNdsInfo returns, '\n'-separated. */
std::string nds_format_info(const NdsInfo &info);

/* The truncated-dump check the process paths need, from the sniff
 * info alone: a truncated sniff (info.truncated, the file stops
 * before its 0x4000 header or the secure words its header needs)
 * or a file shorter than the used size its header claims
 * (trim_size > file_size). Returns 0 when the sniffed file is
 * complete (logging the DS-mode-dump fallback note when
 * info.dsi_area_missing explains why the 0x210 size was folded back
 * to the 0x80 one), else logs the reason (when log is non-null) and
 * returns 23. nds_process_staged runs it before opening the staged
 * file, on the info from the caller's sniff of that same staged
 * copy (every op set stages, ops 0 included). */
int nds_check_complete(const NdsInfo &info,
                       const std::function<void(const std::string &)> &log);

/* The text forms of the two area states ("none"/"encrypted"/
 * "decrypted", plus "unknown" and "not-checked" for modcrypt), for
 * the JNI text protocol; the core itself compares the enums. */
const char *nds_secure_state_name(enum NdsSecureState state);
const char *nds_modcrypt_state_name(enum NdsModcryptState state);

/* Applies ops to the file at path in place (secure-area decrypt
 * via the vendored ndstool code, modcrypt via patch/nds_modcrypt.c,
 * trim by truncation). log/progress/cancelled may be null (progress is
 * reported 0..100 over this call). Calls on different files
 * may run concurrently: each works on its own staged file, and the
 * secure-area decrypt keeps its state in per-call locals.
 * info is the caller's validated sniff of this same file (from
 * nds_sniff_fd on the input fd or its staged copy): the core trusts
 * its secure/modcrypt/trim fields and reads only the 0x4000-byte
 * header snapshot from the staged file, so a modcrypt job detects
 * the state once, in that sniff. The caller rejects a truncated
 * info first (23); the core refuses one too, refuses a staged
 * file whose size differs from info.file_size (22) -- one fstat, so
 * a short staging copy can never be trusted against the sniff --
 * and, for a modcrypt job whose info carries a checked
 * DECRYPTED/ENCRYPTED state, refuses a staged header describing no
 * modcrypt areas (22) against that state. */
int nds_process_staged(const char *path, int ops, const NdsInfo &info,
                       const std::function<void(const std::string &)> &log,
                       const std::function<void(int)> &progress,
                       const std::function<bool()> &cancelled);

/* Operation bits (same values as the Kotlin constants). Bits 2 and 8
 * are invalid: there is no re-encryption. */
enum {
    NDS_OP_SECURE_DECRYPT = 1,
    NDS_OP_MODCRYPT_DECRYPT = 4,
    NDS_OP_TRIM = 16,
};
