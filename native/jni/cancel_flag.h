/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <atomic>
#include <chrono>
#include <functional>
#include <mutex>
#include <thread>

/* Set by nativeCancel, cleared by nativeClearCancel, polled between
 * steps by the job entry points (nativeDecryptCia, nativeProcessNds,
 * the bundle session steps (nativeBundleBegin/Append/Placeholder/
 * Patch/Pad/Finish) and nativeUnpackEntry -- the session steps and
 * unpack through their CopyOptions), by nativeNdsInfo's slow
 * (staging/extraction) paths, which poll it alongside their own
 * per-call sniff token (jni_util.h CancelPoller: the sniff's own
 * token polls the caller job's cancellation, never g_cancel, so a
 * cancelled sniff cannot poison a job queued behind it).
 * nativeListBundle polls its own per-call token in the walk and
 * between enrichment sniffs, never this flag. Kotlin clears it
 * under nativeJobMutex immediately before
 * the native call -- in runNative for the jobs, and in ndsInfo
 * for the sniff (whose wrapper bypasses runNative) -- so
 * a cancel pressed while no job was running, or left over from a
 * cancelled job, never poisons the next caller, and a stop pressed
 * for a job queued on g_process_mutex behind a preview or sniff is
 * not lost to an entry-point clear after the lock. No native entry
 * point clears it itself; nativePreview neither clears nor polls it
 * -- it polls its own per-call token (the caller job's cancellation,
 * passed like nativeNdsInfo's sniff token) to bound its sniff walk
 * and to skip its ctrtool icon run when the caller job has already
 * cancelled, so a stale flag can never poison a preview and a
 * cancelled preview never sets the flag a queued job polls.
 * nativeCiaProfile likewise polls only its caller job's per-call
 * token (never this flag), so a cancelled profile walk cannot
 * poison a queued job either. Defined in cia3ds_jni.cpp. */
extern std::atomic<bool> g_cancel;

/* Serializes every entry point that runs a job or extracts/previews
 * with ctrtool -- nativeDecryptCia, nativeProcessNds, nativePreview,
 * and the slow (staging/extraction) paths of nativeNdsInfo (its TWL
 * extraction and its pipe staging): they share g_cancel, the
 * process-global stdout/stderr redirection in StdoutCapture, and
 * fixed staging dirs under tmpDir. The bundle entry points (the
 * session steps, nativeListBundle, nativeUnpackEntry) take it
 * likewise: they share g_cancel and the job serialization (only one
 * job's progress/log callbacks run at a time), but not ctrtool's
 * stdout redirection or the staging dirs. nativeCancel never takes
 * it (it only stores to the atomic, so it can interrupt a running
 * job). Everything else stays lock-free because it touches none of
 * that state: the pure pread sniffs (nativeCiaProfile, polling its
 * caller job's per-call token per content, and nativeNdsInfo's
 * regular-fd path) and the prefix tests
 * (nativeIsTwlCia/nativeIsNdsRomPrefix/nativeIsBundlePrefix).
 * Defined in cia3ds_jni.cpp. */
extern std::mutex g_process_mutex;

/* Takes g_process_mutex in short try_lock slices, polling cancelled
 * between slices (and once more after acquiring, for a fire that
 * landed in the acquiring slice), so a pick sniff, preview or bundle
 * list queued behind a running job settles promptly when its own
 * token fires instead of waiting out the job and then running its
 * slow leg for nobody. Returns false -- lock not held -- when
 * cancelled fires; the caller returns its settled cancelled shape
 * then, never the settled success/not-found verdict. cancelled may
 * be null. Job entry points do not use this: queueing behind
 * earlier jobs is their design (their stop survives into the polls
 * inside, the flag being cleared in Kotlin before the call, never
 * after the lock). */
inline bool lock_process_mutex_polling(const std::function<bool()> &cancelled,
                                       std::unique_lock<std::mutex> &lock) {
    lock = std::unique_lock<std::mutex>(g_process_mutex, std::defer_lock);
    while (!lock.try_lock()) {
        if (cancelled && cancelled()) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    if (cancelled && cancelled()) {
        lock.unlock();
        return false;
    }
    return true;
}
