#include "metadata_sniff.h"

#include "io_util.h"
#include "ncsd_header.h"

#include <mbedtls/aes.h>

#include "KeyBag.h"

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <sys/types.h>
#include <unistd.h>
#include <vector>

namespace {

uint64_t rd_u64_be(const uint8_t *p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; ++i) v = (v << 8) | p[i];
    return v;
}
uint16_t rd_u16_be(const uint8_t *p) {
    return (uint16_t)(((uint16_t)p[0] << 8) | p[1]);
}
uint32_t rd_u32_be(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16)
         | ((uint32_t)p[2] << 8)  | (uint32_t)p[3];
}

uint64_t align_up(uint64_t v, uint64_t a) {
    return (v + (a - 1)) & ~(a - 1);
}

// Offset of the TMD in a CIA: header, cert chain and ticket, each
// padded up to 64 bytes.
uint64_t cia_tmd_offset(uint32_t cert_size, uint32_t ticket_size) {
    const uint64_t kAlign = 64;
    return align_up(0x2020, kAlign) + align_up(cert_size, kAlign)
         + align_up(ticket_size, kAlign);
}

void format_title_id(uint64_t v, std::string &out) {
    char buf[17];
    snprintf(buf, sizeof(buf), "%016llx", (unsigned long long)v);
    out = buf;
}

uint64_t sig_section_size(uint32_t sig_type) {
    switch (sig_type) {
        case 0x010000: case 0x010003: return 4 + 0x200 + 0x3C + 0x40;
        case 0x010001: case 0x010004: return 4 + 0x100 + 0x3C + 0x40;
        case 0x010002: case 0x010005: return 4 + 0x3C  + 0x40 + 0x40;
        default: return 0;
    }
}

/* Everything both CIA readers need from the header/signature/TMD
 * walk: where the TMD body starts, where the first content starts,
 * where the content records start, the TMD title id, version and
 * content count, and the header's content bitarray (header+0x20,
 * 0x2000 bytes: kCiaMaxContentNum 0x10000 contents at one bit each in
 * cia.h). read_at(dst, n, off) moves n bytes from off into dst or
 * returns false (pread_full for an fd, a bounds-checked memcpy for a
 * prefix buffer) -- the only difference between the two readers, so
 * the layout walk exists exactly once, in three reads (the full
 * 0x2020 header, the signature type, the 100-byte TMD header that
 * carries the title id). The record-table read itself is likewise
 * shared: read_cia_records below. */
struct CiaTmdLayout {
    uint64_t ticket_off = 0;
    uint64_t tmd_body_off = 0;
    uint64_t content_off = 0;
    uint64_t records_off = 0;
    uint64_t title_id = 0;
    uint16_t title_version = 0;
    uint16_t num_contents = 0;
    uint8_t content_bitarray[0x2000];
};

template <typename ReadAt>
bool read_cia_tmd_layout(const ReadAt &read_at, CiaTmdLayout &out) {
    uint8_t hdr[0x2020];
    if (!read_at(hdr, sizeof(hdr), 0)) return false;
    if (rd_u32_le(hdr + 0x00) != 0x2020) return false;
    uint32_t cert_size  = rd_u32_le(hdr + 0x08);
    uint32_t ticket_size = rd_u32_le(hdr + 0x0C);
    uint32_t tmd_size    = rd_u32_le(hdr + 0x10);

    const uint64_t kAlign = 64;
    uint64_t tmd_off = cia_tmd_offset(cert_size, ticket_size);

    uint8_t sig_type_buf[4];
    if (!read_at(sig_type_buf, 4, tmd_off)) return false;
    uint64_t sig_sz = sig_section_size(rd_u32_be(sig_type_buf));
    if (sig_sz == 0) return false;

    /* The 100-byte ESTitleMetaHeader: title id at +0x0C, version at
     * +0x5C, content count at +0x5E. */
    uint8_t tmd_hdr[100];
    if (!read_at(tmd_hdr, sizeof(tmd_hdr), tmd_off + sig_sz)) return false;

    out.ticket_off = align_up(0x2020, kAlign) + align_up(cert_size, kAlign);
    out.tmd_body_off = tmd_off + sig_sz;
    out.content_off = tmd_off + align_up(tmd_size, kAlign);
    /* 100 is the 100-byte ESTitleMetaHeader and 0x920 (2336) is the
     * ESV1TitleMetaHeader that follows it -- a 32-byte hash plus 64
     * content-meta groups of 36 bytes each (es_tmd.h next to the
     * vendored ctrtool) -- so records_off is where the content
     * records start. */
    out.records_off = out.tmd_body_off + 100 + 0x920;
    out.title_id = rd_u64_be(tmd_hdr + 0x0C);
    out.title_version = rd_u16_be(tmd_hdr + 0x5C);
    out.num_contents = rd_u16_be(tmd_hdr + 0x5E);
    memcpy(out.content_bitarray, hdr + 0x20, sizeof(out.content_bitarray));
    return true;
}

