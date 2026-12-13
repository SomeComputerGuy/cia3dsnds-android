/* SPDX-License-Identifier: GPL-3.0-only */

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
#include <cstring>
#include <functional>
#include <string>
#include <vector>

#include "../wiiu/wiiu_folders.h"
#include "../wiiu/wiiu_wua.h"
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

/* Copy the caller's candidate keys into native memory. The keys
 * arrive as one flat blob (16 bytes per candidate, in list order)
 * plus the parallel title-ID array, so staging is two bulk region
 * reads however many candidates there are (a full key database is
 * ~5,400 rows, probed and again processed). Indices must stay
 * aligned with the caller's lists: a trailing partial key is
 * dropped, and a missing/short title-ID array pads with 0 (no
 * title ID), which can only lose the direct title-key trial,
 * never the common-key one. */
std::vector<WiiuCandidate> readCandidates(JNIEnv *env,
                                          jbyteArray flatKeys,
                                          jlongArray candidateTitleIds) {
    std::vector<WiiuCandidate> candidates;
    if (!flatKeys) return candidates;
    jsize flatLen = env->GetArrayLength(flatKeys);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return candidates;
    }
    jsize n = flatLen / 16;
    jsize tidCount = 0;
    if (candidateTitleIds) {
        tidCount = env->GetArrayLength(candidateTitleIds);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            tidCount = 0;
        }
    }
    /* The flat blob is a copy of every candidate key: it wipes
     * itself on every exit from here, failure or success. */
    WiiuWipedBuffer blob;
    blob.bytes.assign((size_t)flatLen, 0);
    if (flatLen > 0) {
        env->GetByteArrayRegion(flatKeys, 0, flatLen,
                                (jbyte *)blob.bytes.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return candidates;
        }
    }
    std::vector<jlong> tids;
    if (tidCount > 0) {
        tids.assign((size_t)tidCount, 0);
        env->GetLongArrayRegion(candidateTitleIds, 0, tidCount, tids.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            tids.clear();
        }
    }
    candidates.reserve((size_t)n);
    for (jsize i = 0; i < n; i++) {
        WiiuCandidate candidate;
        std::memcpy(candidate.key.data(),
                    blob.bytes.data() + (size_t)i * 16, 16);
        if (i < (jsize)tids.size()) {
            candidate.titleId = (uint64_t)tids[(size_t)i];
        }
        candidates.push_back(candidate);
    }
    return candidates;
}

/* Staged candidate keys wipe on destruction, so an exception
 * escaping an entry's impl (settled by its catch(...) wrapper)
 * still leaves no key copy unwiped in freed memory. */
struct CandidateGuard {
    std::vector<WiiuCandidate> candidates;
    ~CandidateGuard() {
        for (auto &c : candidates) wiiuZeroize(c.key);
    }
    CandidateGuard(const CandidateGuard &) = delete;
    CandidateGuard &operator=(const CandidateGuard &) = delete;
    CandidateGuard() = default;
};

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

/* The one done/total -> percent adapter both process entries
 * share (100 when total is 0 or done reaches it), so the two
 * cannot drift. The reporter must outlive the returned lambda. */
std::function<void(uint64_t, uint64_t, const std::string &)>
makeWiiuProgress(ProgressReporter &progress) {
    return [&progress](uint64_t done, uint64_t total, const std::string &msg) {
        int pct = 100;
        if (total > 0 && done < total) {
            uint64_t q = done / total * 100;
            uint64_t r = done % total;
            pct = (int)(q + r * 100 / total);
            if (pct > 100) pct = 100;
        }
        progress.post(pct, msg);
    };
}

void clearJniException(JNIEnv *env) {
    if (env->ExceptionCheck()) env->ExceptionClear();
}

