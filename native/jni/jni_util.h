/* SPDX-License-Identifier: MIT AND GPL-3.0-only */

#pragma once

#include <jni.h>
#include <android/log.h>

#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

#include "io_util.h"
#include "log.h"

inline std::string utf8_sanitised(const std::string &text,
                                  bool keep_newlines = false) {
    std::string out;
    out.reserve(text.size());
    size_t i = 0;
    while (i < text.size()) {
        unsigned char c = (unsigned char)text[i];
        if (c < 0x80) {
            if (c == '\t') {
                out.push_back('\t');
            } else if (c == '\r') {
                out.append("\\r");
            } else if (c == '\n' && keep_newlines) {
                out.push_back('\n');
            } else if (c == '\n') {
                out.append("\\n");
            } else if (c < 0x20 || c == 0x7F) {
                out.push_back('?');
            } else {
                out.push_back((char)c);
            }
            ++i;
            continue;
        }
        size_t len;
        uint32_t cp;
        uint32_t min_cp;
        if ((c & 0xE0) == 0xC0) { len = 2; cp = c & 0x1F; min_cp = 0x80; }
        else if ((c & 0xF0) == 0xE0) { len = 3; cp = c & 0x0F; min_cp = 0x800; }
        else if ((c & 0xF8) == 0xF0) { len = 4; cp = c & 0x07; min_cp = 0x10000; }
        else { out.push_back('?'); ++i; continue; }
        bool valid = i + len <= text.size();
        for (size_t k = 1; valid && k < len; ++k) {
            unsigned char cc = (unsigned char)text[i + k];
            if ((cc & 0xC0) != 0x80) { valid = false; break; }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (valid && (cp < min_cp || cp > 0x10FFFF
                      || (cp >= 0xD800 && cp <= 0xDFFF))) {
            valid = false;
        }
        if (!valid) {
            out.push_back('?');
            ++i;
            continue;
        }
        if (cp >= 0x10000) {
            uint32_t v = cp - 0x10000;
            uint32_t halves[2] = {0xD800 + (v >> 10), 0xDC00 + (v & 0x3FF)};
            for (uint32_t half : halves) {
                out.push_back((char)(0xE0 | (half >> 12)));
                out.push_back((char)(0x80 | ((half >> 6) & 0x3F)));
                out.push_back((char)(0x80 | (half & 0x3F)));
            }
        } else {
            out.append(text, i, len);
        }
        i += len;
    }
    return out;
}

struct ProgressReporter {
    JNIEnv *env;
    jobject callback;
    jmethodID onProgress;

    void post(int percent, const std::string &msg) const {
        if (!callback || !onProgress) return;
        jstring jmsg = env->NewStringUTF(utf8_sanitised(msg).c_str());
        if (!jmsg) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return;
        }
        env->CallVoidMethod(callback, onProgress, (jint)percent, jmsg);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(jmsg);
    }
};

inline jmethodID callback_method(JNIEnv *env, jobject cb, const char *name,
                                 const char *sig) {
    jclass cls = env->GetObjectClass(cb);
    if (!cls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "GetObjectClass for %s failed", name);
        return nullptr;
    }
    jmethodID method = env->GetMethodID(cls, name, sig);
    if (!method && env->ExceptionCheck()) {
        env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                            "GetMethodID %s failed", name);
    }
    env->DeleteLocalRef(cls);
    return method;
}

inline ProgressReporter progress_reporter(JNIEnv *env, jobject callback) {
    ProgressReporter progress{env, callback, nullptr};
    if (callback) {
        progress.onProgress = callback_method(
            env, callback, "onProgress", "(ILjava/lang/String;)V");
    }
    return progress;
}

struct LogSink : Log {
    JNIEnv *env;
    jobject callback;
    jmethodID onLine;

    void emit(const std::string &line) const override {
        __android_log_print(ANDROID_LOG_INFO, "cia3ds-jni", "%s", line.c_str());
        if (!callback || !onLine) return;
        jstring jline = env->NewStringUTF(utf8_sanitised(line).c_str());
        if (!jline) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return;
        }
        env->CallVoidMethod(callback, onLine, jline);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(jline);
    }
};