/* Content 0's TMD hash, selected by its index field (not assumed to
 * be the first record); empty when no record carries index 0. */
void select_content0_sha256(const uint8_t *records, uint32_t num_contents,
                            std::string &out) {
    for (uint32_t i = 0; i < num_contents; ++i) {
        const uint8_t *cmd = records + (size_t)i * 48;
        if (rd_u16_be(cmd + 0x04) != 0) continue;
        char hbuf[65];
        for (int j = 0; j < 32; ++j)
            snprintf(hbuf + j * 2, 3, "%02x", cmd[0x10 + j]);
        hbuf[64] = '\0';
        out = hbuf;
        return;
    }
}

/* The one bulk read of a CIA's content-record table (one 48-byte
 * ESV1ContentMeta each: id@0, index@4, type@6, size@8, hash@16), at
 * tmd.records_off: a DLC CIA's hundreds of records over FUSE/SAF are
 * otherwise ~2 round trips each. False when the read fails;
 * num_contents == 0 reads nothing and succeeds with empty records. */
bool read_cia_records(int fd, const CiaTmdLayout &tmd,
                      std::vector<uint8_t> &records) {
    records.assign((size_t)tmd.num_contents * 48, 0);
    return tmd.num_contents == 0 ||
           pread_full(fd, records.data(), records.size(),
                      (off_t)tmd.records_off);
}

/* The title fields both CIA readers report from the layout: the
 * TWL test on the title id, the formatted title id and version. */
void fill_title_fields(const CiaTmdLayout &tmd, SniffedMetadata &out) {
    out.is_twl_cia = is_twl_title_id(tmd.title_id);
    format_title_id(tmd.title_id, out.title_id);
    char vbuf[16];
    snprintf(vbuf, sizeof(vbuf), "%u", (unsigned)tmd.title_version);
    out.title_version = vbuf;
}

bool aes128_cbc_decrypt(const uint8_t *in, size_t len,
                        const uint8_t *key, const uint8_t *iv,
                        uint8_t *out) {
    if (len % 16 != 0) return false;
    uint8_t iv_copy[16];
    memcpy(iv_copy, iv, sizeof(iv_copy));
    mbedtls_aes_context ctx;
    mbedtls_aes_init(&ctx);
    int rc = mbedtls_aes_setkey_dec(&ctx, key, 128);
    if (rc == 0) {
        rc = mbedtls_aes_crypt_cbc(&ctx, MBEDTLS_AES_DECRYPT, len,
                                   iv_copy, in, out);
    }
    mbedtls_aes_free(&ctx);
    return rc == 0;
}

/* Seed-crypto flag of a TMD-encrypted content, from just its first
 * 0x200 bytes decrypted the way ctrtool decrypts a CIA content
 * (CiaProcess.cpp:313-332 for the title key, :528-533 with the IV
 * from createContentIv :830-834 for the content): the ticket's
 * title key (offset 0x1BF in the ESTicket layout, es_ticket.h:95)
 * under the common key its key index selects (0x1F1, es_ticket.h:107;
 * the built-in table is ctrtool's, KeyBag.cpp:96-151, reached
 * through KeyBagInitializer's common_key map -- no second copy
 * here), IV = ticket title id (0x1DC, es_ticket.h:99) as 8 big-endian
 * bytes + 8 zero bytes; then the content under that title key, IV =
 * content index (u16 BE) + 14 zero bytes. On success needs_seed
 * takes the NCCH other_flag byte at 0x18F, bit 0x20; false (the
 * caller stays unknown) when the ticket or content cannot be read,
 * the key index is not in the table, or the decrypted header is
 * not an NCCH. One read of each region, no second pass. */
