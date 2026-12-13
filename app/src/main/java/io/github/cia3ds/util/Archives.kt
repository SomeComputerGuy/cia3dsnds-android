// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import io.github.cia3ds.R
import io.github.cia3ds.jni.ArchiveStatus
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.GamePreview
import io.github.cia3ds.jni.NdsInfo
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

// The one archive abstraction: every picked archive is scanned,
// settled and extracted through here, so the UI, batch prep and
// the service all read the same entries and refusals whichever
// reader served them. ZipArchive and NativeArchive are the two
// readers behind it; nothing here knows which one served an entry
// beyond the head-bytes choice in detectArchiveKind.

// Leading bytes of a .cia entry kept during the pick-time scan for
// the DSiWare test: the CIA header, cert chain and ticket plus the
// TMD title id (tmd_off + sig size + 0x0C, title id 8 bytes --
// native sniff_cia_twl_prefix) fit well inside this for ordinary
// cert chains, which are a few KiB; a prefix that does not settle it
// falls back to the full sniff of the extracted entry. The prefix is
// dropped once the entry's verdict settles (see scanSettledArchive);
// only an unsettled entry keeps its bytes for a later re-check.
const val CIA_PREFIX_BYTES = 16 * 1024

// Leading bytes of a plain-ROM (.nds/.dsi/.srl) entry kept for the
// header-only ROM test: the logo CRC and unitcode the sniff checks
// first live inside the first 0x160 bytes (native nds_core.h).
const val NDS_HEADER_PREFIX_BYTES = 0x160

// The banner block a per-entry tile reads (native nds_core.cpp
// sniff_banner: icon needs 0x240, title 0x440 at the header's banner
// offset): the window a scan captures for a plain-ROM entry beyond
// its retained header prefix.
const val NDS_BANNER_BYTES = 0x440

// The furthest banner end (offset + NDS_BANNER_BYTES) a tile capture
// reads to: real dumps end within ~3.1 MiB (measured on the project
// dumps), so 16 MiB bounds a pathological offset's read-ahead while
// never refusing an ordinary ROM. Past it the entry keeps a
// header-only tile.
const val MAX_TILE_BANNER_END_BYTES = 16 * 1024 * 1024

// Aggregate decompressed bytes one scan reads for tile captures
// beyond what the scan itself reads (a seekable entry re-read to its
// banner end, a native scan's read-ahead to its window end): ~20
// ordinary ROMs' worth (the dumps' banner ends sum ~7.8 MiB for
// four), and well under a second of local decompression. Captures
// during a pass the scan already makes (streaming read-through,
// solid skip) charge nothing here -- they read no extra bytes.
const val MAX_TILE_EXTRA_BYTES = 64L * 1024 * 1024

// Case-B (proxy fd) capture time budgets, from the measured cost of
// reaching a banner end over 64 KiB round trips (23-48 trips/entry
// on the dumps): a first prefix read past the limit is one round
// trip that slow, so every capture would cost seconds per entry and
// all are refused; cumulative measured capture time past the total
// refuses the rest.
const val TILE_FIRST_READ_LIMIT_MS = 50L
const val TILE_PROXY_TIME_BUDGET_MS = 1000L

// The most entries one archive scan indexes, whichever reader serves
// it: past this the whole archive refuses TooManyEntries instead of
// materialising an unbounded index from an untrusted file. Both
// readers count every entry against it -- directories included,
// as the native core counts every header -- and the native reader
// receives this value on every call (ArchiveNative.nativeScan /
// nativeExtract), so both readers refuse hostile indexes the
// same way from this one constant.
const val MAX_ARCHIVE_ENTRIES = 10000

// The most uncompressed bytes one archive entry may hold, whichever
// reader serves it: past this the whole archive refuses
// EntryTooLarge. The zip reader enforces it here -- declared size
// in the seekable scan, counted size in the streaming scan, and
// the same bound again at extraction -- and the native reader
// receives this value on every call, so both readers refuse a
// bomb entry the same way.
const val MAX_ARCHIVE_ENTRY_BYTES = 16L * 1024 * 1024 * 1024

// The most decompressed bytes one archive scan may inflate across
// every entry it reads through, whichever reader serves it: the
// per-entry cap above bounds one entry, but a small highly
// compressed archive of 10,000 entries could otherwise burn
// unbounded pick-time CPU inflating entry after entry just to
// count sizes (Stop is the only brake on a scan the user already
// abandoned). The budget matches the per-entry cap -- one scan
// inflates at most as much as one maximum entry -- and refuses
// the whole archive EntryTooLarge past it, the same refusal a
// single over-cap entry gets. Only the reads a scan actually
// inflates count against it: the streaming zip scan reads every
// entry through, and the native scan reads through each entry it
// counts or keeps a prefix (or a transient head) of -- and
// charges the declared remainder of a sized entry whose
// next-header advance must inflate through it on a stacked
// filter, a non-seekable source, or in the 7zip/RAR5 format
// readers (whose skips decode inside the reader -- see
// archive_core's remainder_must_be_inflated), where libarchive
// cannot seek past it; a seekable zip scan inflates only
// retained prefixes, whose reads the retained-prefix budget
// already bounds in aggregate, and extraction is a job-time read
// under the per-entry cap, not a pick-time scan. The native
// reader receives this value on every scan (ArchiveNative.nativeScan).
const val MAX_ARCHIVE_TOTAL_BYTES = 16L * 1024 * 1024 * 1024

// Aggregate budget for the prefix bytes one scan retains across all
// entries (each entry's own keeping is keepBytesFor's): an entry
// keeps its prefix only when the full ask fits what remains of the
// budget (no partial prefixes), so past that, later entries are
// kept without a prefix and their verdict settles from the
// extracted entry instead -- or from the transient head the
// sequential scans classify in their one pass (see
// classifyArchiveEntryHead), which retains nothing. Without it, 10,000 .cia-named entries
// would hold ~160 MiB of prefixes at pick time.
const val MAX_RETAINED_PREFIX_BYTES = 4 * 1024 * 1024

// Aggregate budget for the entry-name bytes one native scan retains
// across all entries, the name twin of MAX_RETAINED_PREFIX_BYTES:
// the native core keeps its two budgets as independent counters
// (archive_core.h), each capped at its own limit, so past this a
// scan's later entries keep only the leaf capped at 255 bytes in
// this file's sanitiser form (stem plus extension -- the form
// sanitizeArchiveEntryName caps the extracted name to, so the
// scanned and extracted names agree) instead of the whole name.
// Passed on every native scan
// (ArchiveNative.nativeScan) like the prefix budget.
const val MAX_RETAINED_NAME_BYTES = 4 * 1024 * 1024

// The cache directory every archive temp lives in: extracted-entry
// temps (one at a time per service item, deleted by their owner)
// and the staged copy a pipe-backed archive is scanned/extracted
// from (held by the one StagedArchiveSession a pick owns from its scan
// through batch prep and into its service job, deleted when the
// pick is replaced/cleared or the job ends). The session likewise
// holds each uri's one open seekable zip (ZipArchive's reader) for
// the same span, so a scan's central-directory parse serves every
// extract of the pick instead of one parse per entry.
const val ARCHIVE_TMP_DIR_NAME = "cia3ds-archive-tmp"

// The same cache dir under its pre-archive name: when the zip-only
// reader's temps joined the other archive formats the dir was
// renamed, and older versions' orphaned temps stayed behind in the
// old one, outside every sweep of the new one. A sweep takes this
// dir too (its contents, then the dir itself).
const val LEGACY_ARCHIVE_TMP_DIR_NAME = "cia3ds-zip-tmp"

// One entry's display tile, built at settle from the bytes the scan
// retained (see buildArchiveEntryTile): an NDS tile's info is
// display-only when it came from the retained header/banner bytes
// (its area fields are unknown -- the verdict's carried info, from
// the full sniff, is the one process decisions read), marked by a
// blank banner title and no icon when only the header was captured.
// A 3DS tile carries the prefix preview's title fields and no icon
// (the SMDH is not in a retained prefix). Placeholder is the
// file-list tile (name + suffix family) for an entry whose bytes no
// capture read; the UI replaces it when a later sniff settles the
// entry with real info.
sealed interface ArchiveEntryTile {
    data class Nds(val info: NdsInfo) : ArchiveEntryTile
    data class ThreeDs(val preview: GamePreview) : ArchiveEntryTile
    data object Placeholder : ArchiveEntryTile
}

