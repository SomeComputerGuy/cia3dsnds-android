/* JNI surface for Wii U disc images. The transforms live in
 * native/wiiu/; this file is the staging/progress/log plumbing
 * around them, mirroring nds_jni.cpp. Return codes are
 * RESEARCH.md 6.1's (30 not a Wii U image, 31 disc key, 32 common
 * key, 33 I/O, 34 corrupt, 35 output not seekable, 13 cancelled).
 * Key bytes are copied out of the Java arrays, used, and wiped;
 * they never appear in a log line. */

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
    JNIEnv *env, jobject /*thiz*/, jint inFd, jobjectArray candidateKeys) {
    /* Pure pread probing (headers, SI files, FSTs, two meta files):
     * touches none of the shared job state, so it stays lock-free
     * like nativeNdsInfo's regular-file sniff. Kotlin clears the
     * cancel flag under nativeJobMutex before calling, the one
     * cancel rule every entry point follows; this probe polls it
     * between key trials and returns a failed result when aborted. */
    std::vector<WiiuKey> candidates;
    if (candidateKeys) {
        jsize n = env->GetArrayLength(candidateKeys);
        if (!env->ExceptionCheck()) {
            candidates.reserve((size_t)n);
            for (jsize i = 0; i < n; i++) {
                jobject elem = env->GetObjectArrayElement(candidateKeys, i);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    break;
                }
                WiiuKey key{};
                if (elem && readKey(env, (jbyteArray)elem, key)) {
                    candidates.push_back(key);
                } else {
                    wiiuZeroize(key);
                }
                if (elem) env->DeleteLocalRef(elem);
                /* Indices must stay aligned with the caller's list:
                 * a malformed entry becomes a zero key that simply
                 * never matches, provided below by padding. */
                if (candidates.size() < (size_t)i + 1) {
                    candidates.push_back(WiiuKey{});
                }
            }
        } else {
            env->ExceptionClear();
        }
    }

    WiiuEnv wenv;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    WiiuProbeInfo info;
    int rc = wiiuProbe((int)inFd, candidates, wenv, info);
    for (auto &k : candidates) wiiuZeroize(k);
    candidates.clear();

    if (rc == kWiiuCancelled || info.probeFailed) {
        return makeWiiuResult(env, "", {}, true);
    }
    return makeWiiuResult(env, wiiuProbeText(info), info.icon, false);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuProcess(
    JNIEnv *env, jobject /*thiz*/, jint inFd, jint outFd, jint op,
    jbyteArray discKeyArr, jbyteArray commonKeyArr,
    jobject progressCallback, jobject logCallback) {
    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    sink.emitf("== cia3ds: process Wii U (op=%d) ==", (int)op);

    WiiuKey discKey{};
    WiiuKey commonKey{};
    const WiiuKey *discKeyPtr = nullptr;
    const WiiuKey *commonKeyPtr = nullptr;
    if (discKeyArr && readKey(env, discKeyArr, discKey)) discKeyPtr = &discKey;
    if (commonKeyArr && readKey(env, commonKeyArr, commonKey)) {
        commonKeyPtr = &commonKey;
    }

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
    int rc = wiiuProcess((int)inFd, (int)outFd, (int)op, discKeyPtr,
                         commonKeyPtr, wenv);

    wiiuZeroize(discKey);
    wiiuZeroize(commonKey);
    return rc;
}
