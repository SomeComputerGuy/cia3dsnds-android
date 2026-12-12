// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.util.Log
import io.github.cia3ds.R
import io.github.cia3ds.jni.ArchiveStatus
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.GamePreview
import io.github.cia3ds.jni.NdsInfo
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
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

// Aggregate budget for the prefix bytes one scan retains across all
// entries (each entry's own keeping is keepBytesFor's): an entry
// keeps its prefix only when the full ask fits what remains of the
// budget (no partial prefixes), so past that, later entries are
// kept without a prefix and their verdict settles from the
// extracted entry instead. Without it, 10,000 .cia-named entries
// would hold ~160 MiB of prefixes at pick time.
const val MAX_RETAINED_PREFIX_BYTES = 4 * 1024 * 1024

// The cache directory every archive temp lives in: extracted-entry
// temps (one at a time per service item, deleted by their owner)
// and the staged copy a pipe-backed 7z is scanned/extracted from
// (held by the one StagedArchiveSession a pick owns from its scan
// through batch prep and into its service job, deleted when the
// pick is replaced/cleared or the job ends).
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
// keeps the prefix bytes only while the verdict is Unknown, for the
// settling sniff's re-check. kind is the reader detectArchiveKind
// picked for this archive, stamped by scanArchive so extraction
// dispatches without re-reading head bytes; null on an entry no
// scan stamped (detected again at extract time as a fallback).
class ArchiveEntryInfo(
    val name: String,
    val size: Long,
    val index: Int,
    val prefix: ByteArray? = null,
    val banner: ByteArray? = null,
    val tile: ArchiveEntryTile? = null,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
    val kind: ArchiveKind? = null,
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
// (see scanSettledArchive), so the pick can say what it skipped
// instead of quietly counting fewer files than the archive holds;
// a raw reader scan leaves that list empty.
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

// The refusal one native status maps to, or null where the status
// is not a refusal the caller reports that way: OK (entries ride
// along), NEEDS_SEEK (the caller stages and retries) and CANCELLED
// (the caller's own cancellation, re-thrown as such) stay with the
// caller. An unknown code reads Unreadable, never a guessed
// success.
internal fun refusalForArchiveStatus(status: Int): ArchiveRefusal? = when (status) {
    ArchiveStatus.OK, ArchiveStatus.NEEDS_SEEK, ArchiveStatus.CANCELLED -> null
    ArchiveStatus.NOT_ARCHIVE, ArchiveStatus.UNSUPPORTED -> ArchiveRefusal.Unsupported
    ArchiveStatus.ENCRYPTED -> ArchiveRefusal.Encrypted
    ArchiveStatus.MULTI_VOLUME -> ArchiveRefusal.MultiVolume
    ArchiveStatus.DICT_TOO_LARGE -> ArchiveRefusal.DictionaryTooLarge
    ArchiveStatus.CORRUPT -> ArchiveRefusal.Damaged
    ArchiveStatus.TOO_MANY_ENTRIES -> ArchiveRefusal.TooManyEntries
    ArchiveStatus.ENTRY_TOO_LARGE -> ArchiveRefusal.EntryTooLarge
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
    val input = ctx.contentResolver.openInputStream(uri)
        ?: throw IOException("could not open archive: $uri")
    return input.use { stream ->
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
}

// One archive scan: a multi-volume name is refused before anything
// is read (the picker owns one document, and a lone volume can
// never be read whole); otherwise the head bytes pick the reader
// and the scan runs there. A uri that cannot be opened at all
// refuses Unreadable -- a failed scan, not an empty archive. The
// detected kind is stamped on every entry (see ArchiveEntryInfo)
// so later extracts never re-read the head bytes; session, when
// given, holds the one staged copy a pipe-backed archive needs
// for the caller's whole pick instead of staging
// per call.
suspend fun scanArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession? = null,
): ArchiveScan {
    if (archiveName?.isMultiVolumeArchiveName() == true) {
        return ArchiveScan.Refused(ArchiveRefusal.MultiVolume)
    }
    val head = try {
        readArchiveHeadBytes(ctx, uri)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    val kind = detectArchiveKind(head, archiveName)
        ?: return ArchiveScan.Refused(ArchiveRefusal.Unsupported)
    val scan = try {
        when (kind) {
            ArchiveKind.Zip -> scanZipArchive(ctx, uri, archiveName)
            ArchiveKind.Native -> scanNativeArchive(ctx, uri, archiveName, session)
        }
    } catch (e: ZipScanRefusal) {
        ArchiveScan.Refused(e.refusal)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    return if (scan is ArchiveScan.Entries) {
        scan.copy(entries = scan.entries.map { entry ->
            if (entry.kind == null) {
                ArchiveEntryInfo(
                    entry.name, entry.size, entry.index,
                    prefix = entry.prefix, banner = entry.banner,
                    tile = entry.tile, verdict = entry.verdict, kind = kind,
                )
            } else {
                entry
            }
        })
    } else {
        scan
    }
}

// Extracts the entry at entryIndex to a fresh temp file under tmpRoot
// (the shared cia3ds-archive-tmp cache dir by default), through the
// reader kind names -- the kind scanArchive stamped on the entry,
// detected from the head bytes only when the caller carries none.
// Returns ArchiveExtract.Refused (no temp left behind) when the
// entry is missing or the archive cannot be read there; only the
// caller's own cancellation throws. entrySize is the scanned size
// (-1 when the scan could not count one): the native reader
// refuses data longer or shorter than it when known. Cancelling
// the caller aborts between chunks (zip copy loop, native
// keepGoing alike), deletes the partial temp and propagates.
// session, when given, holds the one staged copy a pipe-backed
// archive needs for the caller's whole job instead of staging per
// entry.
suspend fun extractArchiveEntryToTemp(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entryIndex: Int,
    entryName: String,
    entrySize: Long = -1L,
    tmpRoot: File = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME),
    kind: ArchiveKind? = null,
    session: StagedArchiveSession? = null,
): ArchiveExtract {
    val reader = kind ?: run {
        val head = try {
            readArchiveHeadBytes(ctx, archiveUri)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
        }
        detectArchiveKind(head, archiveName)
            ?: return ArchiveExtract.Refused(ArchiveRefusal.Unsupported)
    }
    return when (reader) {
        ArchiveKind.Zip -> extractZipEntryToTemp(
            ctx, archiveUri, entryIndex, entryName, entrySize, tmpRoot,
        )
        ArchiveKind.Native -> extractNativeEntryToTemp(
            ctx, archiveUri, archiveName, entryIndex, entryName, entrySize, tmpRoot, session,
        )
    }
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
// settleArchiveEntryVerdict).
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

// The settled verdict for one archive entry: the prefix
// classification when it settles, otherwise the full native sniff of
// the extracted entry. A failed sniff stays Unknown. Used for the
// pick-time settle in scanSettledArchive and batch prep's retry of
// any entry still Unknown; the service reuses a carried NdsInfo and
// sniffs its own extracted temp only for a prefix-settled
// (info-less) verdict. A failed extraction settles Unknown for this
// entry alone -- never a throw that aborts a whole scan -- and the
// detailed form below carries that refusal so callers can show its
// plain reason (batch prep's skipped entries, the single-entry
// retry).
suspend fun settleArchiveEntryVerdict(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entry: ArchiveEntryInfo,
    session: StagedArchiveSession? = null,
): NdsVerdict = settleArchiveEntryVerdictDetailed(
    ctx, archiveUri, archiveName, entry, session,
).verdict

// One entry's settle outcome: its verdict, and the extraction
// refusal when the settling extraction itself refused (null for a
// settled verdict and for a sniff that merely failed).
internal data class SettledArchiveEntry(
    val verdict: NdsVerdict,
    val refused: ArchiveExtract.Refused? = null,
)

internal suspend fun settleArchiveEntryVerdictDetailed(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entry: ArchiveEntryInfo,
    session: StagedArchiveSession? = null,
): SettledArchiveEntry {
    val verdict = classifyArchiveEntryPrefix(ctx, entry)
    if (verdict != NdsVerdict.Unknown) return SettledArchiveEntry(verdict)
    val extracted = try {
        extractArchiveEntryToTemp(
            ctx, archiveUri, archiveName, entry.index, entry.name, entry.size,
            kind = entry.kind, session = session,
        )
    } catch (t: CancellationException) {
        throw t
    } catch (_: Throwable) {
        // extractArchiveEntryToTemp reports failures as Refused and
        // throws only cancellation; this catch keeps the settle's
        // contract (Unknown for this entry) even against a reader
        // that throws anyway.
        return SettledArchiveEntry(NdsVerdict.Unknown)
    }
    if (extracted is ArchiveExtract.Refused) {
        return SettledArchiveEntry(NdsVerdict.Unknown, extracted)
    }
    val tmp = (extracted as ArchiveExtract.Extracted).file
    return try {
        SettledArchiveEntry(
            when (val sniff = Cia3ds.get(ctx).ndsInfo(Uri.fromFile(tmp))) {
                is NdsSniffResult.Nds -> NdsVerdict.Nds(sniff.info)
                NdsSniffResult.NotNds -> NdsVerdict.NotNds
                is NdsSniffResult.Failed -> NdsVerdict.Unknown
            },
        )
    } catch (t: Throwable) {
        // ndsInfo already folds its own failures into Failed and lets
        // CancellationException through; this catch is the engine
        // load (Cia3ds.get) failing before the sniff could run.
        if (t is CancellationException) throw t
        SettledArchiveEntry(NdsVerdict.Unknown)
    } finally {
        runCatching { tmp.delete() }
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
// entry: composition, the format rows, naming and batch prep then
// all read the stored verdict instead of paying another
// classification per use. The retained prefix bytes are dropped once
// the verdict settles; only an entry whose settling sniff failed
// (verdict still Unknown) keeps them, for the settling sniff's .cia
// re-check at batch prep.
suspend fun scanSettledArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession? = null,
): ArchiveScan {
    // One staged copy for the whole pick: the caller-owned session
    // (when given) is staged once here and every settling
    // extraction -- here, at batch prep's retry and in the service
    // job -- reuses it, instead of a fresh whole-archive copy per
    // phase. A caller-supplied session is NOT closed here: its
    // owner deletes it when the pick is replaced/cleared or its
    // job ends. With no session the scan owns a local one and
    // closes it, as before.
    val ownedSession = session ?: StagedArchiveSession()
    try {
        return when (val scan = scanArchive(ctx, uri, archiveName, ownedSession)) {
            is ArchiveScan.Refused -> scan
            is ArchiveScan.Entries -> {
                val out = mutableListOf<ArchiveEntryInfo>()
                for (entry in scan.entries.filter { it.name.isSupportedInputName() }) {
                    val verdict = settleArchiveEntryVerdict(ctx, uri, archiveName, entry, ownedSession)
                    out += ArchiveEntryInfo(
                        entry.name,
                        entry.size,
                        entry.index,
                        // The tile is built from the retained bytes
                        // before they drop: they stay only on an
                        // unsettled entry (the settling sniff's
                        // re-check), the banner window never past
                        // the tile it built.
                        prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                        tile = buildArchiveEntryTile(ctx, entry, verdict),
                        verdict = verdict,
                        kind = entry.kind,
                    )
                }
                ArchiveScan.Entries(
                    out,
                    stagedArchiveBytes = maxOf(
                        scan.stagedArchiveBytes,
                        ownedSession.stagedBytesFor(uri),
                    ),
                    // The entries this settle dropped by name, in
                    // scan order: carried so the tile and the log
                    // can name what was skipped (the count alone
                    // would read as if the archive held fewer
                    // files than it does).
                    skippedEntryNames = scan.entries
                        .filterNot { it.name.isSupportedInputName() }
                        .map { it.name },
                )
            }
        }
    } finally {
        if (session == null) {
            ownedSession.close()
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

// The one staged copy a pipe-backed archive needs for one pick:
// owned by the caller from its scan through batch prep's settle
// retry and handed into the service job (on the job's archive
// items), so the archive is copied to cache once per pick, not
// once per phase. stageArchiveToCache runs once per archive uri
// (a refusal is memoized with it, so a dozen entries never
// re-copy or re-refuse the same archive), every scan/extract in
// the pick reads the same staged file, and close() deletes it
// when the pick is replaced/cleared or the job ends. close() is
// idempotent (the pick still holds the reference after its job
// has closed it, and resets after that must stay harmless). With
// no session the readers stage for the one call and delete in
// their own finally, as before.
//
// The session is shared between threads by design -- the UI reads
// stagedBytesFor on the main thread (space preflight), close()
// runs there (pick reset / scan relaunch) and on the service
// thread (job end), while stageFor copies on IO coroutines -- so
// the map is a ConcurrentHashMap and the copy itself runs outside
// any lock (it can take minutes on a whole archive; holding one
// across it would block the main-thread reads). Install is
// putIfAbsent after the copy: the loser of a concurrent stage
// deletes its duplicate and returns the winner. close() sets the
// closed flag and snapshots+clears the map under a short lock
// that only serialises the flag with install/snapshot (never the
// copy); a stageFor that finishes copying after close() sees the
// flag, deletes its own copy and refuses instead of resurrecting
// an entry no map owns. A closed session refuses every later stage
// as Unreadable without copying again: its pick is over, and the
// caller reports the same unreadable archive a failed stage does
// instead of reading a stage file close() already deleted.
class StagedArchiveSession {
    private val byUri = ConcurrentHashMap<String, ArchiveStaging>()

    // Each staged file's length, recorded once when its stage is
    // installed (a staged copy never changes size): stagedBytesFor
    // reads this instead of statting the same file once per item.
    private val stagedBytesByUri = ConcurrentHashMap<String, Long>()

    // Guards only closed + install/snapshot below, held for map
    // operations alone -- never across a staging copy.
    private val installLock = Any()

    @Volatile
    private var closed = false

    internal suspend fun stageFor(ctx: Context, uri: Uri): ArchiveStaging =
        stageForKey(uri.toString()) { stageArchiveToCache(ctx, uri) }

    // stageFor's shape over a bare key and stager, so the
    // close-vs-late-stage and duplicate-stage races are unit
    // testable without a Context: one shared outcome per key (a
    // refusal memoizes with its copy), the copy computed outside
    // any lock and installed with putIfAbsent (the loser deletes
    // its duplicate stage), and a closed session refusing a late
    // stage after deleting the copy it just made.
    internal suspend fun stageForKey(
        key: String,
        stager: suspend () -> ArchiveStaging,
    ): ArchiveStaging {
        if (closed) return ArchiveStaging.Refused(ArchiveRefusal.Unreadable)
        byUri[key]?.let { return it }
        val fresh = stager()
        var winner: ArchiveStaging? = null
        synchronized(installLock) {
            if (!closed) {
                val existing = byUri.putIfAbsent(key, fresh)
                winner = existing ?: fresh
                if (existing == null && fresh is ArchiveStaging.Staged) {
                    stagedBytesByUri[key] = fresh.file.length()
                }
            }
        }
        val installed = winner
        if (installed == null || closed) {
            // Closed while the copy ran (or just after we installed
            // it, before close()'s snapshot): our copy is the
            // session's to delete no longer -- close() owns any
            // winner another thread installed; ours is deleted
            // here, whoever else may also delete it.
            if (fresh is ArchiveStaging.Staged) {
                runCatching { fresh.file.delete() }
            }
            return ArchiveStaging.Refused(ArchiveRefusal.Unreadable)
        }
        if (installed !== fresh && fresh is ArchiveStaging.Staged) {
            runCatching { fresh.file.delete() }
        }
        return installed
    }

    // The staged copy's length for this uri, 0 when this session
    // holds none for it (never staged, staging refused, or already
    // closed): the service's cue that the job's stage does not
    // exist yet and still has to be charged for, and batch prep's
    // anticipatory charge for a stage the settle retry just made.
    internal fun stagedBytesFor(uri: Uri): Long = stagedBytesForKey(uri.toString())

    internal fun stagedBytesForKey(key: String): Long =
        stagedBytesByUri[key] ?: 0L

    // The staged copy itself for this uri, null when this session
    // holds none for it (never staged, staging refused, or already
    // closed): a reader that would otherwise reopen the provider
    // uri and re-ask whether it needs seek can read the copy the
    // session already holds instead.
    internal fun stagedFileFor(uri: Uri): File? = stagedFileForKey(uri.toString())

    internal fun stagedFileForKey(key: String): File? =
        (byUri[key] as? ArchiveStaging.Staged)?.file

    // The staged files this session currently holds, for a sweep
    // that must spare a live stage (the service job's start sweep
    // would otherwise delete the pick's stage from under the
    // session that is about to read it).
    internal fun stagedFiles(): Set<File> =
        byUri.values.filterIsInstance<ArchiveStaging.Staged>().map { it.file }.toSet()

    internal fun close() {
        var snapshot: List<ArchiveStaging> = emptyList()
        synchronized(installLock) {
            if (!closed) {
                closed = true
                snapshot = byUri.values.toList()
                byUri.clear()
                stagedBytesByUri.clear()
            }
        }
        snapshot.forEach { staging ->
            if (staging is ArchiveStaging.Staged) {
                runCatching { staging.file.delete() }
            }
        }
    }
}

// Deletes every archive temp (staged copies and entry temps) left
// in ARCHIVE_TMP_DIR_NAME, and every leftover of the pre-rename
// LEGACY_ARCHIVE_TMP_DIR_NAME the same way, deleting that dir
// itself once empty. The session that owned a live stage
// deletes it in close() and entry temps in their owners' finally,
// so anything still here at a sweep is orphaned by a process
// death mid-scan/prep/job -- files nothing else will ever delete,
// occupying cache across picks. Swept when a new archive scan
// starts (the input gates guarantee no job or prep is live then,
// and cancelling the previous scan first makes it race-free) and
// again at service job start as the backstop.
internal fun sweepArchiveTmpDir(ctx: Context, spare: Set<File> = emptySet()) {
    val sparedPaths = spare.map { it.absolutePath }.toSet()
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

// A bounded staging copy stopped past its cap -- the chunk that
// crossed it unwritten, or a write that filled the volume anyway
// (the ENOSPC mapping in copyArchiveStage folds both into this
// stop). The caller refuses NotEnoughSpace for it either way.
internal class ArchiveStageCapExceeded : Exception("archive staging exceeds its space cap")

// Copies input to out in chunks under capBytes, checking for
// cancellation between chunks (a pipe-backed archive can copy for
// minutes; the caller's job owns the cancel). Stops with
// ArchiveStageCapExceeded before writing a chunk that would take
// the total past capBytes -- a write past the free space measured
// at the start fails ENOSPC inside write itself, before any
// post-write check could run -- and likewise when a write fails
// ENOSPC anyway (the volume shrank after the measurement). Every
// other failure propagates as itself, CancellationException
// included; the caller deletes the partial stage and picks the
// refusal. Returns the bytes copied. The stream half of
// stageArchiveToCache, split out so the cap behaviour is unit
// testable without a Context.
internal suspend fun copyArchiveStage(
    input: InputStream,
    out: OutputStream,
    capBytes: Long,
): Long {
    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
    var written = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = input.read(buf)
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
    return written
}

// A pipe-backed archive a reader can only serve with seek (7z) is
// staged to one cache file for the duration of the single call that
// asked: copied under ARCHIVE_TMP_DIR_NAME and deleted by the
// caller (or kept by a StagedArchiveSession). The copy is capped
// at the cache volume's free space measured at the start --
// providers that hand out pipes commonly report no size, so the
// reported-size check alone would let the copy fill the volume --
// and a copy that does not fit refuses NotEnoughSpace instead of
// reading as a generic unreadable archive. The cap is checked
// before each chunk is written (a chunk crossing it would fail
// ENOSPC inside the write instead, copyArchiveStage), and an
// ENOSPC write anyway (the volume shrank after the measurement)
// maps to the same refusal. CancellationException
// propagates (and the partial stage is deleted first).
internal suspend fun stageArchiveToCache(ctx: Context, uri: Uri): ArchiveStaging {
    val tmpRoot = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME)
    tmpRoot.mkdirs()
    val freeAtStart = runCatching { StatFs(tmpRoot.path).availableBytes }.getOrNull()
    val reportedSize = runCatching {
        androidx.documentfile.provider.DocumentFile.fromSingleUri(ctx, uri)?.length()
    }.getOrNull() ?: -1L
    if (reportedSize > 0 && freeAtStart != null && freeAtStart < reportedSize) {
        Log.w(TAG, "archive staging refused: needs $reportedSize bytes, $freeAtStart free in cache")
        return ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
    }
    val capBytes = freeAtStart ?: Long.MAX_VALUE
    val stage = File(tmpRoot, UUID.randomUUID().toString() + ".stage")
    return try {
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw IOException("could not open archive: $uri")
        input.use { stream ->
            stage.outputStream().use { out ->
                copyArchiveStage(stream, out, capBytes)
            }
        }
        ArchiveStaging.Staged(stage)
    } catch (t: ArchiveStageCapExceeded) {
        runCatching { stage.delete() }
        Log.w(
            TAG,
            "archive staging refused: needs more than $capBytes free bytes in cache",
        )
        ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
    } catch (t: CancellationException) {
        runCatching { stage.delete() }
        throw t
    } catch (t: Throwable) {
        runCatching { stage.delete() }
        // Free space can still shrink between the measurement at
        // the start and a write (another app, a concurrent temp):
        // a write that then fails ENOSPC is the same not-enough-
        // space refusal, never a generic Unreadable.
        if (isNoSpaceError(t)) {
            Log.w(TAG, "archive staging refused: cache volume full", t)
            ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
        } else {
            Log.w(TAG, "archive staging failed", t)
            ArchiveStaging.Refused(ArchiveRefusal.Unreadable)
        }
    }
}

// Whether this failure is the cache volume filling up (ENOSPC from
// a write): the errno text at any depth of the cause chain, since
// providers and streams wrap it differently.
private fun isNoSpaceError(t: Throwable): Boolean =
    generateSequence(t as Throwable?) { it.cause }.any { cause ->
        val message = cause.message ?: return@any false
        message.contains("ENOSPC", ignoreCase = true) ||
            message.contains("No space left", ignoreCase = true)
    }

private const val TAG = "cia3ds-archive"
