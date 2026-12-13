/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <functional>
#include <string>

/* DSiWare (TWL) titles carry bit 47 of the title id (the same test
 * ctrtool's CiaProcess::isTwlTitle uses); a TWL CIA's content is an
 * SRL, not an NCCH. */
inline bool is_twl_title_id(uint64_t title_id) {
    return ((title_id >> 47) & 1) == 1;
}

/* The same test on a title id carried as 16 hex chars (the form the
 * sniffs format and the JNI layer passes around). */
inline bool is_twl_title_id_hex(const std::string &title_id_hex) {
    if (title_id_hex.size() < 16) return false;
    return is_twl_title_id(strtoull(title_id_hex.c_str(), nullptr, 16));
}

/* The title-kind classification every entry point shares (moved here
 * from cia3ds_jni.cpp; shared by cia3ds_jni.cpp and bundle_jni.cpp):
 * classify_kind reads the title-id high word, kind_to_suffix spells
 * a kind the way the META log lines and the Kotlin
 * TitleKind.fromNative expect. */
enum class CiaKind {
    Game = 0,
    Demo = 1,
    System = 2,
    DLC = 3,
    Patch = 4,
    TWL = 5,
    Unknown = 6,
};

CiaKind classify_kind(const std::string &title_id_hex);
const char *kind_to_suffix(CiaKind k);

struct SniffedMetadata {
    std::string title_id;
    // Decimal TMD title version for a CIA; empty for an NCSD (it has
    // no TMD -- makerom derives the version from the exheader
    // remaster version), for a Simple CIA (also no TMD -- same
    // derivation, so the field stays empty rather than a fabricated
    // "0" that would pass makerom -ver 0 and suppress it) and for
    // anything the sniff could not settle. Readers that display a
    // version show an empty one as "0".
    std::string title_version;
    bool already_decrypted = false;
    bool valid = false;
    // DSiWare (TWL) CIA: is_twl_title_id on the TMD title id. Its
    // single content is an SRL, not an NCCH, so callers handle it
    // through the NDS path. A Simple CIA never sets it, whatever
    // the id (ctrtool's exception; fill_title_fields settles it
    // once, for every reader).
    bool is_twl_cia = false;
    std::string content0_sha256;  // lowercase hex of TMD content 0's hash;
                                  // only sniff_cia_twl_fd fills it
    /* NCCH seed-crypto need, OR-ed over every included content
     * (CIA) or partition (NCSD), and the bare NCCH's own header:
     * 1 = OtherFlag_SeededAesKeyY (other_flag byte at NCCH offset
     * 0x8F -- partition offset 0x18F -- bit 0x20; ctrtool's
     * NcchProcess.cpp tests it before consulting any seed) is set
     * on at least one, 0 = clear on every content whose header
     * could be read, or a TWL CIA (its SRL content has no NCCH
     * seed crypto), -1 = unknown (no content settled the bit: a
     * header could not be read -- for a TMD-encrypted content only
     * its first 0x200 bytes are decrypted header-only, ticket
     * title key and all, and a failure there -- unknown common key
     * index, short read, no NCCH magic -- settles nothing). One
     * content carrying the bit is enough for ctrtool to consult a
     * seed for it, so a clear bit on content 0 alone never settles
     * 0 while a later content is unread. Callers fetch a CDN seed
     * only when this is not 0 and the bundled seeddb.bin lacks the
     * title, mirroring ctrtool's seeddb-first order. A sniff taken
     * with want_needs_seed=false (below) never settles it: this
     * stays -1 however clear the headers are. */
    int needs_seed = -1;
    // Container the sniff settled on: "cia", "ncsd" (CCI/3DS) or
    // "ncch" (bare CXI/APP); empty while invalid. CIA is the only
    // container the pre-bundle sniffs produced.
    std::string container;
    // NCCH format version (u16 at NCCH+0x12: 0 CFA, 1 CXI prototype,
    // 2 CXI): the bare NCCH's own, or an NCSD's partition 0's (the
    // base NCCH Azahar's TitleInfo reads). It is a format version,
    // never a title version -- title_version stays empty for NCSD
    // and "0" for NCCH -- and is kept only where the Azahar
    // metadata blob needs the raw value. 0 for a CIA (its content
    // NCCHs are not read past the NoCrypto flag) and when no NCCH
    // header was read.
    uint16_t ncch_version = 0;
    // The same NCCH's content_size (u32 at NCCH+0x04) times its own
    // content unit (0x200 << exponent byte at NCCH+0x8E, or 1 for a
    // format-1 prototype), in bytes; 0 when unavailable, as for CIA
    // above.
    uint64_t content_size = 0;
    /* The byte extent the container's own headers claim, from the
     * container base: a CIA's last included content's end at the
     * layout's 16-byte-aligned offsets (content_off plus the
     * aligned offset of the cumulative size before it plus its
     * declared size; a Simple CIA's content section likewise), an
     * NCSD's farthest partition end, a bare NCCH's
     * content_size. The complete claim or 0, never a partial walk's
     * subtotal: 0 when unavailable (a CIA whose content-record
     * table could not be read, an NCSD header that does not parse,
     * a partition extent that overflows). The decrypt pipeline
     * compares it against the staged/input size before trusting
     * the already-decrypted verdict the headers alone settled: a
     * pipe that ended after the headers stages short of its own
     * claims. */
    uint64_t claimed_size = 0;
};

