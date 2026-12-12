/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <cstdio>
#include <fcntl.h>
#include <fstream>
#include <sstream>
#include <string>
#include <unistd.h>

/* Redirects stdout/stderr to a file for the scope of the object, so
 * in-process ctrtool/makerom runs keep the app's own output clean;
 * read() restores the fds and returns what was captured. A stream
 * whose saved dup (or the redirect dup2) failed is left on its
 * original fd, never redirected without a way to restore it, and a
 * saved dup for a stream that was not redirected is closed, so a
 * failure here cannot leave stdout/stderr pointed at the capture
 * file for the rest of the process. */
class StdoutCapture {
public:
    /* The destructor restores the process-global stdout/stderr from the
     * saved dups, so a copy would restore twice (the second time from
     * fd numbers another open may since have reused) and a move would
     * do the same from the moved-from shell; every caller is a
     * fixed-scope local, so both are deleted. */
    StdoutCapture(const StdoutCapture &) = delete;
    StdoutCapture &operator=(const StdoutCapture &) = delete;
    StdoutCapture(StdoutCapture &&) = delete;
    StdoutCapture &operator=(StdoutCapture &&) = delete;

    StdoutCapture(const std::string &path) : path_(path), saved_stdout_(-1), saved_stderr_(-1),
                                             redirected_stdout_(false), redirected_stderr_(false) {
        fflush(stdout);
        fflush(stderr);
        saved_stdout_ = dup(STDOUT_FILENO);
        saved_stderr_ = dup(STDERR_FILENO);
        int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0600);
        if (fd < 0) {
            if (saved_stdout_ >= 0) { close(saved_stdout_); saved_stdout_ = -1; }
            if (saved_stderr_ >= 0) { close(saved_stderr_); saved_stderr_ = -1; }
            return;
        }
        if (saved_stdout_ >= 0 && dup2(fd, STDOUT_FILENO) >= 0) redirected_stdout_ = true;
        if (saved_stderr_ >= 0 && dup2(fd, STDERR_FILENO) >= 0) redirected_stderr_ = true;
        close(fd);
    }

    ~StdoutCapture() { restore(); }

    void restore() {
        if (redirected_stdout_ || redirected_stderr_) {
            fflush(stdout);
            fflush(stderr);
        }
        if (redirected_stdout_) {
            /* Only a successful dup2 retires the saved fd: on failure
             * the saved dup and the flag stay put for a later retry,
             * because closing saved_stdout_ here would destroy the
             * only copy of the original stdout and strand fd 1 on
             * the capture file for the rest of the process. */
            if (dup2(saved_stdout_, STDOUT_FILENO) >= 0) {
                redirected_stdout_ = false;
                close(saved_stdout_);
                saved_stdout_ = -1;
            }
        } else if (saved_stdout_ >= 0) {
            close(saved_stdout_);
            saved_stdout_ = -1;
        }
        if (redirected_stderr_) {
            if (dup2(saved_stderr_, STDERR_FILENO) >= 0) {
                redirected_stderr_ = false;
                close(saved_stderr_);
                saved_stderr_ = -1;
            }
        } else if (saved_stderr_ >= 0) {
            close(saved_stderr_);
            saved_stderr_ = -1;
        }
    }

    std::string read() {
        restore();
        std::ifstream f(path_);
        std::stringstream ss;
        ss << f.rdbuf();
        return ss.str();
    }

private:
    std::string path_;
    int saved_stdout_;
    int saved_stderr_;
    bool redirected_stdout_;
    bool redirected_stderr_;
};
