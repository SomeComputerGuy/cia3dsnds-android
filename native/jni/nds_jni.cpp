/* SPDX-License-Identifier: GPL-3.0-only */

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstdarg>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <poll.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#include "cancel_flag.h"
#include "copy_file.h"
#include "jni_util.h"
#include "metadata_sniff.h"
#include "nds_core.h"
#include "twl_cia.h"

namespace {

bool fd_is_regular(int fd) {
    struct stat st;
    return fd >= 0 && fstat(fd, &st) == 0 && S_ISREG(st.st_mode);
}

struct SniffedInput {
    bool is_twl = false;
    int rc = 22;
    SniffedMetadata meta;
    NdsInfo info;
};

int reject_sniff(const Log &sink, int rc, const NdsInfo &info, bool is_twl,
                 bool from_twl_srl) {
    if (is_twl || rc == 0) return 0;
    if (rc == 13) {
        sink.emit("Cancelled by user.");
        return 13;
    }
    if (rc == 20) {
        sink.emit(from_twl_srl
                      ? "ERR: the title inside this CIA is not a DS/DSi ROM"
                      : "ERR: not an NDS/DSi ROM");
        return 20;
    }
    if (rc == 22 && info.truncated) {
        sink.emit(from_twl_srl
                      ? "ERR: the title inside this CIA is a truncated ROM "
                        "(shorter than its header)"
                      : "ERR: input is a truncated ROM (shorter than its header)");
        return 23;
    }
    std::string msg = from_twl_srl
                          ? "ERR: the title inside this CIA could not be read"
                          : "ERR: cannot read the input";
    if (info.io_errno != 0) {
        msg += ": " + std::string(strerror(info.io_errno)) + " (errno " +
               std::to_string(info.io_errno) + ")";
    }
    msg += ".";
    sink.emit(msg);
    return 22;
}

SniffedInput sniff_input_fd(int fd, int wants,
                            const std::function<bool()> &cancelled = nullptr,
                            const std::function<void(int)> &progress =
                                nullptr) {
    SniffedInput in;
    in.is_twl = sniff_cia_twl_fd(fd, in.meta,
                                   cancelled ? &cancelled : nullptr) &&
                  in.meta.valid && in.meta.is_twl_cia;
    in.rc = in.is_twl ? 0 : nds_sniff_fd(fd, in.info, wants, cancelled,
                                             progress);
    return in;
}

int stage_fd_to_path(int fd, const std::string &dest, const Log &sink,
                     const std::function<void(int)> &progress,
                     const std::function<bool()> &cancelled,
                     uint64_t total_hint = 0) {
    CopyOptions opts;
    opts.progress = progress;
    opts.cancelled = cancelled;
    CopyOutcome out;
    if (!copy_fd_to_path(fd, dest, out, opts, total_hint, total_hint)) {
        if (!out.cancelled) {
            emit_copy_error(sink, "staging input to the working file",
                            out, false);
        }
        return out.cancelled ? 13 : 22;
    }
    return 0;
}

int read_fd_prefix(int fd, size_t cap, const std::function<bool()> &cancelled,
                   std::vector<uint8_t> &prefix) {
    prefix.clear();
    uint8_t buf[8192];
    while (prefix.size() < cap) {
        if (cancelled && cancelled()) return 13;
        size_t want = std::min(sizeof(buf), cap - prefix.size());

        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLIN;
        for (;;) {
            pfd.revents = 0;
            int ready;
            do {
                ready = poll(&pfd, 1, cancelled ? 100 : -1);
            } while (ready < 0 && errno == EINTR);
            if (ready < 0) return 22;
            if (ready > 0) break;
            if (cancelled && cancelled()) return 13;
        }
        ssize_t n;
        do {
            n = ::read(fd, buf, want);
        } while (n < 0 && errno == EINTR);
        if (n < 0) return 22;
        if (n == 0) {
            break;
        }
        prefix.insert(prefix.end(), buf, buf + n);
    }
    return 0;
}

int extract_twl_srl(int fd, const std::string &cia_path,
                    const std::string &work,
                    const SniffedMetadata &meta, const Log &sink,
                    const std::function<void(int)> &progress,
                    const std::function<bool()> &cancelled,
                    std::string &srl_path) {
    FdGuard fd_guard;
    std::string staged_cia = cia_path;
    if (staged_cia.empty()) {
        int dup_fd = -1;
        staged_cia = try_fd_path(fd, dup_fd);
        fd_guard.fd = dup_fd;
        if (staged_cia.empty()) {
            staged_cia = work + "/input.cia";
            int rc = stage_fd_to_path(fd, staged_cia, sink, progress,
                                      cancelled);
            if (rc != 0) return rc;
        }
    }
    return twl_cia_extract_srl(staged_cia, work,
                               meta.content0_sha256, sink, cancelled,
                               srl_path);
}

jobject make_nds_info_result(JNIEnv *env, const std::string &text,
                             const uint32_t *pixels, bool has_icon,
                             bool failed) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/Cia3ds$NdsInfoResult");
    if (!cls) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jobject result = ctor ? env->NewObject(cls, ctor) : nullptr;
    if (!result) {
        env->DeleteLocalRef(cls);
        return nullptr;
    }

