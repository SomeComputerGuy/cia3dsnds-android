/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#include "metadata_sniff.h"

#include "io_util.h"
#include "ncsd_header.h"

#include <mbedtls/aes.h>

#include "KeyBag.h"

#include <cctype>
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
uint64_t rd_u64_le(const uint8_t *p) {
    uint64_t v = 0;
    for (int i = 7; i >= 0; --i) v = (v << 8) | p[i];
    return v;
}

uint64_t align_up(uint64_t v, uint64_t a) {
    return (v + (a - 1)) & ~(a - 1);
}

bool cancelled_now(const std::function<bool()> *cancelled) {
    return cancelled && (*cancelled)();
}

bool pread_bounded(int fd, void *dst, size_t n, uint64_t base,
                   uint64_t length, uint64_t off) {
    if (off > length || (uint64_t)n > length - off) return false;
    return pread_full(fd, dst, n, base + off);
}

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

struct CiaTmdLayout {
    uint64_t ticket_off = 0;
    uint64_t tmd_body_off = 0;
    uint64_t content_off = 0;
    uint64_t records_off = 0;
    uint64_t title_id = 0;
    uint16_t title_version = 0;
    uint16_t num_contents = 0;
    uint8_t content_bitarray[0x2000];
    bool simple = false;
    uint8_t simple_ncch_flags = 0;
    uint64_t simple_content_size = 0;
};

template <typename ReadAt>
int read_cia_tmd_layout(const ReadAt &read_at, CiaTmdLayout &out) {
    uint8_t hdr[0x2020];
    if (!read_at(hdr, sizeof(hdr), 0)) return -1;
    if (rd_u32_le(hdr + 0x00) != 0x2020) return 0;
    uint32_t cert_size  = rd_u32_le(hdr + 0x08);
    uint32_t ticket_size = rd_u32_le(hdr + 0x0C);
    uint32_t tmd_size    = rd_u32_le(hdr + 0x10);

    if (rd_u16_le(hdr + 0x06) == 0x00FF) {
        const uint64_t kAlign = 64;
        uint64_t pos = 0x2020;
        if (cert_size) pos = align_up(pos, kAlign) + cert_size;
        if (ticket_size) pos = align_up(pos, kAlign) + ticket_size;
        if (tmd_size) pos = align_up(pos, kAlign) + tmd_size;
        uint64_t simple_content_size = rd_u64_le(hdr + 0x18);
        if (simple_content_size == 0) return 0;
        uint64_t content_off = align_up(pos, kAlign);
        uint8_t ncch_hdr[0x200];
        if (!read_at(ncch_hdr, sizeof(ncch_hdr), content_off)) return -1;
        const uint8_t *ncch = ncch_hdr + 0x100;
        if (ncch[0] != 'N' || ncch[1] != 'C' || ncch[2] != 'C'
            || ncch[3] != 'H') {
            return 0;
        }
        out.simple = true;
        out.content_off = content_off;
        out.simple_content_size = simple_content_size;
        out.num_contents = 1;
        out.simple_ncch_flags = ncch[0x8F];
        uint64_t program_id = 0;
        for (int i = 0; i < 8; ++i) {
            program_id |= (uint64_t)ncch[0x18 + i] << (i * 8);
        }
        out.title_id = program_id;
        memcpy(out.content_bitarray, hdr + 0x20,
               sizeof(out.content_bitarray));
        return 1;
    }

    const uint64_t kAlign = 64;
    uint64_t tmd_off = cia_tmd_offset(cert_size, ticket_size);

    uint8_t sig_type_buf[4];
    if (!read_at(sig_type_buf, 4, tmd_off)) return -1;
    uint64_t sig_sz = sig_section_size(rd_u32_be(sig_type_buf));
    if (sig_sz == 0) return 0;

    uint8_t tmd_hdr[100];
    if (!read_at(tmd_hdr, sizeof(tmd_hdr), tmd_off + sig_sz)) return -1;

    out.ticket_off = align_up(0x2020, kAlign) + align_up(cert_size, kAlign);
    out.tmd_body_off = tmd_off + sig_sz;
    out.content_off = tmd_off + align_up(tmd_size, kAlign);
    out.records_off = out.tmd_body_off + 100 + 0x920;
    out.title_id = rd_u64_be(tmd_hdr + 0x0C);
    out.title_version = rd_u16_be(tmd_hdr + 0x5C);
    out.num_contents = rd_u16_be(tmd_hdr + 0x5E);
    memcpy(out.content_bitarray, hdr + 0x20, sizeof(out.content_bitarray));
    return 1;
}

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