/* The Kotlin WiiuFolderAccess callback surface (proguard-kept in
 * app/proguard-rules.pro): native calls these methods on the
 * caller's access object, one file at a time. Every call is
 * exception-checked and cleared: a throwing provider reads as
 * -2 (openers) / -1 (counts) with `failed` set, so native maps a
 * provider failure to rc 33 instead of mistaking it for a missing
 * file (-1 / corrupt) or an empty folder; a CancellationException
 * also sets the shared cancel flag so the job stops as cancelled.
 * No pending exception ever crosses into further JNI work.
 * Implementations must be thread-safe (they run on the native job
 * thread) and must return detached fds that native closes. */
bool consumeCallbackException(JNIEnv *env, bool &failed) {
    if (!env->ExceptionCheck()) return false;
    failed = true;
    jobject exc = env->ExceptionOccurred();
    if (exc) {
        for (const char *name : {"kotlinx/coroutines/CancellationException",
                                 "java/util/concurrent/CancellationException"}) {
            jclass cls = env->FindClass(name);
            if (cls) {
                bool isCancel = env->IsInstanceOf(exc, cls) == JNI_TRUE;
                env->DeleteLocalRef(cls);
                if (isCancel) {
                    g_cancel.store(true, std::memory_order_relaxed);
                    break;
                }
            }
        }
        env->DeleteLocalRef(exc);
    }
    env->ExceptionClear();
    return true;
}

struct FolderAccessAdapter {
    JNIEnv *env = nullptr;
    jobject access = nullptr; /* kept alive by the titles array */
    bool failed = false;      /* a callback threw (provider/IO) */
    jmethodID openContent = nullptr;
    jmethodID openH3 = nullptr; /* optional: accesses predating it */
    jmethodID contentOffset = nullptr;
    jmethodID contentSize = nullptr;
    jmethodID h3Offset = nullptr;
    jmethodID h3Size = nullptr;

    jmethodID openFile = nullptr;
    jmethodID fileOffset = nullptr;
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
        if (consumeCallbackException(env, failed)) return -2;
        return (int)r;
    }
    int callOpenH3(uint32_t contentId) {
        if (!openH3) return -1;
        jint r = env->CallIntMethod(access, openH3, (jint)contentId);
        if (consumeCallbackException(env, failed)) return -2;
        return (int)r;
    }
    int64_t callContentOffset(uint32_t contentId) {
        if (!contentOffset) return 0;
        jlong r = env->CallLongMethod(access, contentOffset, (jint)contentId);
        if (consumeCallbackException(env, failed)) return 0;
        return (int64_t)r;
    }
    int64_t callContentSize(uint32_t contentId) {
        if (!contentSize) return -1;
        jlong r = env->CallLongMethod(access, contentSize, (jint)contentId);
        if (consumeCallbackException(env, failed)) return -1;
        return (int64_t)r;
    }
    int64_t callH3Offset(uint32_t contentId) {
        if (!h3Offset) return 0;
        jlong r = env->CallLongMethod(access, h3Offset, (jint)contentId);
        if (consumeCallbackException(env, failed)) return 0;
        return (int64_t)r;
    }
    int64_t callH3Size(uint32_t contentId) {
        if (!h3Size) return -1;
        jlong r = env->CallLongMethod(access, h3Size, (jint)contentId);
        if (consumeCallbackException(env, failed)) return -1;
        return (int64_t)r;
    }
    int64_t callFileOffset(int index) {
        if (!fileOffset) return 0;
        jlong r = env->CallLongMethod(access, fileOffset, index);
        if (consumeCallbackException(env, failed)) return 0;
        return (int64_t)r;
    }
    int callOpenFile(int index) {
        if (!usable()) return -1;
        jint r = env->CallIntMethod(access, openFile, index);
        if (consumeCallbackException(env, failed)) return -2;
        return (int)r;
    }
    int callFileCount() {
        if (!usable()) return 0;
        jint r = env->CallIntMethod(access, fileCount);
        if (consumeCallbackException(env, failed)) return -1;
        return (int)r;
    }
    std::string callFilePath(int index) {
        if (!usable()) return "";
        jstring s = (jstring)env->CallObjectMethod(access, filePath, index);
        consumeCallbackException(env, failed);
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
        consumeCallbackException(env, failed);
        return (int64_t)r;
    }
};