    jstring jtext = new_string_or_empty(env, text.c_str(), true);
    jfieldID ft = env->GetFieldID(cls, "text", "Ljava/lang/String;");
    if (ft && jtext) env->SetObjectField(result, ft, jtext);
    if (jtext) env->DeleteLocalRef(jtext);
    if (failed) {
        jfieldID ff = env->GetFieldID(cls, "failed", "Z");
        if (ff) env->SetBooleanField(result, ff, JNI_TRUE);
    }
    if (has_icon) {
        jintArray arr = env->NewIntArray(32 * 32);
        if (arr) {
            env->SetIntArrayRegion(arr, 0, 32 * 32, (jint *)pixels);
            jfieldID fi = env->GetFieldID(cls, "icon", "[I");
            if (fi) env->SetObjectField(result, fi, arr);
            env->DeleteLocalRef(arr);
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }
    env->DeleteLocalRef(cls);
    return result;
}

jobject make_failed_nds_info_result(JNIEnv *env) {
    return make_nds_info_result(env, "", nullptr, false, true);
}

jobject make_info_result_from_fd(JNIEnv *env, const SniffedInput &in) {
    if (in.rc == 20) return nullptr;
    if (in.rc != 0 && !(in.rc == 22 && in.info.truncated)) {
        return make_failed_nds_info_result(env);
    }
    return make_nds_info_result(env, nds_format_info(in.info), in.info.banner_icon,
                                in.info.has_banner_icon, false);
}

jobject make_info_result_from_twl_srl(JNIEnv *env,
                                      const std::string &srl_path,
                                      const std::function<bool()> &cancelled) {
    FdGuard srl_fd;
    srl_fd.fd = open(srl_path.c_str(), O_RDONLY);
    if (srl_fd.fd < 0) return make_failed_nds_info_result(env);
    NdsInfo info;
    int rc = nds_sniff_fd(srl_fd.fd, info,
                          NDS_SNIFF_WANT_MODCRYPT | NDS_SNIFF_WANT_BANNER,
                          cancelled);
    if (rc != 0 && !(rc == 22 && info.truncated)) {
        return make_failed_nds_info_result(env);
    }
    std::string text = nds_format_info(info) + "\ncontainer=twl-cia";
    return make_nds_info_result(env, text, info.banner_icon,
                                info.has_banner_icon, false);
}

}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeNdsInfo(
    JNIEnv *env, jobject, jint inFd, jstring jTmpDir,
    jobject jSniffCancel) {

    CancelPoller sniff_cancel = cancel_poller(env, jSniffCancel);
    auto cancelled = [&]() -> bool {
        return g_cancel.load(std::memory_order_relaxed) ||
               sniff_cancel.cancelled();
    };
    if (fd_is_regular((int)inFd)) {
        SniffedInput in = sniff_input_fd(
            (int)inFd, NDS_SNIFF_WANT_MODCRYPT | NDS_SNIFF_WANT_BANNER,
            cancelled);
        if (in.is_twl) {
            std::unique_lock<std::mutex> lock;
            if (!lock_process_mutex_polling(cancelled, lock)) {
                return make_failed_nds_info_result(env);
            }
            std::string tmp_dir;
            if (!jstring_to_string(env, jTmpDir, tmp_dir)) {
                return make_failed_nds_info_result(env);
            }
            std::string work = tmp_dir + "/nds-info-work";
            WorkGuard work_guard{work};
            if (!prepare_work_dir(tmp_dir, work)) {
                return make_failed_nds_info_result(env);
            }
            if (cancelled()) return make_failed_nds_info_result(env);
            std::string srl_path;
            int rc = extract_twl_srl((int)inFd, "", work, in.meta,
                                     NullSink{}, std::function<void(int)>(),
                                     cancelled, srl_path);
            if (rc != 0) return make_failed_nds_info_result(env);
            return make_info_result_from_twl_srl(env, srl_path, cancelled);
        }
        return make_info_result_from_fd(env, in);
    }

    std::vector<uint8_t> prefix;
    int prc = read_fd_prefix((int)inFd, 64 * 1024, cancelled, prefix);
    if (prc != 0) return make_failed_nds_info_result(env);
    if (!nds_looks_like_rom_header(prefix.data(), prefix.size()) &&
        sniff_cia_twl_prefix(prefix.data(), prefix.size()) != 1) {
        return nullptr;
    }
    {
        std::unique_lock<std::mutex> lock;
        if (!lock_process_mutex_polling(cancelled, lock)) {
            return make_failed_nds_info_result(env);
        }
        std::string tmp_dir;
        if (!jstring_to_string(env, jTmpDir, tmp_dir)) {
            return make_failed_nds_info_result(env);
        }
        std::string work = tmp_dir + "/nds-info-work";
        WorkGuard work_guard{work};
        if (!prepare_work_dir(tmp_dir, work)) {
            return make_failed_nds_info_result(env);
        }
        std::string staged_path = work + "/input.bin";
        CopyOutcome copy_out;
        CopyOptions copy_opts;
        copy_opts.cancelled = cancelled;
        if (!copy_prefix_then_fd_to_path((int)inFd, prefix.data(),
                                         prefix.size(), staged_path,
                                         copy_out, copy_opts)) {
            return make_failed_nds_info_result(env);
        }
        FdGuard staged_fd;
        staged_fd.fd = open(staged_path.c_str(), O_RDONLY);
        if (staged_fd.fd < 0) return make_failed_nds_info_result(env);
        SniffedInput in = sniff_input_fd(
            staged_fd.fd, NDS_SNIFF_WANT_MODCRYPT | NDS_SNIFF_WANT_BANNER,
            cancelled);
        if (in.is_twl) {
            if (cancelled()) return make_failed_nds_info_result(env);
            std::string srl_path;
            int rc = extract_twl_srl(staged_fd.fd, staged_path,
                                     work, in.meta, NullSink{},
                                     std::function<void(int)>(), cancelled,
                                     srl_path);
            if (rc != 0) return make_failed_nds_info_result(env);
            return make_info_result_from_twl_srl(env, srl_path, cancelled);
        }
        return make_info_result_from_fd(env, in);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeIsTwlCia(
    JNIEnv *env, jobject, jbyteArray jPrefix) {

    ByteArrayGuard prefix(env, jPrefix);
    if (!prefix.ok()) return -1;
    int twl = sniff_cia_twl_prefix((const uint8_t *)prefix.bytes,
                                   (size_t)prefix.len);
    return twl == -2 ? -1 : twl;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeIsNdsRomPrefix(
    JNIEnv *env, jobject, jbyteArray jPrefix) {

    ByteArrayGuard prefix(env, jPrefix);
    if (!prefix.ok()) return JNI_FALSE;
    return nds_looks_like_rom_header((const uint8_t *)prefix.bytes,
                                     (size_t)prefix.len) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeNdsTileInfo(
    JNIEnv *env, jobject, jbyteArray jHeader, jbyteArray jBanner) {

    ByteArrayGuard header(env, jHeader);
    if (!header.ok()) return nullptr;

    std::vector<uint8_t> banner_copy;
    if (jBanner != nullptr) {
        ByteArrayGuard banner_guard(env, jBanner);
        if (banner_guard.ok()) {
            banner_copy.assign((const uint8_t *)banner_guard.bytes,
                               (const uint8_t *)banner_guard.bytes
                                   + banner_guard.len);
        }
    }
    NdsInfo info;
    if (!nds_info_from_header_banner((const uint8_t *)header.bytes,
                                     (size_t)header.len,
                                     banner_copy.data(), banner_copy.size(),
                                     info)) {
        return nullptr;
    }
    return make_nds_info_result(env, nds_format_info(info), info.banner_icon,
                                info.has_banner_icon, false);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeProcessNds(
    JNIEnv *env, jobject,
    jint inFd, jint outFd,
    jstring jTmpDir, jstring jOriginalName, jint ops, jlong inputSizeHint,
    jobject progressCallback, jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    std::string tmp_dir;
    std::string orig_name;
    if (!jstring_to_string(env, jTmpDir, tmp_dir) ||
        !jstring_to_string(env, jOriginalName, orig_name)) {
        return 22;
    }

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    sink.emitf("== cia3ds: process NDS %s (ops=%d) ==",
               orig_name.c_str(), (int)ops);

    auto cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    auto leg_progress = [&](const char *label) {
        return [&, label](int pct) {
            progress.post(5 + pct * 35 / 100, label);
        };
    };

    int sniff_last = -1;
    auto sniff_progress = [&](int pct) {
        int mapped = 40 + pct * 5 / 100;
        if (mapped != sniff_last) {
            sniff_last = mapped;
            progress.post(mapped, "Reading metadata");
        }
    };

    progress.post(2, "Reading metadata");

    bool regular = fd_is_regular((int)inFd);
    SniffedMetadata meta;
    bool is_twl = false;
    NdsInfo info;
    auto emit_twl_meta = [&](const SniffedMetadata &m) {
        sink.emitf("twl: DSiWare CIA title=%s version=%s",
                   m.title_id.c_str(),
                   m.title_version.empty() ? "0" : m.title_version.c_str());
    };

    bool want_modcrypt = ((int)ops & NDS_OP_MODCRYPT_DECRYPT) != 0;
    int sniff_wants = want_modcrypt ? NDS_SNIFF_WANT_MODCRYPT : 0;
    if (regular) {
        SniffedInput in = sniff_input_fd((int)inFd, 0, cancelled);
        meta = in.meta;
        info = in.info;
        is_twl = in.is_twl;
        if (int rc = reject_sniff(sink, in.rc, in.info, in.is_twl, false); rc != 0) {
            return rc;
        }
        if (is_twl) emit_twl_meta(meta);
    }

    std::string work = tmp_dir + "/nds-work";
    WorkGuard work_guard{work};
    if (!prepare_work_dir(tmp_dir, work)) {
        sink.emitf("ERR: cannot create work dir %s", work.c_str());
        return 22;
    }

    std::string staged_input;
    if (!regular) {
        staged_input = work + "/input.bin";
        progress.post(5, "Staging input");
        uint64_t size_hint = inputSizeHint > 0 ? (uint64_t)inputSizeHint : 0;
        int src = stage_fd_to_path((int)inFd, staged_input, sink,
                                   leg_progress("Staging input"), cancelled,
                                   size_hint);
        if (src == 13) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (src != 0) return 22;
        FdGuard staged_fd;
        staged_fd.fd = open(staged_input.c_str(), O_RDONLY);
        if (staged_fd.fd < 0) {
            int e = errno;
            sink.emit("ERR: cannot open the staged input: " +
                 std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
            return 22;
        }
        SniffedInput in = sniff_input_fd(staged_fd.fd, sniff_wants, cancelled,
                                         sniff_progress);
        meta = in.meta;
        info = in.info;
        is_twl = in.is_twl;
        if (int rc = reject_sniff(sink, in.rc, in.info, in.is_twl, false); rc != 0) {
            return rc;
        }
        if (is_twl) emit_twl_meta(meta);
    }

    std::string staged;
    if (is_twl) {

        progress.post(staged_input.empty() ? 5 : 40,
                      "Extracting DSiWare title");
        int erc = extract_twl_srl((int)inFd, staged_input,
                                  work, meta, sink,
                                  leg_progress("Extracting DSiWare title"),
                                  cancelled, staged);
        if (erc == 13) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (erc != 0) {
            return erc;
        }

        FdGuard srl_fd;
        srl_fd.fd = open(staged.c_str(), O_RDONLY);
        if (srl_fd.fd < 0) {
            int e = errno;
            sink.emit("ERR: cannot open the extracted title: " +
                 std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
            return 22;
        }
        int srl_rc = nds_sniff_fd(srl_fd.fd, info, sniff_wants, cancelled,
                                  sniff_progress);
        if (int rc = reject_sniff(sink, srl_rc, info, false, true); rc != 0) {
            return rc;
        }
        sink.emitf("META: title_id=%s", meta.title_id.c_str());
        sink.emitf("META: kind=TWL");
        sink.emitf("META: version=%s",
                   meta.title_version.empty() ? "0" : meta.title_version.c_str());
    } else if (!staged_input.empty()) {
        staged = staged_input;
    } else {

        staged = work + "/input.nds";
        progress.post(5, "Staging input");
        int src = stage_fd_to_path((int)inFd, staged, sink,
                                   leg_progress("Staging input"), cancelled);
        if (src == 13) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (src != 0) return 22;

        FdGuard staged_fd;
        staged_fd.fd = open(staged.c_str(), O_RDONLY);
        if (staged_fd.fd < 0) {
            int e = errno;
            sink.emit("ERR: cannot open the staged input: " +
                 std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
            return 22;
        }
        SniffedInput in = sniff_input_fd(staged_fd.fd, sniff_wants, cancelled,
                                         sniff_progress);
        if (in.is_twl) {
            sink.emit("ERR: the staged copy does not match the "
                      "sniffed input");
            return 22;
        }
        if (int rc = reject_sniff(sink, in.rc, in.info, in.is_twl, false);
            rc != 0) {
            return rc;
        }
        info = in.info;
    }

    sink.emitf("nds: family=%s title=%s gamecode=%s secure=%s modcrypt=%s "
               "used=%llu file=%llu",
               info.family.c_str(), info.title.c_str(), info.gamecode.c_str(),
               nds_secure_state_name(info.secure),
               nds_modcrypt_state_name(info.modcrypt),
               (unsigned long long)info.used_size,
               (unsigned long long)info.file_size);

    auto core_log = [&](const std::string &line) { sink.emit(line); };
    auto core_progress = [&](int pct) {
        progress.post(45 + pct * 40 / 100, "Processing");
    };
    int crc = nds_process_staged(staged.c_str(), (int)ops, info,
                                core_log, core_progress, cancelled);
    if (crc == 13) {
        sink.emit("Cancelled by user.");
        return 13;
    }
    if (crc != 0) {
        return crc;
    }

    sink.emitf("META: family=%s", info.family.c_str());
    if (((int)ops & NDS_OP_TRIM) && !info.trim_available) {
        sink.emit("META: trim_actual=untrimmed");
    }

    progress.post(85, "Saving output");
    auto saving_progress = [&](int pct) {
        progress.post(85 + pct * 15 / 100, "Saving output");
    };
    CopyOutcome save_out;
    CopyOptions save_opts;
    save_opts.flush = true;
    save_opts.progress = saving_progress;
    save_opts.cancelled = cancelled;

    bool saved = copy_path_to_fd(staged, (int)outFd, save_out, save_opts);
    if (!saved) {
        if (save_out.cancelled) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        emit_copy_error(sink, "writing the output", save_out, true);
        return 22;
    }

    progress.post(100, "Done");
    return 0;
}
