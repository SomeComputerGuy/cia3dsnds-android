#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

/* DSiWare (TWL) titles carry bit 47 of the title id (the same test
 * ctrtool's CiaProcess::isTwlTitle uses); a TWL CIA's content is an
 * SRL, not an NCCH. */
inline bool is_twl_title_id(uint64_t title_id) {
    return ((title_id >> 47) & 1) == 1;
}

struct SniffedMetadata {
    std::string title_id;
    // Decimal TMD title version for a CIA; empty for an NCSD (it has
    // no TMD -- makerom derives the version from the exheader
    // remaster version) and for anything the sniff could not settle.
    // Readers that display a version show an empty one as "0".
    std::string title_version;
    bool already_decrypted = false;
    bool is_3ds = false;
    bool valid = false;
    // DSiWare (TWL) CIA: is_twl_title_id on the TMD title id. Its
    // single content is an SRL, not an NCCH, so callers handle it
    // through the NDS path.
    bool is_twl_cia = false;
    std::string content0_sha256;  // lowercase hex of TMD content 0's hash;
                                  // only sniff_cia_twl_fd fills it
    /* NCCH seed-crypto need, from the NCCH header of content 0
     * (CIA) or partition 0 (NCSD): 1 =
     * OtherFlag_SeededAesKeyY (other_flag byte at partition offset
     * 0x18F, bit 0x20 -- ctrtool's NcchProcess.cpp tests it before
     * consulting any seed) is set, 0 = clear, or a TWL CIA (its SRL
     * content has no NCCH seed crypto), -1 = unknown (the header
     * could not be read: for a TMD-encrypted CIA content 0 only its
     * first 0x200 bytes are decrypted header-only, ticket title key
     * and all, and a failure there -- unknown common key index,
     * short read, no NCCH magic -- stays unknown). Callers fetch a
     * CDN seed only when this is not 0 and the bundled seeddb.bin
     * lacks the title, mirroring ctrtool's seeddb-first order. */
    int needs_seed = -1;
};

bool sniff_metadata_from_fd(int fd, SniffedMetadata &out);

/* FD twin of sniff_cia_twl_prefix: settles the DSiWare (TWL) question
 * from the CIA header/TMD layout alone (title id/version, bit 47), so
 * a caller that only needs that bit -- the NDS sniff, which never
 * reads already_decrypted -- pays no content-record walk and no
 * per-content NCCH preads. Returns true when the layout parsed (the
 * fd is a CIA; out.valid set, is_twl_cia settled), false otherwise
 * (not a CIA, or a truncated one -- out then untouched). Only a
 * settled TWL CIA also fills content0_sha256, from one bulk read of
 * the content records; a non-TWL CIA leaves it empty. */
bool sniff_cia_twl_fd(int fd, SniffedMetadata &out);

/* TWL test on the leading bytes of a CIA (header, cert chain, ticket,
 * TMD): 1 = DSiWare (TWL) CIA, 0 = CIA but not TWL, -1 = the bytes do
 * not settle it (too short, or not a CIA). Only the header sizes and
 * the TMD title id (bit 47, as in sniff_cia) are read, so `len` may be
 * far smaller than the whole CIA. */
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
