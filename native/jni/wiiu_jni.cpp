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

#include <deque>
#include <mutex>
#include <string>
#include <vector>

#include "../wiiu/wiiu_folders.h"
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

void clearJniException(JNIEnv *env) {
    if (env->ExceptionCheck()) env->ExceptionClear();
}

/* The Kotlin WiiuFolderAccess callback surface (proguard-kept in
 * app/proguard-rules.pro): native calls these methods on the
 * caller's access object, one file at a time. Every call is
 * exception-checked and cleared: a throwing provider reads as
 * -1 / empty, never as a pending exception crossing into further
 * JNI work. Implementations must be thread-safe (they run on the
 * native job thread) and must return detached fds that native
 * closes. */
struct FolderAccessAdapter {
    JNIEnv *env = nullptr;
    jobject access = nullptr; /* local ref owned by the JNI frame */
    jmethodID openContent = nullptr;
    jmethodID openFile = nullptr;
    jmethodID fileCount = nullptr;
    jmethodID filePath = nullptr;
    jmethodID fileSize = nullptr;

    bool usable() const {
        return access && openContent && openFile && fileCount && filePath &&
               fileSize;
    }

    int callOpenContent(uint32_t contentId) {
        if (!usable()) return -1;
        jint r = env->CallIntMethod(access, openContent, (jint)contentId);
        clearJniException(env);
        return (int)r;
    }
    int callOpenFile(int index) {
        if (!usable()) return -1;
        jint r = env->CallIntMethod(access, openFile, index);
        clearJniException(env);
        return (int)r;
    }
    int callFileCount() {
        if (!usable()) return 0;
        jint r = env->CallIntMethod(access, fileCount);
        clearJniException(env);
        return (int)r;
    }
    std::string callFilePath(int index) {
        if (!usable()) return "";
        jstring s = (jstring)env->CallObjectMethod(access, filePath, index);
        clearJniException(env);
        if (!s) return "";
        const char *u = env->GetStringUTFChars(s, nullptr);
        clearJniException(env);
        std::string out = u ? u : "";
        if (u) env->ReleaseStringUTFChars(s, u);
        env->DeleteLocalRef(s);
        return out;
    }
    int64_t callFileSize(int index) {
        if (!usable()) return -1;
        jlong r = env->CallLongMethod(access, fileSize, index);
        clearJniException(env);
        return (int64_t)r;
    }
};

bool initFolderAdapter(JNIEnv *env, jobject access,
                       FolderAccessAdapter &adapter) {
    adapter.env = env;
    adapter.access = access;
    if (!access) return false;
    jclass cls = env->FindClass("io/github/cia3ds/jni/WiiuFolderAccess");
    if (!cls) {
        clearJniException(env);
        return false;
    }
    adapter.openContent = env->GetMethodID(cls, "openContent", "(I)I");
    adapter.openFile = env->GetMethodID(cls, "openFile", "(I)I");
    adapter.fileCount = env->GetMethodID(cls, "fileCount", "()I");
    adapter.filePath =
        env->GetMethodID(cls, "filePath", "(I)Ljava/lang/String;");
    adapter.fileSize = env->GetMethodID(cls, "fileSize", "(I)J");
    env->DeleteLocalRef(cls);
    clearJniException(env);
    return adapter.usable();
}

bool copyByteArray(JNIEnv *env, jbyteArray array,
                   std::vector<uint8_t> &out) {
    out.clear();
    if (!array) return true;
    jsize n = env->GetArrayLength(array);
    clearJniException(env);
    out.resize((size_t)n);
    if (n > 0) {
        env->GetByteArrayRegion(array, 0, n, (jbyte *)out.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            out.clear();
            return false;
        }
    }
    return true;
}

/* Read one Kotlin WiiuFolderTitle (fields kept by proguard) into
 * the native folder input: the access adapter is primed, the TMD
 * and ticket bytes copied, and for an installed folder the file
 * list enumerated through the callback. The adapter must outlive
 * the title's use; callers keep adapters in a deque. */
