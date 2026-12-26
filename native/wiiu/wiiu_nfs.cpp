/* SPDX-License-Identifier: GPL-3.0-only */

#include "wiiu_nfs.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <map>

#include "../jni/copy_file.h"

namespace {

constexpr size_t kNfsHeaderSize = 0x200;
constexpr size_t kNfsBlockSize = 0x8000;
constexpr uint32_t kNfsMaxRanges = 61;
constexpr size_t kNfsMaxFiles = 1000;
constexpr size_t kCisoHeaderSize = 0x8000;
constexpr size_t kCisoMapSize = kCisoHeaderSize - 8;
constexpr uint32_t kCisoBlockSize = 2 * 1024 * 1024;
constexpr uint64_t kNfsPerCiso = kCisoBlockSize / kNfsBlockSize;

struct NfsRange {
    uint64_t start = 0;
    uint64_t count = 0;
};

uint32_t readBe32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | p[3];
}

std::string lowerPath(std::string path) {
    for (char &c : path) {
        if (c >= 'A' && c <= 'Z') c = (char)(c - 'A' + 'a');
    }
    return path;
}

bool parseNfsHeader(const uint8_t *header, std::vector<NfsRange> &ranges) {
    if (std::memcmp(header, "EGGS", 4) != 0 ||
        std::memcmp(header + kNfsHeaderSize - 4, "SGGE", 4) != 0) {
        return false;
    }
    const uint32_t count = readBe32(header + 0x10);
    if (count == 0 || count > kNfsMaxRanges) return false;
    uint64_t end = 0;
    for (uint32_t i = 0; i < count; i++) {
        NfsRange range;
        range.start = readBe32(header + 0x14 + i * 8);
        range.count = readBe32(header + 0x18 + i * 8);
        if (range.count == 0) continue;
        if (range.start < end) return false;
        end = range.start + range.count;
        if (end > (uint64_t)kCisoMapSize * kNfsPerCiso) return false;
        ranges.push_back(range);
    }
    return !ranges.empty() && ranges.front().start == 0;
}

class CisoWriter {
public:
    CisoWriter(int outFd, const WiiuKey &key, const WiiuEnv &env)
        : outFd_(outFd), key_(key), env_(env), opts_(wiiuEnvCopyOptions(env)) {}

    bool feed(const uint8_t *data, size_t len) {
        while (len > 0 && !(headerDone_ && rangeIndex_ == ranges_.size())) {
            const size_t want = headerDone_ ? kNfsBlockSize : kNfsHeaderSize;
            const size_t take = std::min(len, want - held_);
            std::memcpy(buffer_ + held_, data, take);
            held_ += take;
            data += take;
            len -= take;
            if (held_ < want) return true;
            held_ = 0;
            if (!(headerDone_ ? writeBlock() : writeHeader())) return false;
        }
        return true;
    }

    int finish() {
        if (rc_ != 0) return rc_;
        if (!headerDone_ || rangeIndex_ != ranges_.size()) return kWiiuCorrupt;
        if (!padTo(kCisoHeaderSize + usedBlocks_ * (uint64_t)kCisoBlockSize)) {
            return rc_;
        }
        CopyOutcome flushed;
        return copy_flush_fd(outFd_, flushed) ? 0 : kWiiuIo;
    }

    int rc() const { return rc_; }
    uint64_t written() const { return written_; }

private:
    bool fail(int rc) {
        rc_ = rc;
        return false;
    }

    bool write(const uint8_t *data, size_t len) {
        CopyOutcome out;
        if (!copy_file_detail::write_all(outFd_, (const char *)data, len, out,
                                         opts_)) {
            return fail(out.cancelled ? kWiiuCancelled : kWiiuIo);
        }
        written_ += len;
        return true;
    }

    bool padTo(uint64_t target) {
        static const uint8_t zeros[64 * 1024] = {};
        while (written_ < target) {
            const size_t len =
                (size_t)std::min<uint64_t>(sizeof(zeros), target - written_);
            if (!write(zeros, len)) return false;
        }
        return true;
    }

    bool writeHeader() {
        if (!parseNfsHeader(buffer_, ranges_)) return fail(kWiiuCorrupt);
        std::vector<uint8_t> header(kCisoHeaderSize, 0);
        std::memcpy(header.data(), "CISO", 4);
        for (int i = 0; i < 4; i++) {
            header[4 + i] = (uint8_t)(kCisoBlockSize >> (8 * i));
        }
        for (const NfsRange &range : ranges_) {
            for (uint64_t block = range.start / kNfsPerCiso;
                 block <= (range.start + range.count - 1) / kNfsPerCiso;
                 block++) {
                if (slots_.emplace(block, usedBlocks_).second) usedBlocks_++;
                header[8 + block] = 1;
            }
            totalBlocks_ += range.count;
        }
        headerDone_ = true;
        return write(header.data(), header.size());
    }