bool initFolderAdapter(JNIEnv *env, jobject access,
                       FolderAccessAdapter &adapter) {
    adapter.env = env;
    adapter.access = access;
    if (!access) return false;
    /* Method IDs are looked up on the object's own class, the
     * pattern progress_reporter/log_sink in jni_util.h use for
     * every other callback: the concrete class is what Call*
     * Method dispatches on, and it is the class proguard keeps. */
    jclass cls = env->GetObjectClass(access);
    if (!cls) {
        clearJniException(env);
        return false;
    }
    adapter.openContent = env->GetMethodID(cls, "openContent", "(I)I");
    adapter.openH3 = env->GetMethodID(cls, "openH3", "(I)I");
    adapter.contentOffset =
        env->GetMethodID(cls, "contentOffset", "(I)J");
    adapter.contentSize = env->GetMethodID(cls, "contentSize", "(I)J");
    adapter.h3Offset = env->GetMethodID(cls, "h3Offset", "(I)J");
    adapter.h3Size = env->GetMethodID(cls, "h3Size", "(I)J");
    clearJniException(env);
    adapter.openFile = env->GetMethodID(cls, "openFile", "(I)I");
    adapter.fileOffset = env->GetMethodID(cls, "fileOffset", "(I)J");
    clearJniException(env);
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
    bool adapterOk = initFolderAdapter(env, access, adapter);
    /* The access object stays reachable through the title (itself
     * held by the caller's titles array), so this local ref can go
     * once the adapter has it: keeping one ref per title in the
     * local table is what overflows it on multi-title calls. */
    if (access) env->DeleteLocalRef(access);
    if (!adapterOk) return false;

    if (env->GetBooleanField(titleObj, fIsNus) == JNI_TRUE) {
        clearJniException(env);
        WiiuNusTitle nus;
        jbyteArray tmd = (jbyteArray)env->GetObjectField(titleObj, fTmd);
        clearJniException(env);
        bool tmdOk = tmd && copyByteArray(env, tmd, nus.tmd);
        if (tmd) env->DeleteLocalRef(tmd);
        if (!tmdOk) return false;
        jbyteArray ticket =
            (jbyteArray)env->GetObjectField(titleObj, fTicket);
        clearJniException(env);
        bool ticketOk = !ticket || copyByteArray(env, ticket, nus.ticket);
        if (ticket) env->DeleteLocalRef(ticket);
        if (!ticketOk) return false;
        FolderAccessAdapter *adapterPtr = &adapter;
        nus.openContent = [adapterPtr](uint32_t contentId) {
            return adapterPtr->callOpenContent(contentId);
        };
        nus.openH3 = [adapterPtr](uint32_t contentId) {
            return adapterPtr->callOpenH3(contentId);
        };
        nus.contentOffset = [adapterPtr](uint32_t contentId) {
            int64_t v = adapterPtr->callContentOffset(contentId);
            return v > 0 ? (uint64_t)v : 0;
        };
        nus.contentSize = [adapterPtr](uint32_t contentId) {
            int64_t v = adapterPtr->callContentSize(contentId);
            return v < 0 ? UINT64_MAX : (uint64_t)v;
        };
        nus.h3Offset = [adapterPtr](uint32_t contentId) {
            int64_t v = adapterPtr->callH3Offset(contentId);
            return v > 0 ? (uint64_t)v : 0;
        };
        nus.h3Size = [adapterPtr](uint32_t contentId) {
            int64_t v = adapterPtr->callH3Size(contentId);
            return v < 0 ? UINT64_MAX : (uint64_t)v;
        };
        out = std::move(nus);
        return true;
    }

    WiiuPlainTitle plain;
    plain.titleId = (uint64_t)env->GetLongField(titleObj, fTitleId);
    plain.version = (int32_t)env->GetIntField(titleObj, fVersion);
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
        env->DeleteLocalRef(dirs);
    }
    int count = adapter.callFileCount();
    /* -1 is the adapter's provider-failure signal, distinct from
     * a folder that genuinely listed no files (0). */
    if (count < 0) return false;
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
    plain.fileOffset = [adapterPtr](size_t index) {
        int64_t v = adapterPtr->callFileOffset((int)index);
        return v > 0 ? (uint64_t)v : 0;
    };
    out = std::move(plain);
    return true;
}

} // namespace

