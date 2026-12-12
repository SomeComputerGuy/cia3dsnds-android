// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.jni

// Status codes of the native archive reader (libarchive behind
// archive_core in native/jni), mirrored by the native status enum.
// OK is the only success: every other code refuses the whole
// archive (scan) or the one entry (extract), with the CANCELLED
// code reserved for a keepGoing veto from the Kotlin callback.
object ArchiveStatus {
    const val OK = 0
    const val NOT_ARCHIVE = 1
    const val ENCRYPTED = 2
    const val MULTI_VOLUME = 3
    const val DICT_TOO_LARGE = 4
    const val CORRUPT = 5
    const val NEEDS_SEEK = 6
    const val TOO_MANY_ENTRIES = 7
    const val ENTRY_TOO_LARGE = 8
    const val CANCELLED = 9
    const val IO_ERROR = 10
    const val UNSUPPORTED = 11
    const val NOT_ENOUGH_SPACE = 12
}

// Per-call callback into Kotlin, polled by the native reader while
// it works: prefixBytesFor(name) is asked once per entry during a
// scan how many of its leading bytes to retain (0 keeps none),
// tileWindowFor(name, prefix) once the prefix is in hand for one
// extra byte window to keep (intArrayOf(offset, length) into the
// entry, or null for none -- the offset is usually read out of the
// prefix itself), and keepGoing(bytesDone) about every MiB whether
// the caller is still interested -- false aborts the call with
// ArchiveStatus.CANCELLED.
// bytesDone is the compressed input bytes served so far (bytes a
// seek passes over are not served and not counted). The callback
// travels with the call and touches no engine global, so an archive
// scan never stops (or is stopped by) a decrypt job running beside
// it.
interface ArchiveCallback {
    fun prefixBytesFor(name: ByteArray): Int
    fun tileWindowFor(name: ByteArray, prefix: ByteArray): IntArray?
    // One entry's transient head past the retained-prefix budget
    // (see archive_core.h entryHead): name and head as UTF-8/raw
    // bytes like the scan's names, the entry's counted index and
    // its declared/counted size (-1 when unknown). The default
    // offers no classification (false); a scan callback that
    // settles entries from these bytes records its verdict itself
    // and answers true.
    fun entryHead(
        name: ByteArray, head: ByteArray, entryIndex: Int, entrySize: Long,
    ): Boolean = false
    fun keepGoing(bytesDone: Long): Boolean
}

// One native scan, filled field by field from JNI (hence the plain
// class with no constructor arguments): status is an ArchiveStatus
// code; on any non-OK status the three entry arrays are empty and
// message carries the reader's error text for the log only (never
// shown raw); DICT_TOO_LARGE also fills neededBytes/limitBytes
// when known (0 = unknown). On OK, names/sizes/prefixes run
// parallel over the archive's regular-file entries in header
// order: names[i] is the entry path as UTF-8 bytes (raw pathname
// bytes where the format has no UTF-8 name; the raw single-file
// format reports one EMPTY array, and Kotlin derives that entry's
// name from the archive name), sizes[i] is the header size, or the
// counted size when the header has none (sizeless entries are
// always counted through), and
// prefixes[i] the retained leading bytes (null when 0 were asked
// for or the full ask exceeds the scan's remaining prefix budget
// -- no partial prefixes --, the short bytes themselves when the
// entry is shorter). windows[i] is the tile window tileWindowFor
// asked for, on the same terms. droppedNames holds the names
// (same UTF-8 bytes) of the entries the scan did not count --
// hardlinks and symlink/other non-regular, non-directory
// entries -- in header order, so the caller can name them as
// skipped instead of the archive quietly holding fewer files
// than it lists. A null result (only when even the IO_ERROR
// result could not be built) maps to Unreadable in the caller,
// never a stray NPE.
class ArchiveScanResult {
    @JvmField var status: Int = ArchiveStatus.IO_ERROR
    @JvmField var message: String? = null
    @JvmField var neededBytes: Long = 0L
    @JvmField var limitBytes: Long = 0L
    @JvmField var names: Array<ByteArray> = emptyArray()
    @JvmField var sizes: LongArray = LongArray(0)
    @JvmField var prefixes: Array<ByteArray?> = emptyArray()
    @JvmField var windows: Array<ByteArray?> = emptyArray()
    @JvmField var droppedNames: Array<ByteArray> = emptyArray()
}

// One native extraction: status is an ArchiveStatus code and
// neededBytes/limitBytes the DICT_TOO_LARGE pair as on the scan
// result. entryName is the extracted entry's raw name bytes as
// UTF-8 (an EMPTY array for the raw single-file format, whose
// name the caller derives): the caller verifies it against the
// scanned name the index was counted under, refusing when the
// archive changed since the scan.
class ArchiveExtractResult {
    @JvmField var status: Int = ArchiveStatus.IO_ERROR
    @JvmField var message: String? = null
    @JvmField var neededBytes: Long = 0L
    @JvmField var limitBytes: Long = 0L
    @JvmField var entryName: ByteArray = ByteArray(0)
}

// The libarchive reader in libcia3ds.so. Loading it here too is
// harmless (System.loadLibrary is idempotent for the same library:
// the second load returns at once), and this object may be used
// before the decrypt engine has loaded the library. Both entry
// points read their fd from its current position and never close
// it -- the caller owns both fds. nativeExtract writes the entry
// at entryIndex (position in the scan's regular-file list) to
// outFd and stops CORRUPT when the data exceeds expectedSize
// (>= 0) or ends short of it; maxBytes >= 0 instead caps the copy
// at that bounded head and answers OK-truncated (short of the
// expected/declared size is then the head asked for, not
// corruption), while maxBytes < 0 extracts whole. Every limit crossing here is the
// caller's own cap (util MAX_ARCHIVE_ENTRIES /
// MAX_ARCHIVE_ENTRY_BYTES / MAX_ARCHIVE_TOTAL_BYTES /
// MAX_RETAINED_PREFIX_BYTES /
// MAX_RETAINED_NAME_BYTES), passed on
// each call so the native reader enforces the same caps as the
// zip reader; the native side keeps no copies of them.
object ArchiveNative {
    init { System.loadLibrary("cia3ds") }
    @JvmStatic external fun nativeScan(
        fd: Int, callback: ArchiveCallback, maxEntries: Long, maxEntryBytes: Long,
        maxTotalBytes: Long, maxRetainedPrefixBytes: Long, maxRetainedNameBytes: Long,
    ): ArchiveScanResult?
    @JvmStatic external fun nativeExtract(
        fd: Int, entryIndex: Int, expectedSize: Long, outFd: Int, callback: ArchiveCallback,
        maxEntries: Long, maxEntryBytes: Long, maxTotalBytes: Long, maxBytes: Long,
    ): ArchiveExtractResult?
}
