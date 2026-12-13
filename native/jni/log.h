/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <cstdarg>
#include <cstdio>
#include <string>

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
            if (!line.empty()) emit(line);
            if (nl == std::string::npos) break;
            start = nl + 1;
        }
    }
};

struct NullSink : Log {
    void emit(const std::string &) const override {}
};
