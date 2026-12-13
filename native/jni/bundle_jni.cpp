// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>
#include <android/log.h>

#include <cerrno>
#include <cctype>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#include "bundle.h"
#include "cancel_flag.h"
#include "copy_file.h"
#include "jni_util.h"
#include "metadata_sniff.h"

/* JNI plumbing for the bundle entry points (the session writer's
 * nativeBundleBegin/Append/Placeholder/Patch/Pad/Finish,
 * nativeListBundle, nativeIsBundlePrefix,
 * nativeUnpackEntry): the
 * tar core lives in bundle.h, the container sniff in
 * metadata_sniff.*, and this file only moves fds, arrays and
 * callbacks across the boundary -- the same split as
 * cia3ds_jni.cpp/nds_jni.cpp. The job halves of the session
 * writer and the unpack entry point
 * serialize on g_process_mutex and poll
 * g_cancel (the session steps through the copy options); the
 * lister serializes likewise but polls its own per-call token
 * (jni_util.h CancelPoller: the caller job's cancellation,
 * never g_cancel, so a running job's stop cannot abort an
 * uncancelled list queued behind it on the mutex) while taking
 * the mutex (lock_process_mutex_polling, cancel_flag.h), in the
 * walk, between enrichment sniffs and inside them (per CIA
 * content);
 * nativeIsBundlePrefix
 * does neither -- it touches no shared state, like the other
 * prefix tests (cancel_flag.h). None of them clears the flag
 * (Kotlin clears it under nativeJobMutex immediately before a
 * job call; the read-only sniffs never clear it, like
 * nativePreview, and the lister never polls it at all). */