bool encrypted_needs_seed(int fd, const CiaTmdLayout &tmd, uint64_t off,
                          uint16_t index, int &needs_seed) {
    uint8_t ticket[0x1F2];
    if (!pread_full(fd, ticket, sizeof(ticket), (off_t)tmd.ticket_off)) {
        return false;
    }
    static const ctrtool::KeyBagInitializer key_bag(
        false, tc::Optional<std::string>(), tc::Optional<tc::io::Path>(),
        tc::Optional<std::string>());
    auto kit = key_bag.common_key.find(ticket[0x1F1]);
    if (kit == key_bag.common_key.end()) return false;
    uint8_t iv[16] = {0};
    memcpy(iv, ticket + 0x1DC, 8);
    uint8_t title_key[16];
    if (!aes128_cbc_decrypt(ticket + 0x1BF, sizeof(title_key),
                            kit->second.data(), iv, title_key)) {
        return false;
    }
    uint8_t enc[0x200];
    if (!pread_full(fd, enc, sizeof(enc), (off_t)off)) return false;
    uint8_t civ[16] = {0};
    civ[0] = (uint8_t)(index >> 8);
    civ[1] = (uint8_t)index;
    uint8_t plain[0x200];
    if (!aes128_cbc_decrypt(enc, sizeof(enc), title_key, civ, plain)) {
        return false;
    }
    if (plain[0x100] != 'N' || plain[0x101] != 'C' || plain[0x102] != 'C'
        || plain[0x103] != 'H') {
        return false;
    }
    needs_seed = (plain[0x18F] & 0x20) ? 1 : 0;
    return true;
}