bool readFolderTitle(JNIEnv *env, jobject titleObj,
                     FolderAccessAdapter &adapter, WiiuFolderTitle &out) {
    if (!titleObj) return false;
    jclass cls = env->GetObjectClass(titleObj);
    if (!cls) {
        clearJniException(env);
        return false;
    }
    jfieldID fAccess =
        env->GetFieldID(cls, "access",
                        "Lio/github/cia3ds/jni/WiiuFolderAccess;");
    jfieldID fIsNus = env->GetFieldID(cls, "isNus", "Z");
    jfieldID fTmd = env->GetFieldID(cls, "tmd", "[B");
    jfieldID fTicket = env->GetFieldID(cls, "ticket", "[B");
    jfieldID fTitleId = env->GetFieldID(cls, "titleId", "J");
    jfieldID fVersion = env->GetFieldID(cls, "version", "I");
    jfieldID fDirs = env->GetFieldID(cls, "dirs", "[Ljava/lang/String;");
    env->DeleteLocalRef(cls);
    clearJniException(env);
    if (!fAccess || !fIsNus || !fTmd || !fTicket || !fTitleId || !fVersion ||
        !fDirs) {
        return false;
    }
    jobject access = env->GetObjectField(titleObj, fAccess);
    clearJniException(env);
    if (!initFolderAdapter(env, access, adapter)) return false;

    if (env->GetBooleanField(titleObj, fIsNus) == JNI_TRUE) {
        clearJniException(env);
        WiiuNusTitle nus;
        jbyteArray tmd = (jbyteArray)env->GetObjectField(titleObj, fTmd);
        clearJniException(env);
        if (!tmd || !copyByteArray(env, tmd, nus.tmd)) return false;
        jbyteArray ticket =
            (jbyteArray)env->GetObjectField(titleObj, fTicket);
        clearJniException(env);
        if (ticket && !copyByteArray(env, ticket, nus.ticket)) return false;
        FolderAccessAdapter *adapterPtr = &adapter;
        nus.openContent = [adapterPtr](uint32_t contentId) {
            return adapterPtr->callOpenContent(contentId);
        };
        out = std::move(nus);
        return true;
    }

    WiiuPlainTitle plain;
    plain.titleId = (uint64_t)env->GetLongField(titleObj, fTitleId);
    plain.version = (uint32_t)env->GetIntField(titleObj, fVersion);
    clearJniException(env);
    jobjectArray dirs =
        (jobjectArray)env->GetObjectField(titleObj, fDirs);
    clearJniException(env);
    if (dirs) {
        jsize n = env->GetArrayLength(dirs);
        clearJniException(env);
        for (jsize i = 0; i < n; i++) {
            jstring s = (jstring)env->GetObjectArrayElement(dirs, i);
            clearJniException(env);
            if (!s) continue;
            const char *u = env->GetStringUTFChars(s, nullptr);
            clearJniException(env);
            if (u) {
                plain.dirs.push_back(u);
                env->ReleaseStringUTFChars(s, u);
            }
            env->DeleteLocalRef(s);
        }
    }
    int count = adapter.callFileCount();
    if (count > 0) {
        plain.files.reserve((size_t)count);
        for (int i = 0; i < count; i++) {
            WiiuPlainFile file;
            file.path = adapter.callFilePath(i);
            int64_t size = adapter.callFileSize(i);
            file.size = size < 0 ? UINT64_MAX : (uint64_t)size;
            plain.files.push_back(std::move(file));
        }
    }
    FolderAccessAdapter *adapterPtr = &adapter;
    plain.openFile = [adapterPtr](size_t index) {
        return adapterPtr->callOpenFile((int)index);
    };
    out = std::move(plain);
    return true;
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

/* Probe one title folder (NUS or installed) through its
 * WiiuFolderAccess callback. Lock-free like the disc probe: pure
 * reads through the callback, Kotlin clears the cancel flag under
 * nativeJobMutex before calling, and this probe polls it between
 * key trials. */
extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuProbeFolder(
    JNIEnv *env, jobject /*thiz*/, jobject title, jobjectArray candidateKeys,
    jlongArray candidateTitleIds) {
    std::vector<WiiuCandidate> candidates =
        readCandidates(env, candidateKeys, candidateTitleIds);

    std::deque<FolderAccessAdapter> adapters;
    adapters.emplace_back();
    WiiuFolderTitle folderTitle;
    bool ok = readFolderTitle(env, title, adapters.front(), folderTitle);
    if (!ok) {
        wipeCandidates(candidates);
        return makeWiiuResult(env, "", {}, true);
    }

    WiiuEnv wenv;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    WiiuProbeInfo info;
    int rc = wiiuProbeFolder(folderTitle, candidates,
                             wiiuBundledCommonKey(), wenv, info);
    wipeCandidates(candidates);

    if (rc == kWiiuCancelled || info.probeFailed) {
        return makeWiiuResult(env, "", {}, true);
    }
    return makeWiiuResult(env, wiiuProbeText(info), info.icon, false);
}

/* Write one WUA holding every title folder in `titles` (one or
 * many; the multi-title shape is Pack mode's entry point). Same
 * staging, progress, cancel and key-wiping rules as the disc
 * process entry point. */
extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuFoldersToWua(
    JNIEnv *env, jobject /*thiz*/, jint outFd, jobjectArray titles,
    jobjectArray candidateKeys, jlongArray candidateTitleIds,
    jobject progressCallback, jobject logCallback) {
    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    sink.emitf("== cia3ds: process Wii U title folders ==");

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

    int rc = kWiiuNotWiiu;
    std::deque<FolderAccessAdapter> adapters;
    std::vector<WiiuFolderTitle> folderTitles;
    bool ok = titles != nullptr;
    if (ok) {
        jsize n = env->GetArrayLength(titles);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            ok = false;
        } else {
            folderTitles.reserve((size_t)n);
            for (jsize i = 0; i < n && ok; i++) {
                jobject elem = env->GetObjectArrayElement(titles, i);
                clearJniException(env);
                adapters.emplace_back();
                WiiuFolderTitle folderTitle;
                ok = elem && readFolderTitle(env, elem, adapters.back(),
                                             folderTitle);
                if (elem) env->DeleteLocalRef(elem);
                if (ok) folderTitles.push_back(std::move(folderTitle));
            }
            if (folderTitles.empty()) ok = false;
        }
    }
    if (ok) {
        rc = wiiuFoldersToWua((int)outFd, folderTitles, candidates,
                              wiiuBundledCommonKey(), wenv);
    }

    wipeCandidates(candidates);
    return rc;
}