    bool writeBlock() {
        const NfsRange &range = ranges_[rangeIndex_];
        const uint64_t logical = range.start + rangeOffset_;
        uint8_t iv[16] = {};
        for (int i = 0; i < 8; i++) {
            iv[15 - i] = (uint8_t)(logical >> (8 * i));
        }
        if (!wiiuAesCbcDecryptInPlace(buffer_, kNfsBlockSize, key_, iv)) {
            return fail(kWiiuIo);
        }
        if (logical == 0) {
            if (readBe32(buffer_ + 0x18) != 0x5D1C9EA3) return fail(kWiiuCorrupt);
            buffer_[0x61] = 1;
        }
        const uint64_t at =
            kCisoHeaderSize +
            slots_.at(logical / kNfsPerCiso) * (uint64_t)kCisoBlockSize +
            (logical % kNfsPerCiso) * kNfsBlockSize;
        if (!padTo(at) || !write(buffer_, kNfsBlockSize)) return false;
        doneBlocks_++;
        if (++rangeOffset_ == range.count) {
            rangeIndex_++;
            rangeOffset_ = 0;
        }
        const uint64_t done = doneBlocks_ * kNfsBlockSize;
        const uint64_t total = totalBlocks_ * kNfsBlockSize;
        const int percent = (int)(doneBlocks_ * 100 / totalBlocks_);
        if (percent != lastPercent_ && percent < 100) {
            lastPercent_ = percent;
            env_.post(done, total, "CISO");
        }
        if (env_.jobLog) env_.jobLog->progress(done, total, 0);
        return true;
    }

    int outFd_;
    WiiuKey key_;
    const WiiuEnv &env_;
    CopyOptions opts_;
    std::vector<NfsRange> ranges_;
    std::map<uint64_t, uint32_t> slots_;
    uint32_t usedBlocks_ = 0;
    uint64_t totalBlocks_ = 0;
    uint64_t doneBlocks_ = 0;
    size_t rangeIndex_ = 0;
    uint64_t rangeOffset_ = 0;
    uint64_t written_ = 0;
    int lastPercent_ = -1;
    int rc_ = 0;
    bool headerDone_ = false;
    size_t held_ = 0;
    uint8_t buffer_[kNfsBlockSize];
};

}

int wiiuWriteCiso(int outFd, const WiiuPreparedTitle &title,
                  const WiiuEnv &env) {
    std::map<std::string, const WiiuPreparedFile *> files;
    for (const WiiuPreparedFile &file : title.files) {
        files.emplace(lowerPath(file.path), &file);
    }
    const auto keyFile = files.find(kWiiuNfsKeyPath);
    if (keyFile == files.end() || files.count(kWiiuNfsFirstPath) == 0) {
        return kWiiuNotWiiu;
    }
    std::vector<uint8_t> keyBytes;
    int rc = keyFile->second->stream(env, [&](const uint8_t *data, size_t len) {
        keyBytes.insert(keyBytes.end(), data, data + len);
        return keyBytes.size() <= 16;
    });
    WiiuKey key{};
    if (keyBytes.size() != key.size()) return rc != 0 ? rc : kWiiuCorrupt;
    if (rc != 0) return rc;
    std::copy(keyBytes.begin(), keyBytes.end(), key.begin());

    if (env.jobLog) {
        env.jobLog->begin();
        env.jobLog->titles({title});
        env.jobLog->totalFiles = 0;
    }
    auto writer = std::make_unique<CisoWriter>(outFd, key, env);
    for (size_t i = 0; i < kNfsMaxFiles; i++) {
        char path[40];
        std::snprintf(path, sizeof(path), "content/hif_%06zu.nfs", i);
        const auto part = files.find(path);
        if (part == files.end()) break;
        rc = part->second->stream(env, [&](const uint8_t *data, size_t len) {
            return writer->feed(data, len);
        });
        if (writer->rc() != 0) return writer->rc();
        if (rc != 0) return rc;
    }
    if (env.jobLog) env.jobLog->finishing();
    rc = writer->finish();
    if (rc != 0) return rc;
    env.post(writer->written(), writer->written(), "Done");
    if (env.jobLog) env.jobLog->done(writer->written());
    return 0;
}
