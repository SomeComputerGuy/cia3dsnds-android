// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>

#include <cstdint>
#include <string>
#include <vector>

#include "archive_core.h"
#include "jni_util.h"

/* JNI glue for ArchiveNative: all archive work is in archive_core;
 * this marshals results and the callback. Names and prefixes cross
 * as byte arrays (never NewStringUTF on archive bytes); error text
 * is made plain ASCII for the log. Exceptions from callback
 * methods become CANCELLED/IO_ERROR and are cleared, so the call
 * site sees a result, never a stray throw. A C++ exception out of
 * the core (a bad_alloc from its entry vectors or name copies on a
 * crafted archive) is caught the same way, marshalling included:
 * the whole entry runs under catch(...) and settles as an
 * IO_ERROR result (null only if even that fails, which Kotlin
 * maps to Unreadable), so an exception escaping a JNI entry point
 * never aborts the process. A null callback (the
 * Kotlin declarations are non-null, but JNI can be reached without
 * Kotlin) answers IO_ERROR without touching the archive. */

/* The decoder memory limit the vendored libarchive patches read
 * (archive_config.h): the plain RAM-based default from
 * archive_core (RAM/4, capped at 512 MiB on every ABI and split
 * between the archive operations live at once), computed
 * from the machine on each call. The app sets no other value. */
extern "C" uint64_t cia3ds_archive_memlimit_bytes(void) {
    return archive_default_mem_limit();
}

namespace {

struct JniCallbacks : ArchiveCallbacks {
    JNIEnv *env = nullptr;
    jobject callback = nullptr;
    jmethodID prefixMid = nullptr;
    jmethodID tileMid = nullptr;
    jmethodID entryMid = nullptr;
    jmethodID keepMid = nullptr;
    bool prefixFailed = false;
    bool keepFailed = false;

