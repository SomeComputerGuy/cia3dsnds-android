/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cerrno>
#include <functional>
#include <iostream>
#include <signal.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

/* Run one vendored tool (ctrtool_main / makerom_main) in a forked
 * child the caller can cancel. The tools run to completion without
 * ever polling a cancel flag, so called in-process a Stop pressed
 * during a multi-minute extract/decrypt/rebuild waits for the tool
 * to return while g_process_mutex stays held and every job queued
 * on it stalls behind a job the user already stopped. In the
 * child, this thread polls was_cancelled every 100 ms and SIGKILLs
 * the child when it fires, then reaps it before returning false, so
 * no tool output, work-dir write or stdout redirection outlives the
 * cancel. The child ends by flushing the C streams and
 * std::cout/std::cerr explicitly, then _exit: its captured output
 * reaches the caller's StdoutCapture file as a return from the
 * tool's main would leave it, without running the parent process's
 * atexit handlers or static destructors in the fork copy. A fork
 * failure falls back to running the tool inline (the old behaviour)
 * and reports its exit code. Returns true when the tool ran to
 * completion (exit_code its status, 1 when it died by signal or
 * could not be waited for), false when cancelled (exit_code
 * untouched beyond its preset). Shared by cia3ds_jni.cpp and
 * twl_cia.cpp, hence JNI-free: a caller without JNI headers (the
 * DSiWare extraction, also built into host test drivers) includes
 * it directly. */
inline bool run_tool_in_child(const std::function<int()> &tool,
                              const std::function<bool()> &was_cancelled,
                              int &exit_code) {
    exit_code = 1;
    pid_t pid = fork();
    if (pid == 0) {
        int rc = tool();
        fflush(nullptr);
        std::cout.flush();
        std::cerr.flush();
        _exit(rc);
    }
    if (pid < 0) {
        exit_code = tool();
        return true;
    }
    int status = 0;
    bool reaped = false;
    for (;;) {
        pid_t done = waitpid(pid, &status, WNOHANG);
        if (done == pid) {
            reaped = true;
            break;
        }
        if (done < 0 && errno != EINTR) break;
        if (was_cancelled()) {
            kill(pid, SIGKILL);
            while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {
            }
            return false;
        }
        if (done == 0) {
            struct timespec pause {0, 100000000L};
            nanosleep(&pause, nullptr);
        }
    }
    /* Decode status only when waitpid actually reaped the child: a
     * failed wait (ECHILD and friends) breaks the loop above with
     * status still at its zero initialiser, whose WIFEXITED reads
     * as exit 0 -- success for a status never collected. The preset
     * 1 above stands instead, per the contract. */
    if (reaped && WIFEXITED(status)) exit_code = WEXITSTATUS(status);
    return true;
}
