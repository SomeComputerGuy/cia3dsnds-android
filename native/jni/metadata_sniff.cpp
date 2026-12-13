/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#include "metadata_sniff.h"

#include "io_util.h"
#include "ncsd_header.h"

#include <mbedtls/aes.h>

#include "KeyBag.h"

#include <cerrno>
#include <cctype>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sys/types.h>
#include <thread>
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

/* pread_full clamped to [base, base + length): a read starting at
 * or running past length (or wrapping base + off) fails without
 * touching the fd, so a mid-archive sniff stays inside its entry.
 * length UINT64_MAX bounds only by EOF, as the whole-file sniff
 * always was. */
bool pread_bounded(int fd, void *dst, size_t n, uint64_t base,
                   uint64_t length, uint64_t off) {
    if (off > length || (uint64_t)n > length - off) return false;
    if (off > UINT64_MAX - base) return false;
    return pread_full(fd, dst, n, base + off);
}

/* Poll-sliced bounded pread for a sniff whose caller can cancel:
 * copy_file.h's copy_loop shape (its wait_ready + O_NONBLOCK
 * source), so a stalled provider cannot park the sniff past Stop
 * under g_process_mutex while the caller waits. The token is
 * polled on every wait iteration, ready or not: a proxy-regular
 * fd polls ready at once, and a spurious-ready EAGAIN loops back
 * here, so checking only on a timeout slice would busy-spin past
 * Stop. False when cancelled, on a poll error, or on a failed or
 * short read -- the caller settles nothing on false either way
 * (its own next token poll reports a cancellation). Without a
 * token the plain blocking pread_bounded keeps its old behaviour. */
bool wait_readable_for_pread(int fd,
                             const std::function<bool()> *cancelled) {
    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = POLLIN;
    for (;;) {
        pfd.revents = 0;
        int ready;
        do {
            ready = poll(&pfd, 1, 100);
        } while (ready < 0 && errno == EINTR);
        if (ready < 0) return false;
        if (ready > 0 && (pfd.revents & POLLNVAL) != 0) return false;
        if (cancelled && (*cancelled)()) return false;
        if (ready > 0
            && (pfd.revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            return true;
        }
    }
}

bool pread_bounded_polled(int fd, void *dst, size_t n, uint64_t base,
                          uint64_t length, uint64_t off,
                          const std::function<bool()> *cancelled) {
    if (!cancelled) return pread_bounded(fd, dst, n, base, length, off);
    if (off > length || (uint64_t)n > length - off) return false;
    if (off > UINT64_MAX - base) return false;
    uint8_t *p = (uint8_t *)dst;
    size_t got = 0;
    while (got < n) {
        if ((*cancelled)()) return false;
        if (!wait_readable_for_pread(fd, cancelled)) return false;
        ssize_t r = pread(fd, p + got, n - got, (off_t)(base + off + got));
        if (r < 0 && errno == EINTR) continue;
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            /* A ready-at-once fd (a proxy polls ready while pread
             * answers EAGAIN) loops straight back to
             * wait_readable_for_pread, which returns at once --
             * sleep briefly so the retry cannot busy-spin a core
             * under g_process_mutex until bytes move or the user
             * cancels (the token is still polled every iteration). */
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
            continue;
        }
        if (r <= 0) return false;
        got += (size_t)r;
    }
    return true;
}

/* Restores a borrowed sniff fd's flags on scope exit (copy_file.h's
 * FdFlagsGuard shape): the sliced preads above are only genuinely
 * non-blocking with O_NONBLOCK set for the sniff's duration, and
 * the flag word lives on the shared open file description, so the
 * caller's fd must get its flags back on every exit. Regular files
 * ignore O_NONBLOCK; an fd already non-blocking keeps its mode. */
struct SniffFdFlagsGuard {
    int fd = -1;
    int flags = 0;
    bool active = false;
    ~SniffFdFlagsGuard() {
        if (active) {
            int rc = fcntl(fd, F_SETFL, flags);
            (void)rc;
        }
    }
    void arm(int fd_) {
        int fl = fcntl(fd_, F_GETFL, 0);
        if (fl >= 0 && (fl & O_NONBLOCK) == 0
            && fcntl(fd_, F_SETFL, fl | O_NONBLOCK) == 0) {
            fd = fd_;
            flags = fl;
            active = true;
        }
    }
};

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
    /* Simple CIA (format_version 0xFF): no TMD walk exists -- the
     * one plain content's NCCH header carries the title id and the
     * flags below (see read_cia_tmd_layout's simple branch). False
     * for every default-format CIA. */
    bool simple = false;
    uint8_t simple_ncch_flags = 0;  // NCCH+0x8F of the simple content
    /* Simple CIA only: the CIA header's content-section size
     * (header+0x18, the le64 content_size in cia.h) -- the simple
     * branch's own claimed extent is content_off plus this, in
     * place of the default format's record-table sum. */
    uint64_t simple_content_size = 0;
};

