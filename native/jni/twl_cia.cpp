/* SPDX-License-Identifier: GPL-3.0-only */

#include "twl_cia.h"

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <unistd.h>

#include <mbedtls/sha256.h>

#include "argv.h"
#include "stdout_capture.h"
#include "tool_child.h"

int ctrtool_main(int argc, char *argv[], char *envp[]);

namespace {

/* Lowercase hex SHA-256 of the file at path; false when it cannot be
 * read or hashed, or when cancelled fires mid-read (the caller
 * re-checks its own cancel flag to tell a cancel from a read error
 * and answer 13 instead of the IO error). */
bool sha256_file_hex(const std::string &path, std::string &out_hex,
                     const std::function<bool()> &cancelled) {
    FILE *f = fopen(path.c_str(), "rb");
    if (!f) return false;
    mbedtls_sha256_context ctx;
    mbedtls_sha256_init(&ctx);
    bool ok = mbedtls_sha256_starts_ret(&ctx, 0) == 0;
    uint8_t buf[65536];
    while (ok) {
        if (cancelled && cancelled()) { ok = false; break; }
        size_t n = fread(buf, 1, sizeof(buf), f);
        if (n > 0 && mbedtls_sha256_update_ret(&ctx, buf, n) != 0) ok = false;
        if (n < sizeof(buf)) break;
    }
    if (ferror(f)) ok = false;
    fclose(f);
    uint8_t digest[32];
    if (ok && mbedtls_sha256_finish_ret(&ctx, digest) != 0) ok = false;
    mbedtls_sha256_free(&ctx);
    if (!ok) return false;
    char hex[65];
    for (int i = 0; i < 32; ++i) snprintf(hex + i * 2, 3, "%02x", digest[i]);
    hex[64] = '\0';
    out_hex = hex;
    return true;
}

} // namespace

int twl_cia_extract_srl(const std::string &cia_path,
                        const std::string &work_dir,
                        const std::string &expected_sha256_hex,
                        const Log &sink,
                        const std::function<bool()> &cancelled,
                        std::string &out_srl_path) {
    auto cancelled_now = [&]() -> bool { return cancelled && cancelled(); };
    if (cancelled_now()) return 13;
    if (expected_sha256_hex.empty()) {
        sink.emit("ERR: no TMD content hash for this DSiWare CIA, so "
                  "the extracted title cannot be verified.");
        return 24;
    }

    std::string prefix = work_dir + "/c";
    std::string contents_arg = "--contents=" + prefix;
    /* No --seeddb: a TWL CIA carries an SRL, not an NCCH, so seed
     * crypto never applies (ctrtool only reads a seeddb when the
     * flag is given, and fails the extraction when it is missing). */
    sink.emit("twl: $ ctrtool " + contents_arg + " " + cia_path);
    int rc = 1;
    bool tool_done;
    std::string captured;
    {
        StdoutCapture cap(work_dir + "/tool.log");
        Argv argv({"ctrtool", contents_arg, cia_path});
        char *empty_envp[] = {nullptr};
        /* Forked like every other tool run (tool_child.h): a Stop
         * pressed during the extraction SIGKILLs the child within
         * 100 ms instead of waiting out the run in-process. */
        tool_done = run_tool_in_child(
            [&]() { return ctrtool_main(argv.size(), argv.data(), empty_envp); },
            cancelled_now, rc);
        captured = cap.read();
    }
    sink.emitBlock(captured);
    if (!tool_done) return 13;
    sink.emit("twl: [ctrtool --contents exit=" + std::to_string(rc) + "]");
    if (rc != 0) {
        sink.emit("ERR: ctrtool could not extract the title from this DSiWare CIA.");
        return 24;
    }
    if (cancelled_now()) return 13;

    /* ctrtool writes "<prefix>.<index:04x>.<content id:08x>" files next
     * to the prefix. A TWL CIA carries one content (the SRL at index
     * 0), so require exactly one c.0000.* file (the fresh-prefix
     * precondition is in twl_cia.h): none, or several (e.g. a stale
     * c.0000.<old id> beside this run's file), is an extraction
     * failure, not a guess. Files at other indices (c.0001.* and up)
     * are ignored by design -- content 0 is the title, and it is
     * hash-verified below before anything uses it. */
    std::string found;
    int matches = 0;
    DIR *d = opendir(work_dir.c_str());
    if (!d) {
        int e = errno;
        sink.emit("ERR: cannot read the extracted contents in " + work_dir +
             ": " + strerror(e) + " (errno " + std::to_string(e) + ").");
        return 22;
    }
    struct dirent *e;
    while ((e = readdir(d)) != nullptr) {
        std::string name = e->d_name;
        if (name.rfind("c.0000.", 0) == 0) {
            found = name;
            ++matches;
        }
    }
    closedir(d);
    if (matches == 0) {
        sink.emit("ERR: no title content was extracted from this DSiWare CIA.");
        return 24;
    }
    if (matches != 1) {
        sink.emit("ERR: multiple title contents were extracted from this "
             "DSiWare CIA (expected exactly one).");
        return 24;
    }

    std::string extracted = work_dir + "/" + found;
    {
        std::string actual;
        if (!sha256_file_hex(extracted, actual, cancelled_now)) {
            if (cancelled_now()) return 13;
            sink.emit("ERR: cannot read the extracted title content to verify "
                 "its hash.");
            return 22;
        }
        if (actual != expected_sha256_hex) {
            sink.emit("ERR: extracted title does not match the CIA's TMD hash "
                 "(file may be corrupt, truncated, or missing keys).");
            return 24;
        }
        sink.emit("twl: extracted content matches the TMD hash");
    }
    if (cancelled_now()) return 13;

    out_srl_path = work_dir + "/content.srl";
    if (rename(extracted.c_str(), out_srl_path.c_str()) != 0) {
        int e = errno;
        sink.emit("ERR: cannot move the extracted title content into place: " +
             std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
        return 22;
    }
    return 0;
}