bool sniff_cia(int fd, SniffedMetadata &out) {
    auto fd_read = [&](uint8_t *dst, size_t n, uint64_t off) {
        return pread_full(fd, dst, n, off);
    };
    CiaTmdLayout tmd;
    if (!read_cia_tmd_layout(fd_read, tmd)) return false;

    uint16_t num_contents = tmd.num_contents;

    /* Every included content decides the decrypted verdict, the way
     * ctrtool's CiaProcess imports them: records in TMD order,
     * contents the CIA header bitarray disables skipped without
     * advancing (bit i at header+0x20+i/8, mask 1<<(7-i%8) -- the
     * tc::bn::bitarray<8192,true,false> layout in libnintendo-n3ds
     * cia.h), each included content at content_off +
     * align16(cumulative size) (kCiaContentAlignment). The title is
     * decrypted only when no included content is TMD-encrypted and
     * every included NCCH carries NoCrypto; for TWL titles (whose
     * single content is an SRL, no NCCH) the TMD bits decide. */
    bool any_encrypted = false;
    bool ncch_decrypted = true;
    bool saw_ncch = false;
    bool saw_content = false;
    int content0_needs_seed = -1;
    {
        /* The record table is read in one bulk pread (read_cia_records);
         * the bitarray is the layout's header read above. A failed bulk
         * read settles not-decrypted exactly as the old per-record
         * failure did (any_encrypted). */
        std::vector<uint8_t> records;
        bool records_ok = read_cia_records(fd, tmd, records);
        if (!records_ok) any_encrypted = true;
        uint64_t content_pos = 0;
        for (uint32_t i = 0; i < num_contents && records_ok; ++i) {
            const uint8_t *cmd = records.data() + (size_t)i * 48;
            uint16_t index = rd_u16_be(cmd + 0x04);
            uint16_t type = rd_u16_be(cmd + 0x06);
            uint64_t size = rd_u64_be(cmd + 0x08);
            if ((tmd.content_bitarray[index / 8] & (1u << (7 - (index % 8)))) == 0) continue;
            uint64_t off = tmd.content_off + align_up(content_pos, 16);
            content_pos += size;
            if (size == 0) continue;
            saw_content = true;
            if ((type & 0x1) != 0) {
                any_encrypted = true;
                /* Content 0's seed flag from its first 0x200 bytes
                 * decrypted header-only (encrypted_needs_seed);
                 * stays unknown when that decrypt cannot be done. */
                if (index == 0 && size >= 0x200
                    && !is_twl_title_id(tmd.title_id)) {
                    int ns;
                    if (encrypted_needs_seed(fd, tmd, off, index, ns)) {
                        content0_needs_seed = ns;
                    }
                }
            } else if (size >= 0x200) {
                uint8_t ncch[0x100];
                /* An unreadable NCCH header is not a verified
                 * non-NCCH content: only a successful read whose
                 * magic is not NCCH is ignored, a failed pread
                 * settles not-decrypted exactly as a failed record
                 * read above does (and as sniff_ncsd does). */
                if (!pread_full(fd, ncch, sizeof(ncch), (off_t)(off + 0x100))) {
                    ncch_decrypted = false;
                } else if (ncch[0] == 'N' && ncch[1] == 'C' && ncch[2] == 'C'
                        && ncch[3] == 'H') {
                    saw_ncch = true;
                    if ((ncch[0x88 + 7] & 0x04) == 0) ncch_decrypted = false;
                    /* Content 0's seed-crypto flag (other_flag byte
                     * 0x88+7 of the header read here -- partition
                     * offset 0x18F -- bit 0x20 SeededAesKeyY): stays
                     * unknown (-1) when content 0 is unreadable or
                     * not an NCCH (a TMD-encrypted content 0 takes
                     * the decrypt path above instead, and likewise
                     * stays unknown when that cannot be done). */
                    if (index == 0) {
                        content0_needs_seed =
                            (ncch[0x88 + 7] & 0x20) ? 1 : 0;
                    }
                }
            }
        }
    }

    out.is_3ds = false;
    // TWL titles carry bit 47 of the title id (fill_title_fields);
    // their content is an SRL with no NCCH header, so the NCCH check
    // below cannot tell a decrypted one apart. For TWL the TMD
    // record decides.
    fill_title_fields(tmd, out);
    /* A TWL CIA's content is an SRL, not an NCCH: no seed crypto. */
    out.needs_seed = out.is_twl_cia ? 0 : content0_needs_seed;
    out.already_decrypted = out.is_twl_cia
        ? (saw_content && !any_encrypted)
        : (saw_content && saw_ncch && !any_encrypted && ncch_decrypted);
    out.valid = true;
    return true;
}

bool sniff_ncsd(int fd, SniffedMetadata &out) {
    uint8_t ncsd[0x100];
    if (!pread_full(fd, ncsd, sizeof(ncsd), 0x100)) return false;
    if (ncsd[0] != 'N' || ncsd[1] != 'C' || ncsd[2] != 'S' || ncsd[3] != 'D') {
        return false;
    }
    uint64_t title_id_le = 0;
    for (int i = 0; i < 8; ++i) {
        title_id_le |= (uint64_t)ncsd[0x08 + i] << (i * 8);
    }

    /* Decrypted only when every partition in the table carries an
     * NCCH with NoCrypto -- the same partition walk
     * carve_ncsd_partitions makes, through the one header parse. A
     * partition that cannot be read as an NCCH settles the verdict
     * as not decrypted (the ctrtool fallback stays available). */
    bool ncch_decrypted = false;
    int partition0_needs_seed = -1;
    NcsdHeader header;
    if (parse_ncsd_header(ncsd, header)) {
        bool any = false;
        bool all = true;
        for (int i = 0; i < 8; ++i) {
            if (header.partitions[i].size_blocks == 0) continue;
            any = true;
            uint64_t off = (uint64_t)header.partitions[i].offset_blocks
                         * header.block_size;
            uint8_t ncch[0x100];
            bool readable = pread_full(fd, ncch, sizeof(ncch), (off_t)(off + 0x100))
                    && ncch[0] == 'N' && ncch[1] == 'C' && ncch[2] == 'C'
                    && ncch[3] == 'H';
            /* Partition 0's seed-crypto flag (other_flag byte 0x88+7
             * of its plain NCCH header, bit 0x20 SeededAesKeyY),
             * captured whether or not the partition is NoCrypto --
             * an encrypted NCSD still carries a plain header. Stays
             * unknown (-1) when partition 0 is absent or unreadable. */
            if (i == 0 && readable) {
                partition0_needs_seed = (ncch[0x88 + 7] & 0x20) ? 1 : 0;
            }
            if (!readable || (ncch[0x88 + 7] & 0x04) == 0) {
                all = false;
            }
        }
        ncch_decrypted = any && all;
    }

    out.is_3ds = true;
    format_title_id(title_id_le, out.title_id);
    /* No TMD in an NCSD, so no title version to report: leave it
     * empty. Callers must not invent one (a fake "0" passed to
     * makerom's -ver would suppress its remaster-version default);
     * display readers show the empty value as "0". */
    out.needs_seed = partition0_needs_seed;
    out.already_decrypted = ncch_decrypted;
    out.valid = true;
    return true;
}

}

