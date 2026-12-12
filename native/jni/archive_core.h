// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <cstdint>
#include <string>
#include <utility>
#include <vector>

/* Pure C++ archive core (no JNI): scan and extract through
 * libarchive under the caller's limits. archive_jni.cpp is the
 * JNI glue. The fd is read from its current position, never
 * closed. */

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
};

/* Every field is set by the caller on every call -- the app passes
 * its util/Archives.kt constants through JNI -- so the caps live
 * in one place and cannot drift between readers. The decoder
 * memory limit is not a per-call limit: vendored libarchive reads
 * the one process-wide cia3ds_archive_memlimit_bytes() (declared
 * in archive_config.h), which the caller answers with
 * archive_default_mem_limit() below. */
struct ArchiveLimits {
    /* Caps every header seen (counted entries, directories, links,
     * null entries), not only regular-file entries. */
    int64_t maxEntries;
    uint64_t maxEntryBytes;
    /* Aggregate bytes of entry prefixes retained across one scan.
     * An entry keeps its prefix only when the full ask fits the
     * remaining budget (no partial prefixes); entries past that
     * are still listed but carry no prefix (the caller then
     * extracts to sniff). 0 retains none. */
    uint64_t maxRetainedPrefixBytes;
};

struct ArchiveCallbacks {
    virtual ~ArchiveCallbacks() {}
    /* Leading bytes to keep for the entry being scanned (0 = none).
     * Called once per regular-file entry during a scan. */
    virtual int prefixBytesFor(const std::string &name) = 0;
    /* One extra byte window to keep from the entry being scanned,
     * asked once its retained prefix is in hand (the prefix is often
     * what locates the window): {offset, length} into the entry's
     * uncompressed bytes, or a non-positive offset for none. The
     * window is collected while the scan reads the entry anyway --
     * no second decompression -- and counts against the same
     * aggregate retention budget as the prefixes. The default keeps
     * none, so callers that never draw tiles need not answer. */
    virtual std::pair<int64_t, int64_t> tileWindowFor(
            const std::string &name, const std::vector<uint8_t> &prefix) {
        (void)name; (void)prefix;
        return {-1, 0};
    }
    /* Polled about every 1 MiB of input read, once per header and
     * once per chunk the loops read; bytesDone is the compressed
     * input bytes served so far (bytes a seek passes over are not
     * served and not counted). False aborts with CANCELLED. */
    virtual bool keepGoing(int64_t bytesDone) = 0;
};

struct ArchiveEntryInfo {
    std::string name;                 /* raw format: empty */
    int64_t size = -1;                /* header size, or counted; -1 unknown */
    std::vector<uint8_t> prefix;      /* kept leading bytes (short only
                                         when the entry itself is) */
    bool hasPrefix = false;           /* false when none kept (not asked,
                                         the full ask exceeds the remaining
                                         aggregate budget) */
    std::vector<uint8_t> tileWindow;  /* kept window bytes (short only
                                         when the entry itself is) */
    bool hasTileWindow = false;       /* false when none kept (not asked,
                                         or the ask exceeds the remaining
                                         aggregate budget) */
};

struct ArchiveScanOutcome {
    ArchiveStatus status = ArchiveStatus::IO_ERROR;
    std::string message;              /* libarchive text, for the log only */
    std::string format;               /* libarchive format name, when known */
    uint64_t neededBytes = 0;         /* DICT_TOO_LARGE: 0 = unknown */
    uint64_t limitBytes = 0;
    std::vector<ArchiveEntryInfo> entries;  /* empty unless status == OK */
};

struct ArchiveExtractOutcome {
    ArchiveStatus status = ArchiveStatus::IO_ERROR;
    std::string message;
    uint64_t neededBytes = 0;
    uint64_t limitBytes = 0;
};

/* The decoder memory limit the app runs under: RAM/4, capped at
 * 512 MiB on 32-bit. archive_jni.cpp answers
 * cia3ds_archive_memlimit_bytes() with this; the core reads the
 * same symbol for its DICT_TOO_LARGE limitBytes. */
uint64_t archive_default_mem_limit();

ArchiveScanOutcome archive_scan_fd(int fd, ArchiveCallbacks &cb,
                                   const ArchiveLimits &limits);

/* Writes entry entryIndex (position among regular-file entries) to
 * outFd, enforcing expectedSize when >= 0. */
ArchiveExtractOutcome archive_extract_fd(int fd, int entryIndex,
                                         int64_t expectedSize, int outFd,
                                         ArchiveCallbacks &cb,
                                         const ArchiveLimits &limits);
