// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <cstdint>
#include <string>
#include <utility>
#include <vector>

enum class ArchiveStatus : int {
    OK = 0,
    NOT_ARCHIVE = 1,
    ENCRYPTED = 2,
    MULTI_VOLUME = 3,
    DICT_TOO_LARGE = 4,
    CORRUPT = 5,
    NEEDS_SEEK = 6,
    TOO_MANY_ENTRIES = 7,
    ENTRY_TOO_LARGE = 8,
    CANCELLED = 9,
    IO_ERROR = 10,
    UNSUPPORTED = 11,
    NOT_ENOUGH_SPACE = 12,
};

struct ArchiveLimits {
    int64_t maxEntries;
    uint64_t maxEntryBytes;
    uint64_t maxTotalBytes;
    uint64_t maxRetainedPrefixBytes;
    uint64_t maxRetainedNameBytes;
};

struct ArchiveCallbacks {
    virtual ~ArchiveCallbacks() {}
    virtual int prefixBytesFor(const std::string &name) = 0;
    virtual std::pair<int64_t, int64_t> tileWindowFor(
            const std::string &name, const std::vector<uint8_t> &prefix) {
        (void)name; (void)prefix;
        return {-1, 0};
    }
    virtual bool entryHead(const std::string &name,
                           const std::vector<uint8_t> &head,
                           int64_t entryIndex, int64_t entrySize) {
        (void)name; (void)head; (void)entryIndex; (void)entrySize;
        return false;
    }
    virtual bool keepGoing(int64_t bytesDone) = 0;
};

struct ArchiveEntryInfo {
    std::string name;
    int64_t size = -1;
    std::vector<uint8_t> prefix;
    bool hasPrefix = false;
    std::vector<uint8_t> tileWindow;
    bool hasTileWindow = false;
};

struct ArchiveScanOutcome {
    ArchiveStatus status = ArchiveStatus::IO_ERROR;
    std::string message;
    std::string format;
    uint64_t neededBytes = 0;
    uint64_t limitBytes = 0;
    std::vector<ArchiveEntryInfo> entries;
    std::vector<std::string> droppedNames;
};

struct ArchiveExtractOutcome {
    ArchiveStatus status = ArchiveStatus::IO_ERROR;
    std::string message;
    uint64_t neededBytes = 0;
    uint64_t limitBytes = 0;
    std::string entryName;
};

uint64_t archive_default_mem_limit();

ArchiveScanOutcome archive_scan_fd(int fd, ArchiveCallbacks &cb,
                                   const ArchiveLimits &limits);

ArchiveExtractOutcome archive_extract_fd(int fd, int entryIndex,
                                         int64_t expectedSize, int outFd,
                                         ArchiveCallbacks &cb,
                                         const ArchiveLimits &limits,
                                         int64_t maxOutputBytes);
