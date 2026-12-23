/* SPDX-License-Identifier: GPL-3.0-only */

#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <jni.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

#include "../jni/jni_util.h"
#include "fd_path.h"

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif

#define DESKTOP_JNI(ret, name) \
    extern "C" JNIEXPORT ret JNICALL Java_io_github_cia3ds_desktop_NativeFs_##name

DESKTOP_JNI(jint, open)(JNIEnv *env, jobject, jstring path, jboolean writable,
                        jboolean create, jboolean truncate) {
    std::string name;
    if (!jstring_to_string(env, path, name)) return -EINVAL;
    int flags = O_CLOEXEC | (writable ? O_RDWR : O_RDONLY);
    if (create) flags |= O_CREAT;
    if (truncate) flags |= O_TRUNC;
    int fd = ::open(name.c_str(), flags, 0644);
    return fd >= 0 ? fd : -errno;
}

DESKTOP_JNI(jint, close)(JNIEnv *, jobject, jint fd) {
    return ::close(fd) == 0 ? 0 : -errno;
}

DESKTOP_JNI(jint, dup)(JNIEnv *, jobject, jint fd) {
    int copy = ::dup(fd);
    return copy >= 0 ? copy : -errno;
}

DESKTOP_JNI(jlong, seek)(JNIEnv *, jobject, jint fd, jlong offset,
                         jint whence) {
    off_t at = ::lseek(fd, (off_t)offset, whence);
    return at >= 0 ? (jlong)at : -(jlong)errno;
}

DESKTOP_JNI(jlong, size)(JNIEnv *, jobject, jint fd) {
    struct stat st;
    if (::fstat(fd, &st) != 0) return -(jlong)errno;
    return S_ISREG(st.st_mode) ? (jlong)st.st_size : -(jlong)ESPIPE;
}

DESKTOP_JNI(jint, read)(JNIEnv *env, jobject, jint fd, jbyteArray buffer,
                        jint offset, jint length) {
    char chunk[65536];
    size_t want = (size_t)length < sizeof(chunk) ? (size_t)length : sizeof(chunk);
    ssize_t n;
    do {
        n = ::read(fd, chunk, want);
    } while (n < 0 && errno == EINTR);
    if (n < 0) return -errno;
    if (n > 0) {
        env->SetByteArrayRegion(buffer, offset, (jsize)n, (const jbyte *)chunk);
    }
    return (jint)n;
}

DESKTOP_JNI(jint, write)(JNIEnv *env, jobject, jint fd, jbyteArray buffer,
                         jint offset, jint length) {
    char chunk[65536];
    jint done = 0;
    while (done < length) {
        jint part = length - done;
        if (part > (jint)sizeof(chunk)) part = (jint)sizeof(chunk);
        env->GetByteArrayRegion(buffer, offset + done, part, (jbyte *)chunk);
        if (env->ExceptionCheck()) return -EINVAL;
        jint written = 0;
        while (written < part) {
            ssize_t n = ::write(fd, chunk + written, (size_t)(part - written));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return n < 0 ? -errno : -EIO;
            written += (jint)n;
        }
        done += part;
    }
    return done;
}

DESKTOP_JNI(jstring, path)(JNIEnv *env, jobject, jint fd) {
    char buf[16384];
    if (!cia3ds_fd_path(fd, buf, sizeof(buf))) return nullptr;
    return env->NewStringUTF(utf8_sanitised(buf).c_str());
}

DESKTOP_JNI(jstring, errorText)(JNIEnv *env, jobject, jint error) {
    return new_string_or_empty(env, strerror(error));
}