bool sniff_metadata_from_fd(int fd, SniffedMetadata &out) {
    out = SniffedMetadata{};
    if (fd < 0) return false;
    if (sniff_cia(fd, out)) return true;
    out = SniffedMetadata{};
    if (sniff_ncsd(fd, out)) return true;
    out = SniffedMetadata{};
    return false;
}

bool sniff_cia_twl_fd(int fd, SniffedMetadata &out) {
    auto fd_read = [&](uint8_t *dst, size_t n, uint64_t off) {
        return pread_full(fd, dst, n, off);
    };
    CiaTmdLayout tmd;
    if (!read_cia_tmd_layout(fd_read, tmd)) return false;

    fill_title_fields(tmd, out);
    out.valid = true;
    if (out.is_twl_cia && tmd.num_contents > 0) {
        /* One bulk read of the record table for content 0's hash --
         * the only record read the TWL verdict needs (the TMD hash
         * gate in twl_cia refuses extraction when it stays empty). */
        std::vector<uint8_t> records;
        if (read_cia_records(fd, tmd, records)) {
            select_content0_sha256(records.data(), tmd.num_contents,
                                   out.content0_sha256);
        }
    }
    return true;
}

int sniff_cia_twl_prefix(const uint8_t *data, size_t len) {
    if (!data) return -1;
    auto buf_read = [&](uint8_t *dst, size_t n, uint64_t off) {
        if (off > len || n > len - off) return false;
        memcpy(dst, data + (size_t)off, n);
        return true;
    };
    CiaTmdLayout tmd;
    if (!read_cia_tmd_layout(buf_read, tmd)) return -1;
    // Same test as sniff_cia: TWL titles carry bit 47 of the title id.
    return is_twl_title_id(tmd.title_id) ? 1 : 0;
}

bool sniff_tile_prefix(const uint8_t *data, size_t len, SniffedMetadata &out) {
    out = SniffedMetadata{};
    if (!data) return false;
    auto buf_read = [&](uint8_t *dst, size_t n, uint64_t off) {
        if (off > len || n > len - off) return false;
        memcpy(dst, data + (size_t)off, n);
        return true;
    };
    CiaTmdLayout tmd;
    if (read_cia_tmd_layout(buf_read, tmd)) {
        fill_title_fields(tmd, out);
        out.valid = true;
        return true;
    }
    /* NCSD: the header sits at 0x100 with the title id little-endian
     * at its +0x08 (sniff_ncsd reads the same fields from the fd).
     * No TMD, so no title version -- left empty, as there. */
    if (len >= 0x200 && data[0x100] == 'N' && data[0x101] == 'C'
        && data[0x102] == 'S' && data[0x103] == 'D') {
        uint64_t title_id_le = 0;
        for (int i = 0; i < 8; ++i) {
            title_id_le |= (uint64_t)data[0x108 + i] << (i * 8);
        }
        out.is_3ds = true;
        format_title_id(title_id_le, out.title_id);
        out.valid = true;
        return true;
    }
    out = SniffedMetadata{};
    return false;
}