/* The failed WiiuProbeResult a probe/list escape settles as,
 * built under its own catch(...): null only if even this fails
 * (Kotlin reads null as the same failure). */
jobject probe_failed_result(JNIEnv *env) {
    try {
        return makeWiiuResult(env, "", {}, true);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
}

/* The entry bodies above, factored out of their JNI entries so
 * each entry can run under catch(...): an exception escaping
 * across JNI (a bad_alloc from a header-sized copy buffer, the
 * ZArchive reader's name-table resizes) aborts the process, so
 * the thin entries settle any escape as their ordinary failure
 * result instead (33 for process entries, a failed probe result
 * for probes/list, null for unwrap) -- the shape cia3ds_jni.cpp
 * and archive_jni.cpp already use. CandidateGuard above wipes
 * staged keys on the escape path. */
static jobject wiiu_probe_impl(
    JNIEnv *env, jobject thiz, jint inFd, jbyteArray candidateKeys,
    jlongArray candidateTitleIds) {
    /* Pure pread probing (headers, SI files, FSTs, two meta files):
     * touches none of the shared job state, so it stays lock-free
     * like nativeNdsInfo's regular-file sniff. Kotlin clears the
     * cancel flag under nativeJobMutex before calling, the one
     * cancel rule every entry point follows; this probe polls it
     * between key trials and returns a failed result when aborted. */
    CandidateGuard guard;
    guard.candidates = readCandidates(env, candidateKeys, candidateTitleIds);

    WiiuEnv wenv;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    WiiuProbeInfo info;
    int rc = wiiuProbe((int)inFd, guard.candidates, wiiuBundledCommonKey(), wenv,
                       info);

    if (rc == kWiiuCancelled || info.probeFailed) {
        return makeWiiuResult(env, "", {}, true);
    }
    return makeWiiuResult(env, wiiuProbeText(info), info.icon, false);
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuProbe(
    JNIEnv *env, jobject thiz, jint inFd, jbyteArray candidateKeys,
    jlongArray candidateTitleIds) {
    try {
        return wiiu_probe_impl(env, thiz, inFd, candidateKeys, candidateTitleIds);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return probe_failed_result(env);
    }
}


static jint wiiu_process_impl(
    JNIEnv *env, jobject thiz, jint inFd, jint outFd, jint op,
    jbyteArray candidateKeys, jlongArray candidateTitleIds,
    jobject progressCallback, jobject logCallback) {
    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    sink.emitf("== cia3ds: process Wii U (op=%d) ==", (int)op);

    CandidateGuard guard;
    guard.candidates = readCandidates(env, candidateKeys, candidateTitleIds);

    WiiuEnv wenv;
    wenv.log = &sink;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };
    wenv.progress = makeWiiuProgress(progress);

    /* The entry point never clears g_cancel itself: Kotlin clears
     * it in runNative under nativeJobMutex immediately before this
     * call, so a stop pressed while queued on the lock survives. */
    int rc = wiiuProcess((int)inFd, (int)outFd, (int)op, guard.candidates,
                         wiiuBundledCommonKey(), wenv);

    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuProcess(
    JNIEnv *env, jobject thiz, jint inFd, jint outFd, jint op,
    jbyteArray candidateKeys, jlongArray candidateTitleIds,
    jobject progressCallback, jobject logCallback) {
    try {
        return wiiu_process_impl(env, thiz, inFd, outFd, op, candidateKeys, candidateTitleIds, progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 33;
    }
}


/* Unwrap one ticket's title key under the bundled common key (the
 * vault importer's per-ticket step, the same AES-128-CBC unwrap the
 * disc matching runs): the caller hands over the ticket's encrypted
 * title key (16 bytes) and title ID (8 bytes, big-endian), and gets
 * the decrypted title key back. Null on any malformed input. The
 * bundled key itself never leaves native. */
static jbyteArray wiiu_unwrap_ticket_key_impl(
    JNIEnv *env, jobject thiz, jbyteArray encryptedKey,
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

extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuUnwrapTicketKey(
    JNIEnv *env, jobject thiz, jbyteArray encryptedKey,
    jbyteArray titleId) {
    try {
        return wiiu_unwrap_ticket_key_impl(env, thiz, encryptedKey, titleId);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
}


/* Probe one title folder (NUS or installed) through its
 * WiiuFolderAccess callback. Lock-free like the disc probe: pure
 * reads through the callback, Kotlin clears the cancel flag under
 * nativeJobMutex before calling, and this probe polls it between
 * key trials. */
static jobject wiiu_probe_folder_impl(
    JNIEnv *env, jobject thiz, jobject title, jbyteArray candidateKeys,
    jlongArray candidateTitleIds) {
    CandidateGuard guard;
    guard.candidates = readCandidates(env, candidateKeys, candidateTitleIds);

    std::deque<FolderAccessAdapter> adapters;
    adapters.emplace_back();
    WiiuFolderTitle folderTitle;
    bool ok = readFolderTitle(env, title, adapters.front(), folderTitle);
    if (!ok) {
            return makeWiiuResult(env, "", {}, true);
    }

    WiiuEnv wenv;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    WiiuProbeInfo info;
    int rc = wiiuProbeFolder(folderTitle, guard.candidates,
                             wiiuBundledCommonKey(), wenv, info);

    if (rc == kWiiuCancelled || info.probeFailed) {
        return makeWiiuResult(env, "", {}, true);
    }
    return makeWiiuResult(env, wiiuProbeText(info), info.icon, false);
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuProbeFolder(
    JNIEnv *env, jobject thiz, jobject title, jbyteArray candidateKeys,
    jlongArray candidateTitleIds) {
    try {
        return wiiu_probe_folder_impl(env, thiz, title, candidateKeys, candidateTitleIds);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return probe_failed_result(env);
    }
}


/* Write one WUA holding every title folder in `titles` (one or
 * many; the multi-title shape is Pack mode's entry point). Same
 * staging, progress, cancel and key-wiping rules as the disc
 * process entry point. */
static jint wiiu_folders_to_wua_impl(
    JNIEnv *env, jobject thiz, jint outFd, jobjectArray titles,
    jbyteArray candidateKeys, jlongArray candidateTitleIds,
    jobject progressCallback, jobject logCallback) {
    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    sink.emitf("== cia3ds: process Wii U title folders ==");

    CandidateGuard guard;
    guard.candidates = readCandidates(env, candidateKeys, candidateTitleIds);

    WiiuEnv wenv;
    wenv.log = &sink;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };
    wenv.progress = makeWiiuProgress(progress);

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
        rc = wiiuFoldersToWua((int)outFd, folderTitles, guard.candidates,
                              wiiuBundledCommonKey(), wenv);
    } else {
        /* A callback that threw while staging (provider failure)
         * is rc 33, not "not a title folder". */
        for (const auto &adapter : adapters) {
            if (adapter.failed) {
                rc = kWiiuIo;
                break;
            }
        }
    }

    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuFoldersToWua(
    JNIEnv *env, jobject thiz, jint outFd, jobjectArray titles,
    jbyteArray candidateKeys, jlongArray candidateTitleIds,
    jobject progressCallback, jobject logCallback) {
    try {
        return wiiu_folders_to_wua_impl(env, thiz, outFd, titles, candidateKeys, candidateTitleIds, progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 33;
    }
}


/* List one .wua's titles (Bundle unpack rows) in the probe's
 * key=value text shape. Lock-free like the probes: pure reads
 * over the input fd, Kotlin clears the cancel flag under
 * nativeJobMutex before calling. A file that is no ZArchive is
 * a settled empty list, never a failure. */
static jobject wiiu_list_wua_impl(JNIEnv *env,
                                                   jobject thiz,
                                                   jint inFd) {
    WiiuEnv wenv;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };
    std::vector<WiiuWuaTitleInfo> titles;
    int rc = wiiuListWua((int)inFd, titles, wenv);
    if (rc == kWiiuNotWiiu) {
        return makeWiiuResult(env, "titles=0\n", {}, false);
    }
    if (rc != 0) {
        return makeWiiuResult(env, "", {}, true);
    }
    std::string text;
    char buf[1024];
    for (size_t i = 0; i < titles.size(); i++) {
        const WiiuWuaTitleInfo &t = titles[i];
        std::snprintf(buf, sizeof(buf),
                      "title.%zu.root=%s\n", i, t.root.c_str());
        text += buf;
        std::snprintf(buf, sizeof(buf), "title.%zu.titleId=%016llx\n", i,
                      (unsigned long long)t.titleId);
        text += buf;
        std::snprintf(buf, sizeof(buf), "title.%zu.version=%u\n", i,
                      t.version);
        text += buf;
        std::snprintf(buf, sizeof(buf), "title.%zu.name=%s\n", i,
                      t.name.c_str());
        text += buf;
        std::snprintf(buf, sizeof(buf), "title.%zu.shortName=%s\n", i,
                      t.shortName.c_str());
        text += buf;
        std::snprintf(buf, sizeof(buf), "title.%zu.dataBytes=%llu\n", i,
                      (unsigned long long)t.dataBytes);
        text += buf;
        std::snprintf(buf, sizeof(buf), "title.%zu.fileCount=%u\n", i,
                      t.fileCount);
        text += buf;
        if (t.hasAppTitleId) {
            std::snprintf(buf, sizeof(buf),
                          "title.%zu.appTitleId=%016llx\n", i,
                          (unsigned long long)t.appTitleId);
            text += buf;
        }
        if (t.hasAppVersion) {
            std::snprintf(buf, sizeof(buf), "title.%zu.appVersion=%u\n", i,
                          t.appVersion);
            text += buf;
        }
    }
    return makeWiiuResult(env, text, {}, false);
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuListWua(JNIEnv *env,
                                                   jobject thiz,
                                                   jint inFd) {
    try {
        return wiiu_list_wua_impl(env, thiz, inFd);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return probe_failed_result(env);
    }
}


/* Write one .wua holding every source in `sources` (disc, folder
 * and single-title .wua sources mixed, in list order): the
 * Bundle job's one engine call. Same staging/progress/cancel and
 * key-wiping rules as the folders entry point; source fds stay
 * the caller's (native never closes them). */
static jint wiiu_bundle_to_wua_impl(
    JNIEnv *env, jobject thiz, jint outFd, jobjectArray sources,
    jbyteArray candidateKeys, jlongArray candidateTitleIds,
    jobject progressCallback, jobject logCallback) {
    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    sink.emitf("== cia3ds: process Wii U bundle ==");

    CandidateGuard guard;
    guard.candidates = readCandidates(env, candidateKeys, candidateTitleIds);

    WiiuEnv wenv;
    wenv.log = &sink;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };
    wenv.progress = makeWiiuProgress(progress);

    int rc = kWiiuNotWiiu;
    std::deque<FolderAccessAdapter> adapters;
    std::vector<WiiuTitleSource> titleSources;
    bool ok = sources != nullptr;
    if (ok) {
        jsize n = env->GetArrayLength(sources);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            ok = false;
        } else {
            /* WiiuBundleSource field IDs, looked up once on the
             * concrete class (proguard-kept). */
            jfieldID fKind = nullptr;
            jfieldID fFd = nullptr;
            jfieldID fFolder = nullptr;
            titleSources.reserve((size_t)n);
            for (jsize i = 0; i < n && ok; i++) {
                jobject elem = env->GetObjectArrayElement(sources, i);
                clearJniException(env);
                if (!elem) {
                    ok = false;
                    break;
                }
                if (!fKind) {
                    jclass cls = env->GetObjectClass(elem);
                    if (cls) {
                        fKind = env->GetFieldID(cls, "kind", "I");
                        fFd = env->GetFieldID(cls, "fd", "I");
                        fFolder = env->GetFieldID(
                            cls, "folder",
                            "Lio/github/cia3ds/jni/WiiuFolderTitle;");
                        env->DeleteLocalRef(cls);
                    }
                    clearJniException(env);
                    ok = fKind && fFd && fFolder;
                    if (!ok) {
                        env->DeleteLocalRef(elem);
                        break;
                    }
                }
                jint kind = env->GetIntField(elem, fKind);
                jint fd = env->GetIntField(elem, fFd);
                jobject folderObj = env->GetObjectField(elem, fFolder);
                clearJniException(env);
                if (kind == 0) {
                    titleSources.push_back(WiiuDiscTitle{(int)fd});
                } else if (kind == 2) {
                    titleSources.push_back(WiiuWuaTitle{(int)fd});
                } else if (kind == 1 && folderObj) {
                    adapters.emplace_back();
                    WiiuFolderTitle folderTitle;
                    ok = readFolderTitle(env, folderObj, adapters.back(),
                                         folderTitle);
                    if (ok) {
                        titleSources.push_back(std::move(folderTitle));
                    }
                } else {
                    ok = false;
                }
                if (folderObj) env->DeleteLocalRef(folderObj);
                env->DeleteLocalRef(elem);
            }
            if (titleSources.empty()) ok = false;
        }
    }
    if (ok) {
        rc = wiiuBundleToWua((int)outFd, titleSources, guard.candidates,
                             wiiuBundledCommonKey(), wenv);
    } else {
        for (const auto &adapter : adapters) {
            if (adapter.failed) {
                rc = kWiiuIo;
                break;
            }
        }
    }

    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuBundleToWua(
    JNIEnv *env, jobject thiz, jint outFd, jobjectArray sources,
    jbyteArray candidateKeys, jlongArray candidateTitleIds,
    jobject progressCallback, jobject logCallback) {
    try {
        return wiiu_bundle_to_wua_impl(env, thiz, outFd, sources, candidateKeys, candidateTitleIds, progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 33;
    }
}


/* Unpack one .wua title into its own single-title .wua. Same
 * staging rules as the disc process entry point. */
static jint wiiu_unpack_wua_impl(
    JNIEnv *env, jobject thiz, jint inFd, jint outFd, jstring root,
    jobject progressCallback, jobject logCallback) {
    std::lock_guard<std::mutex> lock(g_process_mutex);

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);
    sink.emitf("== cia3ds: unpack Wii U title ==");

    std::string rootText;
    if (root) {
        const char *u = env->GetStringUTFChars(root, nullptr);
        clearJniException(env);
        if (u) {
            rootText = u;
            env->ReleaseStringUTFChars(root, u);
        }
    }

    WiiuEnv wenv;
    wenv.log = &sink;
    wenv.cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };
    wenv.progress = makeWiiuProgress(progress);

    int rc = wiiuUnpackWuaTitle((int)inFd, (int)outFd, rootText, wenv);
    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeWiiuUnpackWua(
    JNIEnv *env, jobject thiz, jint inFd, jint outFd, jstring root,
    jobject progressCallback, jobject logCallback) {
    try {
        return wiiu_unpack_wua_impl(env, thiz, inFd, outFd, root, progressCallback, logCallback);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 33;
    }
}

