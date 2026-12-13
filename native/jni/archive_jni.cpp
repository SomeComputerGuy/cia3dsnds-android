// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>

#include <cstdint>
#include <string>
#include <vector>

#include "archive_core.h"
#include "jni_util.h"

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

jbyteArray byte_array(JNIEnv *env, const uint8_t *data, size_t len) {
    jbyteArray arr = env->NewByteArray((jsize)len);
    if (arr == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    if (len > 0) {
        env->SetByteArrayRegion(arr, 0, (jsize)len, (const jbyte *)data);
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
    env->GetIntArrayRegion(win, 0, 2, pair);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(win);
    return {pair[0], pair[1]};
}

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
    jstring js = new_string_or_empty(env, ascii_only(message).c_str());
    if (js == nullptr && env->ExceptionCheck()) env->ExceptionClear();
    return js;
}

void put_bytes(JNIEnv *env, jobjectArray arr, jsize index,
               const uint8_t *data, size_t len) {
    jbyteArray item = byte_array(env, data, len);
    if (item == nullptr) return;
    env->SetObjectArrayElement(arr, index, item);
    env->DeleteLocalRef(item);
}

jobject make_scan_result(JNIEnv *env, const ArchiveScanOutcome &outcome) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/ArchiveScanResult");
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jfieldID fStatus = env->GetFieldID(cls, "status", "I");
    jfieldID fMessage = env->GetFieldID(cls, "message", "Ljava/lang/String;");
    jfieldID fNeeded = env->GetFieldID(cls, "neededBytes", "J");
    jfieldID fLimit = env->GetFieldID(cls, "limitBytes", "J");
    if (ctor == nullptr || fStatus == nullptr || fMessage == nullptr ||
        fNeeded == nullptr || fLimit == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    jobject result = env->NewObject(cls, ctor);
    if (result == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    env->SetIntField(result, fStatus, (jint)outcome.status);
    jstring js = message_string(env, outcome.message);
    if (js != nullptr) {
        env->SetObjectField(result, fMessage, js);
        env->DeleteLocalRef(js);
    }
    env->SetLongField(result, fNeeded, (jlong)outcome.neededBytes);
    env->SetLongField(result, fLimit, (jlong)outcome.limitBytes);

    if (outcome.status == ArchiveStatus::OK) {
        jfieldID fNames = env->GetFieldID(cls, "names", "[[B");
        jfieldID fPrefixes = env->GetFieldID(cls, "prefixes", "[[B");
        jfieldID fWindows = env->GetFieldID(cls, "windows", "[[B");
        jfieldID fSizes = env->GetFieldID(cls, "sizes", "[J");
        jfieldID fDropped = env->GetFieldID(cls, "droppedNames", "[[B");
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
        if (names == nullptr || prefixes == nullptr || windows == nullptr ||
            sizes == nullptr || dropped == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (names != nullptr) env->DeleteLocalRef(names);
            if (prefixes != nullptr) env->DeleteLocalRef(prefixes);
            if (windows != nullptr) env->DeleteLocalRef(windows);
            if (sizes != nullptr) env->DeleteLocalRef(sizes);
            if (dropped != nullptr) env->DeleteLocalRef(dropped);
            if (byteArrayCls != nullptr) env->DeleteLocalRef(byteArrayCls);
            env->DeleteLocalRef(result);
            env->DeleteLocalRef(cls);
            return nullptr;
        }
        for (size_t i = 0; i < outcome.entries.size(); i++) {
            const ArchiveEntryInfo &entry = outcome.entries[i];
            put_bytes(env, names, (jsize)i,
                      (const uint8_t *)entry.name.data(), entry.name.size());
            if (entry.hasPrefix) {
                put_bytes(env, prefixes, (jsize)i,
                          entry.prefix.data(), entry.prefix.size());
            }
            if (entry.hasTileWindow) {
                put_bytes(env, windows, (jsize)i,
                          entry.tileWindow.data(), entry.tileWindow.size());
            }
            jlong value = (jlong)entry.size;
            env->SetLongArrayRegion(sizes, (jsize)i, 1, &value);
        }
        for (size_t i = 0; i < outcome.droppedNames.size(); i++) {
            const std::string &name = outcome.droppedNames[i];
            put_bytes(env, dropped, (jsize)i,
                      (const uint8_t *)name.data(), name.size());
        }
        env->SetObjectField(result, fNames, names);
        env->SetObjectField(result, fPrefixes, prefixes);
        env->SetObjectField(result, fWindows, windows);
        env->SetObjectField(result, fSizes, sizes);
        env->SetObjectField(result, fDropped, dropped);
        env->DeleteLocalRef(names);
        env->DeleteLocalRef(prefixes);
        env->DeleteLocalRef(windows);
        env->DeleteLocalRef(sizes);
        env->DeleteLocalRef(dropped);
        env->DeleteLocalRef(byteArrayCls);
    }
    env->DeleteLocalRef(cls);
    return result;
}

jobject make_extract_result(JNIEnv *env,
                            const ArchiveExtractOutcome &outcome) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/ArchiveExtractResult");
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jfieldID fStatus = env->GetFieldID(cls, "status", "I");
    jfieldID fMessage = env->GetFieldID(cls, "message", "Ljava/lang/String;");
    jfieldID fNeeded = env->GetFieldID(cls, "neededBytes", "J");
    jfieldID fLimit = env->GetFieldID(cls, "limitBytes", "J");
    if (ctor == nullptr || fStatus == nullptr || fMessage == nullptr ||
        fNeeded == nullptr || fLimit == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    jobject result = env->NewObject(cls, ctor);
    if (result == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    env->SetIntField(result, fStatus, (jint)outcome.status);
    jstring js = message_string(env, outcome.message);
    if (js != nullptr) {
        env->SetObjectField(result, fMessage, js);
        env->DeleteLocalRef(js);
    }
    env->SetLongField(result, fNeeded, (jlong)outcome.neededBytes);
    env->SetLongField(result, fLimit, (jlong)outcome.limitBytes);
    jfieldID fEntry = env->GetFieldID(cls, "entryName", "[B");
    if (fEntry != nullptr) {
        jbyteArray entryArr = byte_array(
            env, (const uint8_t *)outcome.entryName.data(),
            outcome.entryName.size());
        if (entryArr != nullptr) {
            env->SetObjectField(result, fEntry, entryArr);
            env->DeleteLocalRef(entryArr);
        }
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(cls);
    return result;
}

}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_ArchiveNative_nativeScan(
    JNIEnv *env, jclass, jint fd, jobject callback, jlong maxEntries,
    jlong maxEntryBytes, jlong maxTotalBytes, jlong maxRetainedPrefixBytes,
    jlong maxRetainedNameBytes) {
    JniCallbacks cb;
    ArchiveLimits limits;
    limits.maxEntries = (int64_t)maxEntries;
    limits.maxEntryBytes = (uint64_t)maxEntryBytes;
    limits.maxTotalBytes = (uint64_t)maxTotalBytes;
    limits.maxRetainedPrefixBytes = (uint64_t)maxRetainedPrefixBytes;
    limits.maxRetainedNameBytes = (uint64_t)maxRetainedNameBytes;
    ArchiveScanOutcome outcome;
    if (callback != nullptr && setup_callbacks(env, callback, cb)) {
        outcome = archive_scan_fd((int)fd, cb, limits);
        if (apply_callback_failure(cb, outcome.status, outcome.message)) {
            outcome.entries.clear();
        }
    } else {
        outcome.status = ArchiveStatus::IO_ERROR;
    }
    return make_scan_result(env, outcome);
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_ArchiveNative_nativeExtract(
    JNIEnv *env, jclass, jint fd, jint entryIndex, jlong expectedSize,
    jint outFd, jobject callback, jlong maxEntries, jlong maxEntryBytes,
    jlong maxTotalBytes, jlong maxBytes) {
    JniCallbacks cb;
    ArchiveLimits limits;
    limits.maxEntries = (int64_t)maxEntries;
    limits.maxEntryBytes = (uint64_t)maxEntryBytes;
    limits.maxTotalBytes = (uint64_t)maxTotalBytes;
    limits.maxRetainedPrefixBytes = 0;
    limits.maxRetainedNameBytes = 0;
    ArchiveExtractOutcome outcome;
    if (callback != nullptr && setup_callbacks(env, callback, cb)) {
        outcome = archive_extract_fd(
            (int)fd, (int)entryIndex, (int64_t)expectedSize, (int)outFd, cb,
            limits, (int64_t)maxBytes);
        apply_callback_failure(cb, outcome.status, outcome.message);
    } else {
        outcome.status = ArchiveStatus::IO_ERROR;
    }
    return make_extract_result(env, outcome);
}