    int prefixBytesFor(const std::string &name) override;
    std::pair<int64_t, int64_t> tileWindowFor(
        const std::string &name, const std::vector<uint8_t> &prefix) override;
    bool entryHead(const std::string &name,
                   const std::vector<uint8_t> &head,
                   int64_t entryIndex, int64_t entrySize) override;
    bool keepGoing(int64_t bytesDone) override {
        jboolean ok = env->CallBooleanMethod(
            callback, keepMid, (jlong)bytesDone);
        if (env->ExceptionCheck()) { env->ExceptionClear(); keepFailed = true; return false; }
        return ok == JNI_TRUE;
    }
};

/* One byte array from raw bytes, exception cleared on failure
 * (returns nullptr). Empty input is a real empty array. */
jbyteArray byte_array(JNIEnv *env, const uint8_t *data, size_t len) {
    jbyteArray arr = env->NewByteArray((jsize)len);
    if (arr == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    if (len > 0) {
        env->SetByteArrayRegion(arr, 0, (jsize)len, (const jbyte *)data);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(arr);
            env->ExceptionClear();
            return nullptr;
        }
    }
    return arr;
}

int JniCallbacks::prefixBytesFor(const std::string &name) {
    jbyteArray arr =
        byte_array(env, (const uint8_t *)name.data(), name.size());
    if (arr == nullptr) {
        prefixFailed = true;
        return 0;
    }
    jint want = env->CallIntMethod(callback, prefixMid, arr);
    bool failed = env->ExceptionCheck() == JNI_TRUE;
    env->DeleteLocalRef(arr);
    if (failed) {
        env->ExceptionClear();
        prefixFailed = true;
        return 0;
    }
    return (int)want;
}

/* The tile-window ask crosses as a two-int array {offset, length}
 * (jint pair: entry offsets and window lengths are far inside int
 * range, and the core validates the pair before use). A callback
 * failure here only loses the window -- unlike a prefix failure it
 * never refuses the scan -- so any failure reads as no window. */
std::pair<int64_t, int64_t> JniCallbacks::tileWindowFor(
    const std::string &name, const std::vector<uint8_t> &prefix) {
    jbyteArray nameArr =
        byte_array(env, (const uint8_t *)name.data(), name.size());
    if (nameArr == nullptr) return {-1, 0};
    jbyteArray prefixArr =
        byte_array(env, prefix.data(), prefix.size());
    if (prefixArr == nullptr) {
        env->DeleteLocalRef(nameArr);
        return {-1, 0};
    }
    jintArray win = (jintArray)env->CallObjectMethod(
        callback, tileMid, nameArr, prefixArr);
    env->DeleteLocalRef(nameArr);
    env->DeleteLocalRef(prefixArr);
    if (env->ExceptionCheck() || win == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (win != nullptr) env->DeleteLocalRef(win);
        return {-1, 0};
    }
    jint pair[2] = {-1, 0};
    if (env->GetArrayLength(win) >= 2) {
        env->GetIntArrayRegion(win, 0, 2, pair);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    env->DeleteLocalRef(win);
    return {pair[0], pair[1]};
}

/* The transient-head offer crosses as (name bytes, head bytes,
 * entry index, entry size). A callback with no such method (an
 * older interface shape reaching this entry without Kotlin) or any
 * failure here only loses the classification -- like a tile
 * window, it never refuses the scan. */
bool JniCallbacks::entryHead(const std::string &name,
                             const std::vector<uint8_t> &head,
                             int64_t entryIndex, int64_t entrySize) {
    if (entryMid == nullptr) return false;
    jbyteArray nameArr =
        byte_array(env, (const uint8_t *)name.data(), name.size());
    if (nameArr == nullptr) return false;
    jbyteArray headArr =
        byte_array(env, head.data(), head.size());
    if (headArr == nullptr) {
        env->DeleteLocalRef(nameArr);
        return false;
    }
    jboolean ok = env->CallBooleanMethod(
        callback, entryMid, nameArr, headArr,
        (jint)entryIndex, (jlong)entrySize);
    env->DeleteLocalRef(nameArr);
    env->DeleteLocalRef(headArr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return ok == JNI_TRUE;
}

/* libarchive messages are ASCII except for any file name embedded
 * in them; pass only printable ASCII to NewStringUTF. */
std::string ascii_only(const std::string &text) {
    std::string out = text;
    for (char &c : out) {
        unsigned char u = (unsigned char)c;
        if (u < 0x20 || u >= 0x7f) c = '?';
    }
    return out;
}

bool setup_callbacks(JNIEnv *env, jobject callback, JniCallbacks &out) {
    jclass cls = env->GetObjectClass(callback);
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    out.prefixMid = env->GetMethodID(cls, "prefixBytesFor", "([B)I");
    out.tileMid = env->GetMethodID(cls, "tileWindowFor", "([B[B)[I");
    out.keepMid = env->GetMethodID(cls, "keepGoing", "(J)Z");
    /* The transient-head method is optional (an interface default
     * in Kotlin, absent only where JNI reaches a callback without
     * it): missing reads as no classification offered. Every
     * lookup runs on the live class reference, before it is
     * deleted below. */
    out.entryMid = env->GetMethodID(cls, "entryHead", "([B[BIJ)Z");
    env->DeleteLocalRef(cls);
    if (out.prefixMid == nullptr || out.tileMid == nullptr
        || out.keepMid == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    if (out.entryMid == nullptr && env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    out.env = env;
    out.callback = callback;
    return true;
}

/* A usable callback, or false: no callback at all, or a callback
 * whose methods cannot be found. Either way the entry points
 * answer IO_ERROR without running the core. */
bool resolve_callbacks(JNIEnv *env, jobject callback, JniCallbacks &out) {
    if (callback == nullptr) return false;
    return setup_callbacks(env, callback, out);
}

/* A callback failure overrides the core's outcome: keepGoing
 * failing (throwing, or the cleared exception it left) reads as
 * the caller's cancellation, a prefixBytesFor failure as IO_ERROR;
 * the message is dropped either way. Returns true when applied. */
bool apply_callback_failure(const JniCallbacks &cb, ArchiveStatus &status,
                            std::string &message) {
    if (cb.keepFailed) {
        status = ArchiveStatus::CANCELLED;
        message.clear();
        return true;
    }
    if (cb.prefixFailed) {
        status = ArchiveStatus::IO_ERROR;
        message.clear();
        return true;
    }
    return false;
}

jstring message_string(JNIEnv *env, const std::string &message) {
    if (message.empty()) return nullptr;
    return new_string_or_empty(env, ascii_only(message).c_str());
}

/* The result object both entry points build: the class, a new
 * instance, and the four fields scan and extract share already
 * set. The scan adds its entry arrays through the kept class
 * reference before finish_common_result drops it. On failure the
 * result is deleted and false returned. */
struct CommonResult {
    jobject result = nullptr;
    jclass cls = nullptr;
    jfieldID status = nullptr;
    jfieldID message = nullptr;
    jfieldID needed = nullptr;
    jfieldID limit = nullptr;
};

bool begin_common_result(JNIEnv *env, const char *className,
                         ArchiveStatus status, const std::string &message,
                         uint64_t neededBytes, uint64_t limitBytes,
                         CommonResult &out) {
    jclass cls = env->FindClass(className);
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    out.status = env->GetFieldID(cls, "status", "I");
    out.message = env->GetFieldID(cls, "message", "Ljava/lang/String;");
    out.needed = env->GetFieldID(cls, "neededBytes", "J");
    out.limit = env->GetFieldID(cls, "limitBytes", "J");
    if (ctor == nullptr || out.status == nullptr || out.message == nullptr ||
        out.needed == nullptr || out.limit == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return false;
    }
    jobject result = env->NewObject(cls, ctor);
    if (result == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return false;
    }
    out.cls = cls;
    out.result = result;
    auto set_int = [&](jfieldID field, jint value) {
        env->SetIntField(result, field, value);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return true;
    };
    auto set_long = [&](jfieldID field, jlong value) {
        env->SetLongField(result, field, value);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return true;
    };
    auto set_string = [&](jfieldID field, const std::string &value) {
        jstring js = message_string(env, value);
        if (js == nullptr) {
            if (!env->ExceptionCheck()) return true;
            env->ExceptionClear();
            return false;
        }
        env->SetObjectField(result, field, js);
        bool failed = env->ExceptionCheck() == JNI_TRUE;
        env->DeleteLocalRef(js);
        if (failed) env->ExceptionClear();
        return !failed;
    };
    if (!set_int(out.status, (jint)status) ||
        !set_string(out.message, message) ||
        !set_long(out.needed, (jlong)neededBytes) ||
        !set_long(out.limit, (jlong)limitBytes)) {
        env->DeleteLocalRef(result);
        env->DeleteLocalRef(cls);
        out.result = nullptr;
        out.cls = nullptr;
        return false;
    }
    return true;
}

void finish_common_result(JNIEnv *env, CommonResult &common) {
    if (common.cls != nullptr) env->DeleteLocalRef(common.cls);
    common.cls = nullptr;
}

/* One element of a scan result array, from raw bytes without a
 * copy: false (exception cleared) on any allocation or set
 * failure, so the caller can delete the whole result instead of
 * leaving a hole in it. */
bool put_bytes(JNIEnv *env, jobjectArray arr, jsize index,
               const uint8_t *data, size_t len) {
    jbyteArray item = byte_array(env, data, len);
    if (item == nullptr) return false;
    env->SetObjectArrayElement(arr, index, item);
    bool failed = env->ExceptionCheck() == JNI_TRUE;
    env->DeleteLocalRef(item);
    if (failed) env->ExceptionClear();
    return !failed;
}

jobject make_scan_result(JNIEnv *env, const ArchiveScanOutcome &outcome) {
    CommonResult common;
    if (!begin_common_result(env, "io/github/cia3ds/jni/ArchiveScanResult",
                             outcome.status, outcome.message,
                             outcome.neededBytes, outcome.limitBytes,
                             common)) {
        return nullptr;
    }
    jobject result = common.result;
    if (outcome.status == ArchiveStatus::OK) {
        jfieldID fNames = env->GetFieldID(common.cls, "names", "[[B");
        jfieldID fPrefixes = env->GetFieldID(common.cls, "prefixes", "[[B");
        jfieldID fWindows = env->GetFieldID(common.cls, "windows", "[[B");
        jfieldID fSizes = env->GetFieldID(common.cls, "sizes", "[J");
        jfieldID fDropped = env->GetFieldID(common.cls, "droppedNames", "[[B");
        jclass byteArrayCls = env->FindClass("[B");
        jsize count = (jsize)outcome.entries.size();
        jsize droppedCount = (jsize)outcome.droppedNames.size();
        jobjectArray names = nullptr;
        jobjectArray prefixes = nullptr;
        jobjectArray windows = nullptr;
        jlongArray sizes = nullptr;
        jobjectArray dropped = nullptr;
        if (fNames != nullptr && fPrefixes != nullptr && fWindows != nullptr &&
            fSizes != nullptr && fDropped != nullptr && byteArrayCls != nullptr) {
            names = env->NewObjectArray(count, byteArrayCls, nullptr);
            prefixes = env->NewObjectArray(count, byteArrayCls, nullptr);
            windows = env->NewObjectArray(count, byteArrayCls, nullptr);
            sizes = env->NewLongArray(count);
            dropped = env->NewObjectArray(droppedCount, byteArrayCls, nullptr);
        }
        if (fNames == nullptr || fPrefixes == nullptr || fWindows == nullptr ||
            fSizes == nullptr || fDropped == nullptr || byteArrayCls == nullptr ||
            names == nullptr || prefixes == nullptr || windows == nullptr ||
            sizes == nullptr || dropped == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (names != nullptr) env->DeleteLocalRef(names);
            if (prefixes != nullptr) env->DeleteLocalRef(prefixes);
            if (windows != nullptr) env->DeleteLocalRef(windows);
            if (sizes != nullptr) env->DeleteLocalRef(sizes);
            if (dropped != nullptr) env->DeleteLocalRef(dropped);
            if (byteArrayCls != nullptr) env->DeleteLocalRef(byteArrayCls);
            env->DeleteLocalRef(result);
            finish_common_result(env, common);
            return nullptr;
        }
        /* All-or-nothing, like the array bailout above: any
         * per-element allocation or Set* failure deletes the
         * arrays and the result instead of leaving a null hole
         * (or a pending exception) in an OK result. Sizes are set
         * per element (no C++ scratch vector to allocate here). */
        bool filled = true;
        for (size_t i = 0; i < outcome.entries.size() && filled; i++) {
            const ArchiveEntryInfo &entry = outcome.entries[i];
            filled = put_bytes(env, names, (jsize)i,
                               (const uint8_t *)entry.name.data(),
                               entry.name.size());
            if (filled && entry.hasPrefix) {
                filled = put_bytes(env, prefixes, (jsize)i,
                                   entry.prefix.data(), entry.prefix.size());
            }
            if (filled && entry.hasTileWindow) {
                filled = put_bytes(env, windows, (jsize)i,
                                   entry.tileWindow.data(),
                                   entry.tileWindow.size());
            }
            if (filled) {
                jlong value = (jlong)entry.size;
                env->SetLongArrayRegion(sizes, (jsize)i, 1, &value);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    filled = false;
                }
            }
        }
        for (size_t i = 0; i < outcome.droppedNames.size() && filled; i++) {
            const std::string &name = outcome.droppedNames[i];
            filled = put_bytes(env, dropped, (jsize)i,
                               (const uint8_t *)name.data(), name.size());
        }
        if (filled) {
            env->SetObjectField(result, fNames, names);
            env->SetObjectField(result, fPrefixes, prefixes);
            env->SetObjectField(result, fWindows, windows);
            env->SetObjectField(result, fSizes, sizes);
            env->SetObjectField(result, fDropped, dropped);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                filled = false;
            }
        }
        env->DeleteLocalRef(names);
        env->DeleteLocalRef(prefixes);
        env->DeleteLocalRef(windows);
        env->DeleteLocalRef(sizes);
        env->DeleteLocalRef(dropped);
        env->DeleteLocalRef(byteArrayCls);
        if (!filled) {
            env->DeleteLocalRef(result);
            finish_common_result(env, common);
            return nullptr;
        }
    }
    finish_common_result(env, common);
    return result;
}

jobject make_extract_result(JNIEnv *env,
                            const ArchiveExtractOutcome &outcome) {
    CommonResult common;
    if (!begin_common_result(env, "io/github/cia3ds/jni/ArchiveExtractResult",
                             outcome.status, outcome.message,
                             outcome.neededBytes, outcome.limitBytes,
                             common)) {
        return nullptr;
    }
    jobject result = common.result;
    /* The extracted entry's raw name bytes (empty array for the
     * raw format), set all-or-nothing like the scan arrays: a
     * failure deletes the result instead of leaving an OK extract
     * with no name to verify. */
    jfieldID fEntry = env->GetFieldID(common.cls, "entryName", "[B");
    jbyteArray entryArr = fEntry != nullptr
        ? byte_array(env, (const uint8_t *)outcome.entryName.data(),
                     outcome.entryName.size())
        : nullptr;
    if (fEntry == nullptr || entryArr == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (entryArr != nullptr) env->DeleteLocalRef(entryArr);
        env->DeleteLocalRef(result);
        finish_common_result(env, common);
        return nullptr;
    }
    env->SetObjectField(result, fEntry, entryArr);
    env->DeleteLocalRef(entryArr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(result);
        finish_common_result(env, common);
        return nullptr;
    }
    finish_common_result(env, common);
    return result;
}

/* The IO_ERROR result a marshalling failure (a null result above,
 * or a bad_alloc it threw) settles as instead: the entry below
 * builds it under its own catch(...) and answers null only if
 * even this fails, which the Kotlin side maps to Unreadable the
 * same way (the bundle lister's shape). */
jobject make_scan_io_error(JNIEnv *env) {
    ArchiveScanOutcome outcome;
    outcome.status = ArchiveStatus::IO_ERROR;
    return make_scan_result(env, outcome);
}

jobject make_extract_io_error(JNIEnv *env) {
    ArchiveExtractOutcome outcome;
    outcome.status = ArchiveStatus::IO_ERROR;
    return make_extract_result(env, outcome);
}

/* A Kotlin limit crosses as a positive jlong; anything else (a
 * stray negative) reads as 0, the fail-closed end of every cap. */
uint64_t limit_or_zero(jlong value) {
    return value > 0 ? (uint64_t)value : 0;
}

}  // namespace

/* @JvmStatic in object ArchiveNative: the second argument is the
 * class, not an instance. Every limit is the caller's (the app's
 * util constants), so the native reader runs under the same caps
 * as the zip reader on both entry points. */
extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_ArchiveNative_nativeScan(
    JNIEnv *env, jclass, jint fd, jobject callback, jlong maxEntries,
    jlong maxEntryBytes, jlong maxTotalBytes, jlong maxRetainedPrefixBytes,
    jlong maxRetainedNameBytes) {
    JniCallbacks cb;
    ArchiveLimits limits;
    limits.maxEntries = (int64_t)limit_or_zero(maxEntries);
    limits.maxEntryBytes = limit_or_zero(maxEntryBytes);
    limits.maxTotalBytes = limit_or_zero(maxTotalBytes);
    /* Prefixes and names each keep their own aggregate budget,
     * passed separately by the caller (see archive_core.h): two
     * independent counters, not one figure shared between them. */
    limits.maxRetainedPrefixBytes = limit_or_zero(maxRetainedPrefixBytes);
    limits.maxRetainedNameBytes = limit_or_zero(maxRetainedNameBytes);
    ArchiveScanOutcome outcome;
    /* The whole entry -- core and marshalling alike -- runs under
     * catch(...): marshalling allocates too (message copies, the
     * result arrays' elements), and a bad_alloc escaping here
     * would abort the process exactly as one from the core would.
     * A marshalling failure settles as an IO_ERROR result (null
     * only if even that cannot be built; Kotlin maps null to
     * Unreadable). */
    try {
        if (resolve_callbacks(env, callback, cb)) {
            try {
                outcome = archive_scan_fd((int)fd, cb, limits);
            } catch (...) {
                if (env->ExceptionCheck()) env->ExceptionClear();
                outcome = ArchiveScanOutcome();
                outcome.status = ArchiveStatus::IO_ERROR;
            }
            if (apply_callback_failure(cb, outcome.status, outcome.message)) {
                outcome.entries.clear();
            }
        } else {
            if (env->ExceptionCheck()) env->ExceptionClear();
            outcome.status = ArchiveStatus::IO_ERROR;
        }
        jobject result = make_scan_result(env, outcome);
        if (result != nullptr) return result;
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    try {
        return make_scan_io_error(env);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_ArchiveNative_nativeExtract(
    JNIEnv *env, jclass, jint fd, jint entryIndex, jlong expectedSize,
    jint outFd, jobject callback, jlong maxEntries, jlong maxEntryBytes,
    jlong maxTotalBytes, jlong maxBytes) {
    JniCallbacks cb;
    ArchiveLimits limits;
    limits.maxEntries = (int64_t)limit_or_zero(maxEntries);
    limits.maxEntryBytes = limit_or_zero(maxEntryBytes);
    /* The run-up aggregate (see archive_core.h): the caller's
     * total, charged over the entries skipped before the target. */
    limits.maxTotalBytes = limit_or_zero(maxTotalBytes);
    limits.maxRetainedPrefixBytes = 0;
    limits.maxRetainedNameBytes = 0;
    ArchiveExtractOutcome outcome;
    /* Whole entry under catch(...), as nativeScan: marshalling is
     * inside the cover, a failure settling as IO_ERROR (or null,
     * mapped to Unreadable in Kotlin, if even that fails). */
    try {
        if (resolve_callbacks(env, callback, cb)) {
            try {
                /* maxBytes crosses signed: < 0 extracts whole, >= 0
                 * caps the copy at that bounded head. */
                outcome = archive_extract_fd(
                    (int)fd, (int)entryIndex, (int64_t)expectedSize, (int)outFd, cb,
                    limits, (int64_t)maxBytes);
            } catch (...) {
                if (env->ExceptionCheck()) env->ExceptionClear();
                outcome = ArchiveExtractOutcome();
                outcome.status = ArchiveStatus::IO_ERROR;
            }
            apply_callback_failure(cb, outcome.status, outcome.message);
        } else {
            if (env->ExceptionCheck()) env->ExceptionClear();
            outcome.status = ArchiveStatus::IO_ERROR;
        }
        jobject result = make_extract_result(env, outcome);
        if (result != nullptr) return result;
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    try {
        return make_extract_io_error(env);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
}
