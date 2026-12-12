/* JNI surface for Wii U disc images. The transforms live in
 * native/wiiu/; this file is the staging/progress/log plumbing
 * around them, mirroring nds_jni.cpp. Return codes are
 * RESEARCH.md 6.1's (30 not a Wii U image, 31 disc key, 32 no title
 * key, 33 I/O, 34 corrupt, 35 output not seekable, 13 cancelled).
 * Candidate key bytes are copied out of the Java arrays together
 * with their parallel title IDs, used by the shared matching in
 * wiiu_ops.cpp (the same matching the probe runs), and wiped; they
 * never appear in a log line. */

#include <jni.h>

#include <mutex>
#include <string>
#include <vector>

#include "../wiiu/wiiu_ops.h"
#include "cancel_flag.h"
#include "jni_util.h"

namespace {

bool readKey(JNIEnv *env, jbyteArray array, WiiuKey &out) {
    if (!array) return false;
    jsize n = env->GetArrayLength(array);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    if (n != 16) return false;
    env->GetByteArrayRegion(array, 0, n, (jbyte *)out.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        wiiuZeroize(out);
        return false;
    }
    return true;
}

/* Copy the caller's candidate keys and their parallel title IDs
 * into native memory. Indices must stay aligned with the caller's
 * lists: a malformed key entry becomes a zero key that simply never
 * matches, and a missing/short title-ID array pads with 0 (no
 * title ID), which can only lose the direct title-key trial, never
 * the common-key one. */
std::vector<WiiuCandidate> readCandidates(JNIEnv *env,
                                          jobjectArray candidateKeys,
                                          jlongArray candidateTitleIds) {
    std::vector<WiiuCandidate> candidates;
    if (!candidateKeys) return candidates;
    jsize n = env->GetArrayLength(candidateKeys);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return candidates;
    }
    jsize tidCount = 0;
    if (candidateTitleIds) {
        tidCount = env->GetArrayLength(candidateTitleIds);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            tidCount = 0;
        }
    }
    candidates.reserve((size_t)n);
    for (jsize i = 0; i < n; i++) {
        jobject elem = env->GetObjectArrayElement(candidateKeys, i);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            break;
        }
        WiiuCandidate candidate;
        if (elem && readKey(env, (jbyteArray)elem, candidate.key)) {
            /* keep the key as read */
        } else {
            wiiuZeroize(candidate.key);
        }
        if (elem) env->DeleteLocalRef(elem);
        if (i < tidCount) {
            jlong tid = 0;
            env->GetLongArrayRegion(candidateTitleIds, i, 1, &tid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            } else {
                candidate.titleId = (uint64_t)tid;
            }
        }
        candidates.push_back(candidate);
    }
    return candidates;
}

void wipeCandidates(std::vector<WiiuCandidate> &candidates) {
    for (auto &c : candidates) wiiuZeroize(c.key);
    candidates.clear();
}

