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

const val CIA_PREFIX_BYTES = 16 * 1024

const val NDS_HEADER_PREFIX_BYTES = 0x160

const val NDS_BANNER_BYTES = 0x440

const val MAX_TILE_EXTRA_BYTES = 64L * 1024 * 1024

const val TILE_FIRST_READ_LIMIT_MS = 50L
const val TILE_PROXY_TIME_BUDGET_MS = 1000L

const val MAX_ARCHIVE_ENTRIES = 10000

const val MAX_ARCHIVE_ENTRY_BYTES = 16L * 1024 * 1024 * 1024

const val MAX_ARCHIVE_TOTAL_BYTES = 16L * 1024 * 1024 * 1024

const val MAX_RETAINED_PREFIX_BYTES = 4 * 1024 * 1024

const val MAX_RETAINED_NAME_BYTES = 4 * 1024 * 1024

const val ARCHIVE_TMP_DIR_NAME = "cia3ds-archive-tmp"

const val LEGACY_ARCHIVE_TMP_DIR_NAME = "cia3ds-zip-tmp"

sealed interface ArchiveEntryTile {
    data class Nds(val info: NdsInfo) : ArchiveEntryTile
    data class ThreeDs(val preview: GamePreview) : ArchiveEntryTile
    data object Placeholder : ArchiveEntryTile
}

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
    val rawName: String? = null,
)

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

sealed interface ArchiveExtract {
    data class Extracted(val file: File) : ArchiveExtract

    data class Refused(
        val reason: ArchiveRefusal,
        val neededBytes: Long = 0L,
        val limitBytes: Long = 0L,
    ) : ArchiveExtract
}

enum class ArchiveKind { Zip, Native }

internal fun keepBytesFor(entryName: String): Int = when {
    entryName.isCiaName() -> CIA_PREFIX_BYTES
    entryName.isThreeDsRomName() -> CIA_PREFIX_BYTES
    entryName.isNdsRomName() -> NDS_HEADER_PREFIX_BYTES
    else -> 0
}

internal fun ndsBannerOffset(headerPrefix: ByteArray): Int? {
    if (headerPrefix.size < NDS_HEADER_PREFIX_BYTES) return null
    val offset = (headerPrefix[0x68].toInt() and 0xFF) or
        ((headerPrefix[0x69].toInt() and 0xFF) shl 8) or
        ((headerPrefix[0x6A].toInt() and 0xFF) shl 16) or
        ((headerPrefix[0x6B].toInt() and 0xFF) shl 24)
    return offset.takeIf { it > 0 }
}

internal enum class PickFdKind { Local, Proxy, Pipe }

internal fun classifyPickFd(pfd: ParcelFileDescriptor): PickFdKind {
    val file = File("/proc/self/fd/${pfd.fd}")
    if (!file.isFile) return PickFdKind.Pipe
    val target = runCatching { file.canonicalPath }.getOrNull() ?: return PickFdKind.Local
    return if (target.contains("appfuse")) PickFdKind.Proxy else PickFdKind.Local
}

internal class TileCaptureBudget(
    val proxy: Boolean,
    private val extraBytesCap: Long = MAX_TILE_EXTRA_BYTES,
    private val timeBudgetMs: Long = TILE_PROXY_TIME_BUDGET_MS,
) {
    private var extraBytesUsed = 0L
    private var captureMs = 0L
    private var refused = false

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
        val end = offset.toLong() + NDS_BANNER_BYTES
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

    fun noteCaptureTime(ms: Long) {
        if (!proxy) return
        captureMs += ms
        if (captureMs > timeBudgetMs) refused = true
    }

    fun refuseAll() {
        refused = true
    }
}

