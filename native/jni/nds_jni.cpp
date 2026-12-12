/* SPDX-License-Identifier: GPL-3.0-only */

/* JNI surface for NDS/DSi ROMs. The actual transforms live in
 * patch/nds_core.cpp; this file is
 * the staging/progress/log plumbing around them, mirroring
 * cia3ds_jni.cpp. Return codes (0 ok, 13 cancelled,
 * 20 not an NDS/DSi ROM, 21 op not applicable, 22 IO error,
 * 23 secure-area verification failed or truncated ROM, 24 DSiWare
 * CIA extraction or TMD hash verification failed). A DSiWare (TWL) CIA input is
 * extracted to its SRL first (twl_cia.cpp) and then handled exactly
 * like that cart dump. */
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstdarg>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <poll.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#include "cancel_flag.h"
#include "copy_file.h"
#include "jni_util.h"
#include "metadata_sniff.h"
#include "nds_core.h"
#include "twl_cia.h"

namespace {

/* Jobs are serialized on g_process_mutex (cancel_flag.h), shared
 * with the 3DS entry point; see there for what it guards. */

/* Only a regular file can be pread/sniffed in place. Anything else
 * (a pipe-backed SAF fd from a cloud/streaming provider, a socket)
 * is read sequentially instead: nativeProcessNds stages it to a
 * regular file first, and nativeNdsInfo reads a bounded prefix and
 * stages the whole input only when that prefix could be an NDS
 * ROM or a DSiWare CIA (below). copy_file.h reads such fds
 * sequentially, so staging works exactly like the copy the 3DS
 * path already does before sniffing. */
bool fd_is_regular(int fd) {
    struct stat st;
    return fd >= 0 && fstat(fd, &st) == 0 && S_ISREG(st.st_mode);
}

/* The one input classification, shared by every entry point: a
 * metadata sniff settles the DSiWare (TWL) case, the ROM sniff the
 * rest. Truncated is a ROM with a valid header whose sniff stopped
 * at that header (info.truncated): the info tails still report it,
 * process refuses it as truncated (23). Cancelled is a sniff the
 * detect pass aborted (13): the info tails report a failed sniff,
 * process returns the cancel. A failed sniff without the flag is an
 * IO error -- the core stops early after filling the info fields
 * too, so family alone cannot tell the two apart. The two helpers
 * below map a kind to its info outcome / process return code
 * exactly once -- every edge calls them instead of switching on
 * the kind itself. */
enum class InputKind { Rom, Twl, NotRom, IoError, Truncated, Cancelled };

struct SniffedInput {
    InputKind kind = InputKind::IoError;
    SniffedMetadata meta;
    NdsInfo info;
    /* Errno of the failed sniff read behind an IoError kind (0 when
     * none is available, e.g. a short read at EOF), carried out of
     * the sniff so reject_input_kind logs the real cause. */
    int io_errno = 0;
};

InputKind classify_sniff(bool is_twl, int sniff_rc, const NdsInfo &info) {
    if (is_twl) return InputKind::Twl;
    if (sniff_rc == 13) return InputKind::Cancelled;
    if (sniff_rc == 20) return InputKind::NotRom;
    if (sniff_rc != 0) {
        return info.truncated ? InputKind::Truncated : InputKind::IoError;
    }
    return InputKind::Rom;
}

/* The one kind -> info-outcome mapping. NotRom is null (the settled
 * not-a-ROM verdict the caller may fall through to the 3DS engine
 * with) -- except from an extracted TWL SRL, where the metadata
 * sniff already settled this as a DSiWare CIA, so a non-ROM SRL is
 * a failed sniff instead. Truncated still reports what was found;
 * IoError (and Twl, which info edges branch on first) is failed. */
enum class InfoOutcome { NotRom, Report, Failed };

InfoOutcome info_outcome_for_kind(InputKind kind, bool from_twl_srl) {
    if (kind == InputKind::Rom || kind == InputKind::Truncated) {
        return InfoOutcome::Report;
    }
    if (kind == InputKind::NotRom && !from_twl_srl) {
        return InfoOutcome::NotRom;
    }
    return InfoOutcome::Failed;
}

/* The one kind -> process-rc mapping for nativeProcessNds: 0 when
 * the job may proceed (Rom, or Twl before extraction), 13 for
 * Cancelled, 20 for NotRom, 22 for IoError and 23 for Truncated
 * everywhere -- including the post-extraction SRL re-sniff, where an
 * unreadable extracted file is an IO error, not a not-a-ROM verdict
 * (the header's rc table above; Kotlin shows different messages for
 * 20, 22 and 23). Truncated is rejected here at every edge: the core
 * sniff already stopped at the header (its truncated flag), and
 * 23 names that case instead of the core's 22. An IoError logs the
 * sniff read's errno when one is available (io_errno), and says
 * plainly that the read failed when it is not. Logs the reason and
 * returns the rc to return, or 0 with nothing logged. */
int reject_input_kind(const Log &sink, InputKind kind, bool from_twl_srl,
                      int io_errno) {
    switch (kind) {
        case InputKind::Rom:
        case InputKind::Twl:
            return 0;
        case InputKind::Cancelled:
            sink.emit("Cancelled by user.");
            return 13;
        case InputKind::NotRom:
            sink.emit(from_twl_srl
                          ? "ERR: the title inside this CIA is not a DS/DSi ROM"
                          : "ERR: not an NDS/DSi ROM");
            return 20;
        case InputKind::IoError: {
            std::string msg = from_twl_srl
                                  ? "ERR: the title inside this CIA could not be read"
                                  : "ERR: cannot read the input";
            if (io_errno != 0) {
                msg += ": " + std::string(strerror(io_errno)) + " (errno " +
                       std::to_string(io_errno) + ")";
            }
            msg += ".";
            sink.emit(msg);
            return 22;
        }
        case InputKind::Truncated:
            sink.emit(from_twl_srl
                          ? "ERR: the title inside this CIA is a truncated ROM "
                            "(shorter than its header)"
                          : "ERR: input is a truncated ROM (shorter than its header)");
            return 23;
    }
    return 22;
}

/* wants is the sniff mask (nds_core.h): both bits for the info
 * previews (they report the modcrypt state and the banner), and
 * the modcrypt bit alone for the process entries when the job
 * asked for that op (they hand their info to the core, which
 * reuses that detect; nobody there reads the banner). cancelled /
 * progress go straight to the sniff's detect pass (defaults: no
 * poll, no report, for callers with nothing behind the sniff). */
SniffedInput sniff_input_fd(int fd, int wants,
                            const std::function<bool()> &cancelled = nullptr,
                            const std::function<void(int)> &progress =
                                nullptr) {
    SniffedInput in;
    /* The layout probe settles TWL (and fills content0's hash for a
     * TWL CIA) without sniff_cia's record/NCCH walk: this side never
     * reads already_decrypted, and preview runs the full sniff for
     * the callers that do. */
    bool is_twl = sniff_cia_twl_fd(fd, in.meta) && in.meta.valid &&
                  in.meta.is_twl_cia;
    int sniff_rc = is_twl ? 0 : nds_sniff_fd(fd, in.info, wants, cancelled,
                                             progress);
    in.kind = classify_sniff(is_twl, sniff_rc, in.info);
    in.io_errno = in.info.io_errno;
    return in;
}

/* Sniffs an already-extracted SRL on an open fd: the file is known
 * to be the title inside a TWL CIA, so no CIA metadata probe runs on
 * it (classify_sniff with is_twl false) and it can never classify as
 * Twl. Both the info tail and the process re-sniff go through here
 * on the one fd they hold open. */
SniffedInput sniff_extracted_srl_fd(
    int fd, int wants,
    const std::function<bool()> &cancelled = nullptr,
    const std::function<void(int)> &progress = nullptr) {
    SniffedInput in;
    int sniff_rc = nds_sniff_fd(fd, in.info, wants, cancelled, progress);
    in.kind = classify_sniff(false, sniff_rc, in.info);
    in.io_errno = in.info.io_errno;
    return in;
}

/* Stages fd to dest (which must be writable), reporting the copy's
 * raw 0..100 percentage to progress when the total is known and
 * polling cancelled between chunks. The total is the fd's regular
 * size when it has one; for a non-regular fd total_hint (the size
 * Kotlin's provider reported, 0 when unknown) is the progress
 * denominator instead, and with neither the copy reports no
 * percentage at all -- progress is simply never called, which is
 * the honest outcome for a stream of unknown length. Returns 0 on
 * success, 13 when cancelled and 22 on IO error (already logged
 * through sink). */
int stage_fd_to_path(int fd, const std::string &dest, const Log &sink,
                     const std::function<void(int)> &progress,
                     const std::function<bool()> &cancelled,
                     uint64_t total_hint = 0) {
    CopyOptions opts;
    opts.progress = progress;
    opts.cancelled = cancelled;
    CopyOutcome out;
    if (!copy_fd_to_path(fd, dest, out, opts, total_hint)) {
        if (!out.cancelled) {
            emit_copy_error(sink, "staging input to the working file",
                            out, false);
        }
        return out.cancelled ? 13 : 22;
    }
    return 0;
}

/* Reads up to cap bytes from fd sequentially into prefix (stopping
 * early at EOF, which eof then reports), polling cancelled between
 * chunks and between short poll slices while a read waits for
 * bytes. Returns 0 on success (prefix may be short at EOF), 13
 * when cancelled and 22 on IO error. Used to settle a pipe-backed
 * fd's first bytes without staging the whole input: the sniff runs
 * on every single-file pick, including plain 3DS files, and a
 * multi-gigabyte .cci from a pipe provider must not be downloaded
 * into the cache just to be told it is not an NDS ROM.
 *
 * The wait for each chunk is cancel-aware, as archive_core.cpp's
 * read_streaming does: a plain blocking read on a stalled pipe
 * provider (no bytes, no EOF) would never return to the cancel
 * poll, so a cancelled pick sniff would park past Stop until the
 * provider moved. poll() in 100 ms slices wakes to poll cancelled
 * between slices; with no cancel poller the wait is a plain
 * blocking poll. */
int read_fd_prefix(int fd, size_t cap, const std::function<bool()> &cancelled,
                   std::vector<uint8_t> &prefix, bool &eof) {
    prefix.clear();
    eof = false;
    uint8_t buf[8192];
    while (prefix.size() < cap) {
        if (cancelled && cancelled()) return 13;
        size_t want = std::min(sizeof(buf), cap - prefix.size());
        /* Wait until the fd is readable (or at EOF / in error), in
         * cancel slices, then read: a ready poll guarantees the
         * read below does not block on a stalled provider. */
        {
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLIN;
            for (;;) {
                pfd.revents = 0;
                int ready;
                do {
                    ready = poll(&pfd, 1, cancelled ? 100 : -1);
                } while (ready < 0 && errno == EINTR);
                if (ready < 0) return 22;
                if (ready > 0 && (pfd.revents & POLLNVAL) != 0) return 22;
                if (ready > 0 &&
                    (pfd.revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
                    break;
                }
                /* A timeout slice: the cancel check, then wait
                 * again. */
                if (cancelled && cancelled()) return 13;
            }
        }
        ssize_t n;
        do {
            n = ::read(fd, buf, want);
        } while (n < 0 && errno == EINTR);
        if (n < 0) return 22;
        if (n == 0) {
            eof = true;
            break;
        }
        prefix.insert(prefix.end(), buf, buf + n);
    }
    return 0;
}

/* The bounded-prefix test for a pipe-backed fd: the ROM header test
 * (0x160 bytes) or the CIA TWL prefix test settles every ordinary
 * input, so only a settled ROM or DSiWare CIA is staged whole
 * below. A CIA-shaped prefix (header_size 0x2020 little-endian at
 * offset 0) the TWL test could not settle within the prefix --
 * an oversized cert chain pushes the TMD past it -- is staged too,
 * letting the full sniff of the staged file settle it rather than
 * returning a confident not-NDS for a real DSiWare CIA. A prefix
 * the TWL test settled invalid (-2: the signature type in hand is
 * outside the known table, or the header size is wrong) is not
 * staged: no later bytes can change that verdict, so staging it
 * whole would only download a multi-gigabyte pipe input to relearn
 * not-NDS. */
bool prefix_might_be_nds(const std::vector<uint8_t> &prefix, bool eof) {
    if (nds_looks_like_rom_header(prefix.data(), prefix.size())) return true;
    int twl = sniff_cia_twl_prefix(prefix.data(), prefix.size());
    if (twl == 1) return true;
    /* Settled: a CIA, but not TWL, or bytes that already rule a CIA
     * out. Staging either whole could only confirm not-NDS after a
     * full download. */
    if (twl == 0 || twl == -2) return false;
    return !eof && prefix.size() >= 4 && prefix[0] == 0x20 &&
           prefix[1] == 0x20 && prefix[2] == 0 && prefix[3] == 0;
}

/* Extracts the SRL of a DSiWare (TWL) CIA under work (which must
 * exist), verifying it against the TMD hash in meta; on success
 * srl_path holds work/content.srl. When cia_path is empty, fd is
 * handed to ctrtool through its /proc/self/fd path when it is a
 * regular file (try_fd_path, jni_util.h), and staged to
 * work/input.cia only when that probe fails on a regular fd:
 * pipe-backed callers pass their already-staged CIA as cia_path,
 * so the fallback never fires for them. When cia_path is not
 * empty it is the already-staged CIA and fd is ignored. progress
 * receives the raw 0..100 staging-copy percentage only: ctrtool
 * extraction has no progress source, so it reports nothing and the
 * caller's bar holds at its end-of-staging mark for that leg.
 * Mapping the raw percentage into the caller's range is the
 * caller's job, done in exactly one place per entry point. Return
 * codes match twl_cia_extract_srl (0, 13, 22, 24). */
int extract_twl_srl(int fd, const std::string &cia_path,
                    const std::string &work,
                    const SniffedMetadata &meta, const Log &sink,
                    const std::function<void(int)> &progress,
                    const std::function<bool()> &cancelled,
                    std::string &srl_path) {
    FdGuard fd_guard;
    std::string staged_cia = cia_path;
    if (staged_cia.empty()) {
        int dup_fd = -1;
        staged_cia = try_fd_path(fd, dup_fd);
        fd_guard.fd = dup_fd;
        if (staged_cia.empty()) {
            staged_cia = work + "/input.cia";
            int rc = stage_fd_to_path(fd, staged_cia, sink, progress,
                                      cancelled);
            if (rc != 0) return rc;
        }
    }
    return twl_cia_extract_srl(staged_cia, work,
                               meta.content0_sha256, sink, cancelled,
                               srl_path);
}

/* Builds the Kotlin-side NdsInfoResult (text, icon, failed)
 * nativeNdsInfo returns, so info and banner icon come back from the
 * one call that sniffed the ROM -- for a DSiWare CIA, from the one
 * extraction that call already made. A null return is the settled
 * not-NDS verdict; a result with failed set is a sniff that could
 * not settle either way (IO, a failed DSiWare extraction), which
 * the Kotlin side must not cache or dispatch on as not-NDS. */
jobject make_nds_info_result(JNIEnv *env, const std::string &text,
                             const uint32_t *pixels, bool has_icon,
                             bool failed) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/Cia3ds$NdsInfoResult");
    if (!cls) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jobject result = ctor ? env->NewObject(cls, ctor) : nullptr;
    if (!result) {
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    /* text is nds_format_info's multi-line key=value block: its LFs
     * are the structural separators the Kotlin parser splits on, so
     * they pass through (keep_newlines); every other control in a
     * value is still neutralised by the sanitiser. */
    jstring jtext = new_string_or_empty(env, text.c_str(), true);
    jfieldID ft = env->GetFieldID(cls, "text", "Ljava/lang/String;");
    if (ft && jtext) env->SetObjectField(result, ft, jtext);
    if (jtext) env->DeleteLocalRef(jtext);
    if (failed) {
        jfieldID ff = env->GetFieldID(cls, "failed", "Z");
        if (ff) env->SetBooleanField(result, ff, JNI_TRUE);
    }
    if (has_icon) {
        jintArray arr = env->NewIntArray(32 * 32);
        if (arr) {
            env->SetIntArrayRegion(arr, 0, 32 * 32, (jint *)pixels);
            jfieldID fi = env->GetFieldID(cls, "icon", "[I");
            if (fi) env->SetObjectField(result, fi, arr);
            env->DeleteLocalRef(arr);
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }
    env->DeleteLocalRef(cls);
    return result;
}

jobject make_failed_nds_info_result(JNIEnv *env) {
    return make_nds_info_result(env, "", nullptr, false, true);
}

/* The plain-ROM info tail, shared by the lock-free regular-fd path
 * and the staged pipe path in nativeNdsInfo. NotRom is the settled
 * not-a-ROM verdict and gets null; a truncated ROM still reports
 * what was found; IoError reports failed instead of a confident
 * not-NDS. Twl never reaches here (callers branch on it first). */
jobject make_info_result_from_fd(JNIEnv *env, const SniffedInput &in) {
    switch (info_outcome_for_kind(in.kind, false)) {
        case InfoOutcome::NotRom:
            return nullptr;
        case InfoOutcome::Failed:
            return make_failed_nds_info_result(env);
        case InfoOutcome::Report:
            break;
    }
    /* The sniff already decoded the banner icon from its one banner
     * read, so no second read of the fd happens here. */
    return make_nds_info_result(env, nds_format_info(in.info), in.info.banner_icon,
                                in.info.has_banner_icon, false);
}

/* The TWL info tail, shared by both nativeNdsInfo TWL branches: the
 * metadata sniff already settled this as a TWL CIA, so an SRL that
 * does not sniff as a ROM is a failed sniff, not a not-NDS verdict
 * for the 3DS engine to pick up. The SRL is opened once for the
 * sniff (classify_sniff with is_twl false: the file is a known SRL,
 * so no CIA metadata probe runs on it), and the sniff decodes the
 * banner icon from its one banner read, so no second icon call or
 * cache is needed. */
jobject make_info_result_from_twl_srl(JNIEnv *env,
                                      const std::string &srl_path,
                                      const std::function<bool()> &cancelled) {
    FdGuard srl_fd;
    srl_fd.fd = open(srl_path.c_str(), O_RDONLY);
    if (srl_fd.fd < 0) return make_failed_nds_info_result(env);
    SniffedInput in = sniff_extracted_srl_fd(
        srl_fd.fd, NDS_SNIFF_WANT_MODCRYPT | NDS_SNIFF_WANT_BANNER, cancelled);
    if (info_outcome_for_kind(in.kind, true) != InfoOutcome::Report) {
        return make_failed_nds_info_result(env);
    }
    std::string text = nds_format_info(in.info) + "\ncontainer=twl-cia";
    return make_nds_info_result(env, text, in.info.banner_icon,
                                in.info.has_banner_icon, false);
}

} // namespace

/* The five entry bodies, factored out of their JNI entries so each
 * entry runs under catch(...): an exception escaping across JNI (a
 * bad_alloc from a staging copy's buffer or a sniff's string/vector
 * growth) aborts the process, so the thin entries settle any escape
 * as the entry's ordinary failure result instead -- the
 * cia3ds_jni.cpp/bundle_jni.cpp shape. nativeNdsInfo's failure shape
 * is a failed NdsInfoResult, never nullptr: null is the settled
 * not-NDS verdict its callers cache and dispatch on. */

static jobject nds_info_impl(
    JNIEnv *env, jobject /*thiz*/, jint inFd, jstring jTmpDir,
    jobject jSniffCancel) {
    /* A DSiWare (TWL) CIA reports the info of the SRL inside it, like
     * a cart dump of the same title would: extract the title
     * (ctrtool --contents) and sniff the SRL. The tmp param is
     * only touched on the slow (extraction/staging) paths.
     * The staging/extraction legs of both slow paths run under
     * g_process_mutex (they share g_cancel, ctrtool's stdout
     * redirection and the fixed staging dir with the job entry
     * points) and poll cancelled -- g_cancel, the job flag
     * a service Stop sets, OR this call's own sniff token
     * (jSniffCancel: the sniff's own token polls the caller job's
     * cancellation, never g_cancel) -- through the staging copy and the
     * extraction checks, so cancelling the pick/sniff coroutine
     * (picking another file, dismissing a scan, Stop during batch
     * prep) aborts a sniff already inside native. The sniff token is
     * per-call: setting the job flag from the
     * sniff wrapper would poison a job queued on the lock behind
     * this sniff. Neither flag is cleared here: clearing after
     * taking the lock would steal a stop pressed for a job queued
     * on the lock behind this sniff. Kotlin drops any stale g_cancel
     * before calling in, under nativeJobMutex (see ndsInfo), the
     * one cancel rule every entry point follows; the sniff token
     * starts clear with every call. The pure pread sniff of a
     * regular non-TWL fd touches none of that state and stays
     * lock-free; it polls the same combined flag during its
     * modcrypt detect pass, the one long pass it runs. The pipe
     * path's bounded prefix read below is lock-free for the same
     * reason (this call's fd and token only) and polls cancelled
     * between chunks and between short poll slices while a read
     * waits for bytes, so a pick sniff settles its prefix -- and a cancel
     * lands -- without ever queueing on the mutex; only a
     * staging-worthy prefix takes the lock, for the staging and
     * extraction legs. */
    CancelPoller sniff_cancel = cancel_poller(env, jSniffCancel);
    auto cancelled = [&]() -> bool {
        return g_cancel.load(std::memory_order_relaxed) ||
               sniff_cancel.cancelled();
    };
    if (fd_is_regular((int)inFd)) {
        SniffedInput in = sniff_input_fd(
            (int)inFd, NDS_SNIFF_WANT_MODCRYPT | NDS_SNIFF_WANT_BANNER,
            cancelled);
        if (in.kind == InputKind::Twl) {
            std::lock_guard<std::mutex> lock(g_process_mutex);
            std::string tmp_dir;
            if (!jstring_to_string(env, jTmpDir, tmp_dir)) {
                return make_failed_nds_info_result(env);
            }
            std::string work = tmp_dir + "/nds-info-work";
            WorkGuard work_guard{work};
            if (!prepare_work_dir(tmp_dir, work)) {
                return make_failed_nds_info_result(env);
            }
            std::string srl_path;
            int rc = extract_twl_srl((int)inFd, "", work, in.meta,
                                     NullSink{}, std::function<void(int)>(),
                                     cancelled, srl_path);
            if (rc != 0) return make_failed_nds_info_result(env);
            return make_info_result_from_twl_srl(env, srl_path, cancelled);
        }
        return make_info_result_from_fd(env, in);
    }

    /* A pipe-backed (non-regular) fd cannot be pread-sniffed. Read
     * a bounded 64 KiB prefix first and run the two prefix tests on
     * it: neither matching is the settled not-NDS verdict, returned
     * without staging anything -- this sniff runs on every pick,
     * plain 3DS files included, and staging a whole multi-gigabyte
     * .cci from a pipe provider into the cache just to reject it
     * (holding the mutex throughout) is the failure this avoids.
     * Only a matching prefix (a ROM, a DSiWare CIA, or a CIA the
     * prefix could not settle) is staged whole -- prefix, then the
     * rest of the fd -- and run through the same tails above on
     * the staged file. The prefix read runs lock-free, before the
     * mutex is taken: it touches only this call's fd and cancel
     * token (like the regular-fd sniff above), so a pick sniff
     * neither queues behind a running job for its whole duration
     * nor parks in lock acquisition past its token. The mutex is
     * taken only once the prefix settles as staging-worthy, for
     * the shared work-dir staging/extraction below. */
    std::vector<uint8_t> prefix;
    bool at_eof = false;
    int prc = read_fd_prefix((int)inFd, 64 * 1024, cancelled, prefix,
                             at_eof);
    if (prc != 0) return make_failed_nds_info_result(env);
    if (!prefix_might_be_nds(prefix, at_eof)) return nullptr;
    {
        std::lock_guard<std::mutex> lock(g_process_mutex);
        std::string tmp_dir;
        if (!jstring_to_string(env, jTmpDir, tmp_dir)) {
            return make_failed_nds_info_result(env);
        }
        std::string work = tmp_dir + "/nds-info-work";
        WorkGuard work_guard{work};
        if (!prepare_work_dir(tmp_dir, work)) {
            return make_failed_nds_info_result(env);
        }
        std::string staged_path = work + "/input.bin";
        CopyOutcome copy_out;
        CopyOptions copy_opts;
        copy_opts.cancelled = cancelled;
        if (!copy_prefix_then_fd_to_path((int)inFd, prefix.data(),
                                         prefix.size(), staged_path,
                                         copy_out, copy_opts)) {
            return make_failed_nds_info_result(env);
        }
        FdGuard staged_fd;
        staged_fd.fd = open(staged_path.c_str(), O_RDONLY);
        if (staged_fd.fd < 0) return make_failed_nds_info_result(env);
        SniffedInput in = sniff_input_fd(
            staged_fd.fd, NDS_SNIFF_WANT_MODCRYPT | NDS_SNIFF_WANT_BANNER,
            cancelled);
        if (in.kind == InputKind::Twl) {
            std::string srl_path;
            int rc = extract_twl_srl(staged_fd.fd, staged_path,
                                     work, in.meta, NullSink{},
                                     std::function<void(int)>(), cancelled,
                                     srl_path);
            if (rc != 0) return make_failed_nds_info_result(env);
            return make_info_result_from_twl_srl(env, srl_path, cancelled);
        }
        return make_info_result_from_fd(env, in);
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeNdsInfo(
    JNIEnv *env, jobject thiz, jint inFd, jstring jTmpDir,
    jobject jSniffCancel) {
    try {
        return nds_info_impl(env, thiz, inFd, jTmpDir, jSniffCancel);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeNdsInfo: exception escaped");
        return make_failed_nds_info_result(env);
    }
}

static jint is_twl_cia_impl(
    JNIEnv *env, jobject /*thiz*/, jbyteArray jPrefix) {
    /* TWL test on a CIA prefix (see sniff_cia_twl_prefix): lets the UI
     * tell a DSiWare entry from a plain 3DS one without extracting the
     * whole entry first. The settled-invalid -2 folds into -1 here:
     * the Kotlin contract's -1 is "too short / not a CIA", and a
     * prefix whose readable bytes already rule a CIA out is not a
     * CIA. Only the pipe-prefix test in this file needs -2 kept
     * distinct from a merely-too-short -1. */
    ByteArrayGuard prefix(env, jPrefix);
    if (!prefix.ok()) return -1;
    int twl = sniff_cia_twl_prefix((const uint8_t *)prefix.bytes,
                                   (size_t)prefix.len);
    return twl == -2 ? -1 : twl;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeIsTwlCia(
    JNIEnv *env, jobject thiz, jbyteArray jPrefix) {
    try {
        return is_twl_cia_impl(env, thiz, jPrefix);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeIsTwlCia: exception escaped");
        return -1;
    }
}

static jboolean is_nds_rom_prefix_impl(
    JNIEnv *env, jobject /*thiz*/, jbyteArray jPrefix) {
    /* Header-only ROM test on a file prefix (nds_looks_like_rom_header):
     * lets the UI pick a save-as name template without sniffing the
     * whole file -- or, for a zip entry, extracting it first. */
    ByteArrayGuard prefix(env, jPrefix);
    if (!prefix.ok()) return JNI_FALSE;
    return nds_looks_like_rom_header((const uint8_t *)prefix.bytes,
                                     (size_t)prefix.len) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeIsNdsRomPrefix(
    JNIEnv *env, jobject thiz, jbyteArray jPrefix) {
    try {
        return is_nds_rom_prefix_impl(env, thiz, jPrefix);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeIsNdsRomPrefix: exception escaped");
        return JNI_FALSE;
    }
}

static jobject nds_tile_info_impl(
    JNIEnv *env, jobject /*thiz*/, jbyteArray jHeader, jbyteArray jBanner) {
    /* Display-only tile info from an archive entry's retained header
     * and banner bytes (nds_info_from_header_banner): the same
     * NdsInfoResult nativeNdsInfo returns, but from buffers alone --
     * no fd, no extraction, no process lock (a pure parse touching
     * none of the shared job state, like nativeIsNdsRomPrefix). The
     * area fields in the text are the core's unchecked defaults;
     * Kotlin reads this info for the tile only, never for a process
     * decision. Null when the header is not a ROM header (or the
     * banner is null/short: the header fields still report, with no
     * banner title or icon). */
    ByteArrayGuard header(env, jHeader);
    if (!header.ok()) return nullptr;
    /* The banner bytes are copied out of their guard (which cannot
     * be reseated) before the header parse below. */
    std::vector<uint8_t> banner_copy;
    if (jBanner != nullptr) {
        ByteArrayGuard banner_guard(env, jBanner);
        if (banner_guard.ok()) {
            banner_copy.assign((const uint8_t *)banner_guard.bytes,
                               (const uint8_t *)banner_guard.bytes
                                   + banner_guard.len);
        }
    }
    NdsInfo info;
    if (!nds_info_from_header_banner((const uint8_t *)header.bytes,
                                     (size_t)header.len,
                                     banner_copy.data(), banner_copy.size(),
                                     info)) {
        return nullptr;
    }
    return make_nds_info_result(env, nds_format_info(info), info.banner_icon,
                                info.has_banner_icon, false);
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeNdsTileInfo(
    JNIEnv *env, jobject thiz, jbyteArray jHeader, jbyteArray jBanner) {
    try {
        return nds_tile_info_impl(env, thiz, jHeader, jBanner);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeNdsTileInfo: exception escaped");
        return make_failed_nds_info_result(env);
    }
}

static jint process_nds_impl(
    JNIEnv *env, jobject /*thiz*/,
    jint inFd, jint outFd,
    jstring jTmpDir, jstring jOriginalName, jint ops, jlong inputSizeHint,
    jobject progressCallback, jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    std::string tmp_dir;
    std::string orig_name;
    if (!jstring_to_string(env, jTmpDir, tmp_dir) ||
        !jstring_to_string(env, jOriginalName, orig_name)) {
        return 22;
    }

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    sink.emitf("== cia3ds: process NDS %s (ops=%d) ==",
               orig_name.c_str(), (int)ops);

    /* The one cancel rule, same as nativeDecryptCia: Kotlin clears
     * the flag in runNative, under nativeJobMutex before this call
     * (nativeClearCancel), so a stop pressed while this job waited
     * for g_process_mutex survives into the polls below. This entry
     * point never clears it itself after taking the lock. */
    auto cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    /* The one 5..40 leg shared by the staging copies and the DSiWare
     * extraction staging: helpers report a raw 0..100 percentage and
     * this lambda factory is the only place that maps it into the
     * leg's range (the label differs per leg). A helper with no known
     * total (a pipe staging whose size Kotlin could not learn)
     * never calls it, so the leg's bar holds at its opening post
     * until the next leg -- no movement is invented for bytes whose
     * count is unknown. */
    auto leg_progress = [&](const char *label) {
        return [&, label](int pct) {
            progress.post(5 + pct * 35 / 100, label);
        };
    };

    /* The one detect pass that survives into the core (the staged
     * re-sniff, the pipe path's staged sniff, or the extracted-SRL
     * sniff -- exactly one runs per job) reports into the opening
     * of the Processing leg (40..45; the core starts at 45 and polls
     * the job cancel through it, so Stop lands during the pass
     * instead of after it). The detect fires per 8 KiB HMAC chunk,
     * so the mapped value is posted only when it changes, not once
     * per chunk into a six-value range. */
    int sniff_last = -1;
    auto sniff_progress = [&](int pct) {
        int mapped = 40 + pct * 5 / 100;
        if (mapped != sniff_last) {
            sniff_last = mapped;
            progress.post(mapped, "Reading metadata");
        }
    };

    progress.post(2, "Reading metadata");
    /* A DSiWare (TWL) CIA is handled like the cart dump of the title
     * inside it: the SRL is extracted first (below), then the usual
     * NDS transforms run on it. Detection is the TMD title id's
     * TWL flag, before any ctrtool NCCH step. A regular fd is
     * sniffed in place. A pipe-backed (non-regular) fd cannot be
     * pread, so it is staged to a regular file first (below, once
     * the work dir exists) and sniffed there -- the same
     * stage-then-sniff the 3DS path does -- instead of failing as
     * a short file. */
    bool regular = fd_is_regular((int)inFd);
    SniffedMetadata meta;
    bool is_twl = false;
    NdsInfo info;
    auto emit_twl_meta = [&](const SniffedMetadata &m) {
        sink.emitf("twl: DSiWare CIA title=%s version=%s",
                   m.title_id.c_str(),
                   m.title_version.empty() ? "0" : m.title_version.c_str());
    };
    /* The sniffs whose info is handed to the core (the staged
     * re-sniff, the pipe path's staged sniff, the extracted-SRL
     * sniff) run the modcrypt detect only when this job asked for
     * the op, so a job without the op pays no AES+SHA1 pass there
     * (and no banner read anywhere in this entry; the log line
     * further down then reports the state's not-checked text for
     * it). The opening regular-fd sniff below is the exception: it
     * settles only kind/meta for the rejection and the TWL branch,
     * and its info is always replaced before the core runs, so it
     * never wants the detect. */
    bool want_modcrypt = ((int)ops & NDS_OP_MODCRYPT_DECRYPT) != 0;
    int sniff_wants = want_modcrypt ? NDS_SNIFF_WANT_MODCRYPT : 0;
    if (regular) {
        SniffedInput in = sniff_input_fd((int)inFd, 0, cancelled);
        meta = in.meta;
        info = in.info;
        is_twl = in.kind == InputKind::Twl;
        if (int rc = reject_input_kind(sink, in.kind, false, in.io_errno); rc != 0) {
            return rc;
        }
        if (is_twl) emit_twl_meta(meta);
    }

    std::string work = tmp_dir + "/nds-work";
    WorkGuard work_guard{work};
    if (!prepare_work_dir(tmp_dir, work)) {
        sink.emitf("ERR: cannot create work dir %s", work.c_str());
        return 22;
    }

    /* Pipe-backed input: stage it now, then sniff the staged file
     * and carry on from there (staged_input below). inputSizeHint is
     * the size Kotlin's provider reported for this input (-1 when
     * it reported none; a non-positive hint is unknown): fstat gives
     * no total for a pipe, so the hint is the staging leg's progress
     * denominator when present, and with no hint the leg reports no
     * percentage during the copy (see leg_progress). The hint is
     * progress-only -- copy_file.h never verifies the streamed byte
     * count against it. */
    std::string staged_input;
    if (!regular) {
        staged_input = work + "/input.bin";
        progress.post(5, "Staging input");
        uint64_t size_hint = inputSizeHint > 0 ? (uint64_t)inputSizeHint : 0;
        int src = stage_fd_to_path((int)inFd, staged_input, sink,
                                   leg_progress("Staging input"), cancelled,
                                   size_hint);
        if (src == 13) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (src != 0) return 22;
        FdGuard staged_fd;
        staged_fd.fd = open(staged_input.c_str(), O_RDONLY);
        if (staged_fd.fd < 0) {
            int e = errno;
            sink.emit("ERR: cannot open the staged input: " +
                 std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
            return 22;
        }
        SniffedInput in = sniff_input_fd(staged_fd.fd, sniff_wants, cancelled,
                                         sniff_progress);
        meta = in.meta;
        info = in.info;
        is_twl = in.kind == InputKind::Twl;
        if (int rc = reject_input_kind(sink, in.kind, false, in.io_errno); rc != 0) {
            return rc;
        }
        if (is_twl) emit_twl_meta(meta);
    }

    std::string staged;
    bool direct_copy = false;
    if (is_twl) {
        /* Pipe-backed input was already staged above (progress up to
         * 40): extraction starts at that ceiling instead of jumping
         * back to 5. A regular fd reaches ctrtool through its fd
         * path with no staging copy, so extraction starts at 5. The
         * staged-copy fallback inside extract_twl_srl reports
         * through the same 5..40 leg. ctrtool extraction itself
         * reports no progress, so the bar holds during it. */
        progress.post(staged_input.empty() ? 5 : 40,
                      "Extracting DSiWare title");
        int erc = extract_twl_srl((int)inFd, staged_input,
                                  work, meta, sink,
                                  leg_progress("Extracting DSiWare title"),
                                  cancelled, staged);
        if (erc == 13) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (erc != 0) {
            return erc;
        }
        /* Re-sniff the extracted SRL on the one open fd, exactly as
         * the info tail does: a known SRL gets no CIA/NCSD probe, so
         * it can never classify as Twl and slip past the reject with
         * an empty info. A failed open of the just-extracted file
         * is an internal staging failure, not a sniff of the user's
         * input, so it gets its own line (the staged-input twin
         * below and the pipe path above do the same) instead of
         * blaming the title inside the CIA through reject's
         * IoError arm. */
        FdGuard srl_fd;
        srl_fd.fd = open(staged.c_str(), O_RDONLY);
        if (srl_fd.fd < 0) {
            int e = errno;
            sink.emit("ERR: cannot open the extracted title: " +
                 std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
            return 22;
        }
        SniffedInput in = sniff_extracted_srl_fd(srl_fd.fd, sniff_wants,
                                                 cancelled, sniff_progress);
        info = in.info;
        if (int rc = reject_input_kind(sink, in.kind, true, in.io_errno); rc != 0) {
            return rc;
        }
        sink.emitf("META: title_id=%s", meta.title_id.c_str());
        sink.emitf("META: kind=TWL");
        sink.emitf("META: version=%s",
                   meta.title_version.empty() ? "0" : meta.title_version.c_str());
    } else if (!staged_input.empty()) {
        staged = staged_input;
    } else if ((int)ops == 0) {
        /* No transform requested, so no writable mutation target is
         * needed: every write in the core is ops-gated (secure and
         * modcrypt decrypt, trim, the header-CRC fix), and at ops 0
         * the staged copy would only be copied again to the output.
         * Copy the input fd straight to the output fd below instead,
         * after the one ops-agnostic core check (a file shorter than
         * the used size its header claims, 23) applied from the
         * re-sniffed info. The re-sniff is the staged path's
         * discipline without the staging copy: a provider rewrite
         * between the opening sniff read and this second read must
         * not be certified by the first header, so the info the log
         * and META lines below describe is this read's, and a kind
         * change (a TWL CIA appearing under the job) fails as an IO
         * error exactly as a staged copy settling as TWL does. The
         * post-copy re-sniff below closes the remaining window, the
         * copy itself. The
         * sniffs are pread only, so the fd offset is where the copy
         * below starts reading. */
        SniffedInput in = sniff_input_fd((int)inFd, 0, cancelled);
        if (in.kind == InputKind::Twl) {
            sink.emit("ERR: the re-sniffed input does not match the "
                      "sniffed input");
            return 22;
        }
        if (int rc = reject_input_kind(sink, in.kind, false, in.io_errno);
            rc != 0) {
            return rc;
        }
        info = in.info;
        direct_copy = true;
    } else {
        staged = work + "/input.nds";
        progress.post(5, "Staging input");
        int src = stage_fd_to_path((int)inFd, staged, sink,
                                   leg_progress("Staging input"), cancelled);
        if (src == 13) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (src != 0) return 22;
        /* Re-sniff the staged copy and carry on from it, exactly as
         * the pipe path above does: the in-place sniff at the job's
         * open and this staging copy are two reads of the provider
         * fd, and a same-size rewrite between them would otherwise
         * desync the secure/modcrypt/trim state handed to the core
         * (plain areas XORed, encrypted ones left under a cleared
         * header flag) while the job still reported success. A
         * staged copy now settling as TWL changed kind under the
         * job -- extraction was already ruled out for this input --
         * so it fails as an IO error rather than running the ROM
         * transforms on a CIA. A failed open of the just-staged
         * copy is an internal staging failure (the input was
         * already read successfully twice), so it gets the pipe
         * path's dedicated line and rc 22 directly instead of
         * blaming the input through reject's IoError arm. */
        FdGuard staged_fd;
        staged_fd.fd = open(staged.c_str(), O_RDONLY);
        if (staged_fd.fd < 0) {
            int e = errno;
            sink.emit("ERR: cannot open the staged input: " +
                 std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
            return 22;
        }
        SniffedInput in = sniff_input_fd(staged_fd.fd, sniff_wants, cancelled,
                                         sniff_progress);
        if (in.kind == InputKind::Twl) {
            sink.emit("ERR: the staged copy does not match the "
                      "sniffed input");
            return 22;
        }
        if (int rc = reject_input_kind(sink, in.kind, false, in.io_errno);
            rc != 0) {
            return rc;
        }
        info = in.info;
    }

    sink.emitf("nds: family=%s title=%s gamecode=%s secure=%s modcrypt=%s "
               "used=%llu file=%llu",
               info.family.c_str(), info.title.c_str(), info.gamecode.c_str(),
               nds_secure_state_name(info.secure),
               nds_modcrypt_state_name(info.modcrypt),
               (unsigned long long)info.used_size,
               (unsigned long long)info.file_size);

    auto core_log = [&](const std::string &line) { sink.emit(line); };
    if (direct_copy) {
        /* The core's ops-agnostic truncated-dump check, from the
         * re-sniffed info in hand. */
        if (int rc = nds_check_complete(info, core_log); rc != 0) {
            return rc;
        }
        if (cancelled()) {
            sink.emit("Cancelled by user.");
            return 13;
        }
    } else {
        auto core_progress = [&](int pct) {
            progress.post(45 + pct * 40 / 100, "Processing");
        };
        int rc = nds_process_staged(staged.c_str(), (int)ops, info,
                                    core_log, core_progress, cancelled);
        if (rc == 13) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (rc != 0) {
            return rc;
        }
    }

    sink.emitf("META: family=%s", info.family.c_str());
    if (((int)ops & NDS_OP_TRIM) && !info.trim_available) {
        sink.emit("META: trim_actual=untrimmed");
    }

    progress.post(85, "Saving output");
    auto saving_progress = [&](int pct) {
        progress.post(85 + pct * 15 / 100, "Saving output");
    };
    CopyOutcome save_out;
    CopyOptions save_opts;
    save_opts.flush = true;
    save_opts.progress = saving_progress;
    save_opts.cancelled = cancelled;
    /* The direct ops-0 copy streams the input fd itself; every
     * other path copies the processed staged file. */
    bool saved = direct_copy
                     ? copy_fd_to_fd((int)inFd, (int)outFd, save_out,
                                     save_opts)
                     : copy_path_to_fd(staged, (int)outFd, save_out,
                                       save_opts);
    if (!saved) {
        if (save_out.cancelled) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        emit_copy_error(sink, "writing the output", save_out, true);
        return 22;
    }
    /* The direct copy's own size expectation is the re-sniffed
     * file size: the copy helper verifies against the size it
     * fstats at copy time, so a provider truncation between the
     * re-sniff and the copy (including one leaving the helper no
     * size to verify against at all) is caught here instead of
     * shipping a short output under the re-sniffed verdict. */
    if (direct_copy && save_out.copied != info.file_size) {
        sink.emitf("ERR: input changed size while copying "
                   "(%llu bytes copied, re-sniffed size %llu)",
                   (unsigned long long)save_out.copied,
                   (unsigned long long)info.file_size);
        return 23;
    }
    if (direct_copy) {
        /* The copy itself is the long window the pre-copy re-sniff
         * cannot close: a same-size rewrite during the copy (a cloud
         * provider re-materializing the file mid-job, the scenario
         * the staged branch above treats as real) passes the
         * byte-count check while the output holds torn or wholesale
         * replaced bytes under the pre-rewrite verdict -- a
         * replacement header claiming a used size past EOF, which
         * check_complete would refuse on the new bytes, still
         * succeeding. Re-sniff the input fd now (pread, wants=0,
         * exactly the pre-copy re-sniff's mask) and compare the
         * identity fields the verdict was issued on: the
         * family/title/gamecode the log and META lines report, the
         * file/used/trim sizes check_complete judged, and the
         * secure state and unitcode behind them. A mismatch -- or a
         * re-sniff settling as Twl/NotRom/Truncated -- is the
         * input changing while copying: rc 23, and Kotlin deletes
         * the .part output on failure. An IoError is not a changed
         * input but an unreadable one (the provider fd died in the
         * gap after a verified-size copy): it routes through
         * reject_input_kind like every other process edge, rc 22
         * with the sniff's errno, instead of blaming the change.
         * A cancelled re-sniff returns
         * 13 like every other leg. Every other path checks the bytes
         * it processes (the staged re-sniff, the extracted SRL, the
         * core's header snapshot); this closes the direct copy the
         * same way. */
        SniffedInput in = sniff_input_fd((int)inFd, 0, cancelled);
        if (in.kind == InputKind::Cancelled || cancelled()) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (in.kind == InputKind::IoError) {
            return reject_input_kind(sink, in.kind, false, in.io_errno);
        }
        const NdsInfo &now = in.info;
        if (in.kind != InputKind::Rom || now.family != info.family ||
            now.title != info.title || now.gamecode != info.gamecode ||
            now.file_size != info.file_size ||
            now.used_size != info.used_size ||
            now.trim_size != info.trim_size || now.secure != info.secure ||
            now.unitcode != info.unitcode) {
            sink.emit("ERR: input changed while copying (the input no "
                      "longer sniffs as the copied ROM)");
            return 23;
        }
    }

    progress.post(100, "Done");
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeProcessNds(
    JNIEnv *env, jobject thiz,
    jint inFd, jint outFd,
    jstring jTmpDir, jstring jOriginalName, jint ops, jlong inputSizeHint,
    jobject progressCallback, jobject logCallback) {
    try {
        return process_nds_impl(env, thiz, inFd, outFd, jTmpDir,
                                jOriginalName, ops, inputSizeHint,
                                progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeProcessNds: exception escaped");
        return 22;
    }
}
