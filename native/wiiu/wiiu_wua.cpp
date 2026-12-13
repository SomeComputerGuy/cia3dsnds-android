/* SPDX-License-Identifier: GPL-3.0-only */

#include "wiiu_wua.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <istream>
#include <memory>
#include <unistd.h>

#include <zarchive/zarchivereader.h>

namespace {

class FdStreamBuf : public std::streambuf {
public:
    explicit FdStreamBuf(int fd) : fd_(dup(fd)) { setg(buf_, buf_, buf_); }
    ~FdStreamBuf() override {
        if (fd_ >= 0) close(fd_);
    }
    FdStreamBuf(const FdStreamBuf &) = delete;
    FdStreamBuf &operator=(const FdStreamBuf &) = delete;

    bool valid() const { return fd_ >= 0; }

protected:
    int_type underflow() override {
        if (fd_ < 0) return traits_type::eof();
        if (gptr() >= egptr()) {
            uint64_t at = winStart_ + winLen_;
            ssize_t n;
            do {
                n = pread(fd_, buf_, sizeof(buf_), (off_t)at);
            } while (n < 0 && errno == EINTR);
            if (n <= 0) return traits_type::eof();
            winStart_ = at;
            winLen_ = (uint64_t)n;
            setg(buf_, buf_, buf_ + n);
        }
        return traits_type::to_int_type(*gptr());
    }

    std::streamsize xsgetn(char *s, std::streamsize count) override {
        if (fd_ < 0 || count <= 0) return 0;
        std::streamsize done = 0;
        while (done < count) {
            if (gptr() < egptr()) {
                std::streamsize take =
                    std::min<std::streamsize>(egptr() - gptr(), count - done);
                std::memcpy(s + done, gptr(), (size_t)take);
                done += take;
                setg(buf_, gptr() + take, buf_ + winLen_);
                continue;
            }
            std::streamsize want = count - done;
            uint64_t at = winStart_ + winLen_;
            if (want >= (std::streamsize)sizeof(buf_)) {
                ssize_t n;
                do {
                    n = pread(fd_, s + done, (size_t)want, (off_t)at);
                } while (n < 0 && errno == EINTR);
                if (n <= 0) break;
                done += n;
                winStart_ = at + (uint64_t)n;
                winLen_ = 0;
                setg(buf_, buf_, buf_);
                continue;
            }
            if (underflow() == traits_type::eof()) break;
        }
        return done;
    }

    pos_type seekoff(off_type off, std::ios_base::seekdir way,
                     std::ios_base::openmode) override {
        int64_t base = 0;
        if (way == std::ios_base::cur) {
            base = (int64_t)(winStart_ + (uint64_t)(gptr() - buf_));
        } else if (way == std::ios_base::end) {
            if (fd_ < 0) return pos_type(off_type(-1));
            off_t end = lseek(fd_, 0, SEEK_END);
            if (end < 0) return pos_type(off_type(-1));
            base = (int64_t)end;
        }
        int64_t target = base + (int64_t)off;
        if (target < 0) return pos_type(off_type(-1));
        winStart_ = (uint64_t)target;
        winLen_ = 0;
        setg(buf_, buf_, buf_);
        return pos_type((off_type)target);
    }