// One non-directory archive entry from a pick-time scan: its name,
// its uncompressed size in bytes (from the reader's header where it
// has one, counted while reading where it has not, so entries
// without a header size still report their true size when counted),
// its index among the archive's non-directory entries in scan
// order -- the identity extraction uses, so entries with duplicate
// names stay distinct and entries the UI filters out keep the index
// extraction counts to -- and, for .cia entries CIA_PREFIX_BYTES of
// leading bytes, for plain-ROM entries NDS_HEADER_PREFIX_BYTES,
// otherwise null; banner is the NDS banner window a scan captured
// for the tile (see TileCaptureBudget), dropped with the prefix once
// the tile is built, and tile is that built tile (null on a raw scan).
// verdict is the classification the pick-time settle
// stamps on the entry (see scanSettledArchive); the raw scan leaves
// it Unknown, as does any prefix that settles nothing. The entry
// keeps the prefix bytes only while the verdict is Unknown, for a
// later re-settle's prefix test. kind is the reader detectArchiveKind
// picked for this archive, stamped by the reader that produced the
// entry, so extraction dispatches on it without re-reading head
// bytes. settleTried/settleRefused carry that settle's outcome: tried marks
// that a settle already ran for this entry, and refused is the
// settling extraction's refusal when it refused, so batch prep
// records the outcome the scan already found instead of extracting
// the entry again to rediscover it. headTried marks a transient
// head a sequential scan already classified for this entry (see
// classifyArchiveEntryHead) without settling it: the settle then
// skips its bounded-head extract, which would re-read the identical
// head bytes from the archive start, and goes straight to the
// whole-entry sniff. Both settle markers default to untried: an
// entry no settle stamped is settled on demand.
class ArchiveEntryInfo(
    val name: String,
    val size: Long,
    val index: Int,
    val prefix: ByteArray? = null,
    val banner: ByteArray? = null,
    val tile: ArchiveEntryTile? = null,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
    val kind: ArchiveKind,
    val settleTried: Boolean = false,
    val settleRefused: ArchiveExtract.Refused? = null,
    val headTried: Boolean = false,
    // The zip entry's own unsanitised name, where the reader has
    // one: the extract identity guard compares the entry it picks
    // against this (carried on the entry, and recorded into the
    // session at scan time as the same-session fallback, see
    // StagedArchiveSession.recordZipEntryRawNames), so a same-leaf
    // entry under another directory cannot pass under the scanned
    // name when the extract's order and the scan's disagree.
    val rawName: String? = null,
)

// Why a whole archive was refused, one plain user message each (see
// the archive_refused_* strings): the refusal replaces any partial
// entry list, so the tile shows the reason instead of guessing.
enum class ArchiveRefusal {
    Encrypted,
    MultiVolume,
    DictionaryTooLarge,
    Damaged,
    TooManyEntries,
    EntryTooLarge,
    Unsupported,
    Unreadable,
    NotEnoughSpace,
}

// One archive scan's outcome: the entries (with the staged-archive
// bytes a pipe staging copy occupied during this scan, 0 when none
// did -- the cache-side space charge for a batch item built from
// these entries), or the one refusal that stopped the scan. A
// settled scan also carries the names it dropped as unsupported
// (see scanSettledArchive) beside any names its reader already
// skipped (the native scan's hardlink/symlink names), so the pick
// can say what it skipped instead of quietly counting fewer files
// than the archive holds; a raw reader scan leaves that list empty.
sealed interface ArchiveScan {
    data class Entries(
        val entries: List<ArchiveEntryInfo>,
        val stagedArchiveBytes: Long = 0L,
        val skippedEntryNames: List<String> = emptyList(),
    ) : ArchiveScan

    data class Refused(
        val reason: ArchiveRefusal,
        val neededBytes: Long = 0L,
        val limitBytes: Long = 0L,
    ) : ArchiveScan
}

// One entry extraction's outcome, the extract twin of ArchiveScan:
// the temp file (owned by the caller, deleted by it), or the one
// refusal that stopped the extract -- the same ArchiveRefusal
// taxonomy the scan reports, so a refusal that only appears at
// extract time (an oversized dictionary, mid-data corruption)
// reaches the user with its plain message and, for
// DictionaryTooLarge, its needed/limit figures. No temp file is
// left behind on a refusal. Throwing is reserved for the caller's
// own cancellation, which propagates after the partial temp is
// deleted.
sealed interface ArchiveExtract {
    data class Extracted(val file: File) : ArchiveExtract

    data class Refused(
        val reason: ArchiveRefusal,
        val neededBytes: Long = 0L,
        val limitBytes: Long = 0L,
    ) : ArchiveExtract
}

// The reader a picked archive goes to: the platform zip reader, or
// the native libarchive reader for every other supported format.
enum class ArchiveKind { Zip, Native }

// How many leading bytes of one entry a scan retains: the prefix
// its verdict can settle from (see the two constants), 0 for any
// name the verdict does not read.
internal fun keepBytesFor(entryName: String): Int = when {
    entryName.isCiaName() -> CIA_PREFIX_BYTES
    // An NCSD's title id sits in its first 0x200 bytes (the NCSD
    // header at 0x100), inside the same retained span a CIA's TMD
    // fields take: kept so its tile can show them. The verdict
    // classification is unchanged (only .cia names take the TWL
    // prefix test).
    entryName.isThreeDsRomName() -> CIA_PREFIX_BYTES
    entryName.isNdsRomName() -> NDS_HEADER_PREFIX_BYTES
    else -> 0
}

// The banner offset in a plain-ROM header prefix (little-endian at
// 0x68, the field native sniff_banner reads), or null when the
// prefix is short or carries no banner (offset 0).
internal fun ndsBannerOffset(headerPrefix: ByteArray): Int? {
    if (headerPrefix.size < NDS_HEADER_PREFIX_BYTES) return null
    val offset = (headerPrefix[0x68].toInt() and 0xFF) or
        ((headerPrefix[0x69].toInt() and 0xFF) shl 8) or
        ((headerPrefix[0x6A].toInt() and 0xFF) shl 16) or
        ((headerPrefix[0x6B].toInt() and 0xFF) shl 24)
    return offset.takeIf { it > 0 }
}

// How a picked archive's fd serves reads, for the tile-capture
// budgets: a local regular file (random reads are cheap), a proxy
// fd (StorageManager.openProxyFileDescriptor: a regular-looking fd
// under an appfuse mount whose every read is a provider round trip),
// or a pipe (non-seekable: streaming scans and staged copies serve
// it, never random reads).
internal enum class PickFdKind { Local, Proxy, Pipe }

// The kind of an open picked fd, from its /proc/self/fd target: a
// non-regular target (a pipe) is Pipe; a regular target under an
// appfuse mount is Proxy; anything else regular is Local. An
// unreadable target reads Local -- the byte budgets still bound
// every capture, only the proxy time budget goes ungated.
internal fun classifyPickFd(pfd: ParcelFileDescriptor): PickFdKind {
    val file = File("/proc/self/fd/${pfd.fd}")
    if (!file.isFile) return PickFdKind.Pipe
    val target = runCatching { file.canonicalPath }.getOrNull() ?: return PickFdKind.Local
    return if (target.contains("appfuse")) PickFdKind.Proxy else PickFdKind.Local
}

// One scan's tile-capture budget: which banner windows may still be
// captured, under the byte and (proxy only) time caps at the
// MAX_TILE_* constants. windowFor asks for one entry (its retained
// header prefix and declared size, -1 when the reader has none) and
// charges the read-ahead past the prefix unless chargeExtra is
// false (a capture inside a pass the scan already makes). A refusal
// is sticky: once any cap trips, no later entry in the scan
// captures either, so a slow provider costs one bounded look, not
// one per entry. One budget serves one scan on one thread (the
// readers' own), so no synchronisation: the native callback is
// polled from the scan thread that owns the budget.
internal class TileCaptureBudget(
    val proxy: Boolean,
    private val extraBytesCap: Long = MAX_TILE_EXTRA_BYTES,
    private val timeBudgetMs: Long = TILE_PROXY_TIME_BUDGET_MS,
) {
    private var extraBytesUsed = 0L
    private var captureMs = 0L
    private var refused = false

    // The {offset, length} banner window to capture for one entry,
    // or null when no capture is allowed (no sane banner offset, a
    // cap tripped, or already refused).
    fun windowFor(
        headerPrefix: ByteArray,
        entrySize: Long,
        chargeExtra: Boolean = true,
    ): IntArray? {
        if (refused) return null
        if (proxy && captureMs > timeBudgetMs) {
            refused = true
            return null
        }
        val offset = ndsBannerOffset(headerPrefix) ?: return null
        // A window starting inside the retained prefix cannot be
        // collected whole from the chunks after it (the streaming
        // readers ask only once the prefix is in hand; a banner
        // never legitimately sits inside the header span).
        if (offset < headerPrefix.size) return null
        val end = offset.toLong() + NDS_BANNER_BYTES
        if (end > MAX_TILE_BANNER_END_BYTES) return null
        if (entrySize >= 0 && offset >= entrySize) return null
        if (chargeExtra) {
            val extra = (end - headerPrefix.size).coerceAtLeast(0L)
            if (extra > extraBytesCap - extraBytesUsed) {
                refused = true
                return null
            }
            extraBytesUsed += extra
        }
        return intArrayOf(offset, NDS_BANNER_BYTES)
    }

    // One capture's measured duration (proxy scans only charge
    // time): past the total budget, the rest of the scan captures
    // nothing.
    fun noteCaptureTime(ms: Long) {
        if (!proxy) return
        captureMs += ms
        if (captureMs > timeBudgetMs) refused = true
    }

    // Refuse every later capture (the proxy first-read latency gate).
    fun refuseAll() {
        refused = true
    }

    internal fun extraBytes(): Long = extraBytesUsed
}