inline LogSink log_sink(JNIEnv *env, jobject callback) {
    LogSink sink;
    sink.env = env;
    sink.callback = callback;
    sink.onLine = nullptr;
    if (callback) {
        sink.onLine = callback_method(env, callback, "onLine",
                                      "(Ljava/lang/String;)V");
    }
    return sink;
}

struct SeedFetcher {
    JNIEnv *env;
    jobject callback;
    jmethodID onFetch;

    std::string fetch(const std::string &tid_hex) const {
        std::string out;
        if (!callback || !onFetch) return out;
        jstring jtid = env->NewStringUTF(tid_hex.c_str());
        if (!jtid) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return out;
        }
        jbyteArray jbytes = (jbyteArray)env->CallObjectMethod(callback, onFetch, jtid);
        env->DeleteLocalRef(jtid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            if (jbytes) env->DeleteLocalRef(jbytes);
            return out;
        }
        if (!jbytes) return out;
        jsize n = env->GetArrayLength(jbytes);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(jbytes);
            return out;
        }
        if (n > 0) {
            out.resize((size_t)n);
            env->GetByteArrayRegion(jbytes, 0, n, (jbyte *)out.data());
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                out.clear();
            }
        }
        env->DeleteLocalRef(jbytes);
        return out;
    }
};

struct CancelPoller {
    JNIEnv *env;
    jobject callback;
    jmethodID isCancelled;

    bool cancelled() const {
        if (!callback || !isCancelled) return false;
        jboolean r = env->CallBooleanMethod(callback, isCancelled);
        if (env->ExceptionCheck()) env->ExceptionClear();
        return r == JNI_TRUE;
    }
};

inline CancelPoller cancel_poller(JNIEnv *env, jobject callback) {
    CancelPoller poller{env, callback, nullptr};
    if (callback) {
        poller.isCancelled = callback_method(env, callback, "isCancelled",
                                             "()Z");
    }
    return poller;
}

inline SeedFetcher seed_fetcher(JNIEnv *env, jobject callback) {
    SeedFetcher fetcher{env, callback, nullptr};
    if (callback) {
        fetcher.onFetch = callback_method(env, callback, "onFetch",
                                          "(Ljava/lang/String;)[B");
    }
    return fetcher;
}

inline bool make_dir_p(const std::string &path) {
    if (path.empty()) return true;
    if (mkdir(path.c_str(), 0700) == 0) return true;
    if (errno == EEXIST) return true;
    __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni", "mkdir %s failed: %s",
                        path.c_str(), strerror(errno));
    return false;
}

