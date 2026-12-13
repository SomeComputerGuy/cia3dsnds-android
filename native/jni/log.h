/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <cstdarg>
#include <cstdio>
#include <string>

/* One log-line sink interface for the JNI layer: emit() is the only
 * primitive, emitf() formats one line and emitBlock() splits a
 * captured block of tool output into trimmed, non-empty lines.
 * JNI-free on purpose, so the non-JNI headers that take a Log
 * (twl_cia.h, copy_file.h) need no JNI headers; jni_util.h's
 * LogSink is the JNI implementation. */
struct Log {
    virtual ~Log() {}
    virtual void emit(const std::string &line) const = 0;

    void emitf(const char *fmt, ...) const __attribute__((format(printf, 2, 3))) {
        char buf[1024];
        va_list ap;
        va_start(ap, fmt);
        vsnprintf(buf, sizeof(buf), fmt, ap);
        va_end(ap);
        emit(buf);
    }

    /* Replays captured tool output (ctrtool/makerom stdout) a line at
     * a time. A replayed line may never mint a META: line -- Kotlin
     * parses trimmed META: lines as engine metadata, so a tool
     * printing a file-controlled string containing a newline plus
     * "META: ..." would forge title/kind/decrypted state. Only
     * direct emit()/emitf() callers may emit META: lines; replayed
     * ones are dropped. The leading-byte skip mirrors Kotlin trim():
     * ASCII whitespace, plus non-ASCII bytes (a UTF-8 encoded space
     * Kotlin would also trim) -- dropping a stray log line costs
     * nothing. */
    virtual void emitBlock(const std::string &text) const {
        size_t start = 0;
        while (start < text.size()) {
            size_t nl = text.find('\n', start);
            std::string line = (nl == std::string::npos)
                               ? text.substr(start)
                               : text.substr(start, nl - start);
            while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) {
                line.pop_back();
            }
            size_t first = 0;
            while (first < line.size()
                   && ((unsigned char)line[first] <= ' '
                       || (unsigned char)line[first] >= 0x80)) {
                ++first;
            }
            if (!line.empty() && first < line.size()
                && line.compare(first, 5, "META:") != 0) {
                emit(line);
            }
            if (nl == std::string::npos) break;
            start = nl + 1;
        }
    }
};

/* Drops every line; for the paths that log nowhere (the browse-time
 * info sniff has no log callback). */
struct NullSink : Log {
    void emit(const std::string &) const override {}
};