bool read_cia_records(int fd, uint64_t base, uint64_t length,
                      const CiaTmdLayout &tmd,
                      std::vector<uint8_t> &records) {
    records.assign((size_t)tmd.num_contents * 48, 0);
    return tmd.num_contents == 0 ||
           pread_bounded(fd, records.data(), records.size(), base,
                         length, tmd.records_off);
}

void fill_title_fields(const CiaTmdLayout &tmd, SniffedMetadata &out) {
    out.is_twl_cia = !tmd.simple && is_twl_title_id(tmd.title_id);
    format_title_id(tmd.title_id, out.title_id);
    if (tmd.simple) {
        out.title_version.clear();
        return;
    }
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

bool cia_title_key(int fd, uint64_t base, uint64_t length,
                   const CiaTmdLayout &tmd, uint8_t *title_key) {
    uint8_t ticket[0x1F2];
    if (!pread_bounded(fd, ticket, sizeof(ticket), base, length,
                       tmd.ticket_off)) {
        return false;
    }
    static const ctrtool::KeyBagInitializer key_bag(
        false, tc::Optional<std::string>(), tc::Optional<tc::io::Path>(),
        tc::Optional<std::string>());
    auto kit = key_bag.common_key.find(ticket[0x1F1]);
    if (kit == key_bag.common_key.end()) return false;
    uint8_t iv[16] = {0};
    memcpy(iv, ticket + 0x1DC, 8);
    return aes128_cbc_decrypt(ticket + 0x1BF, 16, kit->second.data(), iv,
                              title_key);
}

bool encrypted_content_needs_seed(int fd, uint64_t base, uint64_t length,
                                  uint64_t off, uint16_t index,
                                  const uint8_t *title_key,
                                  int &needs_seed) {
    uint8_t enc[0x200];
    if (!pread_bounded(fd, enc, sizeof(enc), base, length, off)) {
        return false;
    }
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

bool sniff_cia(int fd, uint64_t base, uint64_t length,
               SniffedMetadata &out, bool want_needs_seed,
               const std::function<bool()> *cancelled) {
    auto fd_read = [&](uint8_t *dst, size_t n, uint64_t off) {
        return pread_bounded(fd, dst, n, base, length, off);
    };
    CiaTmdLayout tmd;
    if (read_cia_tmd_layout(fd_read, tmd) != 1) return false;

    if (tmd.simple) {
        if (cancelled_now(cancelled)) return false;
        out.container = "cia";
        fill_title_fields(tmd, out);
        if (want_needs_seed) {
            out.needs_seed = (tmd.simple_ncch_flags & 0x20) ? 1 : 0;
        }
        out.already_decrypted = (tmd.simple_ncch_flags & 0x04) != 0;
        out.claimed_size = tmd.content_off + tmd.simple_content_size;
        out.valid = true;
        return true;
    }

    uint16_t num_contents = tmd.num_contents;

    bool any_encrypted = false;
    bool ncch_decrypted = true;
    bool saw_ncch = false;
    bool saw_content = false;
    bool any_seed = false;
    bool seed_known_clear = false;
    bool seed_unknown = false;
    const bool is_twl = is_twl_title_id(tmd.title_id);
    bool title_key_tried = false;
    bool title_key_ok = false;
    uint8_t title_key[16] = {0};
    uint64_t claimed_end = 0;
    {
        std::vector<uint8_t> records;
        bool records_ok = read_cia_records(fd, base, length, tmd, records);
        if (!records_ok) any_encrypted = true;
        if (records_ok) {
            uint64_t claimed_total = 0;
            uint64_t claimed_pos = 0;
            for (uint32_t i = 0; i < num_contents; ++i) {
                const uint8_t *cmd = records.data() + (size_t)i * 48;
                uint16_t index = rd_u16_be(cmd + 0x04);
                if ((tmd.content_bitarray[index / 8] & (1u << (7 - (index % 8)))) == 0) continue;
                uint64_t size = rd_u64_be(cmd + 0x08);
                if (size == 0) continue;
                claimed_total = align_up(claimed_pos, 16) + size;
                claimed_pos += size;
            }
            claimed_end = tmd.content_off + claimed_total;
        }
        uint64_t content_pos = 0;
        for (uint32_t i = 0; i < num_contents && records_ok; ++i) {
            if (cancelled_now(cancelled)) return false;
            if ((any_encrypted || (!is_twl && !ncch_decrypted))
                && (!want_needs_seed || any_seed || is_twl)) {
                break;
            }
            const uint8_t *cmd = records.data() + (size_t)i * 48;
            uint16_t index = rd_u16_be(cmd + 0x04);
            uint16_t type = rd_u16_be(cmd + 0x06);
            uint64_t size = rd_u64_be(cmd + 0x08);
            if ((tmd.content_bitarray[index / 8] & (1u << (7 - (index % 8)))) == 0) continue;
            uint64_t off = tmd.content_off + align_up(content_pos, 16);
            if (size == 0) continue;
            saw_content = true;
            if ((type & 0x1) != 0) {
                any_encrypted = true;
                if (want_needs_seed && !is_twl && !any_seed && size >= 0x200) {
                    if (!title_key_tried) {
                        title_key_tried = true;
                        title_key_ok = cia_title_key(fd, base, length,
                                                     tmd, title_key);
                    }
                    int ns = 0;
                    if (title_key_ok
                        && encrypted_content_needs_seed(fd, base, length,
                                                        off, index,
                                                        title_key, ns)) {
                        if (ns) any_seed = true;
                        else seed_known_clear = true;
                    } else {
                        seed_unknown = true;
                    }
                }
            } else if (size >= 0x200) {
                uint8_t ncch[0x100];
                if (!pread_bounded(fd, ncch, sizeof(ncch), base,
                                   length, off + 0x100)) {
                    ncch_decrypted = false;
                    seed_unknown = true;
                } else if (ncch[0] == 'N' && ncch[1] == 'C' && ncch[2] == 'C'
                        && ncch[3] == 'H') {
                    saw_ncch = true;
                    if ((ncch[0x88 + 7] & 0x04) == 0) ncch_decrypted = false;
                    if (ncch[0x88 + 7] & 0x20) any_seed = true;
                    else seed_known_clear = true;
                }
            }
            content_pos += size;
        }
    }

    if (cancelled_now(cancelled)) return false;

    out.container = "cia";
    fill_title_fields(tmd, out);
    if (want_needs_seed) {
        out.needs_seed = out.is_twl_cia ? 0
            : any_seed ? 1
            : (seed_known_clear && !seed_unknown ? 0 : -1);
    }
    out.already_decrypted = out.is_twl_cia
        ? (saw_content && !any_encrypted)
        : (saw_content && saw_ncch && !any_encrypted && ncch_decrypted);
    out.claimed_size = claimed_end;
    out.valid = true;
    return true;
}

uint64_t ncch_content_size(const uint8_t *ncch) {
    uint64_t units = rd_u32_le(ncch + 0x04);
    if (rd_u16_le(ncch + 0x12) == 1) return units;
    uint8_t exponent = ncch[0x8E];
    if (exponent > 24) return 0;
    uint64_t unit = (uint64_t)0x200u << exponent;
    return units * unit;
}

bool sniff_ncsd(int fd, uint64_t base, uint64_t length,
                SniffedMetadata &out, bool want_needs_seed) {
    uint8_t ncsd[0x100];
    if (!pread_bounded(fd, ncsd, sizeof(ncsd), base, length, 0x100))
        return false;
    if (ncsd[0] != 'N' || ncsd[1] != 'C' || ncsd[2] != 'S' || ncsd[3] != 'D') {
        return false;
    }
    uint64_t title_id_le = 0;
    for (int i = 0; i < 8; ++i) {
        title_id_le |= (uint64_t)ncsd[0x08 + i] << (i * 8);
    }

    bool ncch_decrypted = false;
    bool any_seed = false;
    bool seed_known_clear = false;
    bool seed_unknown = false;
    NcsdHeader header;
    uint64_t claimed_end = 0;
    bool claimed_complete = false;
    if (parse_ncsd_header(ncsd, header)) {
        claimed_complete = true;
        bool any = false;
        bool all = true;
        for (int i = 0; i < 8; ++i) {
            if (header.partitions[i].size_blocks == 0) continue;
            any = true;
            uint64_t off = 0;
            uint64_t len = 0;
            bool extent_ok = ncsd_partition_extent(
                header, header.partitions[i], off, len);
            if (extent_ok && off + len > claimed_end) {
                claimed_end = off + len;
            }
            if (!extent_ok) claimed_complete = false;
            uint8_t ncch[0x100];
            bool readable = extent_ok
                    && pread_bounded(fd, ncch, sizeof(ncch), base,
                                     length, off + 0x100)
                    && ncch[0] == 'N' && ncch[1] == 'C' && ncch[2] == 'C'
                    && ncch[3] == 'H';
            if (readable) {
                if (ncch[0x88 + 7] & 0x20) any_seed = true;
                else seed_known_clear = true;
            } else {
                seed_unknown = true;
            }
            if (i == 0 && readable) {
                out.ncch_version = rd_u16_le(ncch + 0x12);
                out.content_size = ncch_content_size(ncch);
            }
            if (!readable || (ncch[0x88 + 7] & 0x04) == 0) {
                all = false;
            }
        }
        ncch_decrypted = any && all;
    }

    out.container = "ncsd";
    format_title_id(title_id_le, out.title_id);
    if (want_needs_seed) {
        out.needs_seed = any_seed ? 1
            : (seed_known_clear && !seed_unknown ? 0 : -1);
    }
    out.already_decrypted = ncch_decrypted;
    out.claimed_size = claimed_complete ? claimed_end : 0;
    out.valid = true;
    return true;
}

bool sniff_ncch(int fd, uint64_t base, uint64_t length,
                SniffedMetadata &out, bool want_needs_seed) {
    uint8_t hdr[0x200];
    if (!pread_bounded(fd, hdr, sizeof(hdr), base, length, 0)) return false;
    const uint8_t *ncch = hdr + 0x100;
    if (ncch[0] != 'N' || ncch[1] != 'C' || ncch[2] != 'C'
        || ncch[3] != 'H') {
        return false;
    }
    uint64_t program_id = 0;
    for (int i = 0; i < 8; ++i) {
        program_id |= (uint64_t)ncch[0x18 + i] << (i * 8);
    }
    uint16_t version = rd_u16_le(ncch + 0x12);

    out.container = "ncch";
    format_title_id(program_id, out.title_id);
    out.title_version = "0";
    out.ncch_version = version;
    out.content_size = ncch_content_size(ncch);
    out.claimed_size = out.content_size;
    out.already_decrypted = (ncch[0x8F] & 0x04) != 0;
    if (want_needs_seed) {
        out.needs_seed = (ncch[0x8F] & 0x20) ? 1 : 0;
    }
    out.valid = true;
    return true;
}

}

bool sniff_metadata_at_offset(int fd, uint64_t base_offset,
                              uint64_t length, SniffedMetadata &out,
                              bool want_needs_seed,
                              const std::function<bool()> *cancelled) {
    out = SniffedMetadata{};
    if (fd < 0) return false;
    if (sniff_cia(fd, base_offset, length, out, want_needs_seed, cancelled)) {
        return true;
    }
    out = SniffedMetadata{};
    if (cancelled_now(cancelled)) return false;
    if (sniff_ncsd(fd, base_offset, length, out, want_needs_seed)) {
        if (cancelled_now(cancelled)) {
            out = SniffedMetadata{};
            return false;
        }
        return true;
    }
    out = SniffedMetadata{};
    if (cancelled_now(cancelled)) return false;
    if (sniff_ncch(fd, base_offset, length, out, want_needs_seed)) {
        if (cancelled_now(cancelled)) {
            out = SniffedMetadata{};
            return false;
        }
        return true;
    }
    out = SniffedMetadata{};
    return false;
}

bool sniff_metadata_from_fd(int fd, SniffedMetadata &out,
                            bool want_needs_seed,
                            const std::function<bool()> *cancelled) {
    return sniff_metadata_at_offset(fd, 0, UINT64_MAX, out, want_needs_seed,
                                    cancelled);
}

CiaKind classify_kind(const std::string &title_id_hex) {
    if (title_id_hex.size() < 8) return CiaKind::Unknown;
    std::string hi = title_id_hex.substr(0, 8);
    for (auto &c : hi) c = (char)tolower(c);
    if (hi == "00040000") return CiaKind::Game;
    if (hi == "00040002") return CiaKind::Demo;
    if (hi == "0004000e") return CiaKind::Patch;
    if (hi == "0004008c") return CiaKind::DLC;
    if (hi == "00040010" || hi == "0004001b" || hi == "00040030"
        || hi == "0004009b" || hi == "000400db" || hi == "00040130"
        || hi == "00040138") return CiaKind::System;
    if (is_twl_title_id_hex(title_id_hex))
        return CiaKind::TWL;
    return CiaKind::Unknown;
}

const char *kind_to_suffix(CiaKind k) {
    switch (k) {
        case CiaKind::Game: return "Game";
        case CiaKind::Demo: return "Demo";
        case CiaKind::System: return "System";
        case CiaKind::DLC: return "DLC";
        case CiaKind::Patch: return "Patch";
        case CiaKind::TWL: return "TWL";
        default: return "Unknown";
    }
}

bool sniff_cia_twl_fd(int fd, SniffedMetadata &out,
                      const std::function<bool()> *cancelled) {
    auto fd_read = [&](uint8_t *dst, size_t n, uint64_t off) {
        return pread_bounded(fd, dst, n, 0, UINT64_MAX, off);
    };
    CiaTmdLayout tmd;
    if (read_cia_tmd_layout(fd_read, tmd) != 1) return false;

    SniffedMetadata result;
    fill_title_fields(tmd, result);
    result.valid = true;
    if (result.is_twl_cia && tmd.num_contents > 0 && !tmd.simple) {
        std::vector<uint8_t> records;
        if (read_cia_records(fd, 0, UINT64_MAX, tmd, records)) {
            select_content0_sha256(records.data(), tmd.num_contents,
                                   result.content0_sha256);
        }
    }
    if (cancelled_now(cancelled)) return false;
    out = result;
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
    int layout = read_cia_tmd_layout(buf_read, tmd);
    if (layout == 0) return -2;
    if (layout != 1) return -1;
    if (tmd.simple) return 0;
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
    if (read_cia_tmd_layout(buf_read, tmd) == 1) {
        out.container = "cia";
        fill_title_fields(tmd, out);
        out.valid = true;
        return true;
    }
    if (len >= 0x200 && data[0x100] == 'N' && data[0x101] == 'C'
        && data[0x102] == 'S' && data[0x103] == 'D') {
        uint64_t title_id_le = 0;
        for (int i = 0; i < 8; ++i) {
            title_id_le |= (uint64_t)data[0x108 + i] << (i * 8);
        }
        out.container = "ncsd";
        format_title_id(title_id_le, out.title_id);
        out.valid = true;
        return true;
    }
    out = SniffedMetadata{};
    return false;
}
