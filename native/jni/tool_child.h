/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <cerrno>
#include <cstdio>
#include <functional>
#include <iostream>
#include <mutex>
#include <pthread.h>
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
 * failure is a failed run (exit_code stays at its preset 1), never
 * an inline run: the tool would then ignore Stop for its whole
 * multi-minute run under g_process_mutex, and fork fails exactly
 * under the resource exhaustion where that stall hurts most.
 * Returns true when the tool ran to completion (exit_code its
 * status, 1 when it died by signal, could not be waited for, or
 * the fork itself failed), false when cancelled (exit_code
 * untouched beyond its preset). Shared by cia3ds_jni.cpp and
 * twl_cia.cpp, hence JNI-free: a caller without JNI headers (the
 * DSiWare extraction, also built into host test drivers) includes
 * it directly. */
namespace tool_child_detail {

/* Fork hardening for the shared C streams. The process forks from
 * many threads (every job thread, the GC, finalizers), and a thread
 * sitting inside stdio at the fork instant leaves its FILE lock held
 * in the child copy -- where the tool's own writes would wait on it
 * forever, with g_process_mutex held. The libc's fork path already
 * takes the malloc locks across fork (glibc and bionic both keep
 * malloc atfork handlers of their own); what neither covers is the
 * shared stdout/stderr FILE locks and their buffered bytes. So,
 * once per process: the prepare handler takes both FILE locks
 * (waiting out any in-flight write by another thread) and flushes
 * the buffered bytes, so the child inherits quiescent streams with
 * nothing left to re-emit; the parent and child handlers release
 * the locks again. */
inline void atfork_prepare() {
    flockfile(stdout);
    flockfile(stderr);
    fflush(stdout);
    fflush(stderr);
}

inline void atfork_release() {
    funlockfile(stderr);
    funlockfile(stdout);
}

inline void ensure_atfork_registered() {
    static std::once_flag once;
    std::call_once(once, []() {
        pthread_atfork(atfork_prepare, atfork_release, atfork_release);
    });
}

} // namespace tool_child_detail

inline bool run_tool_in_child(const std::function<int()> &tool,
                              const std::function<bool()> &was_cancelled,
                              int &exit_code) {
    exit_code = 1;
    tool_child_detail::ensure_atfork_registered();
    pid_t pid = fork();
    if (pid == 0) {
        int rc = tool();
        fflush(nullptr);
        std::cout.flush();
        std::cerr.flush();
        _exit(rc);
    }
    if (pid < 0) {
        /* Failed run at the preset exit_code 1 (see the header
         * comment): every caller maps rc != 0 to its tool-failed
         * outcome, and no unkillable inline run stalls the queue. */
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