    pos_type seekpos(pos_type position,
                     std::ios_base::openmode way) override {
        return seekoff((off_type)position, std::ios_base::beg, way);
    }

private:
    int fd_ = -1;
    uint64_t winStart_ = 0;
    uint64_t winLen_ = 0;
    char buf_[64 * 1024];
};

class FdIStream : public std::istream {
public:
    explicit FdIStream(int fd) : std::istream(&buf_), buf_(fd) {}
    bool valid() const { return buf_.valid(); }

private:
    FdStreamBuf buf_;
};

struct WuaKeeper {
    std::unique_ptr<std::istream> streamOwner;
    std::unique_ptr<ZArchiveReader> reader;
};

bool parseTitleRoot(const std::string &name, uint64_t &titleId,
                    uint32_t &version) {
    if (name.size() < 19 || name[16] != '_' || name[17] != 'v') return false;
    titleId = 0;
    for (int i = 0; i < 16; i++) {
        char c = name[(size_t)i];
        uint32_t nib = 0;
        if (c >= '0' && c <= '9') nib = (uint32_t)(c - '0');
        else if (c >= 'a' && c <= 'f') nib = (uint32_t)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') nib = (uint32_t)(c - 'A' + 10);
        else return false;
        titleId = (titleId << 4) | nib;
    }
    uint64_t ver = 0;
    for (size_t i = 18; i < name.size(); i++) {
        char c = name[i];
        if (c < '0' || c > '9') return false;
        ver = ver * 10 + (uint64_t)(c - '0');
        if (ver > 0xFFFF) return false;
    }
    version = (uint32_t)ver;
    return true;
}

bool hasZipMagic(int fd) {
    unsigned char magic[4] = {};
    ssize_t n;
    do {
        n = pread(fd, magic, sizeof(magic), 0);
    } while (n < 0 && errno == EINTR);
    if (n <= 0 || magic[0] != 'P') return false;
    if (n == 1) return true;
    if (magic[1] != 'K') return false;
    if (n == 2) return true;
    if (magic[2] != 3 && magic[2] != 5 && magic[2] != 7) return false;
    if (n == 3) return true;
    return magic[3] == magic[2] + 1;
}

WuaKeeper *openKeeper(int fd, int &rc) {
    rc = kWiiuNotWiiu;
    auto stream = std::make_unique<FdIStream>(fd);
    if (!stream->valid()) {
        rc = kWiiuIo;
        return nullptr;
    }
    bool zipMagic = hasZipMagic(fd);
    auto keeper = std::make_unique<WuaKeeper>();
    keeper->streamOwner = std::move(stream);
    keeper->reader.reset(
        ZArchiveReader::OpenFromStream(std::move(keeper->streamOwner)));
    if (!keeper->reader) {
        rc = zipMagic ? kWiiuCorrupt : kWiiuNotWiiu;
        return nullptr;
    }
    return keeper.release();
}

struct WuaFileRef {
    std::string path;
    ZArchiveNodeHandle node = ZARCHIVE_INVALID_NODE;
    uint64_t size = 0;
};

bool walkWuaFiles(ZArchiveReader *reader, ZArchiveNodeHandle node,
                  const std::string &prefix, int depth,
                  std::vector<WuaFileRef> &out) {
    if (depth > 32) return false;
    uint32_t count = reader->GetDirEntryCount(node);
    for (uint32_t i = 0; i < count; i++) {
        ZArchiveReader::DirEntry entry;
        if (!reader->GetDirEntry(node, i, entry)) return false;
        std::string name(entry.name);
        if (name.empty() || name == "." || name == ".." ||
            name.find('/') != std::string::npos ||
            name.find('\\') != std::string::npos) {
            return false;
        }
        std::string rel = prefix.empty() ? name : prefix + "/" + name;
        ZArchiveNodeHandle handle = reader->LookUp(rel, true, true);
        if (handle == ZARCHIVE_INVALID_NODE) return false;
        if (entry.isDirectory) {
            if (!walkWuaFiles(reader, handle, rel, depth + 1, out)) return false;
        } else if (entry.isFile) {
            out.push_back(WuaFileRef{rel, handle, reader->GetFileSize(handle)});
        }
    }
    return true;
}

int readWuaWhole(ZArchiveReader *reader, const std::string &path,
                 size_t maxBytes, const WiiuEnv &env,
                 std::vector<uint8_t> &out, bool &found) {
    found = false;
    out.clear();
    ZArchiveNodeHandle handle = reader->LookUp(path, true, false);
    if (handle == ZARCHIVE_INVALID_NODE) return 0;
    found = true;
    uint64_t size = reader->GetFileSize(handle);
    if (size > maxBytes) return kWiiuCorrupt;
    out.resize((size_t)size);
    uint64_t done = 0;
    while (done < size) {
        if (env.isCancelled()) return kWiiuCancelled;
        uint64_t chunk = std::min<uint64_t>(size - done, 1u << 20);
        uint64_t got = reader->ReadFromFile(handle, done, chunk,
                                            out.data() + done);
        if (got != chunk) return kWiiuIo;
        done += got;
    }
    return 0;
}

bool titleRoots(ZArchiveReader *reader, std::vector<std::string> &roots) {
    roots.clear();
    uint32_t count = reader->GetDirEntryCount(0);
    for (uint32_t i = 0; i < count; i++) {
        ZArchiveReader::DirEntry entry;
        if (!reader->GetDirEntry(0, i, entry)) return false;
        if (!entry.isDirectory) continue;
        uint64_t tid = 0;
        uint32_t ver = 0;
        if (parseTitleRoot(std::string(entry.name), tid, ver)) {
            roots.push_back(std::string(entry.name));
        }
    }
    return true;
}

}