/* How a CIA TMD layout read settled: Ok (the walk completed),
 * Invalid (bytes already in hand rule a CIA layout out -- a wrong
 * header size or an unknown TMD signature type; no later bytes can
 * change that), or Short (a read ran past the available bytes, so
 * more bytes could still settle it). The prefix reader needs the
 * distinction: a settled-invalid prefix must not be staged whole
 * just to relearn the verdict. The fd CIA sniff keeps it too (a
 * Short settles unsettled there, never an NCSD probe). */
enum class CiaTmdLayoutStatus { Ok, Invalid, Short };

/* How the fd CIA sniff settled: Ok (a verdict was reached), Invalid
 * (the bytes already in hand rule a CIA out, or the cancel token
 * fired mid-walk -- the caller re-polls it either way), or Short
 * (a truncated CIA: the header is valid but the TMD walk ran past
 * the available bytes, so the bytes at +0x100 are still CIA
 * header/cert space and must not be probed as NCSD/NCCH -- the
 * tile-prefix twin settles the same way). */
enum class CiaSniffStatus { Ok, Invalid, Short };

template <typename ReadAt>
CiaTmdLayoutStatus read_cia_tmd_layout(const ReadAt &read_at,
                                       CiaTmdLayout &out) {
    uint8_t hdr[0x2020];
    if (!read_at(hdr, sizeof(hdr), 0)) return CiaTmdLayoutStatus::Short;
    if (rd_u32_le(hdr + 0x00) != 0x2020) return CiaTmdLayoutStatus::Invalid;
    uint32_t cert_size  = rd_u32_le(hdr + 0x08);
    uint32_t ticket_size = rd_u32_le(hdr + 0x0C);
    uint32_t tmd_size    = rd_u32_le(hdr + 0x10);

    if (rd_u16_le(hdr + 0x06) == 0x00FF) {
        /* Simple CIA (FormatVersion_SimpleCia, cia.h:22 in the
         * vendored libnintendo-n3ds): no certificate/ticket/TMD walk
         * settles it -- ctrtool accepts the format at
         * CiaProcess.cpp:192-195 and builds one plain content from
         * the section walk at :196-258 (each nonzero section aligned
         * up to 64 before it) and :381-394 (offset = the content
         * section, unencrypted, cid/cindex 0). Mirror that walk for
         * the content offset -- zero cert/ticket/tmd sizes put it at
         * 0x2020 -- then read the content's NCCH header: its magic
         * gates validity, its program id (+0x18) is the title id and
         * its flags byte (+0x8F) the NoCrypto/seed verdicts the
         * sniff_cia simple branch reports. A zero header content
         * size is ctrtool's "CIA has no Content" refusal. The footer
         * sits past the content and settles nothing here. */
        const uint64_t kAlign = 64;
        uint64_t pos = 0x2020;
        if (cert_size) pos = align_up(pos, kAlign) + cert_size;
        if (ticket_size) pos = align_up(pos, kAlign) + ticket_size;
        if (tmd_size) pos = align_up(pos, kAlign) + tmd_size;
        uint64_t simple_content_size = rd_u64_le(hdr + 0x18);
        if (simple_content_size == 0) return CiaTmdLayoutStatus::Invalid;
        uint64_t content_off = align_up(pos, kAlign);
        uint8_t ncch_hdr[0x200];
        if (!read_at(ncch_hdr, sizeof(ncch_hdr), content_off)) {
            return CiaTmdLayoutStatus::Short;
        }
        const uint8_t *ncch = ncch_hdr + 0x100;
        if (ncch[0] != 'N' || ncch[1] != 'C' || ncch[2] != 'C'
            || ncch[3] != 'H') {
            return CiaTmdLayoutStatus::Invalid;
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
        return CiaTmdLayoutStatus::Ok;
    }

    const uint64_t kAlign = 64;
    uint64_t tmd_off = cia_tmd_offset(cert_size, ticket_size);

    uint8_t sig_type_buf[4];
    if (!read_at(sig_type_buf, 4, tmd_off)) return CiaTmdLayoutStatus::Short;
    uint64_t sig_sz = sig_section_size(rd_u32_be(sig_type_buf));
    if (sig_sz == 0) return CiaTmdLayoutStatus::Invalid;

    /* The 100-byte ESTitleMetaHeader: title id at +0x0C, version at
     * +0x5C, content count at +0x5E. */
    uint8_t tmd_hdr[100];
    if (!read_at(tmd_hdr, sizeof(tmd_hdr), tmd_off + sig_sz)) {
        return CiaTmdLayoutStatus::Short;
    }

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
    return CiaTmdLayoutStatus::Ok;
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
bool read_cia_records(int fd, uint64_t base, uint64_t length,
                      const CiaTmdLayout &tmd,
                      std::vector<uint8_t> &records,
                      const std::function<bool()> *cancelled) {
    records.assign((size_t)tmd.num_contents * 48, 0);
    return tmd.num_contents == 0 ||
           pread_bounded_polled(fd, records.data(), records.size(), base,
                                length, tmd.records_off, cancelled);
}

/* The title fields both CIA readers report from the layout: the
 * TWL test on the title id, the formatted title id and version.
 * The TWL test skips a Simple CIA here, once for every reader:
 * ctrtool forces mIsTwlTitle=false for a Simple CIA
 * (CiaProcess.cpp:381-394) whatever the program id says. */
void fill_title_fields(const CiaTmdLayout &tmd, SniffedMetadata &out) {
    out.is_twl_cia = !tmd.simple && is_twl_title_id(tmd.title_id);
    format_title_id(tmd.title_id, out.title_id);
    /* A Simple CIA has no TMD, so its never-set layout version must
     * not be formatted as a real "0": shown to makerom's -ver gate
     * in a CIA container, that "0" would suppress the remaster
     * version makerom derives from the CXI exheader (the empty
     * version the NCSD branch reports). Leave it empty; display
     * readers show empty as "0". */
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

/* The ticket title key a TMD-encrypted CIA content's first 0x200
 * bytes decrypt under, the way ctrtool decrypts a CIA content
 * (CiaProcess.cpp:313-332 for the title key: the ticket's title key
 * at offset 0x1BF in the ESTicket layout, es_ticket.h:95, under the
 * common key its key index selects, 0x1F1, es_ticket.h:107 -- the
 * built-in table is ctrtool's, KeyBag.cpp:96-151, reached through
 * KeyBagInitializer's common_key map, no second copy here -- IV =
 * ticket title id, 0x1DC, es_ticket.h:99, as 8 big-endian bytes +
 * 8 zero bytes). Split out so the sniff decrypts it once, however
 * many encrypted contents it then sample-reads for their seed
 * flags. False when the ticket cannot be read, the key index is
 * not in the table, or the decrypt fails. */
bool cia_title_key(int fd, uint64_t base, uint64_t length,
                   const CiaTmdLayout &tmd, uint8_t *title_key,
                   const std::function<bool()> *cancelled) {
    uint8_t ticket[0x1F2];
    if (!pread_bounded_polled(fd, ticket, sizeof(ticket), base, length,
                              tmd.ticket_off, cancelled)) {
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

/* Seed-crypto flag of one TMD-encrypted content, from just its
 * first 0x200 bytes decrypted header-only under the title key
 * (CiaProcess.cpp:528-533 with the IV from createContentIv
 * :830-834 for the content: IV = content index, u16 BE, + 14 zero
 * bytes). On success needs_seed takes the NCCH other_flag byte at
 * 0x18F, bit 0x20; false (the caller stays unknown for this
 * content) when the content cannot be read, the decrypt fails, or
 * the decrypted header is not an NCCH. One read. */
bool encrypted_content_needs_seed(int fd, uint64_t base, uint64_t length,
                                  uint64_t off, uint16_t index,
                                  const uint8_t *title_key,
                                  int &needs_seed,
                                  const std::function<bool()> *cancelled) {
    uint8_t enc[0x200];
    if (!pread_bounded_polled(fd, enc, sizeof(enc), base, length, off,
                              cancelled)) {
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

CiaSniffStatus sniff_cia(int fd, uint64_t base, uint64_t length,
               SniffedMetadata &out, bool want_needs_seed,
               const std::function<bool()> *cancelled) {
    auto fd_read = [&](uint8_t *dst, size_t n, uint64_t off) {
        return pread_bounded_polled(fd, dst, n, base, length, off, cancelled);
    };
    CiaTmdLayout tmd;
    CiaTmdLayoutStatus layout = read_cia_tmd_layout(fd_read, tmd);
    if (layout != CiaTmdLayoutStatus::Ok) {
        return layout == CiaTmdLayoutStatus::Short
               ? CiaSniffStatus::Short : CiaSniffStatus::Invalid;
    }

    if (tmd.simple) {
        /* Simple CIA: the one plain content's NCCH header is the
         * whole verdict (the layout read already checked its magic
         * and kept its flags byte; fill_title_fields leaves
         * title_version empty for a simple layout, like an NCSD --
         * never a fabricated "0", which makerom's -ver gate would
         * take as a real version). Mirrors
         * sniff_ncch: decrypted iff NoCrypto (0x04), seed iff
         * SeededAesKeyY (0x20). fill_title_fields leaves
         * is_twl_cia false for a simple layout (ctrtool's Simple-CIA
         * exception, settled there for every reader), so the
         * decrypted/seed verdicts below are the whole answer. */
        if (cancelled && (*cancelled)()) return CiaSniffStatus::Invalid;
        out.container = "cia";
        fill_title_fields(tmd, out);
        if (want_needs_seed) {
            out.needs_seed = (tmd.simple_ncch_flags & 0x20) ? 1 : 0;
        }
        out.already_decrypted = (tmd.simple_ncch_flags & 0x04) != 0;
        /* The claimed extent (SniffedMetadata::claimed_size): the
         * CIA header's content section at content_off, saturating
         * -- the layout read already refused a zero section size,
         * so this is never the 0 "unavailable" value. Without it a
         * Simple CIA truncated after its NCCH header read
         * already-decrypted against a claimed size of 0 and the
         * pipeline's truncated gate never fired. */
        out.claimed_size = tmd.content_off > UINT64_MAX - tmd.simple_content_size
                           ? UINT64_MAX
                           : tmd.content_off + tmd.simple_content_size;
        out.valid = true;
        return CiaSniffStatus::Ok;
    }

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
    /* The seed flag OR-ed over every included content (see
     * SniffedMetadata::needs_seed): any content settled set, any
     * settled clear, any could not settle -- the last two only
     * decide together, at the end. */
    bool any_seed = false;
    bool seed_known_clear = false;
    bool seed_unknown = false;
    const bool is_twl = is_twl_title_id(tmd.title_id);
    /* The ticket title key encrypted contents' seed flags decrypt
     * under, derived lazily once (cia_title_key) -- contents after
     * the first would otherwise re-read and re-decrypt the ticket
     * each. */
    bool title_key_tried = false;
    bool title_key_ok = false;
    uint8_t title_key[16] = {0};
    /* The claimed extent published below (SniffedMetadata::
     * claimed_size): content_off plus the end of the last included
     * content at the layout's aligned offset (the verdict walk's
     * content_off + align_up(before, 16) + size per content),
     * summed from the bulk-read record table in the block below,
     * saturating; 0 stays "unavailable" when that table could not
     * be read. Summing the table itself -- not tracking the verdict
     * walk's content_pos -- keeps the extent complete when the
     * walk stops early once its verdict settles (the settlement
     * and overflow breaks below), where content_pos would publish
     * a partial subtotal. */
    uint64_t claimed_end = 0;
    {
        /* The record table is read in one bulk pread (read_cia_records);
         * the bitarray is the layout's header read above. A failed bulk
         * read settles not-decrypted exactly as the old per-record
         * failure did (any_encrypted). */
        std::vector<uint8_t> records;
        bool records_ok = read_cia_records(fd, base, length, tmd, records,
                                           cancelled);
        if (!records_ok) any_encrypted = true;
        /* The claimed extent, summed in memory from the record
         * table just bulk-read (the verdict walk below may break
         * early): the last included content's end at the walk's
         * offset, content_off + align_up(cumulative-before, 16) +
         * size -- not the plain size sum, which understates the
         * true end by the padding before the last content whenever
         * the sizes before it are not 16-aligned, letting a file
         * truncated inside that last content pass the claimed-size
         * gate as complete. Zero-size contents are skipped, as the
         * walk skips them. Independent of any header read, so a
         * walk that settled early still publishes the complete
         * extent; a failed table read leaves the 0 above. */
        if (records_ok) {
            uint64_t claimed_total = 0;
            uint64_t claimed_pos = 0;
            bool claimed_overflow = false;
            for (uint32_t i = 0; i < num_contents; ++i) {
                const uint8_t *cmd = records.data() + (size_t)i * 48;
                uint16_t index = rd_u16_be(cmd + 0x04);
                if ((tmd.content_bitarray[index / 8] & (1u << (7 - (index % 8)))) == 0) continue;
                uint64_t size = rd_u64_be(cmd + 0x08);
                if (size == 0) continue;
                if (!claimed_overflow) {
                    if (claimed_pos > UINT64_MAX - 15
                        || align_up(claimed_pos, 16) > UINT64_MAX - size
                        || size > UINT64_MAX - claimed_pos) {
                        claimed_overflow = true;
                    } else {
                        claimed_total = align_up(claimed_pos, 16) + size;
                        claimed_pos += size;
                    }
                }
            }
            claimed_end = claimed_overflow
                          || claimed_total > UINT64_MAX - tmd.content_off
                          ? UINT64_MAX
                          : tmd.content_off + claimed_total;
        }
        uint64_t content_pos = 0;
        for (uint32_t i = 0; i < num_contents && records_ok; ++i) {
            /* Poll the caller's cancel token once per content: an
             * all-clear crafted CIA (every content plain NoCrypto,
             * want_needs_seed=false) never reaches the
             * settlement break below and would pread up to 65535
             * content headers while Stop waits. Settled nothing:
             * return false with out untouched (the caller resets
             * it, and its own next poll reports the cancellation). */
            if (cancelled && (*cancelled)()) return CiaSniffStatus::Invalid;
            /* Once the verdict is settled false (an encrypted
             * content, or a plain NCCH without NoCrypto / with an
             * unreadable header) and the seed OR is settled too
             * (some content carries the bit, or a TWL title whose
             * SRL content never consults one), later contents
             * cannot change any output: stop instead of pread-ing
             * their headers over FUSE/SAF for nothing. The record
             * scan itself is in memory, but each header read is a
             * provider round trip. A want_needs_seed=false sniff
             * (profile, bundle lister) settles on the verdict alone:
             * it never reads needs_seed, so the seed half of this
             * condition is dropped and the walk stops the moment
             * already_decrypted is known false. */
            if ((any_encrypted || (!is_twl && !ncch_decrypted))
                && (!want_needs_seed || any_seed || is_twl)) {
                break;
            }
            const uint8_t *cmd = records.data() + (size_t)i * 48;
            uint16_t index = rd_u16_be(cmd + 0x04);
            uint16_t type = rd_u16_be(cmd + 0x06);
            uint64_t size = rd_u64_be(cmd + 0x08);
            if ((tmd.content_bitarray[index / 8] & (1u << (7 - (index % 8)))) == 0) continue;
            /* Checked offsets: content_pos is the sum of attacker-
             * controlled TMD sizes, so the align-up and both sums
             * are overflow-checked before anything is read at the
             * result -- a wrapped offset would land on planted
             * in-file bytes and could settle a verdict (decrypted,
             * seed) on them. An offset that cannot be computed
             * settles not-decrypted and unknown-seed and ends the
             * walk (every later offset is past it too); a size sum
             * that wraps is only acted on after this content's own
             * header (at a still-valid offset) was read, below. */
            if (content_pos > UINT64_MAX - 15
                || align_up(content_pos, 16) > UINT64_MAX - tmd.content_off) {
                any_encrypted = true;
                seed_unknown = true;
                break;
            }
            uint64_t off = tmd.content_off + align_up(content_pos, 16);
            bool advance_overflow = size > UINT64_MAX - content_pos;
            if (size == 0) continue;
            saw_content = true;
            if ((type & 0x1) != 0) {
                any_encrypted = true;
                /* This content's seed flag from its first 0x200
                 * bytes decrypted header-only
                 * (encrypted_content_needs_seed), OR-ed in like
                 * every other content's; skipped once the OR is
                 * settled set, and for TWL titles (no NCCH seed
                 * crypto). Stays unknown for this content when
                 * the decrypt cannot be done. */
                if (want_needs_seed && !is_twl && !any_seed && size >= 0x200) {
                    if (!title_key_tried) {
                        title_key_tried = true;
                        title_key_ok = cia_title_key(fd, base, length,
                                                     tmd, title_key,
                                                     cancelled);
                    }
                    int ns = 0;
                    if (title_key_ok
                        && encrypted_content_needs_seed(fd, base, length,
                                                        off, index,
                                                        title_key, ns,
                                                        cancelled)) {
                        if (ns) any_seed = true;
                        else seed_known_clear = true;
                    } else {
                        seed_unknown = true;
                    }
                }
            } else if (size >= 0x200) {
                uint8_t ncch[0x100];
                /* An unreadable NCCH header is not a verified
                 * non-NCCH content: only a successful read whose
                 * magic is not NCCH is ignored, a failed pread
                 * settles not-decrypted exactly as a failed record
                 * read above does (and as sniff_ncsd does). The
                 * +0x100 is checked too, so it cannot wrap onto
                 * in-file bytes either. */
                if (off > UINT64_MAX - 0x100
                    || !pread_bounded_polled(fd, ncch, sizeof(ncch), base,
                                             length, off + 0x100,
                                             cancelled)) {
                    ncch_decrypted = false;
                    seed_unknown = true;
                } else if (ncch[0] == 'N' && ncch[1] == 'C' && ncch[2] == 'C'
                        && ncch[3] == 'H') {
                    saw_ncch = true;
                    if ((ncch[0x88 + 7] & 0x04) == 0) ncch_decrypted = false;
                    /* This content's seed-crypto flag (other_flag
                     * byte 0x88+7 of the header read here --
                     * partition offset 0x18F -- bit 0x20
                     * SeededAesKeyY), OR-ed in like every other
                     * content's. */
                    if (ncch[0x88 + 7] & 0x20) any_seed = true;
                    else seed_known_clear = true;
                }
            }
            if (advance_overflow) {
                any_encrypted = true;
                seed_unknown = true;
                break;
            }
            content_pos += size;
        }
    }

    /* A cancel that fired inside a sliced read above (the bulk
     * record read settling the walk skipped, a header read on the
     * last content) must not settle a verdict here: return Invalid
     * with out untouched (the caller re-polls its token). */
    if (cancelled && (*cancelled)()) return CiaSniffStatus::Invalid;

    out.container = "cia";
    // TWL titles carry bit 47 of the title id (fill_title_fields);
    // their content is an SRL with no NCCH header, so the NCCH check
    // below cannot tell a decrypted one apart. For TWL the TMD
    // record decides.
    fill_title_fields(tmd, out);
    /* A TWL CIA's content is an SRL, not an NCCH: no seed crypto.
     * Otherwise the OR over the included contents: set if any
     * carried the bit, clear only when every content that could
     * settle it did and none was left unknown, unknown else. A
     * want_needs_seed=false sniff (profile, bundle lister) assigns
     * nothing: the field keeps its -1 default and no encrypted
     * content above paid a title-key derivation or header decrypt
     * for it. */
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
    return CiaSniffStatus::Ok;
}

/* An NCCH's content size in bytes: content_blk_size (u32 at +0x04)
 * in units of 0x200 << the NCCH's own block-size exponent byte at
 * +0x8E (makerom's GetNcchSize; NcchFlags index 6), or 1 for a
 * format-1 prototype -- ctrtool's NcchProcess::importHeader
 * (NcchProcess.cpp:129-141) sets mBlockSize=1 there whatever the
 * exponent byte says, and mContentSize is content_blk_size times
 * it (:159). The one computation both sniff branches share --
 * sniff_ncsd must not use the NCSD header's own media unit, a
 * different header's byte. Saturates at UINT64_MAX; exponents
 * above 24 leave 0 instead of shifting by an unchecked amount
 * (as in parse_ncsd_header) -- the field is informational, never a
 * validity gate. */
uint64_t ncch_content_size(const uint8_t *ncch) {
    uint64_t units = rd_u32_le(ncch + 0x04);
    if (rd_u16_le(ncch + 0x12) == 1) return units;
    uint8_t exponent = ncch[0x8E];
    if (exponent > 24) return 0;
    uint64_t unit = (uint64_t)0x200u << exponent;
    return units > UINT64_MAX / unit ? UINT64_MAX : units * unit;
}

bool sniff_ncsd(int fd, uint64_t base, uint64_t length,
                SniffedMetadata &out, bool want_needs_seed,
                const std::function<bool()> *cancelled) {
    uint8_t ncsd[0x100];
    if (!pread_bounded_polled(fd, ncsd, sizeof(ncsd), base, length, 0x100,
                              cancelled))
        return false;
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
    /* The seed flag OR-ed over every partition's NCCH header (see
     * SniffedMetadata::needs_seed): any partition settled set, any
     * settled clear, any unreadable -- the last two only decide
     * together, at the end. */
    bool any_seed = false;
    bool seed_known_clear = false;
    bool seed_unknown = false;
    NcsdHeader header;
    /* The claimed extent (SniffedMetadata::claimed_size): the
     * farthest partition end, complete or 0 -- a partition whose
     * checked extent fails names no end, so the farthest-end sum of
     * the rest would be a partial subtotal; publish 0 instead (the
     * same complete-or-0 contract as the CIA branches). A header
     * that does not parse leaves it 0 outright below. */
    uint64_t claimed_end = 0;
    bool claimed_complete = false;
    if (parse_ncsd_header(ncsd, header)) {
        claimed_complete = true;
        bool any = false;
        bool all = true;
        for (int i = 0; i < 8; ++i) {
            if (header.partitions[i].size_blocks == 0) continue;
            any = true;
            /* Checked extent (ncsd_partition_extent): an
             * overflowing offset/size (media-unit exponent 24
             * with large u32 counts) names no place in the file,
             * so the partition is unreadable here -- never read
             * at the wrapped offset, which could land on planted
             * in-file bytes. The +0x100 header offset is checked
             * the same way. */
            uint64_t off = 0;
            uint64_t len = 0;
            bool extent_ok = ncsd_partition_extent(
                header, header.partitions[i], off, len);
            if (extent_ok && off + len > claimed_end) {
                claimed_end = off + len;
            }
            if (!extent_ok) claimed_complete = false;
            uint8_t ncch[0x100];
            bool readable = extent_ok && off <= UINT64_MAX - 0x100
                    && pread_bounded_polled(fd, ncch, sizeof(ncch), base,
                                            length, off + 0x100, cancelled)
                    && ncch[0] == 'N' && ncch[1] == 'C' && ncch[2] == 'C'
                    && ncch[3] == 'H';
            /* Every readable partition's seed-crypto flag
             * (other_flag byte 0x88+7 of its plain NCCH header,
             * bit 0x20 SeededAesKeyY), OR-ed in whether or not the
             * partition is NoCrypto -- an encrypted NCSD still
             * carries a plain header. An unreadable partition
             * settles nothing (unknown below). */
            if (readable) {
                if (ncch[0x88 + 7] & 0x20) any_seed = true;
                else seed_known_clear = true;
            } else {
                seed_unknown = true;
            }
            if (i == 0 && readable) {
                /* Partition 0's NCCH version/content size, captured
                 * for the bundle metadata (partition 0 is the base
                 * NCCH Azahar's TitleInfo reads -- its NCCHContainer
                 * is built on partition 0; title_version below stays
                 * empty so the Decrypt UI's version string is
                 * unchanged). Leaves 0 when partition 0 does not
                 * read as an NCCH. */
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
    /* No TMD in an NCSD, so no title version to report: leave it
     * empty. Callers must not invent one (a fake "0" passed to
     * makerom's -ver would suppress its remaster-version default);
     * display readers show the empty value as "0". */
    /* As in sniff_cia: a want_needs_seed=false sniff assigns
     * nothing and the field keeps its -1 default. The partition
     * walk above is still paid in full either way -- at most eight
     * headers, and the header byte read for the verdict is the seed
     * byte too. */
    if (want_needs_seed) {
        out.needs_seed = any_seed ? 1
            : (seed_known_clear && !seed_unknown ? 0 : -1);
    }
    out.already_decrypted = ncch_decrypted;
    out.claimed_size = claimed_complete ? claimed_end : 0;
    out.valid = true;
    return true;
}

/* Bare NCCH (CXI/APP): the NCCH header (0x200 bytes) sits at the
 * base offset, its magic at +0x100 like every NCCH inside a CIA or
 * NCSD partition -- which is also why a bundle entry's data offset
 * sniffs as a CXI with the same branch. program_id and content size
 * come from the header fields. The u16 at +0x12 is the NCCH format
 * version (0 CFA, 1 CXI prototype, 2 CXI), not a title version: it
 * stays in ncch_version only (where the Azahar metadata blob needs
 * the raw value) and title_version stays "0" -- a cartridge/NCCH
 * header carries no title version, and stamping
 * the format version there would feed makerom -ver 2 in Decrypt. */
bool sniff_ncch(int fd, uint64_t base, uint64_t length,
                SniffedMetadata &out, bool want_needs_seed,
                const std::function<bool()> *cancelled) {
    uint8_t hdr[0x200];
    if (!pread_bounded_polled(fd, hdr, sizeof(hdr), base, length, 0,
                              cancelled)) return false;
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
    /* The NoCrypto flag bit the CIA/NCSD walks test. is_twl_cia
     * stays at its false default: this branch is a bare NCCH,
     * never a CIA, and the TWL question is the title-id test the
     * callers already apply (classify_kind, isDsiWareTitleId). */
    out.already_decrypted = (ncch[0x8F] & 0x04) != 0;
    /* The same byte's SeededAesKeyY bit (0x20), the bare NCCH's own
     * seed-crypto need -- without it the value stays at the -1
     * unknown default and every caller pays the seeddb scan and
     * CDN fallback for a seed this header says is not needed. A
     * want_needs_seed=false sniff assigns nothing. */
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
    /* With a cancel token the sniff's preads run poll-sliced
     * (pread_bounded_polled) over a non-blocking source for the
     * sniff's duration, copy_file.h's copy_loop shape: a plain
     * blocking pread on a stalled provider fd would park past Stop
     * under g_process_mutex, and a poll alone cannot save it on a
     * proxy-regular fd (ready at once, the read after it parks in
     * the daemon). The guard restores the borrowed fd's flags on
     * every exit. */
    SniffFdFlagsGuard flags_guard;
    if (cancelled) flags_guard.arm(fd);
    CiaSniffStatus cia = sniff_cia(fd, base_offset, length, out,
                                   want_needs_seed, cancelled);
    if (cia == CiaSniffStatus::Ok) return true;
    out = SniffedMetadata{};
    /* A cancel that fired inside sniff_cia's walk settles nothing
     * here either: do not spend the remaining container attempts
     * (and do not let one settle a verdict) once the caller has
     * cancelled -- it re-checks its token at its next poll point. */
    if (cancelled && (*cancelled)()) return false;
    /* A truncated CIA (valid header, TMD past the available bytes)
     * settles unsettled here, like the tile twin: the bytes at
     * +0x100 are still CIA header/cert space, so probing them for
     * NCSD/NCCH could mislabel the file. Only a settled Invalid
     * earns those probes. */
    if (cia == CiaSniffStatus::Short) return false;
    if (sniff_ncsd(fd, base_offset, length, out, want_needs_seed,
                   cancelled)) {
        /* A cancel firing inside the NCSD sniff (its sliced reads
         * settle false, the walk still completes) must not settle
         * a verdict after it either. */
        if (cancelled && (*cancelled)()) {
            out = SniffedMetadata{};
            return false;
        }
        return true;
    }
    out = SniffedMetadata{};
    if (cancelled && (*cancelled)()) return false;
    if (sniff_ncch(fd, base_offset, length, out, want_needs_seed,
                   cancelled)) {
        if (cancelled && (*cancelled)()) {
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
    /* With a cancel token the probe's preads run poll-sliced over
     * a non-blocking source for its duration (the
     * sniff_metadata_at_offset shape, flags restored on exit):
     * the only caller holds the job's token here, on the process
     * path under g_process_mutex and on the lock-free info path
     * alike, and a plain blocking pread parked Stop past that
     * token on a stalled provider. Without one the plain blocking
     * pread_bounded keeps its old behaviour. */
    SniffFdFlagsGuard flags_guard;
    if (cancelled) flags_guard.arm(fd);
    auto fd_read = [&](uint8_t *dst, size_t n, uint64_t off) {
        return pread_bounded_polled(fd, dst, n, 0, UINT64_MAX, off,
                                    cancelled);
    };
    CiaTmdLayout tmd;
    if (read_cia_tmd_layout(fd_read, tmd) != CiaTmdLayoutStatus::Ok) {
        return false;
    }

    /* Fill a local result and publish it only once the probe has
     * settled, so a token that fires during the record read still
     * settles false with out untouched, like a failed layout read
     * above (the sniff_cia shape). */
    SniffedMetadata result;
    fill_title_fields(tmd, result);
    /* A Simple CIA carries no content records -- the content0 hash
     * read below is a TMD-record read that a simple layout has no
     * table for (and fill_title_fields already leaves is_twl_cia
     * false for one). */
    result.valid = true;
    if (result.is_twl_cia && tmd.num_contents > 0 && !tmd.simple) {
        /* One bulk read of the record table for content 0's hash --
         * the only record read the TWL verdict needs (the TMD hash
         * gate in twl_cia refuses extraction when it stays empty). */
        std::vector<uint8_t> records;
        if (read_cia_records(fd, 0, UINT64_MAX, tmd, records, cancelled)) {
            select_content0_sha256(records.data(), tmd.num_contents,
                                   result.content0_sha256);
        }
    }
    if (cancelled && (*cancelled)()) return false;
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
    switch (read_cia_tmd_layout(buf_read, tmd)) {
        case CiaTmdLayoutStatus::Invalid:
            return -2;
        case CiaTmdLayoutStatus::Short:
            return -1;
        case CiaTmdLayoutStatus::Ok:
            break;
    }
    // Same test as sniff_cia: TWL titles carry bit 47 of the title id.
    // A Simple CIA is the exception: ctrtool forces mIsTwlTitle=false
    // for it (CiaProcess.cpp:394) whatever the NCCH program id says.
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
    CiaTmdLayoutStatus layout = read_cia_tmd_layout(buf_read, tmd);
    if (layout == CiaTmdLayoutStatus::Ok) {
        out.container = "cia";
        fill_title_fields(tmd, out);
        out.valid = true;
        return true;
    }
    /* Short means the retained prefix ends before the TMD walk can
     * settle: the bytes at 0x100 are still CIA header/cert space, so
     * probing them for NCSD could mislabel a truncated CIA. Leave
     * the tile unsettled (the fd sniff decides); only a settled
     * Invalid earns the NCSD probe. */
    if (layout == CiaTmdLayoutStatus::Short) {
        out = SniffedMetadata{};
        return false;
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
        out.container = "ncsd";
        format_title_id(title_id_le, out.title_id);
        out.valid = true;
        return true;
    }
    out = SniffedMetadata{};
    return false;
}