jobject makeWiiuResult(JNIEnv *env, const std::string &text,
                       const std::vector<uint8_t> &icon, bool failed) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/Cia3ds$WiiuProbeResult");
    if (!cls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    if (!ctor) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    jobject obj = env->NewObject(cls, ctor);
    env->DeleteLocalRef(cls);
    if (!obj || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jclass objCls = env->GetObjectClass(obj);
    jfieldID fText = env->GetFieldID(objCls, "text", "Ljava/lang/String;");
    jfieldID fIcon = env->GetFieldID(objCls, "icon", "[B");
    jfieldID fFailed = env->GetFieldID(objCls, "failed", "Z");
    env->DeleteLocalRef(objCls);
    if (!fText || !fIcon || !fFailed) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(obj);
        return nullptr;
    }
    jstring jtext = env->NewStringUTF(text.c_str());
    if (!jtext) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(obj);
        return nullptr;
    }
    env->SetObjectField(obj, fText, jtext);
    env->DeleteLocalRef(jtext);
    if (!icon.empty()) {
        jbyteArray jicon = env->NewByteArray((jsize)icon.size());
        if (jicon) {
            env->SetByteArrayRegion(jicon, 0, (jsize)icon.size(),
                                    (const jbyte *)icon.data());
            env->SetObjectField(obj, fIcon, jicon);
            env->DeleteLocalRef(jicon);
        }
    }
    env->SetBooleanField(obj, fFailed, failed ? JNI_TRUE : JNI_FALSE);
    if (env->ExceptionCheck()) env->ExceptionClear();
    return obj;
}

} // namespace

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuProbe(
    JNIEnv *env, jobject /*thiz*/, jint inFd, jobjectArray candidateKeys,
    jlongArray candidateTitleIds) {
    /* Pure pread probing (headers, SI files, FSTs, two meta files):
     * touches none of the shared job state, so it stays lock-free
     * like nativeNdsInfo's regular-file sniff. Kotlin clears the
     * cancel flag under nativeJobMutex before calling, the one
     * cancel rule every entry point follows; this probe polls it
     * between key trials and returns a failed result when aborted. */
    std::vector<WiiuCandidate> candidates =
        readCandidates(env, candidateKeys, candidateTitleIds);

    WiiuEnv wenv;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    WiiuProbeInfo info;
    int rc = wiiuProbe((int)inFd, candidates, wiiuBundledCommonKey(), wenv,
                       info);
    wipeCandidates(candidates);

    if (rc == kWiiuCancelled || info.probeFailed) {
        return makeWiiuResult(env, "", {}, true);
    }
    return makeWiiuResult(env, wiiuProbeText(info), info.icon, false);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuProcess(
    JNIEnv *env, jobject /*thiz*/, jint inFd, jint outFd, jint op,
    jobjectArray candidateKeys, jlongArray candidateTitleIds,
    jobject progressCallback, jobject logCallback) {
    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    sink.emitf("== cia3ds: process Wii U (op=%d) ==", (int)op);

    std::vector<WiiuCandidate> candidates =
        readCandidates(env, candidateKeys, candidateTitleIds);

    WiiuEnv wenv;
    wenv.log = &sink;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };
    wenv.progress = [&](uint64_t done, uint64_t total, const std::string &msg) {
        int pct = 100;
        if (total > 0 && done < total) {
            uint64_t q = done / total * 100;
            uint64_t r = done % total;
            pct = (int)(q + r * 100 / total);
            if (pct > 100) pct = 100;
        }
        progress.post(pct, msg);
    };

    /* The entry point never clears g_cancel itself: Kotlin clears
     * it in runNative under nativeJobMutex immediately before this
     * call, so a stop pressed while queued on the lock survives. */
    int rc = wiiuProcess((int)inFd, (int)outFd, (int)op, candidates,
                         wiiuBundledCommonKey(), wenv);

    wipeCandidates(candidates);
    return rc;
}

/* Unwrap one ticket's title key under the bundled common key (the
 * vault importer's per-ticket step, the same AES-128-CBC unwrap the
 * disc matching runs): the caller hands over the ticket's encrypted
 * title key (16 bytes) and title ID (8 bytes, big-endian), and gets
 * the decrypted title key back. Null on any malformed input. The
 * bundled key itself never leaves native. */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuUnwrapTicketKey(
    JNIEnv *env, jobject /*thiz*/, jbyteArray encryptedKey,
    jbyteArray titleId) {
    WiiuTicket ticket{};
    WiiuKey enc{};
    uint8_t tid[8] = {};
    if (!readKey(env, encryptedKey, enc)) return nullptr;
    if (!titleId || env->GetArrayLength(titleId) != 8) {
        wiiuZeroize(enc);
        return nullptr;
    }
    env->GetByteArrayRegion(titleId, 0, 8, (jbyte *)tid);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        wiiuZeroize(enc);
        return nullptr;
    }
    for (int i = 0; i < 8; i++) {
        ticket.titleId = (ticket.titleId << 8) | tid[i];
    }
    for (int i = 0; i < 16; i++) ticket.encryptedTitleKey[i] = enc[i];
    wiiuZeroize(enc);
    WiiuKey titleKey{};
    wiiuUnwrapTitleKey(ticket, wiiuBundledCommonKey(), titleKey);
    jbyteArray out = env->NewByteArray(16);
    if (out) {
        env->SetByteArrayRegion(out, 0, 16, (const jbyte *)titleKey.data());
    }
    wiiuZeroize(titleKey);
    return out;
}
