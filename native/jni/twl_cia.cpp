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

int ctrtool_main(int argc, char *argv[], char *envp[]);

namespace {

bool sha256_file_hex(const std::string &path, std::string &out_hex) {
    FILE *f = fopen(path.c_str(), "rb");
    if (!f) return false;
    mbedtls_sha256_context ctx;
    mbedtls_sha256_init(&ctx);
    bool ok = mbedtls_sha256_starts_ret(&ctx, 0) == 0;
    uint8_t buf[65536];
    while (ok) {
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

}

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
    sink.emit("twl: $ ctrtool " + contents_arg + " " + cia_path);
    int rc;
    std::string captured;
    {
        StdoutCapture cap(work_dir + "/tool.log");
        Argv argv({"ctrtool", contents_arg, cia_path});
        char *empty_envp[] = {nullptr};
        rc = ctrtool_main(argv.size(), argv.data(), empty_envp);
        captured = cap.read();
    }
    sink.emitBlock(captured);
    sink.emit("twl: [ctrtool --contents exit=" + std::to_string(rc) + "]");
    if (cancelled_now()) return 13;
    if (rc != 0) {
        sink.emit("ERR: ctrtool could not extract the title from this DSiWare CIA.");
        return 24;
    }

    std::string found;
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
        if (found.empty() && name.rfind("c.0000.", 0) == 0) {
            found = name;
        }
    }
    closedir(d);
    if (found.empty()) {
        sink.emit("ERR: no title content was extracted from this DSiWare CIA.");
        return 24;
    }

    std::string extracted = work_dir + "/" + found;
    {
        std::string actual;
        if (!sha256_file_hex(extracted, actual)) {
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