bool sniff_metadata_from_fd(int fd, SniffedMetadata &out,
                            bool want_needs_seed = true,
                            const std::function<bool()> *cancelled = nullptr);

/* sniff_metadata_from_fd at an explicit base offset: the same CIA
 * layout / NCSD / bare-NCCH branches, every read shifted by
 * base_offset and clamped to [base_offset, base_offset + length) --
 * a read that would leave that window fails, so a sniff mid-archive
 * (the bundle lister's entry enrichment) can never derive metadata
 * from a neighbouring entry's bytes the way Azahar's bounded
 * subfile (TarIOFile(position, size)) cannot. length UINT64_MAX is
 * the whole-file sniff (bounded only by EOF); base_offset 0 with
 * length UINT64_MAX is the sniff above. *fd must be seekable
 * (pread). want_needs_seed=false is for a caller that never reads
 * needs_seed -- the profile sniff and the bundle lister's per-entry
 * enrichment: it leaves needs_seed at its -1 unknown default and
 * pays nothing for a seed verdict -- no ticket title-key derivation,
 * no encrypted content header decrypts -- and the CIA walk stops as
 * soon as already_decrypted is settled either way. Only a caller
 * that will never read needs_seed (the CiaProfileResult fields, the
 * lister enrichment above) may pass it; a caller carrying the value
 * into a seed fetch keeps the default. cancelled, when given, is
 * polled once per CIA content in sniff_cia's walk and per sliced
 * header read (with a token the sniff's preads run poll-sliced over
 * a non-blocking source -- the copy_file.h shape -- so a stalled
 * provider cannot park a read past Stop; without one they stay
 * plain blocking), and between the container attempts. A crafted
 * all-clear CIA with up to 65535 contents otherwise preads every
 * content header while the caller waits to stop. A poll that fires
 * settles nothing: the sniff returns false with out reset, exactly
 * like a failed sniff, and the caller re-checks its own token at
 * its next poll point. */
bool sniff_metadata_at_offset(int fd, uint64_t base_offset,
                              uint64_t length, SniffedMetadata &out,
                              bool want_needs_seed = true,
                              const std::function<bool()> *cancelled = nullptr);

/* FD twin of sniff_cia_twl_prefix: settles the DSiWare (TWL) question
 * from the CIA header/TMD layout alone (title id/version, bit 47), so
 * a caller that only needs that bit -- the NDS sniff, which never
 * reads already_decrypted -- pays no content-record walk and no
 * per-content NCCH preads. Returns true when the layout parsed (the
 * fd is a CIA; out.valid set, is_twl_cia settled), false otherwise
 * (not a CIA, or a truncated one -- out then untouched). Only a
 * settled TWL CIA also fills content0_sha256, from one bulk read of
 * the content records; a non-TWL CIA leaves it empty. cancelled,
 * when given, runs the probe's preads poll-sliced over a
 * non-blocking source (the sniff_metadata_at_offset shape) so a
 * stalled provider cannot park the read past Stop; a token that
 * fires settles false with out untouched, like a failed layout read. */
bool sniff_cia_twl_fd(int fd, SniffedMetadata &out,
                      const std::function<bool()> *cancelled = nullptr);

/* TWL test on the leading bytes of a CIA (header, cert chain, ticket,
 * TMD): 1 = DSiWare (TWL) CIA, 0 = CIA but not TWL, -1 = the bytes do
 * not settle it yet (too short), -2 = the bytes already in hand rule
 * a CIA out (a wrong header size, or a TMD signature type outside
 * sig_section_size's table -- no later bytes can change either).
 * Only the header sizes and the TMD title id (bit 47, as in
 * sniff_cia) are read, so `len` may be far smaller than the whole
 * CIA. The JNI wrapper folds -2 into its -1 ("not a CIA") for the
 * Kotlin contract; the distinction exists for the pipe-prefix test,
 * which stages whole only a -1. */
int sniff_cia_twl_prefix(const uint8_t *data, size_t len);

/* Tile fields from a CIA/NCSD prefix buffer (the leading bytes an
 * archive scan retains, CIA_PREFIX_BYTES): the TMD title id/version
 * (CIA) or the NCSD header title id at 0x108, through the same layout
 * walk sniff_cia_twl_prefix uses. Display only: already_decrypted
 * stays false and needs_seed unknown, because the content walk that
 * judges them reads past any retained prefix -- the fd sniff
 * (sniff_metadata_from_fd) decides those. Returns true when the
 * layout parsed (out.valid set, is_twl_cia settled for a CIA). */
bool sniff_tile_prefix(const uint8_t *data, size_t len, SniffedMetadata &out);