fun detectArchiveKind(head: ByteArray, name: String?): ArchiveKind? {
    if (name != null && name.isSupportedInputName()) return null
    fun startsWith(vararg bytes: Int, offset: Int = 0): Boolean {
        if (head.size < offset + bytes.size) return false
        return bytes.indices.all { (head[offset + it].toInt() and 0xFF) == bytes[it] }
    }
    if (startsWith(0x50, 0x4B, 0x07, 0x08)) return null
    if (startsWith(0x50, 0x4B, 0x03, 0x04) || startsWith(0x50, 0x4B, 0x05, 0x06)) {
        return ArchiveKind.Zip
    }
    if (startsWith(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) return ArchiveKind.Native
    if (startsWith(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)) return ArchiveKind.Native
    if (startsWith(0x1F, 0x8B)) return ArchiveKind.Native
    if (startsWith(0x42, 0x5A, 0x68)) return ArchiveKind.Native
    if (startsWith(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)) return ArchiveKind.Native
    if (startsWith(0x28, 0xB5, 0x2F, 0xFD)) return ArchiveKind.Native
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

internal fun isSevenZipHead(head: ByteArray): Boolean {
    val signature = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
    return head.size >= signature.size &&
        signature.indices.all { head[it] == signature[it] }
}

internal fun isSpannedZipHead(head: ByteArray): Boolean {
    val signature = byteArrayOf(0x50, 0x4B, 0x07, 0x08)
    return head.size >= signature.size &&
        signature.indices.all { head[it] == signature[it] }
}

internal fun streamableArchiveStageHasRoom(
    reportedSize: Long,
    freeBytes: Long?,
): Boolean =
    reportedSize > 0 && freeBytes != null &&
        freeBytes >= reportedSize && freeBytes - reportedSize >= reportedSize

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
                neededBytes / (1024L * 1024L),
                limitBytes / (1024L * 1024L),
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

internal fun archiveEntryTempFile(tmpRoot: File, entryName: String): File {
    val extension = sanitizeArchiveEntryName(entryName, "archive")
        .substringAfterLast('/').substringAfterLast('.', "")
        .filter { it.isLetterOrDigit() }.take(10)
    return File(
        tmpRoot,
        UUID.randomUUID().toString() + if (extension.isEmpty()) "" else ".$extension",
    )
}

internal suspend fun readArchiveHeadBytes(ctx: Context, uri: Uri, maxBytes: Int = 512): ByteArray {
    val input = openInputStreamCancellable(ctx, uri)
        ?: throw IOException("could not open archive: $uri")
    return input.use { stream -> readHeadBytes(stream, maxBytes) }
}

internal suspend fun readArchiveHeadBytesFromFile(file: File, maxBytes: Int = 512): ByteArray =
    file.inputStream().use { stream -> readHeadBytes(stream, maxBytes) }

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
// stage at the next sweep instead of forever: a sweep
// (sweepArchiveTmpDir) spares every live session's staged copies,
// whichever tab or job owns the session, while close()
// unregisters here and deletes its own copies.
private object LiveStagedArchiveSessions {
    private val sessions: MutableSet<StagedArchiveSession> =
        Collections.newSetFromMap(WeakHashMap<StagedArchiveSession, Boolean>())

    fun register(session: StagedArchiveSession) {
        synchronized(sessions) { sessions.add(session) }
    }

    fun unregister(session: StagedArchiveSession) {
        synchronized(sessions) { sessions.remove(session) }
    }

    fun stagedFiles(): Set<File> = synchronized(sessions) {
        sessions.flatMap { it.stagedFiles() }.toSet()
    }

    // Every file a live session must keep a sweep from deleting:
    // its staged copies plus the entry/head temps it produced
    // (trackTempFile). Which tab or job owns the session does not
    // matter -- a sweep on any screen spares all of them.
    fun liveFiles(): Set<File> = synchronized(sessions) {
        sessions.flatMap { it.sparedFiles() }.toSet()
    }

    // Whether any live session spares this file right now, asked
    // per file by a sweep's recheck: membership against the
    // sessions' own sets, so the recheck builds nothing (see
    // StagedArchiveSession.spares).
    fun spares(file: File): Boolean = synchronized(sessions) {
        sessions.any { it.spares(file) }
    }
}

// The one staged copy a pipe-backed archive needs for one pick:
// owned by the caller from its scan through batch prep's settle
// retry and handed into the service job (on the job's archive
// items), so the archive is copied to cache once per pick, not
// once per phase. Staging runs once per archive uri
// (a refusal is memoized with it, so a dozen entries never
// re-copy or re-refuse the same archive), every scan/extract in
// the pick reads the same staged file, and close() deletes it
// when the pick is replaced/cleared or the job ends. close() is
// idempotent (the pick still holds the reference after its job
// has closed it, and resets after that must stay harmless).
//
// sourceFor is where the per-uri decision is made, once: a
// regular, seekable fd is read in place; a pipe-backed 7z (the
// one format only seek can read) is staged once under
// stageArchiveToCache's full-space cap; a pipe-backed streamable
// format (zip, tar family, single-stream compressed --
// everything but the 7z signature) is staged once only with
// twice its reported size free, so the copy reads its provider
// once per pick instead of reopening it for every settle and
// entry without ever consuming the room the job needs (see
// streamableArchiveStageHasRoom) -- otherwise it reads in place
// by stream, memoized, exactly as it did before staging
// existed. A refused stage memoizes with the decision: a
// streamable format then streams in place, while a 7z keeps the
// refusal, reported without reopening the pipe to re-peek for
// NEEDS_SEEK. The head bytes behind that classification are
// read before staging (headFor, at most 512 per uri) and kept,
// so later calls classify from the session, not from a fresh
// provider open.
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

    // Uris sourceFor probed regular and seekable, read in place for
    // the rest of this pick/job without probing again.
    private val inPlaceByUri = ConcurrentHashMap.newKeySet<String>()

    // The head bytes (at most 512) first read for each uri, kept so
    // a memoized refusal classifies its format (7z signature, see
    // isSevenZipHead) and a scan detects its reader without
    // reopening the provider.
    private val headByUri = ConcurrentHashMap<String, ByteArray>()

    // Guards only closed + install/snapshot below, held for map
    // operations alone -- never across a staging copy.
    private val installLock = Any()

    // The seekable zip readers opened for this pick/job, one per
    // uri, held open until close() (or eviction when a seekable
    // scan falls back to streaming, so extracts keep the scan's
    // streaming order): a batch extraction reuses the one
    // central-directory parse the scan paid for instead of
    // re-opening (re-parsing) the directory per entry, and the
    // held enumeration is the very order the scan indexed, so
    // scan order and extract order cannot diverge between the
    // two probes. Sequential scan/extract callers per pick/job,
    // as every caller here already is.
    private val seekableZipByUri = ConcurrentHashMap<String, SeekableZip>()

    // Uris whose seekable zip could not be opened, or was evicted
    // when its scan fell back to streaming (see evictSeekableZip):
    // streaming-only for the rest of this pick/job, so no later
    // extract re-opens the descriptor to relearn the same verdict
    // -- or, after an eviction, re-caches the central-directory
    // reader the fallback exists to keep extracts off (the scan
    // indexed local-header order; a re-cached reader would extract
    // in directory order under those indexes).
    private val streamingOnlyByUri = ConcurrentHashMap.newKeySet<String>()

    // Whether this uri is streaming-only (see streamingOnlyByUri):
    // the seekable opener is not worth re-running for it.
    internal fun isStreamingOnly(uri: Uri): Boolean =
        uri.toString() in streamingOnlyByUri

    // Records this uri streaming-only (see streamingOnlyByUri).
    internal fun recordStreamingOnly(uri: Uri) {
        streamingOnlyByUri.add(uri.toString())
    }

    // The held seekable zip for this uri, null when none is open.
    internal fun cachedSeekableZip(uri: Uri): SeekableZip? =
        seekableZipByUri[uri.toString()]

    // Holds zip as this uri's seekable reader and returns the held
    // one (an already-held winner when another thread installed
    // first; the loser is closed here). A closed session refuses
    // the install, closes zip and returns null -- its pick is
    // over, and the caller falls back as it would with no reader.
    internal fun cacheSeekableZip(uri: Uri, zip: SeekableZip): SeekableZip? {
        var refusedClosed = false
        val installed = synchronized(installLock) {
            if (closed) {
                refusedClosed = true
                null
            } else {
                seekableZipByUri.putIfAbsent(uri.toString(), zip) ?: zip
            }
        }
        if (refusedClosed) {
            runCatching { zip.close() }
            return null
        }
        if (installed !== zip) {
            runCatching { zip.close() }
        }
        return installed
    }

    // The raw (unsanitised) zip entry names this pick's scans
    // recorded per uri, in scan order (list position is the entry
    // index both zip scans assign): the extract identity guard
    // (extractZipEntryToTemp) compares the entry it is about to
    // copy against the name its scan indexed at that index, so a
    // fresh seekable extract in directory order under a scan that
    // indexed local-header order refuses instead of copying a
    // same-leaf entry's bytes under the scanned one's name. A uri
    // never scanned through this session records nothing here, and
    // its extracts then verify against the raw name the caller
    // carries on the entry instead (extractArchiveEntryToTemp's
    // entryRawName).
    private val zipRawEntryNamesByUri = ConcurrentHashMap<String, List<String?>>()

    internal fun recordZipEntryRawNames(uri: Uri, entries: List<ArchiveEntryInfo>) {
        zipRawEntryNamesByUri[uri.toString()] = entries.map { it.rawName }
    }

    internal fun zipEntryRawName(uri: Uri, entryIndex: Int): String? =
        zipRawEntryNamesByUri[uri.toString()]?.getOrNull(entryIndex)

    // Drops (and closes) this uri's held seekable zip: the scan
    // that opened it fell back to the streaming order, so extracts
    // must stream too instead of indexing the central directory.
    // The uri is recorded streaming-only with the eviction, so a
    // later extract consults that record instead of re-opening
    // (and re-caching) the reader this eviction just dropped.
    internal fun evictSeekableZip(uri: Uri) {
        recordStreamingOnly(uri)
        seekableZipByUri.remove(uri.toString())?.let { held ->
            runCatching { held.close() }
        }
    }

    @Volatile
    private var closed = false

    internal suspend fun stageFor(
        ctx: Context,
        uri: Uri,
        reportedSize: Long,
        freeBytes: Long?,
    ): ArchiveStaging =
        stageForKey(uri.toString()) {
            stageArchiveToCache(ctx, uri, reportedSize, freeBytes, session = this)
        }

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
                dropTempFile(fresh.file)
            }
            return ArchiveStaging.Refused(ArchiveRefusal.Unreadable)
        }
        if (installed !== fresh && fresh is ArchiveStaging.Staged) {
            dropTempFile(fresh.file)
        }
        if (installed === fresh && fresh is ArchiveStaging.Staged) {
            // Installed: stagedFiles() spares the copy from here
            // on, so its pre-copy tracking is done.
            untrackTempFile(fresh.file)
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

    // The memoized staging refusal for this uri, null when this
    // session holds a staged copy for it, holds no outcome yet, or
    // is already closed: the refusal half of stagedFileFor, so the
    // session's decision (sourceFor) can report (7z) or stream
    // around (streamable formats) a refusal stageFor already
    // reached instead of re-staging.
    internal fun stagedRefusalForKey(key: String): ArchiveRefusal? =
        (byUri[key] as? ArchiveStaging.Refused)?.reason

    // The head bytes first read for this uri (see headByUri), null
    // when none were read yet in this session.
    internal fun headFor(uri: Uri): ByteArray? = headByUri[uri.toString()]

    // Keeps this uri's head bytes for the rest of the session (see
    // headByUri). The bytes are never mutated by their readers.
    internal fun recordHeadFor(uri: Uri, head: ByteArray) {
        headByUri[uri.toString()] = head
    }

    // This uri's head bytes, read from the provider and memoized
    // on first use (see headByUri), or null when they cannot be
    // read at all -- the caller decides what an unreadable head
    // means for its uri (sourceFor reads in place and lets the
    // caller's own read fail). CancellationException propagates.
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

    // How this uri is read for the rest of the pick/job, decided
    // once per uri and then only read back: the staged copy when
    // one is held, the memoized refusal (Refused for a 7z, whose
    // head signature isSevenZipHead reads, InPlace for a streamable
    // format) when staging already refused, in place when the fd
    // probed regular and seekable, and otherwise one stageFor --
    // gated up front for a streamable format (its kind decided
    // from the head bytes before any copy): staged only when
    // streamableArchiveStageHasRoom holds, otherwise memoized
    // InPlace and read by stream as it always was, so the
    // optimisation can never consume the room the job itself
    // needs. A 7z stages under stageArchiveToCache's full-space
    // cap as before. A refused stage classifies by those same
    // head bytes: 7z refuses with the stage's reason, every other
    // format falls back to the streaming reads it always had. A
    // head that cannot be read at all decides InPlace: the
    // caller's own read then fails as it did before staging
    // existed. The provider-reported size and the cache volume's
    // free bytes are measured once here and passed into the
    // stager, which caps its copy by the same figures.
    // Cancellation propagates.
    internal suspend fun sourceFor(
        ctx: Context,
        uri: Uri,
        archiveName: String? = null,
    ): ArchiveSource {
        val key = uri.toString()
        stagedFileForKey(key)?.let { return ArchiveSource.Staged(it) }
        stagedRefusalForKey(key)?.let { reason ->
            val head = headBytesFor(ctx, uri) ?: return ArchiveSource.InPlace
            return if (isSevenZipHead(head)) {
                ArchiveSource.Refused(reason)
            } else {
                ArchiveSource.InPlace
            }
        }
        if (key in inPlaceByUri) return ArchiveSource.InPlace
        if (!inputNeedsStaging(ctx, uri)) {
            inPlaceByUri.add(key)
            return ArchiveSource.InPlace
        }
        // The kind decides the staging gate below, so read the head
        // bytes (kept for the session, see headByUri) before any
        // copy; unreadable decides InPlace (see the doc above).
        val head = headBytesFor(ctx, uri) ?: return ArchiveSource.InPlace
        // The multi-volume refusals these head bytes settle are
        // checked before any staging copy: a retried head that
        // only reads now (the scan's first head read failed
        // transiently) must not stage the whole segment only for
        // the scan to refuse it after.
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

    // The staged files this session currently holds, for a sweep
    // that must spare a live stage (the service job's start sweep
    // would otherwise delete the pick's stage from under the
    // session that is about to read it).
    internal fun stagedFiles(): Set<File> =
        byUri.values.filterIsInstance<ArchiveStaging.Staged>().map { it.file }.toSet()

    // Entry/head temps this session produced and its owner has
    // not finished with yet: extracted entries (registered by
    // each reader before it starts writing, see
    // extractZipEntryToTemp / extractNativeEntryToTemp), settle
    // head temps written from retained prefixes, and the stage
    // file of a staging copy still running (registered by
    // stageArchiveToCache before its copy starts, installed in
    // byUri only when the copy lands). Owners drop the tracking
    // (dropTempFile) where they delete the file, so the set
    // holds only temps still in use; tracking spares them from
    // a sweep on another tab/job while that owner is still
    // using them (a stale path after the owner's delete is
    // harmless: temp names are UUIDs, and close() clears the
    // set).
    private val liveTempFiles = ConcurrentHashMap.newKeySet<File>()

    // Registered last, after every property above exists: a
    // cross-tab sweep can reach this session (sparedFiles ->
    // stagedFiles) the moment registration publishes it, and a
    // half-built session would hand it null maps.
    init {
        LiveStagedArchiveSessions.register(this)
    }

    internal fun trackTempFile(file: File) {
        liveTempFiles.add(file)
    }

    internal fun untrackTempFile(file: File) {
        liveTempFiles.remove(file)
    }

    // Deletes a tracked temp and drops its tracking together:
    // the one spelling of an owner finishing with a temp, so a
    // sweep's spared set never carries paths whose files are
    // already gone. Untracking after the delete keeps a sweep
    // racing the pair sparing the path until the file is gone.
    // True when the file is gone (a temp that never came to exist
    // counts as gone): the checked-delete callers that must log a
    // refused delete in their own log read it instead of deleting
    // again to learn the outcome.
    internal fun dropTempFile(file: File): Boolean {
        val deleted = runCatching { file.delete() }.getOrDefault(false) == true ||
            !file.exists()
        if (!deleted) {
            Log.w(TAG, "could not delete archive temp ${file.name}")
        }
        untrackTempFile(file)
        return deleted
    }

    // Whether a sweep must spare this file for this session:
    // membership only, never a set built for the answer, so a
    // per-file recheck during a sweep stays O(1) in the tracked
    // temps (the staged copies are the session's few, tested
    // against byUri's values directly).
    internal fun spares(file: File): Boolean =
        file in liveTempFiles ||
            byUri.values.any { (it as? ArchiveStaging.Staged)?.file == file }

    // Everything a sweep must spare for this session: staged
    // copies and live entry/head temps alike.
    internal fun sparedFiles(): Set<File> = stagedFiles() + liveTempFiles

    internal fun close() {
        LiveStagedArchiveSessions.unregister(this)
        var snapshot: List<ArchiveStaging> = emptyList()
        var zipSnapshot: List<SeekableZip> = emptyList()
        synchronized(installLock) {
            if (!closed) {
                closed = true
                snapshot = byUri.values.toList()
                byUri.clear()
                stagedBytesByUri.clear()
                inPlaceByUri.clear()
                headByUri.clear()
                zipSnapshot = seekableZipByUri.values.toList()
                seekableZipByUri.clear()
                streamingOnlyByUri.clear()
                liveTempFiles.clear()
            }
        }
        snapshot.forEach { staging ->
            if (staging is ArchiveStaging.Staged) {
                if (runCatching { staging.file.delete() }.getOrDefault(false) != true &&
                    staging.file.exists()
                ) {
                    Log.w(TAG, "could not delete staged archive ${staging.file.name}")
                }
            }
        }
        zipSnapshot.forEach { held -> runCatching { held.close() } }
    }
}

// Deletes every archive temp (staged copies and entry temps) left
// in ARCHIVE_TMP_DIR_NAME, and every leftover of the pre-rename
// LEGACY_ARCHIVE_TMP_DIR_NAME the same way, deleting that dir
// itself once empty. The session that owned a live stage
// deletes it in close() and entry temps in their owners' finally,
// so a temp still here at a sweep is orphaned by a process
// death mid-scan/prep/job -- files nothing else will ever delete,
// occupying cache across picks. Swept when a new archive scan
// starts and again at service job start as the backstop. Every
// live session's staged copies and tracked entry/head temps are
// always spared (the registry in LiveStagedArchiveSessions,
// whose sessions track the temps they produce), on top of the
// caller's own
// spare set: a pick landed on one tab keeps its session -- and
// its stage -- across a tab switch, so the other tab's pick-time
// sweep must not delete the file under the landed pick; only a
// session nobody holds any more (closed, or dropped without a
// close and garbage-collected) stops being spared. The explicit
// spare set remains for a caller whose live stage the registry
// cannot know (a session this process did not create cannot
// exist here, but the job sweeps spell their own out regardless).
internal fun sweepArchiveTmpDir(ctx: Context, spare: Set<File> = emptySet()) {
    val sparedPaths = (spare + LiveStagedArchiveSessions.liveFiles())
        .map { it.absolutePath }.toSet()
    for (dirName in listOf(ARCHIVE_TMP_DIR_NAME, LEGACY_ARCHIVE_TMP_DIR_NAME)) {
        val tmpRoot = File(ctx.cacheDir, dirName)
        tmpRoot.listFiles()?.forEach { file ->
            // The snapshot above is taken once; a temp registered
            // after it (another tab's live temp between the
            // snapshot and this file's turn) is rechecked by
            // membership against the live sessions themselves,
            // never by rebuilding their file set per file, and
            // must not be unlinked under its writer.
            if (file.absolutePath !in sparedPaths &&
                !LiveStagedArchiveSessions.spares(file)
            ) {
                // Checked: a refused delete strands the stale
                // temp silently otherwise.
                if (runCatching { file.delete() }.getOrDefault(false) != true) {
                    Log.w(TAG, "could not delete stale archive temp ${file.name}")
                }
            }
        }
        if (dirName == LEGACY_ARCHIVE_TMP_DIR_NAME) {
            if (runCatching { tmpRoot.delete() }.getOrDefault(false) != true &&
                tmpRoot.exists()
            ) {
                Log.w(TAG, "could not delete legacy archive temp dir ${tmpRoot.name}")
            }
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
): Long = withStreamCloseOnCancel(input) {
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
    written
}

// A pipe-backed archive is staged to one cache file for its
// session: a 7z can only be served from seek, and a streamable
// kind stages only when its pick has twice its reported size
// free (see StagedArchiveSession.sourceFor, the sole caller),
// so its pick reads the provider once instead of per
// scan/settle/entry. Copied under ARCHIVE_TMP_DIR_NAME and kept
// by the StagedArchiveSession until it closes. The provider-
// reported size and the cache volume's free bytes, measured
// once by the caller for its staging gate, are passed in here
// and cap the copy: providers that hand out pipes commonly
// report no size, so the reported-size check alone would let
// the copy fill the volume --
// and a copy that does not fit refuses NotEnoughSpace instead of
// reading as a generic unreadable archive. When the provider
// does report a size, the cap sits near it (the reported size
// plus 1 MiB of slack for a report that rounds or stales a
// little) instead of at the whole free volume: a provider
// lying about its size -- 1 KiB reported, gigabytes streamed --
// then refuses after ~1 MiB copied instead of filling the cache
// volume before the cap stops it. Only an unreported size
// (reportedSize <= 0) keeps the free-volume cap. An unmeasured free
// space (freeBytes null) refuses the same way before the input is
// opened -- the streamable gate above never stages unmeasured,
// and the mandatory 7z stage must not either: with no measured
// cap the copy would stop only at ENOSPC, filling the volume
// first. The cap is checked
// before each chunk is written (a chunk crossing it would fail
// ENOSPC inside the write instead, copyArchiveStage), and an
// ENOSPC write anyway (the volume shrank after the measurement)
// maps to the same refusal. CancellationException
// propagates (and the partial stage is deleted first). The
// stage file is registered with session (when given) before the
// copy starts: the copy can run for minutes while the session's
// map holds nothing for this uri yet, and a sweep on another tab
// spares only registered files -- registering on install left
// the whole in-flight stage deletable under its writer.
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
        // Near the reported size (plus slack), never the whole
        // volume: see the doc above. Saturating so a reported
        // size near Long.MAX_VALUE cannot overflow the add.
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
        // Cancellable open (openInputStreamCancellable): the
        // close-on-cancel handler copyArchiveStage installs covers
        // only the reads, so a cancel during a blocked provider
        // open would otherwise land only once the open returned.
        val input = openInputStreamCancellable(ctx, uri)
            ?: throw IOException("could not open archive: $uri")
        val copied = input.use { stream ->
            stage.outputStream().use { out ->
                copyArchiveStage(stream, out, capBytes)
            }
        }
        // A provider that ends early under its reported size
        // stages a short copy: installing it as the whole archive
        // would scan a truncated file as complete (the cap above
        // bounds a lying-large provider; this bounds a dying one).
        // A copy ending past the reported size, still under the
        // cap, is by construction the provider's complete stream
        // (the file grew or finished downloading between the size
        // measure and this copy): only the short direction reads
        // as a truncated stage.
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

// Whether this failure is a volume filling up (ENOSPC): an
// ErrnoException carrying ENOSPC at any depth of the cause chain,
// or the ENOSPC / "No space left" message text at any depth (case
// insensitive -- providers and streams wrap and word it
// differently). The one helper beside this file so every caller
// (archive staging here, pack staging in service/PackJob) reads
// the same failure the same way instead of drifting apart.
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
