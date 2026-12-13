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
    /* The output volume filled during an extract write
     * (ENOSPC): kept distinct from IO_ERROR so the caller
     * reports not-enough-space instead of unreadable. */
    NOT_ENOUGH_SPACE = 12,
};

/* Every field is set by the caller on every call -- the app passes
 * its util/Archives.kt constants through JNI, the retained prefix
 * and retained name budgets as separate arguments -- so the caps
 * live in one place and cannot drift between readers. The prefix
 * and name budgets are independent counters, each capped at its
 * own limit. The decoder memory limit is not a per-call limit:
 * vendored libarchive reads the one process-wide
 * cia3ds_archive_memlimit_bytes() (declared in archive_config.h),
 * which the caller answers with archive_default_mem_limit()
 * below. */
struct ArchiveLimits {
    /* Caps every header seen (counted entries, directories, links,
     * null entries), not only regular-file entries. */
    int64_t maxEntries;
    uint64_t maxEntryBytes;
    /* Aggregate decompressed bytes one scan may read through
     * (counted entries and kept prefixes, across every entry):
     * past it the scan refuses ENTRY_TOO_LARGE. A skipped
     * remainder the next-header advance must inflate through
     * (a stacked filter, a non-seekable source, or the 7zip /
     * RAR5 format readers, which decode-and-discard inside the
     * reader) charges its declared size here too, before the
     * advance; any other unfiltered seekable skip charges
     * nothing. The scan-only twin of maxEntryBytes, so a bomb of
     * many small entries cannot burn unbounded pick-time CPU one
     * under-cap entry at a time. An extract charges the same
     * aggregate over its run-up (the skipped entries before the
     * target, on the same predicate) and reads its one entry
     * under maxEntryBytes alone; an extract whose
     * maxTotalBytes is 0 charges no run-up aggregate. */
    uint64_t maxTotalBytes;
    /* Aggregate bytes of entry prefixes retained across one scan.
     * An entry keeps its prefix only when the full ask fits the
     * remaining budget (no partial prefixes); entries past that
     * are still listed but carry no prefix (the caller then
     * extracts to sniff). 0 retains none. */
    uint64_t maxRetainedPrefixBytes;
    /* Aggregate bytes of entry names retained across one scan,
     * mirroring the prefix budget. An entry keeps its whole
     * (per-entry-capped) name only when it fits the remaining
     * budget; past it the entry keeps only its leaf capped at
     * 255 bytes in the caller's sanitiser form (unsafe set stripped,
     * then stem first bytes plus extension, the form the caller
     * sanitises the extracted full name to, so scanned and
     * extracted names agree). 0 retains only those capped leaves. */
    uint64_t maxRetainedNameBytes;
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
    /* One entry's transient head during a scan: the leading bytes
     * prefixBytesFor asked for, collected while the scan reads the
     * entry anyway past the retained-prefix budget (which kept
     * none), so the caller can classify the entry from bytes it
     * will not retain -- no second decompression from the archive
     * start per entry. entryIndex is the entry's position among
     * counted entries; entrySize its declared/counted size (-1
     * when the format gave none and it was not counted). Called
     * once per such entry, never for an entry whose prefix was
     * retained. The default keeps none, so callers that settle
     * from retained prefixes alone need not answer. */
    virtual bool entryHead(const std::string &name,
                           const std::vector<uint8_t> &head,
                           int64_t entryIndex, int64_t entrySize) {
        (void)name; (void)head; (void)entryIndex; (void)entrySize;
        return false;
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
    /* Names of the entries the scan did not count -- hardlinks and
     * symlink/other non-regular, non-directory entries -- in
     * header order, each cut to its leaf's last 255 bytes (the
     * same term the name budget below keeps). Empty unless
     * status == OK; the caller names these as skipped instead of
     * the archive quietly holding fewer files than it lists. */
    std::vector<std::string> droppedNames;
};

struct ArchiveExtractOutcome {
    ArchiveStatus status = ArchiveStatus::IO_ERROR;
    std::string message;
    uint64_t neededBytes = 0;
    uint64_t limitBytes = 0;
    /* The extracted entry's raw name (empty for the raw
     * single-file format, where the caller derives it): the
     * caller verifies it against the scanned name it asked the
     * index for, so an archive changed since the scan cannot
     * extract a different entry under the scanned one's name. */
    std::string entryName;
};

/* The decoder memory limit the app runs under: RAM/4, capped at
 * 512 MiB on every ABI, lowered per operation by the archive
 * operations live when a vendored check samples it (a
 * per-operation threshold, not a process-wide account of
 * dictionary bytes held; see archive_default_mem_limit in
 * archive_core.cpp).
 * archive_jni.cpp answers
 * cia3ds_archive_memlimit_bytes() with this; the core reads the
 * same symbol for its DICT_TOO_LARGE limitBytes. */
uint64_t archive_default_mem_limit();

ArchiveScanOutcome archive_scan_fd(int fd, ArchiveCallbacks &cb,
                                   const ArchiveLimits &limits);

/* Writes entry entryIndex (position among regular-file entries) to
 * outFd, enforcing expectedSize when >= 0. maxOutputBytes >= 0 caps
 * the bytes written: the copy stops there and returns OK with the
 * bounded head (the expected/declared equality checks are skipped,
 * as at a zip head stop); < 0 writes the whole entry. */
ArchiveExtractOutcome archive_extract_fd(int fd, int entryIndex,
                                         int64_t expectedSize, int outFd,
                                         ArchiveCallbacks &cb,
                                         const ArchiveLimits &limits,
                                         int64_t maxOutputBytes);