int wiiuListWua(int fd, std::vector<WiiuWuaTitleInfo> &out,
                const WiiuEnv &env) {
    out.clear();
    int openRc = kWiiuNotWiiu;
    std::unique_ptr<WuaKeeper> keeper(openKeeper(fd, openRc));
    if (!keeper) return openRc;
    ZArchiveReader *reader = keeper->reader.get();

    std::vector<std::string> roots;
    if (!titleRoots(reader, roots)) return kWiiuCorrupt;
    if (roots.empty()) return kWiiuNotWiiu;
    for (const std::string &root : roots) {
        if (env.isCancelled()) return kWiiuCancelled;
        uint64_t tid = 0;
        uint32_t ver = 0;
        parseTitleRoot(root, tid, ver);
        WiiuWuaTitleInfo info;
        info.root = root;
        info.titleId = tid;
        info.version = ver;
        ZArchiveNodeHandle handle = reader->LookUp(root, false, true);
        if (handle == ZARCHIVE_INVALID_NODE) return kWiiuCorrupt;
        std::vector<WuaFileRef> files;
        if (!walkWuaFiles(reader, handle, root, 0, files)) {
            return kWiiuCorrupt;
        }
        info.fileCount = (uint32_t)files.size();
        for (const auto &f : files) info.dataBytes += f.size;
        std::vector<uint8_t> meta;
        bool found = false;
        int rc = readWuaWhole(reader, root + "/meta/meta.xml", kWiiuMetaMaxBytes,
                              env, meta, found);
        if (rc != 0) return rc;
        if (found) {
            info.name = wiiuMetaField(meta, "longname_en");
            info.shortName = wiiuMetaField(meta, "shortname_en");
            if (info.name.empty()) info.name = info.shortName;
        }
        std::vector<uint8_t> appData;
        bool appFound = false;
        rc = readWuaWhole(reader, root + "/code/app.xml", kWiiuMetaMaxBytes,
                          env, appData, appFound);
        if (rc != 0) return rc;
        if (appFound) {
            WiiuAppXmlIdentity appIds = wiiuParseAppXml(appData);
            info.hasAppTitleId = appIds.hasTitleId;
            info.appTitleId = appIds.titleId;
            info.hasAppVersion = appIds.hasVersion;
            info.appVersion = appIds.version;
        }
        out.push_back(std::move(info));
    }
    return 0;
}

int wiiuPrepareWuaTitle(int fd, const std::string &root,
                        const WiiuEnv &env, WiiuPreparedBundle &out) {
    int openRc = kWiiuNotWiiu;
    std::unique_ptr<WuaKeeper> keeper(openKeeper(fd, openRc));
    if (!keeper) return openRc;
    ZArchiveReader *reader = keeper->reader.get();

    std::string wanted = root;
    if (wanted.empty()) {
        std::vector<std::string> roots;
        if (!titleRoots(reader, roots)) return kWiiuCorrupt;
        if (roots.size() != 1) return kWiiuNotWiiu;
        wanted = roots.front();
    }
    uint64_t tid = 0;
    uint32_t ver = 0;
    if (!parseTitleRoot(wanted, tid, ver)) return kWiiuNotWiiu;
    ZArchiveNodeHandle handle = reader->LookUp(wanted, false, true);
    if (handle == ZARCHIVE_INVALID_NODE) return kWiiuCorrupt;

    WiiuPreparedTitle title;
    title.folderId = tid;
    title.folderVersion = ver;

    std::vector<uint8_t> appData;
    bool found = false;
    int rc = readWuaWhole(reader, wanted + "/code/app.xml", kWiiuMetaMaxBytes,
                          env, appData, found);
    if (rc != 0) return rc;
    if (found) {
        WiiuAppXmlIdentity appIds = wiiuParseAppXml(appData);
        if (appIds.hasTitleId) title.folderId = appIds.titleId;
        if (appIds.hasVersion) title.folderVersion = appIds.version;
    }

    std::vector<WuaFileRef> files;
    if (!walkWuaFiles(reader, handle, wanted, 0, files)) {
        return kWiiuCorrupt;
    }
    for (const auto &f : files) title.dataBytes += f.size;
    std::sort(files.begin(), files.end(),
              [](const WuaFileRef &a, const WuaFileRef &b) {
                  return a.path < b.path;
              });

    ZArchiveReader *readerPtr = reader;
    for (const auto &f : files) {
        WiiuPreparedFile file;
        file.path = f.path.substr(wanted.size() + 1);
        ZArchiveNodeHandle node = f.node;
        uint64_t size = f.size;
        file.stream = [readerPtr, node, size](
                          const WiiuEnv &streamEnv,
                          const std::function<bool(const uint8_t *, size_t)> &sink) {
            uint64_t done = 0;
            uint8_t buf[256 * 1024];
            while (done < size) {
                if (streamEnv.isCancelled()) return kWiiuCancelled;
                uint64_t chunk = std::min<uint64_t>(size - done, sizeof(buf));
                uint64_t got = readerPtr->ReadFromFile(node, done, chunk, buf);
                if (got != chunk) return kWiiuIo;
                if (!sink(buf, (size_t)chunk)) return kWiiuIo;
                done += chunk;
            }
            return 0;
        };
        title.files.push_back(std::move(file));
    }
    out.titles.push_back(std::move(title));
    out.keepAlive.push_back([owned = std::shared_ptr<WuaKeeper>(
                                 std::move(keeper))] {});
    return 0;
}

int wiiuUnpackWuaTitle(int inFd, int outFd, const std::string &root,
                       const WiiuEnv &env) {
    WiiuPreparedBundle bundle;
    int rc = wiiuPrepareWuaTitle(inFd, root, env, bundle);
    if (rc != 0) return rc;
    return wiiuWriteWua(outFd, bundle.titles, env);
}