inline bool rmtree(const std::string &path) {
    struct stat st;
    if (lstat(path.c_str(), &st) != 0) return errno == ENOENT;
    if (!S_ISDIR(st.st_mode)) return unlink(path.c_str()) == 0;
    DIR *d = opendir(path.c_str());
    if (!d) return errno == ENOENT;
    bool ok = true;
    struct dirent *e;
    while ((e = readdir(d)) != nullptr) {
        std::string name = e->d_name;
        if (name == "." || name == "..") continue;
        std::string sub = path + "/" + name;
        struct stat st;
        if (lstat(sub.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) {
            ok = rmtree(sub) && ok;
        } else {
            if (unlink(sub.c_str()) != 0) ok = false;
        }
    }
    closedir(d);
    if (rmdir(path.c_str()) != 0) ok = false;
    return ok;
}

inline bool jstring_to_string(JNIEnv *env, jstring value, std::string &out) {
    if (!value) {
        out = "";
        return true;
    }
    const char *c = env->GetStringUTFChars(value, nullptr);
    if (!c) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    const unsigned char *p = (const unsigned char *)c;
    const size_t len = strlen(c);
    out.clear();
    out.reserve(len);
    auto unit_at = [&](size_t i, uint32_t &unit) -> bool {
        if (i + 2 >= len || (p[i] & 0xF0) != 0xE0
            || (p[i + 1] & 0xC0) != 0x80 || (p[i + 2] & 0xC0) != 0x80) {
            return false;
        }
        unit = ((p[i] & 0x0F) << 12) | ((p[i + 1] & 0x3F) << 6)
            | (p[i + 2] & 0x3F);
        return true;
    };
    for (size_t i = 0; i < len;) {
        uint32_t hi = 0;
        uint32_t lo = 0;
        if (p[i] == 0xC0 && i + 1 < len && p[i + 1] == 0x80) {
            out.push_back('\0');
            i += 2;
        } else if (unit_at(i, hi) && hi >= 0xD800 && hi <= 0xDBFF
                   && unit_at(i + 3, lo) && lo >= 0xDC00 && lo <= 0xDFFF) {
            uint32_t cp = 0x10000 + ((hi - 0xD800) << 10) + (lo - 0xDC00);
            out.push_back((char)(0xF0 | (cp >> 18)));
            out.push_back((char)(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char)(0x80 | (cp & 0x3F)));
            i += 6;
        } else {
            out.push_back((char)p[i]);
            ++i;
        }
    }
    env->ReleaseStringUTFChars(value, c);
    return true;
}

inline jstring new_string_or_empty(JNIEnv *env, const char *text,
                                   bool keep_newlines = false) {
    std::string clean = utf8_sanitised(text ? text : "", keep_newlines);
    jstring result = env->NewStringUTF(clean.c_str());
    if (!result && env->ExceptionCheck()) {
        env->ExceptionClear();
        result = env->NewStringUTF("");
    }
    return result;
}

struct WorkGuard {
    WorkGuard() = default;
    explicit WorkGuard(const std::string &path) : p(path) {}
    WorkGuard(const WorkGuard &) = delete;
    WorkGuard &operator=(const WorkGuard &) = delete;
    WorkGuard(WorkGuard &&) = delete;
    WorkGuard &operator=(WorkGuard &&) = delete;

    std::string p;
    ~WorkGuard() { if (!p.empty()) rmtree(p); }
};

inline bool prepare_work_dir(const std::string &tmp_dir, const std::string &work) {
    if (!rmtree(work)) return false;
    if (!make_dir_p(tmp_dir) || !make_dir_p(work)) return false;
    struct stat st;
    return stat(work.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

inline bool fd_is_seekable_regular(int inFd) {
    if (inFd < 0) return false;
    struct stat st;
    if (fstat(inFd, &st) != 0) return false;
    if (!S_ISREG(st.st_mode)) return false;
    return lseek(inFd, 0, SEEK_CUR) != (off_t)-1;
}

inline std::string try_fd_path(int inFd, int &out_dup_fd) {
    out_dup_fd = -1;
    if (!fd_is_seekable_regular(inFd)) return "";
    int dup_fd = dup(inFd);
    char buf[64];
    snprintf(buf, sizeof(buf), "/proc/self/fd/%d", dup_fd);
    int probe = open(buf, O_RDONLY);
    if (probe < 0) {
        close(dup_fd);
        return "";
    }
    close(probe);
    out_dup_fd = dup_fd;
    return buf;
}

struct ByteArrayGuard {
    JNIEnv *env = nullptr;
    jbyteArray arr = nullptr;
    jbyte *bytes = nullptr;
    jsize len = 0;
    bool ok() const { return bytes != nullptr; }
    ByteArrayGuard(JNIEnv *env_, jbyteArray arr_) : env(env_), arr(arr_) {
        if (!arr) return;
        len = env->GetArrayLength(arr);
        if (len <= 0) return;
        bytes = env->GetByteArrayElements(arr, nullptr);
    }
    ByteArrayGuard(const ByteArrayGuard &) = delete;
    ByteArrayGuard &operator=(const ByteArrayGuard &) = delete;
    ~ByteArrayGuard() {
        if (bytes) env->ReleaseByteArrayElements(arr, bytes, JNI_ABORT);
    }
};
