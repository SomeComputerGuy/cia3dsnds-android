/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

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

/* JNI plumbing shared by cia3ds_jni.cpp and nds_jni.cpp: the progress
 * and log callbacks, jstring conversion, and the staging-dir helpers.
 * Kept here so a fix to any of it lands once, in both entry points. */

/* Make text safe for NewStringUTF and for one log line. NewStringUTF
 * expects modified UTF-8, not standard UTF-8: a supplementary code
 * point must travel as a CESU-8 surrogate pair, and a raw NUL would
 * end the C string early, so every code point at or past U+10000 is
 * re-encoded as its surrogate pair (3 bytes a half) and every other
 * control character is neutralised exactly the way the Kotlin log
 * stores do it (BatchLog.panelLine / LogStream.oneLine): CR and LF
 * become the two characters \r and \n, tab stays (it cannot forge a
 * line), and every other C0 control and DEL becomes '?'. C1 controls
 * (U+0080..U+009F), the bidi controls (U+061C, U+200E/U+200F,
 * U+202A..U+202E, U+2066..U+2069) and the U+2028/U+2029 line
 * separators also become '?': a picked filename carrying "\nMETA:
 * already_decrypted=1" must stay one harmless line, never a forged
 * metadata line or a reordered display string. Invalid UTF-8 (a
 * Latin-1 filename in tool output, say) becomes '?' per bad byte, so
 * one bad sequence cannot make the whole line fail and vanish;
 * overlong forms, surrogate code points in the input and values past
 * U+10FFFF count as invalid. The result is modified UTF-8 for
 * NewStringUTF: the only NUL-free, supplementary-safe form.
 *
 * keep_newlines (default off) is for the one caller whose text is a
 * structured multi-line key=value block rather than one line or one
 * field (NdsInfoResult.text, built by nds_format_info): there LF is
 * the structural separator the Kotlin parser splits on, so escaping
 * it to the two characters \n would collapse the block into a single
 * line whose first value never parses. Only LF passes through then;
 * CR is still escaped and every other control is still neutralised,
 * so a value inside the block still cannot forge a line of its own
 * (its fields are printable-ASCII or space-joined by construction).
 * Every single-line/single-field caller keeps the default. */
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
        if ((cp >= 0x80 && cp <= 0x9F) || cp == 0x061C || cp == 0x200E
            || cp == 0x200F || cp == 0x2028 || cp == 0x2029
            || (cp >= 0x202A && cp <= 0x202E)
            || (cp >= 0x2066 && cp <= 0x2069)) {
            /* C1, bidi and line-separator controls: one '?' for the
             * whole sequence, never the bytes verbatim. */
            out.push_back('?');
        } else if (cp >= 0x10000) {
            /* Modified UTF-8 (CESU-8): a supplementary code point
             * travels as its high/low surrogate halves, 3 bytes
             * each, so NewStringUTF accepts it instead of failing
             * the whole string on a standard 4-byte sequence. */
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

/* The one callback-method lookup: GetObjectClass, then GetMethodID,
 * with the same clear-and-log on failure in every factory below. */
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

/* Per-call sniff cancel token distinct from g_cancel (cancel_flag.h):
 * the sniff's own token polls the caller job's cancellation, never
 * g_cancel, so a cancelled sniff cannot poison a job queued behind
 * it on g_process_mutex. */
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
    /* Never follow a symlink at the top: unlink it itself instead of
     * deleting the target's contents. */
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
    /* GetStringUTFChars returns modified UTF-8 (CESU-8): U+0000 as
     * C0 80 and supplementary characters as two 3-byte surrogate
     * halves, 6 bytes where standard UTF-8 takes 4. Every caller
     * here wants standard UTF-8 bytes -- bundle entry names (whose
     * 99-byte limit and tar bytes are measured in standard UTF-8),
     * filesystem paths and display names -- so decode both back:
     * a high+low surrogate pair becomes its 4-byte sequence and
     * C0 80 becomes a NUL byte. Lone surrogates and every other
     * byte pass through unchanged. */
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

/* Every string crossing to Kotlin goes through here, so sanitise
 * once, here: a caller passing foreign bytes (a bundle entry name)
 * must not reach NewStringUTF raw and fail -- or carry lone
 * surrogates from CESU-8-shaped input -- while the callers that
 * already pass safe text (ascii_only, hex IDs) pass through
 * unchanged. */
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

/* Removes the staging dir on scope exit. */
struct WorkGuard {
    /* The destructor rmtree()s p, so a copy would delete the same
     * tree twice (a helper taking or returning a guard by value
     * would erase the caller's live work dir at helper exit) and a
     * move would leave the source naming the same dir; every caller
     * is a fixed-scope local, so both are deleted, like Argv's and
     * StdoutCapture's. A default-constructed guard names nothing --
     * the destructor skips an empty p -- so a caller that sets the
     * dir up only conditionally (the preview's pwork, created only
     * when the ctrtool icon run happens) declares it up front and
     * assigns p once, like FdGuard's fd. */
    WorkGuard() = default;
    explicit WorkGuard(const std::string &path) : p(path) {}
    WorkGuard(const WorkGuard &) = delete;
    WorkGuard &operator=(const WorkGuard &) = delete;
    WorkGuard(WorkGuard &&) = delete;
    WorkGuard &operator=(WorkGuard &&) = delete;

    std::string p;
    ~WorkGuard() { if (!p.empty()) rmtree(p); }
};

/* Prepares a staging work dir under tmp_dir for one job: clears any
 * stale work dir, then creates tmp_dir and work. A failed rmtree is
 * an error, not a silent reuse of the stale dir, and the result is
 * verified to be a directory. Declare the WorkGuard before calling
 * so a partial cleanup is still removed on failure. */
inline bool prepare_work_dir(const std::string &tmp_dir, const std::string &work) {
    if (!rmtree(work)) return false;
    if (!make_dir_p(tmp_dir) || !make_dir_p(work)) return false;
    struct stat st;
    return stat(work.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

/* Seekability of a regular-file fd, independent of whether its
 * /proc/self/fd path reopens: fstat says regular, an lseek(SEEK_CUR)
 * probe says seekable (which leaves the offset alone). A caller
 * that already sniffed through pread settles its verdict on this
 * alone -- a seekable fd whose path will not reopen (a deleted
 * temp, another app's private file) still had an authoritative
 * sniff, while a pipe genuinely needs staging before it can be
 * sniffed again. try_fd_path below builds on it, but its empty
 * return conflates the two, so the verdict stays available here. */
inline bool fd_is_seekable_regular(int inFd) {
    if (inFd < 0) return false;
    struct stat st;
    if (fstat(inFd, &st) != 0) return false;
    if (!S_ISREG(st.st_mode)) return false;
    return lseek(inFd, 0, SEEK_CUR) != (off_t)-1;
}

/* Hands a tool a /proc/self/fd/<dup> path to inFd instead of a
 * staged copy, when inFd is a seekable regular file whose fd path
 * opens cleanly: the returned path works only while the dup (out
 * param) stays open -- park it in an FdGuard for the tool call.
 * Returns "" (out = -1) for pipes and anything non-seekable, where
 * the caller stages a copy instead -- and also for a seekable
 * regular fd whose path will not reopen, which fd_is_seekable_regular
 * above still reports as seekable. Opening the path is a fresh
 * open of the regular file at offset 0 (a new open file
 * description, sharing neither inFd's offset nor its advise
 * state), so a tool opening it reads from the start whatever
 * inFd's offset is -- and inFd's offset is left alone: the
 * seekability probe below only asks, it does not seek. */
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

/* Borrowed elements of a jbyteArray prefix, released with JNI_ABORT on
 * scope exit. ok() is false for a null or empty array and when the
 * elements cannot be borrowed; len is the array length when ok(). */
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