namespace {

/* Case-insensitive ROM-container suffix test for the lister's
 * display enrichment (Azahar's own main/CIA selection stays
 * case-sensitive lowercase; this only decides what to sniff for
 * the listing, never what Azahar would pick). */
bool ends_with_rom_extension(const std::string &name) {
    std::string lower = name;
    for (char &c : lower) c = (char)tolower((unsigned char)c);
    auto ends = [&](const char *ext) {
        size_t n = strlen(ext);
        return lower.size() >= n
            && lower.compare(lower.size() - n, n, ext) == 0;
    };
    return ends(".cia") || ends(".cci") || ends(".cxi")
        || ends(".3ds") || ends(".app") || ends(".zcci")
        || ends(".zcxi");
}

/* Constructs one native-filled result object (FindClass + no-arg
 * ctor, the PreviewResult pattern). *cls_out receives the class
 * while it is still needed for GetFieldID; the caller deletes its
 * local ref when done. Null on any JNI failure. */
jobject make_bundle_result(JNIEnv *env, const char *class_name,
                           jclass &cls_out) {
    cls_out = nullptr;
    jclass cls = env->FindClass(class_name);
    if (!cls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jobject result = ctor ? env->NewObject(cls, ctor) : nullptr;
    if (!result) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    cls_out = cls;
    return result;
}

bool set_bundle_int_field(JNIEnv *env, jclass cls, jobject result,
                          const char *field, const char *sig, jint value) {
    jfieldID f = env->GetFieldID(cls, field, sig);
    if (!f) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    env->SetIntField(result, f, value);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return true;
}

bool set_bundle_bool_field(JNIEnv *env, jclass cls, jobject result,
                           const char *field, bool value) {
    jfieldID f = env->GetFieldID(cls, field, "Z");
    if (!f) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    env->SetBooleanField(result, f, value ? JNI_TRUE : JNI_FALSE);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return true;
}

jobjectArray make_string_array(JNIEnv *env,
                               const std::vector<std::string> &values) {
    jclass str_cls = env->FindClass("java/lang/String");
    if (!str_cls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jobjectArray arr = env->NewObjectArray((jsize)values.size(), str_cls,
                                           nullptr);
    env->DeleteLocalRef(str_cls);
    if (!arr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    for (size_t i = 0; i < values.size(); ++i) {
        jstring js = new_string_or_empty(env, values[i].c_str());
        if (!js) {
            env->DeleteLocalRef(arr);
            return nullptr;
        }
        env->SetObjectArrayElement(arr, (jsize)i, js);
        env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(arr);
            return nullptr;
        }
    }
    return arr;
}

jlongArray make_long_array(JNIEnv *env,
                           const std::vector<uint64_t> &values) {
    jlongArray arr = env->NewLongArray((jsize)values.size());
    if (!arr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    if (!values.empty()) {
        /* The values ride in a jlong scratch buffer: sizes and
         * offsets are file quantities, far inside jlong range. */
        std::vector<jlong> buf(values.size());
        for (size_t i = 0; i < values.size(); ++i) buf[i] = (jlong)values[i];
        env->SetLongArrayRegion(arr, 0, (jsize)buf.size(), buf.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(arr);
            return nullptr;
        }
    }
    return arr;
}

jbooleanArray make_bool_array(JNIEnv *env,
                              const std::vector<bool> &values) {
    jbooleanArray arr = env->NewBooleanArray((jsize)values.size());
    if (!arr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    if (!values.empty()) {
        std::vector<jboolean> buf(values.size());
        for (size_t i = 0; i < values.size(); ++i) {
            buf[i] = values[i] ? JNI_TRUE : JNI_FALSE;
        }
        env->SetBooleanArrayRegion(arr, 0, (jsize)buf.size(), buf.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(arr);
            return nullptr;
        }
    }
    return arr;
}

bool set_bundle_array_field(JNIEnv *env, jclass cls, jobject result,
                            const char *field, const char *sig,
                            jarray value) {
    jfieldID f = env->GetFieldID(cls, field, sig);
    if (!f) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    env->SetObjectField(result, f, value);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return true;
}

} // namespace

namespace {

/* The session steps' shared failure tail: the same log lines the
 * one-shot pack writer emitted, then the rc itself. */
int bundle_session_fail(const LogSink &sink, const CopyOutcome &out,
                        int rc) {
    if (rc == BUNDLE_CANCELLED) {
        sink.emit("Cancelled by user.");
    } else if (rc == BUNDLE_BAD_NAME) {
        sink.emit("ERR: bundle: invalid entry name.");
    } else if (rc == BUNDLE_TOO_MANY) {
        sink.emit("ERR: bundle: too many entries for one bundle.");
    } else if (out.error != 0) {
        emit_copy_error(sink, "bundle", out, true);
    }
    return rc;
}

CopyOptions bundle_session_opts(ProgressReporter &progress,
                                const char *progress_message) {
    CopyOptions opts;
    opts.cancelled = [&]() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };
    if (progress_message) {
        opts.progress = [&progress, progress_message](int pct) {
            progress.post(pct, progress_message);
        };
    }
    return opts;
}

bool bundle_session_cancelled() {
    return g_cancel.load(std::memory_order_relaxed);
}

} // namespace

/* The session writer's steps (bundle.h): one output fd held by
 * the caller across the whole pack job, one entry-point call per
 * step, each call serializing like every other job entry point.
 * begin writes the metadata entry; append streams one produced
 * entry; placeholder+patch+pad are the seekable-output trio that
 * lets a decrypt pipeline write its entry bytes straight into the
 * bundle at the data offset (the caller seeks to it, runs the
 * decrypt with this fd as its output, measures the produced size
 * from the fd position, then patches the header over the
 * placeholder); finish writes the end blocks and flushes, once,
 * like the one-shot writer did. Progress percents are per-step
 * (the append's over its entry bytes); the service maps them onto
 * the job's slices. */

/* The session/list/unpack entry bodies, factored out of their JNI
 * entries so each entry runs under catch(...): an exception escaping
 * across JNI (a bad_alloc from a copy or the marshalling below)
 * aborts the process, so the thin entries settle any escape as
 * BUNDLE_IO_ERROR (JNI_FALSE for the prefix test) instead -- the
 * nativeListBundle shape this file already had. */
static jint bundle_begin_impl(
    JNIEnv *env, jobject /*thiz*/, jint outFd, jbyteArray metadata,
    jint entryCount, jobject progressCallback, jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    if (outFd < 0 || !metadata) return BUNDLE_IO_ERROR;
    std::vector<uint8_t> meta;
    {
        jsize n = env->GetArrayLength(metadata);
        if (n > 0) {
            meta.resize((size_t)n);
            env->GetByteArrayRegion(metadata, 0, n, (jbyte *)meta.data());
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                return BUNDLE_IO_ERROR;
            }
        }
    }

    CopyOutcome out;
    out.total = 512 + bundle_roundup512(meta.size());
    CopyOptions opts = bundle_session_opts(progress, "metadata");
    sink.emitf("== bundle: %d entries ==", (int)entryCount);
    int rc = bundle_begin_fd(outFd, meta.data(), meta.size(), out, opts);
    if (rc == BUNDLE_OK) return BUNDLE_OK;
    return bundle_session_fail(sink, out, rc);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeBundleBegin(
    JNIEnv *env, jobject thiz, jint outFd, jbyteArray metadata,
    jint entryCount, jobject progressCallback, jobject logCallback) {
    try {
        return bundle_begin_impl(env, thiz, outFd, metadata, entryCount,
                                 progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeBundleBegin: exception escaped");
        return BUNDLE_IO_ERROR;
    }
}

static jint bundle_append_impl(
    JNIEnv *env, jobject /*thiz*/, jint outFd, jint inFd,
    jstring jName, jlong size, jobject progressCallback,
    jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    std::string name;
    if (outFd < 0 || inFd < 0 || size < 0 || !jName
        || !jstring_to_string(env, jName, name)) {
        return BUNDLE_IO_ERROR;
    }

    CopyOutcome out;
    out.total = (uint64_t)size;
    CopyOptions opts = bundle_session_opts(progress, name.c_str());
    sink.emitf("adding %s (%lld bytes)", name.c_str(),
               (long long)size);
    int rc = bundle_append_fd_entry(outFd, inFd, name, (uint64_t)size,
                                    out, opts);
    if (rc == BUNDLE_OK) return BUNDLE_OK;
    return bundle_session_fail(sink, out, rc);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeBundleAppend(
    JNIEnv *env, jobject thiz, jint outFd, jint inFd,
    jstring jName, jlong size, jobject progressCallback,
    jobject logCallback) {
    try {
        return bundle_append_impl(env, thiz, outFd, inFd, jName, size,
                                  progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeBundleAppend: exception escaped");
        return BUNDLE_IO_ERROR;
    }
}

static jint bundle_placeholder_impl(
    JNIEnv *env, jobject /*thiz*/, jint outFd, jobject progressCallback,
    jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    if (outFd < 0) return BUNDLE_IO_ERROR;
    CopyOutcome out;
    out.total = 512;
    CopyOptions opts = bundle_session_opts(progress, "");
    int rc = bundle_write_placeholder_header(outFd, out, opts);
    if (rc == BUNDLE_OK) {
        progress.post(100, "");
        return BUNDLE_OK;
    }
    return bundle_session_fail(sink, out, rc);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeBundlePlaceholder(
    JNIEnv *env, jobject thiz, jint outFd, jobject progressCallback,
    jobject logCallback) {
    try {
        return bundle_placeholder_impl(env, thiz, outFd, progressCallback,
                                       logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeBundlePlaceholder: exception escaped");
        return BUNDLE_IO_ERROR;
    }
}

static jint bundle_patch_impl(
    JNIEnv *env, jobject /*thiz*/, jint outFd, jlong offset,
    jstring jName, jlong size, jobject progressCallback,
    jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    (void)progress;

    std::string name;
    if (outFd < 0 || offset < 0 || size < 0 || !jName
        || !jstring_to_string(env, jName, name)) {
        return BUNDLE_IO_ERROR;
    }
    if (bundle_session_cancelled()) {
        sink.emit("Cancelled by user.");
        return BUNDLE_CANCELLED;
    }
    if (!bundle_patch_header_fd(outFd, (uint64_t)offset, name,
                                (uint64_t)size)) {
        CopyOutcome out;
        out.error = EIO;
        out.phase = CopyPhase::Write;
        emit_copy_error(sink, "bundle", out, true);
        return BUNDLE_IO_ERROR;
    }
    return BUNDLE_OK;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeBundlePatch(
    JNIEnv *env, jobject thiz, jint outFd, jlong offset,
    jstring jName, jlong size, jobject progressCallback,
    jobject logCallback) {
    try {
        return bundle_patch_impl(env, thiz, outFd, offset, jName, size,
                                 progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeBundlePatch: exception escaped");
        return BUNDLE_IO_ERROR;
    }
}

static jint bundle_pad_impl(
    JNIEnv *env, jobject /*thiz*/, jint outFd, jlong size,
    jobject progressCallback, jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    if (outFd < 0 || size < 0) return BUNDLE_IO_ERROR;
    CopyOutcome out;
    out.total = bundle_roundup512((uint64_t)size) - (uint64_t)size;
    CopyOptions opts = bundle_session_opts(progress, "");
    int rc = bundle_write_entry_pad_fd(outFd, (uint64_t)size, out, opts);
    if (rc == BUNDLE_OK) return BUNDLE_OK;
    return bundle_session_fail(sink, out, rc);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeBundlePad(
    JNIEnv *env, jobject thiz, jint outFd, jlong size,
    jobject progressCallback, jobject logCallback) {
    try {
        return bundle_pad_impl(env, thiz, outFd, size, progressCallback,
                               logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeBundlePad: exception escaped");
        return BUNDLE_IO_ERROR;
    }
}

static jint bundle_finish_impl(
    JNIEnv *env, jobject /*thiz*/, jint outFd, jlong totalWritten,
    jobject progressCallback, jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    if (outFd < 0) return BUNDLE_IO_ERROR;
    CopyOutcome out;
    out.total = 1024;
    CopyOptions opts = bundle_session_opts(progress, "");
    int rc = bundle_finish_fd(outFd, out, opts);
    if (rc != BUNDLE_OK) return bundle_session_fail(sink, out, rc);
    if (!copy_flush_fd(outFd, out)) {
        emit_copy_error(sink, "bundle", out, true);
        return BUNDLE_IO_ERROR;
    }
    sink.emitf("wrote %lld bytes to output", (long long)totalWritten);
    return BUNDLE_OK;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeBundleFinish(
    JNIEnv *env, jobject thiz, jint outFd, jlong totalWritten,
    jobject progressCallback, jobject logCallback) {
    try {
        return bundle_finish_impl(env, thiz, outFd, totalWritten,
                                  progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeBundleFinish: exception escaped");
        return BUNDLE_IO_ERROR;
    }
}

namespace {

jobject list_bundle_result(JNIEnv *env, jint inFd, jobject jListCancel) {
    /* The list's own token (jni_util.h CancelPoller: the caller
     * job's cancellation, never g_cancel), as nativeNdsInfo's
     * slow paths poll theirs: this walk blocks on
     * g_process_mutex behind a running job, and the global flag
     * would read that job's stop -- or a stale flag a cancelled
     * job left set -- as this pick's own cancellation. The poller
     * is built first so taking the mutex itself polls the token
     * (lock_process_mutex_polling, cancel_flag.h): a list started
     * behind a running job would otherwise park on the blocking
     * lock for the whole job, ignore Stop, and then walk for a
     * caller already gone. A fire while queued settles as the
     * BUNDLE_CANCELLED result the walk's own cancel settles below,
     * never a null (null is the not-a-bundle shape). */
    CancelPoller list_cancel = cancel_poller(env, jListCancel);
    std::function<bool()> cancelled = [&]() -> bool {
        return list_cancel.cancelled();
    };
    std::unique_lock<std::mutex> lock;
    if (!lock_process_mutex_polling(cancelled, lock)) {
        jclass cls = nullptr;
        jobject result = make_bundle_result(
            env, "io/github/cia3ds/jni/Cia3ds$BundleListResult", cls);
        if (!result) return nullptr;
        if (!set_bundle_int_field(env, cls, result, "error", "I",
                                  BUNDLE_CANCELLED)) {
            env->DeleteLocalRef(cls);
            env->DeleteLocalRef(result);
            return nullptr;
        }
        env->DeleteLocalRef(cls);
        return result;   // error set, arrays stay null
    }

    if (inFd < 0) return nullptr;
    struct stat st;
    if (fstat(inFd, &st) != 0 || !S_ISREG(st.st_mode)) return nullptr;

    std::vector<BundleListEntry> listed;
    bool more_than_50 = false;
    int rc = bundle_list_fd(inFd, (uint64_t)st.st_size, listed,
                            more_than_50, cancelled);

    jclass cls = nullptr;
    jobject result = make_bundle_result(
        env, "io/github/cia3ds/jni/Cia3ds$BundleListResult", cls);
    if (!result) return nullptr;
    auto fail = [&]() -> jobject {
        env->DeleteLocalRef(cls);
        env->DeleteLocalRef(result);
        return nullptr;
    };
    if (!set_bundle_int_field(env, cls, result, "error", "I", rc)) {
        return fail();
    }
    if (!set_bundle_bool_field(env, cls, result, "hasMoreThan50",
                               more_than_50)) {
        return fail();
    }
    if (rc != BUNDLE_OK) {
        env->DeleteLocalRef(cls);
        return result;   // error set, arrays stay null
    }

    std::vector<std::string> names, title_ids, kinds, versions, containers;
    std::vector<uint64_t> sizes, offsets;
    std::vector<bool> decrypted, is_twls;
    names.reserve(listed.size());
    for (const BundleListEntry &entry : listed) {
        /* The between-entries poll bounds this enrichment loop
         * itself (the walk above already polled per header); the
         * sniff's own per-content poll (passed below) bounds one
         * crafted CIA whose up-to-65535 content headers would
         * otherwise pread to the end of its walk under
         * g_process_mutex. */
        if (cancelled()) {
            if (!set_bundle_int_field(env, cls, result, "error", "I",
                                      BUNDLE_CANCELLED)) {
                return fail();
            }
            env->DeleteLocalRef(cls);
            return result;   // error set, arrays stay null
        }
        names.push_back(entry.name);
        sizes.push_back(entry.size);
        offsets.push_back(entry.offset);
        auto push_none = [&](const char *container) {
            title_ids.push_back("");
            kinds.push_back("Unknown");
            versions.push_back("");
            containers.push_back(container);
            decrypted.push_back(false);
            is_twls.push_back(false);
        };
        if (entry.name == "metadata") {
            push_none("metadata");
        } else if (ends_with_rom_extension(entry.name)) {
            SniffedMetadata sniff;
            /* want_needs_seed=false: this enrichment keeps only
             * title_id/kind/version/container/already_decrypted/
             * is_twl, so paying the ticket title-key derivation and
             * a decrypt per encrypted content for a needs_seed
             * verdict nobody reads would walk every content header
             * of an all-clear encrypted CIA under g_process_mutex. */
            if (sniff_metadata_at_offset(inFd, entry.offset, entry.size,
                                         sniff, false, &cancelled)
                && sniff.valid) {
                title_ids.push_back(sniff.title_id);
                kinds.push_back(kind_to_suffix(
                    classify_kind(sniff.title_id)));
                versions.push_back(sniff.title_version);
                containers.push_back(sniff.container);
                decrypted.push_back(sniff.already_decrypted);
                is_twls.push_back(sniff.is_twl_cia);
            } else {
                push_none("none");
            }
        } else {
            push_none("none");
        }
    }

    jobjectArray names_arr = make_string_array(env, names);
    jlongArray sizes_arr = make_long_array(env, sizes);
    jlongArray offsets_arr = make_long_array(env, offsets);
    jobjectArray tids_arr = make_string_array(env, title_ids);
    jobjectArray kinds_arr = make_string_array(env, kinds);
    jobjectArray vers_arr = make_string_array(env, versions);
    jobjectArray conts_arr = make_string_array(env, containers);
    jbooleanArray dec_arr = make_bool_array(env, decrypted);
    jbooleanArray twl_arr = make_bool_array(env, is_twls);
    if (!names_arr || !sizes_arr || !offsets_arr || !tids_arr || !kinds_arr
        || !vers_arr || !conts_arr || !dec_arr || !twl_arr) {
        if (names_arr) env->DeleteLocalRef(names_arr);
        if (sizes_arr) env->DeleteLocalRef(sizes_arr);
        if (offsets_arr) env->DeleteLocalRef(offsets_arr);
        if (tids_arr) env->DeleteLocalRef(tids_arr);
        if (kinds_arr) env->DeleteLocalRef(kinds_arr);
        if (vers_arr) env->DeleteLocalRef(vers_arr);
        if (conts_arr) env->DeleteLocalRef(conts_arr);
        if (dec_arr) env->DeleteLocalRef(dec_arr);
        if (twl_arr) env->DeleteLocalRef(twl_arr);
        return fail();
    }
    bool ok = set_bundle_array_field(env, cls, result, "names",
                                     "[Ljava/lang/String;", names_arr)
           && set_bundle_array_field(env, cls, result, "sizes",
                                     "[J", sizes_arr)
           && set_bundle_array_field(env, cls, result, "offsets",
                                     "[J", offsets_arr)
           && set_bundle_array_field(env, cls, result, "titleIds",
                                     "[Ljava/lang/String;", tids_arr)
           && set_bundle_array_field(env, cls, result, "kinds",
                                     "[Ljava/lang/String;", kinds_arr)
           && set_bundle_array_field(env, cls, result, "versions",
                                     "[Ljava/lang/String;", vers_arr)
           && set_bundle_array_field(env, cls, result, "containers",
                                     "[Ljava/lang/String;", conts_arr)
           && set_bundle_array_field(env, cls, result, "decrypted",
                                     "[Z", dec_arr)
           && set_bundle_array_field(env, cls, result, "isTwls",
                                     "[Z", twl_arr);
    env->DeleteLocalRef(names_arr);
    env->DeleteLocalRef(sizes_arr);
    env->DeleteLocalRef(offsets_arr);
    env->DeleteLocalRef(tids_arr);
    env->DeleteLocalRef(kinds_arr);
    env->DeleteLocalRef(vers_arr);
    env->DeleteLocalRef(conts_arr);
    env->DeleteLocalRef(dec_arr);
    env->DeleteLocalRef(twl_arr);
    env->DeleteLocalRef(cls);
    if (!ok) {
        env->DeleteLocalRef(result);
        return nullptr;
    }
    return result;
}

} // namespace

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeListBundle(JNIEnv *env,
                                                  jobject /*thiz*/,
                                                  jint inFd,
                                                  jobject jListCancel) {
    /* A bad_alloc escaping across JNI aborts the process: the
     * lister's allocations (entries, names, the JNI arrays) are
     * the ones a crafted bundle can inflate, so the walk runs
     * under catch(...) and settles as the IO error it is (the
     * caller renders a null result the same way). */
    try {
        return list_bundle_result(env, inFd, jListCancel);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        jclass cls = nullptr;
        jobject result = make_bundle_result(
            env, "io/github/cia3ds/jni/Cia3ds$BundleListResult", cls);
        if (!result) return nullptr;
        if (!set_bundle_int_field(env, cls, result, "error", "I",
                                  BUNDLE_IO_ERROR)) {
            env->DeleteLocalRef(cls);
            env->DeleteLocalRef(result);
            return nullptr;
        }
        env->DeleteLocalRef(cls);
        return result;
    }
}

/* First-header bundle test on a file prefix (see
 * bundle_parse_header): lets the incoming-VIEW probe tell a
 * (possibly renamed) bundle from a ROM by its leading tar block
 * alone, without listing -- and sniffing enrichment for -- the
 * whole archive the Pack tab then lists exactly once. An end
 * record (an empty archive) reads as not a bundle, matching the
 * lister's empty-list verdict. */
static jboolean bundle_prefix_impl(JNIEnv *env, jobject /*thiz*/,
                                   jbyteArray jPrefix) {
    ByteArrayGuard prefix(env, jPrefix);
    if (!prefix.ok() || prefix.len < 512) return JNI_FALSE;
    BundleListEntry entry;
    bool is_end = false;
    if (!bundle_parse_header((const uint8_t *)prefix.bytes, entry, is_end)) {
        return JNI_FALSE;
    }
    return is_end ? JNI_FALSE : JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeIsBundlePrefix(JNIEnv *env,
                                                     jobject thiz,
                                                     jbyteArray jPrefix) {
    try {
        return bundle_prefix_impl(env, thiz, jPrefix);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeIsBundlePrefix: exception escaped");
        return JNI_FALSE;
    }
}

static jint unpack_entry_impl(
    JNIEnv *env, jobject /*thiz*/, jint inFd, jint outFd,
    jlong offset, jlong size, jobject progressCallback,
    jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    CopyOutcome out;
    struct stat st;
    if (inFd < 0 || outFd < 0 || offset < 0 || size < 0
        || fstat(inFd, &st) != 0 || !S_ISREG(st.st_mode)) {
        out.error = inFd >= 0 && outFd >= 0 ? EINVAL : EBADF;
        out.phase = CopyPhase::Read;
        emit_copy_error(sink, "unpack entry", out, true);
        return BUNDLE_IO_ERROR;
    }
    uint64_t file_size = (uint64_t)st.st_size;
    uint64_t uoffset = (uint64_t)offset;
    uint64_t usize = (uint64_t)size;
    if (uoffset > file_size || usize > file_size - uoffset) {
        sink.emitf("ERR: unpack: entry runs past the end of the file "
                   "(offset %lld + %lld bytes in a %lld-byte bundle).",
                   (long long)offset, (long long)size,
                   (long long)file_size);
        return BUNDLE_OUT_OF_BOUNDS;
    }

    out.total = usize;
    CopyOptions opts;
    opts.cancelled = [&]() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };
    opts.progress = [&](int pct) { progress.post(pct, ""); };

    if (!copy_range_to_fd(inFd, uoffset, usize, outFd, out, opts)) {
        if (out.cancelled) {
            sink.emit("Cancelled by user.");
            return BUNDLE_CANCELLED;
        }
        emit_copy_error(sink, "unpack entry", out, true);
        return BUNDLE_IO_ERROR;
    }
    if (!copy_flush_fd(outFd, out)) {
        emit_copy_error(sink, "unpack entry", out, true);
        return BUNDLE_IO_ERROR;
    }
    sink.emitf("unpack: %lld bytes from offset %lld",
               (long long)size, (long long)offset);
    progress.post(100, "");
    return BUNDLE_OK;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeUnpackEntry(
    JNIEnv *env, jobject thiz, jint inFd, jint outFd,
    jlong offset, jlong size, jobject progressCallback,
    jobject logCallback) {
    try {
        return unpack_entry_impl(env, thiz, inFd, outFd, offset, size,
                                 progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "nativeUnpackEntry: exception escaped");
        return BUNDLE_IO_ERROR;
    }
}