// The reader for a picked file, from its first bytes and its name:
// magic bytes decide (a ".zip" that is really RAR goes native, a
// ".rar" that is really zip goes to the zip reader), and the name
// only covers what magic cannot -- it first marks the file an
// archive candidate, and alone it selects zip by ".zip" suffix,
// native for everything else (v7 tar and .lzma alone have no
// reliable magic). A ROM name keeps priority over every magic: a
// ".nds" is a ROM. Null when neither bytes nor name say archive.
fun detectArchiveKind(head: ByteArray, name: String?): ArchiveKind? {
    if (name != null && name.isSupportedInputName()) return null
    fun startsWith(vararg bytes: Int, offset: Int = 0): Boolean {
        if (head.size < offset + bytes.size) return false
        return bytes.indices.all { (head[offset + it].toInt() and 0xFF) == bytes[it] }
    }
    // A spanned/split zip's first segment opens with PK\x07\x08 (the
    // spanning marker), never a local header: no reader here can
    // serve a lone first segment, so it picks no reader (null) --
    // scanArchive refuses it MultiVolume by these bytes whatever
    // the name, ".zip" included.
    if (startsWith(0x50, 0x4B, 0x07, 0x08)) return null
    // zip: local-file header, or the empty-archive end record alone.
    if (startsWith(0x50, 0x4B, 0x03, 0x04) || startsWith(0x50, 0x4B, 0x05, 0x06)) {
        return ArchiveKind.Zip
    }
    // 7z, RAR (4 and 5 share this prefix), gzip, bzip2, xz, zstd.
    if (startsWith(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) return ArchiveKind.Native
    if (startsWith(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)) return ArchiveKind.Native
    if (startsWith(0x1F, 0x8B)) return ArchiveKind.Native
    if (startsWith(0x42, 0x5A, 0x68)) return ArchiveKind.Native
    if (startsWith(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)) return ArchiveKind.Native
    if (startsWith(0x28, 0xB5, 0x2F, 0xFD)) return ArchiveKind.Native
    // tar: "ustar" at 257 (ustar/pax/GNU; v7 tar has no magic).
    if (startsWith(0x75, 0x73, 0x74, 0x61, 0x72, offset = 257)) return ArchiveKind.Native
    if (name != null && (name.isArchiveName() || name.isMultiVolumeArchiveName())) {
        return if (name.substringAfterLast('/').substringAfterLast('\\')
                .lowercase(java.util.Locale.ROOT).endsWith(".zip")
        ) {
            ArchiveKind.Zip
        } else {
            ArchiveKind.Native
        }
    }
    return null
}

// Whether these head bytes carry the 7z signature: the one format
// the native reader cannot serve from a stream (it answers
// NEEDS_SEEK on a pipe, archive_core.cpp's is7zSignature), so the
// one format a refused staging copy refuses outright instead of
// falling back to streaming reads.
internal fun isSevenZipHead(head: ByteArray): Boolean {
    val signature = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
    return head.size >= signature.size &&
        signature.indices.all { head[it] == signature[it] }
}

// Whether these head bytes open a spanned/split zip (PK\x07\x08, the
// spanning marker): the first segment of a split zip, which carries
// no central directory. scanArchive refuses MultiVolume by these
// bytes whatever the file is named.
internal fun isSpannedZipHead(head: ByteArray): Boolean {
    val signature = byteArrayOf(0x50, 0x4B, 0x07, 0x08)
    return head.size >= signature.size &&
        signature.indices.all { head[it] == signature[it] }
}

// Whether a streamable (non-7z) pipe-backed archive may be staged
// at all: staging one is only an optimisation (it reads in place
// by stream either way), so it must never cost the job -- a copy
// that merely fits can leave too little room for the job the
// archive was picked for, which the space preflight then refuses
// (it charges the staged bytes) though the job streamed fine
// unstaged. Stage only with twice the provider-reported size
// free (the copy plus at least an archive's worth left for the
// job); no reported size, or free space that cannot be measured,
// never stages. Written overflow-free (free >= size twice over).
internal fun streamableArchiveStageHasRoom(
    reportedSize: Long,
    freeBytes: Long?,
): Boolean =
    reportedSize > 0 && freeBytes != null &&
        freeBytes >= reportedSize && freeBytes - reportedSize >= reportedSize

// Whether these head bytes carry the archive magic of the family a
// bare ".rNN" / ".zNN" name claims (see hasBareMultiVolumeSuffix):
// RAR's "Rar!" signature for ".rNN", a full 4-byte PK signature
// (local-file header, empty-archive end record or the split-zip
// PK\x07\x08 marker) for ".zNN" -- a bare 2-byte "PK" is not
// enough, any PK-prefixed file would pass. A bare volume name alone is
// ambiguous -- ".z64" is an N64 ROM -- so the scan refuses such a
// name as multi-volume only when its bytes confirm the family.
internal fun bareVolumeMagicMatches(head: ByteArray, name: String?): Boolean {
    if (name == null) return false
    fun startsWith(vararg bytes: Int): Boolean {
        if (head.size < bytes.size) return false
        return bytes.indices.all { (head[it].toInt() and 0xFF) == bytes[it] }
    }
    val leaf = name.substringAfterLast('/').substringAfterLast('\\')
        .lowercase(java.util.Locale.ROOT)
    val bareFamily = if (leaf.length >= 4 && leaf[leaf.length - 4] == '.' &&
        leaf[leaf.length - 2].isDigit() && leaf[leaf.length - 1].isDigit()
    ) {
        leaf[leaf.length - 3]
    } else {
        return false
    }
    return when (bareFamily) {
        'r' -> startsWith(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)
        'z' -> startsWith(0x50, 0x4B, 0x03, 0x04) ||
            startsWith(0x50, 0x4B, 0x05, 0x06) ||
            startsWith(0x50, 0x4B, 0x07, 0x08)
        else -> false
    }
}

// The refusal one native status maps to, or null where the status
// is not a refusal the caller reports that way: OK (entries ride
// along) and CANCELLED (the caller's own cancellation, re-thrown
// as such) stay with the caller. NEEDS_SEEK reads Unreadable, never
// a retry: the session's sourceFor decision staged every archive
// the native reader can only serve from seek (or refused it) before
// the reader ran, so a NEEDS_SEEK here can no longer be retried.
// An unknown code reads Unreadable, never a guessed success.
internal fun refusalForArchiveStatus(status: Int): ArchiveRefusal? = when (status) {
    ArchiveStatus.OK, ArchiveStatus.CANCELLED -> null
    ArchiveStatus.NOT_ARCHIVE, ArchiveStatus.UNSUPPORTED -> ArchiveRefusal.Unsupported
    ArchiveStatus.NEEDS_SEEK -> ArchiveRefusal.Unreadable
    ArchiveStatus.ENCRYPTED -> ArchiveRefusal.Encrypted
    ArchiveStatus.MULTI_VOLUME -> ArchiveRefusal.MultiVolume
    ArchiveStatus.DICT_TOO_LARGE -> ArchiveRefusal.DictionaryTooLarge
    ArchiveStatus.CORRUPT -> ArchiveRefusal.Damaged
    ArchiveStatus.TOO_MANY_ENTRIES -> ArchiveRefusal.TooManyEntries
    ArchiveStatus.ENTRY_TOO_LARGE -> ArchiveRefusal.EntryTooLarge
    ArchiveStatus.NOT_ENOUGH_SPACE -> ArchiveRefusal.NotEnoughSpace
    else -> ArchiveRefusal.Unreadable
}

// Whole mebibytes of a byte count, for the dictionary-too-large
// message's needed/limit figures.
internal fun archiveMiB(bytes: Long): Long = bytes / (1024L * 1024L)

// The one plain message per archive refusal (see the
// archive_refused_* strings): the dictionary refusal carries its
// needed/limit figures in MiB when the reader reported them. A
// plain (non-composable) mapping so the scan tile, the service's
// extract failures, batch prep's skipped entries and the
// single-entry retry all read it the same way.
fun archiveRefusalText(
    ctx: Context,
    reason: ArchiveRefusal,
    neededBytes: Long = 0L,
    limitBytes: Long = 0L,
): String = when (reason) {
    ArchiveRefusal.Encrypted -> ctx.getString(R.string.archive_refused_encrypted)
    ArchiveRefusal.MultiVolume -> ctx.getString(R.string.archive_refused_multi_volume)
    ArchiveRefusal.DictionaryTooLarge ->
        if (neededBytes > 0 && limitBytes > 0) {
            ctx.getString(
                R.string.archive_refused_dictionary_too_large,
                archiveMiB(neededBytes),
                archiveMiB(limitBytes),
            )
        } else {
            ctx.getString(R.string.archive_refused_dictionary_too_large_unknown)
        }
    ArchiveRefusal.Damaged -> ctx.getString(R.string.archive_refused_damaged)
    ArchiveRefusal.TooManyEntries -> ctx.getString(R.string.archive_refused_too_many_entries)
    ArchiveRefusal.EntryTooLarge -> ctx.getString(R.string.archive_refused_entry_too_large)
    ArchiveRefusal.Unsupported -> ctx.getString(R.string.archive_refused_unsupported)
    ArchiveRefusal.Unreadable -> ctx.getString(R.string.archive_refused_unreadable)
    ArchiveRefusal.NotEnoughSpace -> ctx.getString(R.string.archive_refused_not_enough_space)
}

// One entry's extraction temp identity, shared by both readers: a
// UUID plus the entry's sanitised extension. The raw entry name can
// exceed the 255-byte filename limit (a long CJK name from a
// Windows archiver), and the name is only ever shown in logs, never
// needed at this path. Null-to-empty extension means the bare UUID.
internal fun archiveEntryTempFile(tmpRoot: File, entryName: String): File {
    val extension = sanitizeArchiveEntryName(entryName, "archive")
        .substringAfterLast('/').substringAfterLast('.', "")
        .filter { it.isLetterOrDigit() }.take(10)
    return File(
        tmpRoot,
        UUID.randomUUID().toString() + if (extension.isEmpty()) "" else ".$extension",
    )
}

// The first bytes of a picked file, for detectArchiveKind: up to
// maxBytes (512 covers tar's "ustar" at 257) from a fresh stream.
// Throws IOException when the uri cannot be opened at all;
// CancellationException propagates.
internal suspend fun readArchiveHeadBytes(ctx: Context, uri: Uri, maxBytes: Int = 512): ByteArray {
    // Cancellable open (openInputStreamCancellable): the close-on-
    // cancel handler readHeadBytes installs covers only the reads,
    // so a cancel during a blocked provider open would otherwise
    // land only once the open returned.
    val input = openInputStreamCancellable(ctx, uri)
        ?: throw IOException("could not open archive: $uri")
    return input.use { stream -> readHeadBytes(stream, maxBytes) }
}

// The same head bytes from a session's staged copy: a local file
// read, opening no provider uri.
internal suspend fun readArchiveHeadBytesFromFile(file: File, maxBytes: Int = 512): ByteArray =
    file.inputStream().use { stream -> readHeadBytes(stream, maxBytes) }

// Runs block with stream closed on cancellation: the blocking
// reads it makes cannot be interrupted by ensureActive() between
// chunks while a provider stalls, so the close is registered on a
// bare child Job(parent) -- the child completes promptly when the
// parent is cancelled, and its completion handler fires then and
// breaks the blocked read (a handler on the caller's own job would
// fire only at that job's completion, after the read returns).
// The reader's IOException from the close is re-checked against
// the job, so a cancel surfaces as CancellationException, never as
// a copy/read failure; a normal finish disposes the handler before
// cancelling the child, so the stream stays the caller's to close.
// Internal so ZipArchive's streaming and seekable-entry reads wrap
// their streams the same way instead of polling only between
// blocking reads.
internal suspend fun <T> withStreamCloseOnCancel(stream: InputStream, block: suspend () -> T): T {
    val parent = currentCoroutineContext()[Job] ?: return block()
    val closer = Job(parent)
    val handle = closer.invokeOnCompletion { runCatching { stream.close() } }
    try {
        return block()
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        handle.dispose()
        closer.cancel()
    }
}

// Opens uri's stream so a cancellation lands even while the
// provider's own open is blocked: openInputStream blocks its
// thread inside the provider with no stream yet for a close to
// break, so a cancellation can only take effect once the open
// returns (ensureActive between reads never runs). The open runs
// on its own detached async (NonCancellable replaces the Job, as
// SeedFetcher's DNS lookup does: a child Job of this coroutine
// cannot be abandoned, because the parent cannot complete until
// it does) and this call awaits it -- a cancel throws
// CancellationException at the await while the blocked open keeps
// its thread until the provider answers. An abandoned open closes
// its stream on arrival (the completion handler below), never
// handing it to the dead caller; a delivered stream is the
// caller's to close, exactly as a direct openInputStream, and a
// provider refusal (null) or an open failure (IOException)
// passes through unchanged.
internal suspend fun openInputStreamCancellable(
    ctx: Context,
    uri: Uri,
): InputStream? {
    val opened = CoroutineScope(
        currentCoroutineContext() + Dispatchers.IO + NonCancellable,
    ).async {
        ctx.contentResolver.openInputStream(uri)
    }
    try {
        return opened.await()
    } catch (t: CancellationException) {
        opened.invokeOnCompletion { cause ->
            if (cause == null) {
                runCatching { runBlocking { opened.await() }?.close() }
            }
        }
        throw t
    }
}

// The descriptor twin of openInputStreamCancellable, for the
// reads that need an fd rather than a stream (the native scan and
// extract, the seekable zip open, the space probes): the same
// detached NonCancellable async + cancellable await + close on
// arrival, so a cancellation lands while the provider's own
// openFileDescriptor is still blocked in binder -- a plain open
// there parks the calling thread past Stop with no stream or fd
// yet existing for any close handler to break. A delivered
// descriptor is the caller's to close, exactly as a direct
// openFileDescriptor; a provider refusal (null) or an open
// failure (the fd open's own exception) passes through unchanged.
internal suspend fun openFileDescriptorCancellable(
    ctx: Context,
    uri: Uri,
    mode: String = "r",
): ParcelFileDescriptor? {
    val opened = CoroutineScope(
        currentCoroutineContext() + Dispatchers.IO + NonCancellable,
    ).async {
        ctx.contentResolver.openFileDescriptor(uri, mode)
    }
    try {
        return opened.await()
    } catch (t: CancellationException) {
        opened.invokeOnCompletion { cause ->
            if (cause == null) {
                runCatching { runBlocking { opened.await() }?.close() }
            }
        }
        throw t
    }
}

// Up to maxBytes from stream, checking cancellation between reads.
private suspend fun readHeadBytes(stream: InputStream, maxBytes: Int): ByteArray =
    withStreamCloseOnCancel(stream) {
        val buf = ByteArray(maxBytes)
        var readTotal = 0
        while (readTotal < maxBytes) {
            currentCoroutineContext().ensureActive()
            val read = stream.read(buf, readTotal, maxBytes - readTotal)
            if (read <= 0) break
            readTotal += read
        }
        buf.copyOf(readTotal)
    }

// The refusal these head bytes carry before any reader runs, or
// null when they settle nothing: the spanned-zip marker refuses by
// bytes alone, whatever the name (a first segment renamed ".zip"
// would otherwise scan as an empty/partial zip instead of the
// multi-volume refusal), and a bare ".rNN" / ".zNN" name counts as
// multi-volume only when its head bytes carry that family's
// archive magic ("mario.z64" is an N64 ROM, not a ZIP volume).
private fun multiVolumeHeadRefusal(head: ByteArray, archiveName: String?): ArchiveRefusal? = when {
    isSpannedZipHead(head) -> ArchiveRefusal.MultiVolume
    archiveName?.hasBareMultiVolumeSuffix() == true &&
        bareVolumeMagicMatches(head, archiveName) -> ArchiveRefusal.MultiVolume
    else -> null
}

// One archive scan: a container-named multi-volume name (".part1.rar",
// ".7z.001") is refused before anything is read (the picker owns one
// document, and a lone volume can never be read whole); the head
// bytes are read next (memoized by the session, so sourceFor's own
// classification reuses them) and the spanned-zip / bare-volume
// refusals they settle run before the session's staging decision --
// those refusals cost four head bytes already in hand, while
// staging a pipe-backed first segment or bare volume would copy
// the whole segment to cache only to refuse it. A bare
// ".rNN" / ".zNN" name reaches the head bytes first and is refused
// the same way only once its bytes carry that family's magic, so a
// valid tar/7z merely renamed "game.r00" scans instead of refusing
// unread. Otherwise the head bytes pick the
// reader and the scan runs
// there. A uri that cannot be opened at all
// refuses Unreadable -- a failed scan, not an empty archive. Every
// entry carries the reader kind that produced it (see
// ArchiveEntryInfo), so later extracts never re-read the head
// bytes; session decides once per pick how this uri is read (see
// StagedArchiveSession.sourceFor): a pipe-backed archive with
// room to stage it (a 7z that fits, a streamable one only with
// twice its size free) is staged to the session's one cache copy
// and scanned there, a seekable one in place, and a streamable
// one not staged by the streaming reads it always had.
suspend fun scanArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
): ArchiveScan {
    if (archiveName?.isContainerMultiVolumeArchiveName() == true) {
        return ArchiveScan.Refused(ArchiveRefusal.MultiVolume)
    }
    // The head bytes first (memoized on the session, so the
    // staging decision below classifies from them without opening
    // the provider twice), and the refusals they settle before any
    // staging copy is made.
    val head = session.headFor(uri) ?: session.headBytesFor(ctx, uri)
    if (head != null) {
        multiVolumeHeadRefusal(head, archiveName)?.let { refusal ->
            return ArchiveScan.Refused(refusal)
        }
    }
    val stagedFile = when (val source = session.sourceFor(ctx, uri, archiveName)) {
        is ArchiveSource.Staged -> source.file
        is ArchiveSource.Refused -> return ArchiveScan.Refused(source.reason)
        ArchiveSource.InPlace -> null
    }
    val scanHead = head ?: if (stagedFile != null) {
        // The provider head could not be read but the session
        // holds a staged copy (staged under an earlier decision):
        // its bytes are the archive's, read from the copy.
        try {
            readArchiveHeadBytesFromFile(stagedFile).also { session.recordHeadFor(uri, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
        }
    } else {
        return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    if (head == null) {
        multiVolumeHeadRefusal(scanHead, archiveName)?.let { refusal ->
            return ArchiveScan.Refused(refusal)
        }
    }
    val kind = detectArchiveKind(scanHead, archiveName)
        ?: return ArchiveScan.Refused(ArchiveRefusal.Unsupported)
    val scan = try {
        when (kind) {
            ArchiveKind.Zip -> scanZipArchive(ctx, uri, archiveName, session)
            ArchiveKind.Native -> scanNativeArchive(ctx, uri, archiveName, session)
        }
    } catch (e: ZipScanRefusal) {
        ArchiveScan.Refused(e.refusal)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    // The staged-copy charge is the session's own once-per-pick
    // record (see StagedArchiveSession.stagedBytesFor), read once
    // here: the readers report no staged bytes of their own.
    return if (scan is ArchiveScan.Entries) {
        scan.copy(stagedArchiveBytes = session.stagedBytesFor(uri))
    } else {
        scan
    }
}

// The refusal a whole-entry extraction (or a bounded head) must
// stop with before writing anything, when the temp volume
// cannot hold what it is about to write: NotEnoughSpace when
// the bytes the extract will write -- the known entry size,
// capped at a bounded head's maxBytes -- exceed tmpRoot's usable
// space, and null when they fit, when nothing can be known
// ahead (a whole extract of unknown size: the readers' ENOSPC
// mapping then reports the same refusal mid-write; a finite
// maxBytes there is a cap the readers stop at, not a prediction
// of what the entry holds, so charging it against the volume
// would refuse every unknown-size entry on a volume holding
// less than the cap -- the cap bounds the inflate, the volume
// fill bounds itself mid-write), or when the volume's free
// space cannot be measured at all (an unmeasurable volume must
// not refuse every extract; the mid-write mapping still reports
// a fill). tmpRoot is created so the measurement reads the
// volume the temp will land on. Checked before the first byte
// is written so a pick-time or job-time whole-extract that
// cannot fit refuses cleanly instead of filling the cache
// volume and reading Unreadable.
internal fun archiveExtractSpaceRefusal(
    tmpRoot: File,
    entrySize: Long,
    maxBytes: Long,
): ArchiveRefusal? {
    val needed = when {
        entrySize >= 0 -> minOf(entrySize, maxBytes)
        else -> return null
    }
    if (needed <= 0L) return null
    runCatching { tmpRoot.mkdirs() }
    if (!tmpRoot.isDirectory) return null
    val usable = runCatching { tmpRoot.usableSpace }.getOrNull() ?: return null
    if (usable <= 0L) return null
    return if (needed > usable) ArchiveRefusal.NotEnoughSpace else null
}

// Extracts the entry at entryIndex to a fresh temp file under tmpRoot
// (the shared cia3ds-archive-tmp cache dir by default), at most
// maxBytes of it when the caller only needs a bounded head (the
// default extracts the whole entry: both readers stop at the head
// instead of inflating the entry's rest),
// through the reader kind the scan stamped on the entry.
// Returns ArchiveExtract.Refused (no temp left behind) when the
// entry is missing or the archive cannot be read there; only the
// caller's own cancellation throws. entrySize is the scanned size
// (-1 when the scan could not count one): the native reader
// refuses data longer or shorter than it when known. Cancelling
// the caller aborts between chunks (zip copy loop, native
// keepGoing alike), deletes the partial temp and propagates.
// session decides once per job how this uri is read
// (see StagedArchiveSession.sourceFor): a pipe-backed archive
// with room to stage it (a 7z that fits, a streamable one only
// with twice its size free) is extracted from the session's one
// staged copy, a seekable one in place, and a streamable one
// not staged by the streaming reads it always had.
suspend fun extractArchiveEntryToTemp(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entryIndex: Int,
    entryName: String,
    entrySize: Long = -1L,
    tmpRoot: File = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME),
    kind: ArchiveKind,
    session: StagedArchiveSession,
    maxBytes: Long = Long.MAX_VALUE,
    entryRawName: String? = null,
): ArchiveExtract {
    // The session's decision first, as in scanArchive: a staged
    // copy serves this extract without opening the provider, and
    // a memoized refusal for a format only seek can read (7z)
    // refuses here without reopening the pipe to re-peek.
    when (val source = session.sourceFor(ctx, archiveUri, archiveName)) {
        is ArchiveSource.Staged, ArchiveSource.InPlace -> Unit
        is ArchiveSource.Refused -> return ArchiveExtract.Refused(source.reason)
    }
    // The temp's volume checked before a byte is written (see
    // archiveExtractSpaceRefusal): a whole-entry extract that
    // cannot fit refuses NotEnoughSpace here instead of filling
    // the cache volume mid-extract. The readers check again on
    // their own entry points, for direct callers.
    archiveExtractSpaceRefusal(tmpRoot, entrySize, maxBytes)?.let { reason ->
        return ArchiveExtract.Refused(reason)
    }
    val extracted = when (kind) {
        ArchiveKind.Zip -> extractZipEntryToTemp(
            ctx, archiveUri, entryIndex, entryName, entrySize, tmpRoot, session, maxBytes,
            archiveName, entryRawName,
        )
        ArchiveKind.Native -> extractNativeEntryToTemp(
            ctx, archiveUri, archiveName, entryIndex, entryName, entrySize, tmpRoot, session,
            maxBytes,
        )
    }
    // The temp is the owner's until its finally (or the job it
    // was handed to) deletes it: each reader registers it with
    // the session before it starts writing (see
    // extractZipEntryToTemp / extractNativeEntryToTemp), so a
    // sweep on another tab spares it even while the extraction
    // is still running, not only once it has landed.
    return extracted
}

// The name/prefix classification for one archive entry: a plain-ROM
// entry whose retained header bytes pass the ROM-header test is Nds
// (with no info -- a prefix test produces none), one whose full
// 0x160 header fails it is NotNds (the full sniff starts with the
// same test, so the verdicts agree), and a plain-ROM entry shorter
// than the header is Unknown; a .cia is decided by the TWL prefix
// test, Unknown when the prefix settles nothing; anything else is
// NotNds. The one prefix classifier: settling, batch prep and
// naming all read verdicts made here (or by the full sniff in
// settleArchiveEntryVerdictDetailed).
fun classifyArchiveEntryPrefix(ctx: Context, entry: ArchiveEntryInfo): NdsVerdict = when {
    entry.name.isNdsRomName() -> {
        val prefix = entry.prefix
        if (prefix == null || prefix.size < NDS_HEADER_PREFIX_BYTES) {
            NdsVerdict.Unknown
        } else when (runCatching { Cia3ds.get(ctx).isNdsRomPrefix(prefix) }.getOrNull()) {
            true -> NdsVerdict.Nds()
            false -> NdsVerdict.NotNds
            null -> NdsVerdict.Unknown
        }
    }
    entry.name.isCiaName() -> when (
        entry.prefix?.let { runCatching { Cia3ds.get(ctx).isTwlCia(it) }.getOrNull() }
    ) {
        1 -> NdsVerdict.Nds()
        0 -> NdsVerdict.NotNds
        else -> NdsVerdict.Unknown
    }
    else -> NdsVerdict.NotNds
}

// The classification of one entry from a transient head read
// during a sequential scan (the native scan's entryHead offer,
// the streaming zip scan's read-through): the prefix classifier
// above when the head settles it, and -- when the head is the
// whole entry (entrySize == head.size, shorter than its ask) --
// the same prefix tests applied directly to the whole bytes,
// which is all the whole-entry sniff's short-prefix branch
// would read, without extracting the entry a second time.
// Anything else stays Unknown for the settling extraction.
// entryName is the scanned (sanitised) name the head was read
// under.
internal fun classifyArchiveEntryHead(
    ctx: Context,
    entryName: String,
    head: ByteArray,
    entrySize: Long,
    kind: ArchiveKind,
    entryIndex: Int,
): NdsVerdict {
    val settled = classifyArchiveEntryPrefix(
        ctx,
        ArchiveEntryInfo(entryName, entrySize, entryIndex, prefix = head, kind = kind),
    )
    if (settled != NdsVerdict.Unknown) return settled
    if (entrySize < 0 || entrySize != head.size.toLong()) {
        return NdsVerdict.Unknown
    }
    return when {
        entryName.isNdsRomName() ->
            when (runCatching { Cia3ds.get(ctx).isNdsRomPrefix(head) }.getOrNull()) {
                true -> NdsVerdict.Nds()
                false -> NdsVerdict.NotNds
                null -> NdsVerdict.Unknown
            }
        entryName.isCiaName() ->
            when (runCatching { Cia3ds.get(ctx).isTwlCia(head) }.getOrNull()) {
                1 -> NdsVerdict.Nds()
                0 -> NdsVerdict.NotNds
                else -> NdsVerdict.Unknown
            }
        else -> NdsVerdict.NotNds
    }
}

// One entry's settle outcome: its verdict, and the extraction
// refusal when the settling extraction itself refused (null for a
// settled verdict and for a sniff that merely failed). tile is
// the display tile built from a settling head's bytes while they
// were in hand (null when no head settled the entry here, so the
// caller builds it from the entry's retained bytes as before).
// extractedBytes is what this settle's extractions inflated (the
// bytes landed, or the cap a refusal spent), charged by the
// pick-time scan against MAX_ARCHIVE_TOTAL_BYTES across entries.
internal data class SettledArchiveEntry(
    val verdict: NdsVerdict,
    val refused: ArchiveExtract.Refused? = null,
    val tile: ArchiveEntryTile? = null,
    val extractedBytes: Long = 0L,
)

// The settled outcome for one archive entry: the prefix
// classification when it settles, otherwise a retained prefix
// shorter than its bound (which every reader only produces for a
// whole entry, see below) sniffed directly, otherwise a bounded
// head of the
// entry (keepBytesFor bytes -- all the prefix tests read) extracted
// and prefix-classified, and only when the head still settles
// nothing the full native sniff of the whole extracted entry. A
// head shorter than the bound is the whole entry, sniffed directly
// below. A failed sniff stays Unknown. Used for the
// pick-time settle in scanSettledArchive (which stamps the outcome
// on the entry, so batch prep never pays it again), batch prep's
// settle of an entry no scan tried, and the single-entry retry; the
// service reuses a carried NdsInfo and sniffs its own extracted temp
// only for a prefix-settled (info-less) verdict. A failed extraction
// settles Unknown for this entry alone -- never a throw that aborts
// a whole scan -- and rides along as the refusal so callers can show
// its plain reason (batch prep's skipped entries, the single-entry
// retry). maxExtractBytes bounds what this settle's extractions may
// inflate in all (the pick-time scan passes what remains of
// MAX_ARCHIVE_TOTAL_BYTES, so many heads that settle nothing cannot
// force a full inflate-and-delete per entry at pick time; past the
// bound the entry stays Unknown for a later on-demand settle, whose
// default is unbounded); a sized entry larger than what remains
// of the bound is not inflated at all (its truncated temp could
// settle nothing) -- a head may still settle from the prefix
// bytes it did land, as any bounded head does.

internal suspend fun settleArchiveEntryVerdictDetailed(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entry: ArchiveEntryInfo,
    session: StagedArchiveSession,
    maxExtractBytes: Long = Long.MAX_VALUE,
): SettledArchiveEntry {
    // A verdict a sequential scan already settled from its
    // transient head (see classifyArchiveEntryHead) stands: its
    // bytes were read in the scan's one pass, and re-settling here
    // would re-read the archive from its start for this entry.
    // An Unknown stamp is no stamp -- the retry paths re-settle
    // those by extraction, as before (skipping the bounded head
    // below when the scan's head already classified these bytes).
    if (entry.settleTried && entry.verdict != NdsVerdict.Unknown) {
        return SettledArchiveEntry(entry.verdict, entry.settleRefused)
    }
    val verdict = classifyArchiveEntryPrefix(ctx, entry)
    if (verdict != NdsVerdict.Unknown) return SettledArchiveEntry(verdict)
    // What this settle's extractions have inflated so far, against
    // maxExtractBytes (see sniffTmp: every return carries the
    // charge at its point, so the pick-time scan can total it).
    var extractedBytes = 0L
    // The full sniff of one extracted temp (the caller deletes it):
    // a failed sniff stays Unknown.
    suspend fun sniffTmp(tmp: File): SettledArchiveEntry = try {
        SettledArchiveEntry(
            when (val sniff = Cia3ds.get(ctx).ndsInfo(Uri.fromFile(tmp))) {
                is NdsSniffResult.Nds -> NdsVerdict.Nds(sniff.info)
                NdsSniffResult.NotNds -> NdsVerdict.NotNds
                is NdsSniffResult.Failed -> NdsVerdict.Unknown
            },
            extractedBytes = extractedBytes,
        )
    } catch (t: Throwable) {
        // ndsInfo already folds its own failures into Failed and lets
        // CancellationException through; this catch is the engine
        // load (Cia3ds.get) failing before the sniff could run.
        if (t is CancellationException) throw t
        SettledArchiveEntry(NdsVerdict.Unknown, extractedBytes = extractedBytes)
    }
    // Bounded head first: entries past the scan's retained-prefix
    // budget arrive with no prefix and an Unknown verdict, and the
    // tests that settle them read only the head bytes -- extracting
    // the whole entry (gigabytes, hundreds of times over at pick
    // time) to sniff a 16 KiB / 0x160 test is the waste this avoids.
    // A full retained prefix that settled nothing skips the head
    // (it already held these bytes) and falls to the whole sniff.
    // So does a head-tried entry (headTried): a sequential scan
    // already classified this entry's transient head -- the
    // identical bytes this head extract would read -- and left it
    // Unknown, so the head extract could only repeat that verdict
    // at the cost of a second lead-up inflation from the archive
    // start; the whole-entry sniff below is the one re-read left.
    val bound = keepBytesFor(entry.name)
    // A retained prefix shorter than the bound is the whole entry:
    // every reader retains to the entry's end when its ask is
    // unfilled (the zip readers' readPrefixBytes stops at the
    // entry's end, the native core's retention loop reads to EOF
    // unless the ask filled), and prefixes are kept whole-ask-or-
    // nothing, never partial. Sniff those bytes directly instead
    // of head-extracting them back out of the archive -- reopening
    // and re-inflating every preceding entry to re-read bytes
    // already in hand, per tiny entry.
    val retainedPrefix = entry.prefix
    if (bound > 0 && retainedPrefix != null && retainedPrefix.size < bound &&
        (entry.size < 0 || entry.size == retainedPrefix.size.toLong())
    ) {
        val tmp = archiveEntryTempFile(
            File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME), entry.name,
        )
        session.trackTempFile(tmp)
        return try {
            tmp.parentFile?.mkdirs()
            tmp.writeBytes(retainedPrefix)
            sniffTmp(tmp)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            SettledArchiveEntry(NdsVerdict.Unknown)
        } finally {
            session.dropTempFile(tmp)
        }
    }
    val haveFullPrefix = retainedPrefix != null && bound > 0 &&
        retainedPrefix.size >= bound
    // The head may inflate at most the bound and what is left of
    // this settle's extract budget; at zero left no extraction runs
    // and the entry stays Unknown below.
    val headCap = minOf(bound.toLong(), maxExtractBytes - extractedBytes)
    if (bound > 0 && headCap > 0 && !haveFullPrefix && !entry.headTried) {
        val headExtracted = try {
            extractArchiveEntryToTemp(
                ctx, archiveUri, archiveName, entry.index, entry.name, entry.size,
                kind = entry.kind, session = session, maxBytes = headCap,
                entryRawName = entry.rawName,
            )
        } catch (t: CancellationException) {
            throw t
        } catch (_: Throwable) {
            // Same contract as the whole extract below: Unknown for
            // this entry, never a throw out of a settle.
            return SettledArchiveEntry(
                NdsVerdict.Unknown, extractedBytes = extractedBytes + headCap,
            )
        }
        if (headExtracted is ArchiveExtract.Refused) {
            // Charge the cap the refused extract was allowed to
            // inflate: its temp is gone, its CPU was spent.
            return SettledArchiveEntry(
                NdsVerdict.Unknown, headExtracted,
                extractedBytes = extractedBytes + headCap,
            )
        }
        val headTmp = (headExtracted as ArchiveExtract.Extracted).file
        extractedBytes += headTmp.length()
        try {
            val headBytes = runCatching { headTmp.readBytes() }.getOrNull()
            val headVerdict = headBytes?.let { bytes ->
                classifyArchiveEntryPrefix(
                    ctx,
                    ArchiveEntryInfo(
                        entry.name, entry.size, entry.index,
                        prefix = bytes, kind = entry.kind,
                    ),
                )
            }
            if (headVerdict != null && headVerdict != NdsVerdict.Unknown) {
                // The tile is built now, from the head bytes in
                // hand: they drop with the temp, and rebuilding
                // later from the entry's (null) prefix would read
                // Placeholder for a settled entry.
                val tile = headBytes?.let { bytes ->
                    buildArchiveEntryTile(
                        ctx,
                        ArchiveEntryInfo(
                            entry.name, entry.size, entry.index,
                            prefix = bytes, kind = entry.kind,
                        ),
                        headVerdict,
                    )
                }
                return SettledArchiveEntry(
                    headVerdict, tile = tile, extractedBytes = extractedBytes,
                )
            }
            // A head shorter than its cap (or a known-size entry
            // within it) is the whole entry already: sniff it here
            // instead of extracting the same bytes again. A head the
            // budget cap cut short is neither (it reads to its cap,
            // not to the entry's end). Anything else falls through
            // to the whole-entry extract below.
            val headIsWhole = headTmp.length() < headCap ||
                (entry.size >= 0 && entry.size <= headCap)
            if (headIsWhole) return sniffTmp(headTmp)
        } finally {
            session.dropTempFile(headTmp)
        }
    }
    // Past this settle's extract budget no whole entry inflates:
    // the entry stays Unknown (its on-demand retry settles it) --
    // the pick-time scan's remaining budget is spent. A sized
    // entry larger than what remains stays Unknown the same way,
    // without inflating it: the truncated temp would settle
    // nothing from its short bytes, and refusing it on space
    // would charge the whole remaining budget for zero bytes
    // landed. The retry's default budget is unbounded. A
    // sizeless entry passes what remains as its extract cap
    // below: its readers stop at the cap (a truncated temp
    // settles nothing past its head bytes, as a sized entry's
    // would), so one sizeless entry cannot inflate a per-entry
    // cap past the aggregate budget and charge it only after
    // landing. The cap is not charged against the volume ahead
    // (see archiveExtractSpaceRefusal: an unknown size predicts
    // nothing, and the readers' ENOSPC mapping reports a fill).
    val wholeCap = if (maxExtractBytes == Long.MAX_VALUE) {
        Long.MAX_VALUE
    } else {
        maxExtractBytes - extractedBytes
    }
    if (wholeCap <= 0L || (entry.size >= 0 && entry.size > wholeCap)) {
        return SettledArchiveEntry(
            NdsVerdict.Unknown, extractedBytes = extractedBytes,
        )
    }
    // What a refused whole extract charges (see
    // SettledArchiveEntry): the refused temp is gone but the CPU
    // it spent is not refunded, so a sized entry charges its
    // declared size -- at most the wholeCap left, by the gate
    // above -- as the head leg charges its cap, instead of the
    // nothing that would hand the next entry the same remaining
    // budget to inflate again. A sizeless entry has no declared
    // size to charge: it charges what remained (the archive
    // total in an unbounded settle, where the charge is never
    // read). The one refusal that charges nothing is a sized
    // entry's not-enough-space: its space precheck refuses
    // before a byte is written, so nothing inflated. A sizeless
    // entry's precheck cannot refuse (no size is known ahead --
    // see archiveExtractSpaceRefusal), so its not-enough-space
    // is the readers' mid-write ENOSPC mapping, after inflating
    // up to the fill: it charges like any other refusal, or
    // every sizeless entry would fill the volume in turn
    // against the same remaining budget.
    val wholeRefusalCharge = if (entry.size >= 0) {
        entry.size
    } else {
        minOf(wholeCap, MAX_ARCHIVE_TOTAL_BYTES)
    }
    val extracted = try {
        extractArchiveEntryToTemp(
            ctx, archiveUri, archiveName, entry.index, entry.name, entry.size,
            kind = entry.kind, session = session, entryRawName = entry.rawName,
            maxBytes = if (entry.size >= 0L) Long.MAX_VALUE else wholeCap,
        )
    } catch (t: CancellationException) {
        throw t
    } catch (_: Throwable) {
        // extractArchiveEntryToTemp reports failures as Refused and
        // throws only cancellation; this catch keeps the settle's
        // contract (Unknown for this entry) even against a reader
        // that throws anyway.
        return SettledArchiveEntry(
            NdsVerdict.Unknown, extractedBytes = extractedBytes + wholeRefusalCharge,
        )
    }
    if (extracted is ArchiveExtract.Refused) {
        return SettledArchiveEntry(
            NdsVerdict.Unknown, extracted,
            extractedBytes = extractedBytes +
                if (extracted.reason == ArchiveRefusal.NotEnoughSpace &&
                    entry.size >= 0
                ) {
                    0L
                } else {
                    wholeRefusalCharge
                },
        )
    }
    val tmp = (extracted as ArchiveExtract.Extracted).file
    extractedBytes += tmp.length()
    return try {
        sniffTmp(tmp)
    } finally {
        session.dropTempFile(tmp)
    }
}

// The display tile for one settled entry, from the bytes its scan
// retained: a full-sniff verdict's info mirrors onto the tile; a
// prefix-settled plain ROM builds its header/banner tile info from
// the retained bytes (banner possibly null -- a header-only tile);
// a settled 3DS entry builds its title fields from the retained
// prefix; anything else (no bytes kept, a sniff that settled
// nothing) is the placeholder the UI later replaces when a sniff
// settles the entry with real info. Display only: see
// ArchiveEntryTile.
fun buildArchiveEntryTile(
    ctx: Context,
    entry: ArchiveEntryInfo,
    verdict: NdsVerdict,
): ArchiveEntryTile {
    (verdict as? NdsVerdict.Nds)?.info?.let { return ArchiveEntryTile.Nds(it) }
    if (entry.name.isNdsRomName() && verdict is NdsVerdict.Nds) {
        val info = entry.prefix?.let { prefix ->
            runCatching { Cia3ds.get(ctx).ndsTileInfo(prefix, entry.banner) }
                .getOrNull()
        }
        if (info != null) return ArchiveEntryTile.Nds(info)
    }
    if (verdict == NdsVerdict.NotNds) {
        val preview = entry.prefix?.let { prefix ->
            runCatching { Cia3ds.get(ctx).ciaTileInfo(prefix) }.getOrNull()
        }
        if (preview != null) return ArchiveEntryTile.ThreeDs(preview)
    }
    return ArchiveEntryTile.Placeholder
}

// Pick-time archive index: one scan of the archive, kept in UI state
// so batch prep never re-scans the archive per entry. Only supported
// inputs are indexed, matching what the pickers accept. Each
// surviving entry's verdict is settled here, once, and stored on the
// entry with the settle's outcome (settleTried/settleRefused):
// composition, the format rows, naming and batch prep then all read
// the stored verdict instead of paying another classification per
// use -- an entry the scan already tried and left Unknown is never
// extracted again by prep to rediscover the same outcome. The
// retained prefix bytes are dropped once the verdict settles; only
// an entry still Unknown keeps them, for a later re-settle's prefix
// test (the single-entry retry).
suspend fun scanSettledArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
): ArchiveScan {
    // One staged copy for the whole pick: the caller-owned session
    // is staged once here and every settling extraction -- here,
    // at batch prep's retry and in the service job -- reuses it,
    // instead of a fresh whole-archive copy per phase. The session
    // is NOT closed here: its owner deletes it when the pick is
    // replaced/cleared or its job ends.
    return when (val scan = scanArchive(ctx, uri, archiveName, session)) {
        is ArchiveScan.Refused -> scan
        is ArchiveScan.Entries -> {
            val out = mutableListOf<ArchiveEntryInfo>()
            // What the settles below have inflated so far, charged
            // against MAX_ARCHIVE_TOTAL_BYTES across entries like
            // the scan's own reads: past it, a settle extracts
            // nothing and its entry stays Unknown (every sized
            // settle charge is capped at what remained, and a
            // sizeless settle's landed length is clamped by the
            // coerce below, so the subtraction cannot underflow).
            var settleExtractedBytes = 0L
            for (entry in scan.entries.filter { it.name.isSupportedInputName() }) {
                // Head-settled entries return from the settle
                // without suspending, so without this check a
                // cancelled scan would classify up to the entry
                // cap before the caller's join could land.
                currentCoroutineContext().ensureActive()
                val settled = settleArchiveEntryVerdictDetailed(
                    ctx, uri, archiveName, entry, session,
                    maxExtractBytes =
                        (MAX_ARCHIVE_TOTAL_BYTES - settleExtractedBytes)
                            .coerceAtLeast(0L),
                )
                settleExtractedBytes += settled.extractedBytes
                val verdict = settled.verdict
                out += ArchiveEntryInfo(
                    entry.name,
                    entry.size,
                    entry.index,
                    // The tile is built from the retained bytes
                    // before they drop: they stay only on an
                    // unsettled entry (the settling sniff's
                    // re-check, and the banner window beside the
                    // prefix for a later retry's tile -- past the
                    // tile built here it would only repeat).
                    prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                    banner = if (verdict == NdsVerdict.Unknown) entry.banner else null,
                    // A tile already built from a transient head
                    // (see NativeArchive / ZipArchive) or from the
                    // settle's head bytes stands: those bytes are
                    // dropped, so rebuilding here from
                    // entry.prefix would read Placeholder.
                    tile = entry.tile ?: settled.tile
                        ?: buildArchiveEntryTile(ctx, entry, verdict),
                    verdict = verdict,
                    kind = entry.kind,
                    settleTried = true,
                    settleRefused = settled.refused,
                    headTried = entry.headTried,
                    rawName = entry.rawName,
                )
            }
            ArchiveScan.Entries(
                out,
                stagedArchiveBytes = scan.stagedArchiveBytes,
                // The entries this settle dropped by name, in
                // scan order, beside any names the reader itself
                // already skipped (the native scan's hardlink /
                // symlink / non-regular names, in header order):
                // carried so the tile and the log can name what
                // was skipped (the count alone would read as if
                // the archive held fewer files than it does).
                skippedEntryNames = scan.entries
                    .filterNot { it.name.isSupportedInputName() }
                    .map { it.name } + scan.skippedEntryNames,
            )
        }
    }
}

// One staging attempt's outcome: the staged cache file (owned by
// the session or call that staged it), or the refusal that stopped
// it -- NotEnoughSpace when the archive does not fit the cache
// volume, Unreadable for every other failure.
internal sealed interface ArchiveStaging {
    data class Staged(val file: File) : ArchiveStaging
    data class Refused(val reason: ArchiveRefusal) : ArchiveStaging
}

// How one archive uri is read for the rest of a pick/job, decided
// once by StagedArchiveSession.sourceFor: from the session's one
// staged cache copy, from the provider uri in place (a seekable
// fd, or a streamable format not staged or whose staging was
// refused), or not at all -- staging refused for a format only
// seek can read (7z), reported with the staging refusal's reason.
internal sealed interface ArchiveSource {
    data class Staged(val file: File) : ArchiveSource
    data object InPlace : ArchiveSource
    data class Refused(val reason: ArchiveRefusal) : ArchiveSource
}

// Every StagedArchiveSession not yet closed, held weakly so a
// session its owner dropped without closing stops sparing its
private object LiveStagedArchiveSessions {
    private val sessions: MutableSet<StagedArchiveSession> =
        Collections.newSetFromMap(WeakHashMap<StagedArchiveSession, Boolean>())

    fun register(session: StagedArchiveSession) {
        synchronized(sessions) { sessions.add(session) }
    }

    fun unregister(session: StagedArchiveSession) {
        synchronized(sessions) { sessions.remove(session) }
    }

    fun liveFiles(): Set<File> = synchronized(sessions) {
        sessions.flatMap { it.sparedFiles() }.toSet()
    }
}

class StagedArchiveSession {
    private val byUri = ConcurrentHashMap<String, ArchiveStaging>()
    private val inPlaceByUri = ConcurrentHashMap.newKeySet<String>()
    private val headByUri = ConcurrentHashMap<String, ByteArray>()
    private val seekableZipByUri = ConcurrentHashMap<String, SeekableZip>()
    private val streamingOnlyByUri = ConcurrentHashMap.newKeySet<String>()
    private val zipRawEntryNamesByUri = ConcurrentHashMap<String, List<String?>>()
    private val liveTempFiles = ConcurrentHashMap.newKeySet<File>()

    init {
        LiveStagedArchiveSessions.register(this)
    }

    internal fun isStreamingOnly(uri: Uri): Boolean =
        uri.toString() in streamingOnlyByUri

    internal fun recordStreamingOnly(uri: Uri) {
        streamingOnlyByUri.add(uri.toString())
    }

    internal fun cachedSeekableZip(uri: Uri): SeekableZip? =
        seekableZipByUri[uri.toString()]

    internal fun cacheSeekableZip(uri: Uri, zip: SeekableZip): SeekableZip {
        val existing = seekableZipByUri.putIfAbsent(uri.toString(), zip)
        if (existing == null) return zip
        runCatching { zip.close() }
        return existing
    }

    internal fun recordZipEntryRawNames(uri: Uri, entries: List<ArchiveEntryInfo>) {
        zipRawEntryNamesByUri[uri.toString()] = entries.map { it.rawName }
    }

    internal fun zipEntryRawName(uri: Uri, entryIndex: Int): String? =
        zipRawEntryNamesByUri[uri.toString()]?.getOrNull(entryIndex)

    internal fun evictSeekableZip(uri: Uri) {
        recordStreamingOnly(uri)
        seekableZipByUri.remove(uri.toString())?.let { held ->
            runCatching { held.close() }
        }
    }

    internal suspend fun stageFor(
        ctx: Context,
        uri: Uri,
        reportedSize: Long,
        freeBytes: Long?,
    ): ArchiveStaging {
        val key = uri.toString()
        byUri[key]?.let { return it }
        val fresh = stageArchiveToCache(ctx, uri, reportedSize, freeBytes, session = this)
        val existing = byUri.putIfAbsent(key, fresh)
        if (existing == null) {
            if (fresh is ArchiveStaging.Staged) untrackTempFile(fresh.file)
            return fresh
        }
        if (fresh is ArchiveStaging.Staged) dropTempFile(fresh.file)
        return existing
    }

    internal fun stagedBytesFor(uri: Uri): Long =
        (byUri[uri.toString()] as? ArchiveStaging.Staged)?.file?.length() ?: 0L

    internal fun stagedFileFor(uri: Uri): File? =
        (byUri[uri.toString()] as? ArchiveStaging.Staged)?.file

    internal fun headFor(uri: Uri): ByteArray? = headByUri[uri.toString()]

    internal fun recordHeadFor(uri: Uri, head: ByteArray) {
        headByUri[uri.toString()] = head
    }

    internal suspend fun headBytesFor(ctx: Context, uri: Uri): ByteArray? {
        val key = uri.toString()
        headByUri[key]?.let { return it }
        return try {
            readArchiveHeadBytes(ctx, uri).also { headByUri[key] = it }
        } catch (t: CancellationException) {
            throw t
        } catch (_: Throwable) {
            null
        }
    }

    internal suspend fun sourceFor(
        ctx: Context,
        uri: Uri,
        archiveName: String? = null,
    ): ArchiveSource {
        val key = uri.toString()
        stagedFileFor(uri)?.let { return ArchiveSource.Staged(it) }
        (byUri[key] as? ArchiveStaging.Refused)?.let { refused ->
            val head = headBytesFor(ctx, uri) ?: return ArchiveSource.InPlace
            return if (isSevenZipHead(head)) {
                ArchiveSource.Refused(refused.reason)
            } else {
                ArchiveSource.InPlace
            }
        }
        if (key in inPlaceByUri) return ArchiveSource.InPlace
        if (!inputNeedsStaging(ctx, uri)) {
            inPlaceByUri.add(key)
            return ArchiveSource.InPlace
        }
        val head = headBytesFor(ctx, uri) ?: return ArchiveSource.InPlace
        multiVolumeHeadRefusal(head, archiveName)?.let { refusal ->
            return ArchiveSource.Refused(refusal)
        }
        val reportedSize = runCatching {
            androidx.documentfile.provider.DocumentFile.fromSingleUri(ctx, uri)?.length()
        }.getOrNull() ?: -1L
        val freeBytes = runCatching {
            StatFs(ctx.cacheDir.path).availableBytes
        }.getOrNull()
        if (!isSevenZipHead(head) &&
            !streamableArchiveStageHasRoom(reportedSize, freeBytes)
        ) {
            inPlaceByUri.add(key)
            return ArchiveSource.InPlace
        }
        return when (val staged = stageFor(ctx, uri, reportedSize, freeBytes)) {
            is ArchiveStaging.Staged -> ArchiveSource.Staged(staged.file)
            is ArchiveStaging.Refused ->
                if (isSevenZipHead(head)) {
                    ArchiveSource.Refused(staged.reason)
                } else {
                    ArchiveSource.InPlace
                }
        }
    }

    internal fun stagedFiles(): Set<File> =
        byUri.values.filterIsInstance<ArchiveStaging.Staged>().map { it.file }.toSet()

    internal fun trackTempFile(file: File) {
        liveTempFiles.add(file)
    }

    internal fun untrackTempFile(file: File) {
        liveTempFiles.remove(file)
    }

    internal fun dropTempFile(file: File): Boolean {
        val deleted = runCatching { file.delete() }.getOrDefault(false) == true ||
            !file.exists()
        untrackTempFile(file)
        return deleted
    }

    internal fun sparedFiles(): Set<File> = stagedFiles() + liveTempFiles

    internal fun close() {
        LiveStagedArchiveSessions.unregister(this)
        val staged = byUri.values.toList()
        byUri.clear()
        inPlaceByUri.clear()
        headByUri.clear()
        val zips = seekableZipByUri.values.toList()
        seekableZipByUri.clear()
        streamingOnlyByUri.clear()
        zipRawEntryNamesByUri.clear()
        liveTempFiles.clear()
        staged.forEach { staging ->
            if (staging is ArchiveStaging.Staged) staging.file.delete()
        }
        zips.forEach { held -> runCatching { held.close() } }
    }
}

internal fun sweepArchiveTmpDir(ctx: Context, spare: Set<File> = emptySet()) {
    val sparedPaths = (spare + LiveStagedArchiveSessions.liveFiles())
        .map { it.absolutePath }.toSet()
    for (dirName in listOf(ARCHIVE_TMP_DIR_NAME, LEGACY_ARCHIVE_TMP_DIR_NAME)) {
        val tmpRoot = File(ctx.cacheDir, dirName)
        tmpRoot.listFiles()?.forEach { file ->
            if (file.absolutePath !in sparedPaths) {
                runCatching { file.delete() }
            }
        }
        if (dirName == LEGACY_ARCHIVE_TMP_DIR_NAME) {
            runCatching { tmpRoot.delete() }
        }
    }
}

internal class ArchiveStageCapExceeded : Exception("archive staging exceeds its space cap")

internal suspend fun stageArchiveToCache(
    ctx: Context,
    uri: Uri,
    reportedSize: Long,
    freeBytes: Long?,
    session: StagedArchiveSession? = null,
): ArchiveStaging {
    val tmpRoot = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME)
    tmpRoot.mkdirs()
    val freeAtStart = freeBytes
    if (freeAtStart == null) {
        Log.w(TAG, "archive staging refused: free space in cache cannot be measured")
        return ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
    }
    if (reportedSize > 0 && freeAtStart < reportedSize) {
        Log.w(TAG, "archive staging refused: needs $reportedSize bytes, $freeAtStart free in cache")
        return ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
    }
    val capBytes = if (reportedSize > 0) {
        val slack = 1024L * 1024L
        val nearReported =
            if (reportedSize > Long.MAX_VALUE - slack) Long.MAX_VALUE
            else reportedSize + slack
        minOf(freeAtStart, nearReported)
    } else {
        freeAtStart
    }
    val stage = File(tmpRoot, UUID.randomUUID().toString() + ".stage")
    session?.trackTempFile(stage)
    return try {
        val input = openInputStreamCancellable(ctx, uri)
            ?: throw IOException("could not open archive: $uri")
        val copied = withStreamCloseOnCancel(input) {
            input.use { stream ->
                stage.outputStream().use { out ->
                    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
                    var written = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buf)
                        if (read <= 0) break
                        if (written + read > capBytes) throw ArchiveStageCapExceeded()
                        try {
                            out.write(buf, 0, read)
                        } catch (t: Throwable) {
                            if (isNoSpaceError(t)) throw ArchiveStageCapExceeded()
                            throw t
                        }
                        written += read
                    }
                    written
                }
            }
        }
        if (reportedSize > 0 && copied < reportedSize) {
            session?.dropTempFile(stage)
            Log.w(
                TAG,
                "archive staging refused: provider reported $reportedSize bytes, staged $copied",
            )
            return ArchiveStaging.Refused(ArchiveRefusal.Unreadable)
        }
        ArchiveStaging.Staged(stage)
    } catch (t: ArchiveStageCapExceeded) {
        session?.dropTempFile(stage)
        Log.w(
            TAG,
            "archive staging refused: needs more than $capBytes free bytes in cache",
        )
        ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
    } catch (t: CancellationException) {
        session?.dropTempFile(stage)
        throw t
    } catch (t: Throwable) {
        session?.dropTempFile(stage)
        if (isNoSpaceError(t)) {
            Log.w(TAG, "archive staging refused: cache volume full", t)
            ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
        } else {
            Log.w(TAG, "archive staging failed", t)
            ArchiveStaging.Refused(ArchiveRefusal.Unreadable)
        }
    }
}

internal fun isNoSpaceError(t: Throwable): Boolean =
    generateSequence(t as Throwable?) { it.cause }.any { cause ->
        if (cause is ErrnoException && cause.errno == OsConstants.ENOSPC) {
            return@any true
        }
        val message = cause.message ?: return@any false
        message.contains("ENOSPC", ignoreCase = true) ||
            message.contains("No space left", ignoreCase = true)
    }

private const val TAG = "cia3ds-archive"
