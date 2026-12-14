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
import io.github.cia3ds.jni.WiiuFolderAccess
import io.github.cia3ds.jni.WiiuFolderAccessException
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
import kotlinx.coroutines.withContext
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
    val stored: Boolean = false,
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
    entryName.isCiaName() || entryName.isThreeDsRomName() -> CIA_PREFIX_BYTES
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

internal enum class PickFdKind { Local, Proxy }

internal fun classifyPickFd(pfd: ParcelFileDescriptor): PickFdKind {
    val file = File("/proc/self/fd/${pfd.fd}")
    if (!file.isFile) return PickFdKind.Local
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
        .substringAfterLast('.', "")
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

private fun multiVolumeHeadRefusal(head: ByteArray, archiveName: String?): ArchiveRefusal? = when {
    isSpannedZipHead(head) -> ArchiveRefusal.MultiVolume
    else -> null
}

suspend fun scanArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
): ArchiveScan {
    if (archiveName?.isMultiVolumeArchiveName() == true) {
        return ArchiveScan.Refused(ArchiveRefusal.MultiVolume)
    }
    val head = session.headFor(uri) ?: session.headBytesFor(ctx, uri)
    if (head != null) {
        multiVolumeHeadRefusal(head, archiveName)?.let { refusal ->
            return ArchiveScan.Refused(refusal)
        }
    }
    val source = session.sourceFor(ctx, uri, archiveName)
    if (source is ArchiveSource.Refused) return ArchiveScan.Refused(source.reason)
    val scanHead = head ?: session.headFor(uri)
        ?: return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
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
    return if (scan is ArchiveScan.Entries) {
        scan.copy(stagedArchiveBytes = session.stagedBytesFor(uri))
    } else {
        scan
    }
}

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
): ArchiveExtract {
    when (val source = session.sourceFor(ctx, archiveUri, archiveName)) {
        is ArchiveSource.Staged, ArchiveSource.InPlace -> Unit
        is ArchiveSource.Refused -> return ArchiveExtract.Refused(source.reason)
    }
    return when (kind) {
        ArchiveKind.Zip -> extractZipEntryToTemp(
            ctx, archiveUri, entryIndex, entryName, entrySize, tmpRoot, session, maxBytes,
            archiveName,
        )
        ArchiveKind.Native -> extractNativeEntryToTemp(
            ctx, archiveUri, archiveName, entryIndex, entryName, entrySize, tmpRoot, session,
            maxBytes,
        )
    }
}

fun wiiuStageMissingBytes(pairs: List<Pair<Long, Long?>>): Long =
    pairs.sumOf { (scanned, destLength) ->
        if (scanned >= 0L && destLength != null && destLength == scanned) {
            0L
        } else {
            scanned.coerceAtLeast(0L)
        }
    }

suspend fun stageWiiuArchiveTitle(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
    entries: List<ArchiveEntryInfo>,
    prefix: String,
    destDir: File,
    include: (rel: String) -> Boolean,
): ArchiveExtract {
    val selected = mutableListOf<Pair<ArchiveEntryInfo, String>>()
    for (entry in entries) {
        val rel = wiiuArchiveRelPath(entry.name, prefix) ?: continue
        if (rel.isBlank() || rel.endsWith("/")) continue
        if (include(rel)) selected += entry to rel
    }
    val needed = wiiuStageMissingBytes(
        selected.map { (entry, rel) ->
            val dest = File(destDir, rel)
            entry.size to if (dest.isFile) dest.length() else null
        },
    )
    val free = runCatching { StatFs(ctx.cacheDir.path).availableBytes }
        .getOrNull()
    if (!wiiuStageFits(needed, free)) {
        return ArchiveExtract.Refused(ArchiveRefusal.NotEnoughSpace)
    }
    destDir.mkdirs()
    val rootCanon = destDir.canonicalPath
    for ((entry, rel) in selected) {
        currentCoroutineContext().ensureActive()
        val dest = File(destDir, rel)
        val destCanon = dest.canonicalPath
        if (destCanon != rootCanon &&
            !destCanon.startsWith(rootCanon + File.separator)
        ) {
            continue
        }
        if (entry.size >= 0L && dest.isFile && dest.length() == entry.size) {
            continue
        }
        var tmp: File? = null
        try {
            dest.parentFile?.mkdirs()
            val extracted = extractArchiveEntryToTemp(
                ctx, archiveUri, archiveName, entry.index, entry.name,
                entrySize = entry.size, kind = entry.kind,
                session = session,
            )
            val file = when (extracted) {
                is ArchiveExtract.Extracted -> extracted.file
                is ArchiveExtract.Refused -> return extracted
            }
            tmp = file
            withContext(Dispatchers.IO) {
                dest.parentFile?.mkdirs()
                if (!file.renameTo(dest)) {
                    file.copyTo(dest, overwrite = true)
                    file.delete()
                }
            }
            tmp = null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            tmp?.let { runCatching { it.delete() } }
            return ArchiveExtract.Refused(
                if (isNoSpaceError(t)) {
                    ArchiveRefusal.NotEnoughSpace
                } else {
                    ArchiveRefusal.Damaged
                },
                neededBytes = needed,
            )
        }
    }
    return ArchiveExtract.Extracted(destDir)
}

internal suspend fun wiiuZipEntryOffsets(
    ctx: Context,
    uri: Uri,
    session: StagedArchiveSession,
    archiveName: String? = null,
): Map<String, ZipStoredEntry>? = withContext(Dispatchers.IO) {
    val fallbackBase = archiveGroupedBaseName(archiveName ?: "archive")
    val staged = session.stagedFileFor(uri)
    if (staged != null) {
        zipStoredDataOffsets(staged, fallbackBase)?.takeIf {
            zipStoredEntriesCrcMatch(staged, it)
        }
    } else {
        var pfd: ParcelFileDescriptor? = null
        try {
            val opened = ctx.contentResolver.openFileDescriptor(uri, "r")
                ?: return@withContext null
            pfd = opened
            val file = File("/proc/self/fd/${opened.fd}")
            zipStoredDataOffsets(file, fallbackBase)?.takeIf {
                zipStoredEntriesCrcMatch(file, it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } finally {
            pfd?.let { runCatching { it.close() } }
        }
    }
}

internal suspend fun wiiuZipOffsetsFor(
    ctx: Context,
    uri: Uri,
    session: StagedArchiveSession,
    entries: List<ArchiveEntryInfo>,
    archiveName: String? = null,
): Map<String, ZipStoredEntry>? {
    if (entries.firstOrNull()?.kind != ArchiveKind.Zip) return null
    val offsets = wiiuZipEntryOffsets(ctx, uri, session, archiveName) ?: return null
    if (offsets.values.none { it.offset != null }) return null
    val seen = HashSet<String>()
    for (entry in entries) {
        if (!seen.add(entry.name)) return null
        val stored = offsets[entry.name] ?: return null
        if (stored.size != entry.size) return null
        if (entry.stored != (stored.offset != null)) return null
    }
    if (seen.size != offsets.size) return null
    return offsets
}

internal suspend fun readWiiuArchiveRootBytes(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
    entries: List<ArchiveEntryInfo>,
    prefix: String,
    lowerName: String,
    capBytes: Int,
): ByteArray? {
    val entry = entries.firstOrNull { entry ->
        wiiuArchiveRelPath(entry.name, prefix)
            ?.equals(lowerName, ignoreCase = true) == true
    } ?: return null
    if (entry.size > capBytes) return null
    val extracted = extractArchiveEntryToTemp(
        ctx, archiveUri, archiveName, entry.index, entry.name,
        entrySize = entry.size, kind = entry.kind, session = session,
        maxBytes = capBytes.toLong(),
    )
    return when (extracted) {
        is ArchiveExtract.Extracted -> {
            try {
                if (extracted.file.length() > capBytes) {
                    null
                } else {
                    extracted.file.readBytes()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } finally {
                session.dropTempFile(extracted.file)
            }
        }
        is ArchiveExtract.Refused -> null
    }
}

internal class WiiuZipFolderAccess(
    private val ctx: Context,
    private val uri: Uri,
    private val session: StagedArchiveSession,
    entries: List<ArchiveEntryInfo>,
    prefix: String,
    stagedDir: File?,
    offsets: Map<String, ZipStoredEntry>,
) : WiiuFolderAccess {

    private sealed interface Source {
        data class Stored(val offset: Long, val size: Long) : Source
        data class Staged(val file: File) : Source
    }

    private data class PlainEntry(
        val path: String,
        val size: Long,
        val source: Source,
    )

    private val rootByLower = mutableMapOf<String, Source>()
    private val plainEntries = mutableListOf<PlainEntry>()
    private val plainDirs = mutableListOf<String>()

    init {
        val dirs = mutableSetOf<String>()
        for (entry in entries) {
            val rel = wiiuArchiveRelPath(entry.name, prefix) ?: continue
            if (rel.isEmpty() || rel.endsWith("/")) continue
            val stagedFile = stagedDir?.let { File(it, rel) }
                ?.takeIf { it.isFile }
            val source = when {
                stagedFile != null -> Source.Staged(stagedFile)
                else -> {
                    val offset = offsets[entry.name]?.offset ?: continue
                    Source.Stored(offset, entry.size)
                }
            }
            if (!rel.contains('/')) {
                rootByLower[rel.lowercase(java.util.Locale.ROOT)] = source
            }
            val first = rel.substringBefore('/')
                .lowercase(java.util.Locale.ROOT)
            if (first == "code" || first == "content" || first == "meta") {
                plainEntries += PlainEntry(rel, entry.size, source)
                val segments = rel.split('/')
                for (i in 1 until segments.size) {
                    dirs += segments.subList(0, i).joinToString("/")
                }
            }
        }
        plainEntries.sortBy { it.path }
        plainDirs += dirs.sorted()
    }

    fun dirs(): Array<String> = plainDirs.toTypedArray()

    private fun openZipFd(): Int {
        val staged = session.stagedFileFor(uri)
        return try {
            if (staged != null) {
                ParcelFileDescriptor.open(
                    staged, ParcelFileDescriptor.MODE_READ_ONLY,
                ).detachFd()
            } else {
                ctx.contentResolver.openFileDescriptor(uri, "r")
                    ?.detachFd() ?: -1
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw WiiuFolderAccessException("cannot open zip", t)
        }
    }

    private fun openSource(source: Source): Int = when (source) {
        is Source.Stored -> openZipFd()
        is Source.Staged -> try {
            ParcelFileDescriptor.open(
                source.file, ParcelFileDescriptor.MODE_READ_ONLY,
            ).detachFd()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw WiiuFolderAccessException("cannot open staged file", t)
        }
    }

    private fun rootSource(contentId: Int, suffix: String): Source? =
        rootByLower["%08x$suffix".format(java.util.Locale.ROOT, contentId)]

    override fun openContent(contentId: Int): Int =
        rootSource(contentId, ".app")?.let { openSource(it) } ?: -1

    override fun contentOffset(contentId: Int): Long =
        (rootSource(contentId, ".app") as? Source.Stored)?.offset ?: 0L

    override fun contentSize(contentId: Int): Long =
        (rootSource(contentId, ".app") as? Source.Stored)?.size ?: -1L

    override fun openH3(contentId: Int): Int =
        rootSource(contentId, ".h3")?.let { openSource(it) } ?: -1

    override fun h3Offset(contentId: Int): Long =
        (rootSource(contentId, ".h3") as? Source.Stored)?.offset ?: 0L

    override fun h3Size(contentId: Int): Long =
        (rootSource(contentId, ".h3") as? Source.Stored)?.size ?: -1L

    override fun fileCount(): Int = plainEntries.size

    override fun filePath(index: Int): String =
        plainEntries.getOrNull(index)?.path ?: ""

    override fun fileSize(index: Int): Long =
        plainEntries.getOrNull(index)?.size ?: -1L

    override fun openFile(index: Int): Int =
        plainEntries.getOrNull(index)?.let { openSource(it.source) } ?: -1

    override fun fileOffset(index: Int): Long =
        (plainEntries.getOrNull(index)?.source as? Source.Stored)?.offset ?: 0L
}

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
        else -> NdsVerdict.Unknown
    }
}

internal data class SettledArchiveEntry(
    val verdict: NdsVerdict,
    val refused: ArchiveExtract.Refused? = null,
    val tile: ArchiveEntryTile? = null,
    val extractedBytes: Long = 0L,
)

internal suspend fun settleArchiveEntryVerdictDetailed(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entry: ArchiveEntryInfo,
    session: StagedArchiveSession,
    maxExtractBytes: Long = Long.MAX_VALUE,
): SettledArchiveEntry {
    if (entry.settleTried && entry.verdict != NdsVerdict.Unknown) {
        return SettledArchiveEntry(entry.verdict, entry.settleRefused)
    }
    val verdict = classifyArchiveEntryPrefix(ctx, entry)
    if (verdict != NdsVerdict.Unknown) return SettledArchiveEntry(verdict)
    var extractedBytes = 0L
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
        if (t is CancellationException) throw t
        SettledArchiveEntry(NdsVerdict.Unknown, extractedBytes = extractedBytes)
    }
    val bound = keepBytesFor(entry.name)
    val retainedPrefix = entry.prefix
    val haveFullPrefix = retainedPrefix != null && bound > 0 &&
        retainedPrefix.size >= bound
    val headCap = minOf(bound.toLong(), maxExtractBytes - extractedBytes)
    if (bound > 0 && headCap > 0 && !haveFullPrefix && !entry.headTried) {
        val headExtracted = extractArchiveEntryToTemp(
            ctx, archiveUri, archiveName, entry.index, entry.name, entry.size,
            kind = entry.kind, session = session, maxBytes = headCap,
        )
        if (headExtracted is ArchiveExtract.Refused) {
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
            val headIsWhole = headTmp.length() < headCap ||
                (entry.size >= 0 && entry.size <= headCap)
            if (headIsWhole) return sniffTmp(headTmp)
        } finally {
            session.dropTempFile(headTmp)
        }
    }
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
    val wholeRefusalCharge = if (entry.size >= 0) {
        entry.size
    } else {
        minOf(wholeCap, MAX_ARCHIVE_TOTAL_BYTES)
    }
    val extracted = extractArchiveEntryToTemp(
        ctx, archiveUri, archiveName, entry.index, entry.name, entry.size,
        kind = entry.kind, session = session,
        maxBytes = if (entry.size >= 0L) Long.MAX_VALUE else wholeCap,
    )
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

suspend fun scanSettledArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
): ArchiveScan {
    return when (val scan = scanArchive(ctx, uri, archiveName, session)) {
        is ArchiveScan.Refused -> scan
        is ArchiveScan.Entries -> {
            val out = mutableListOf<ArchiveEntryInfo>()
            var settleExtractedBytes = 0L
            for (entry in scan.entries.filter {
                it.name.isSupportedInputName() && !it.name.isWiiuImageName()
            }) {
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
                    prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                    banner = if (verdict == NdsVerdict.Unknown) entry.banner else null,
                    tile = entry.tile ?: settled.tile
                        ?: buildArchiveEntryTile(ctx, entry, verdict),
                    verdict = verdict,
                    kind = entry.kind,
                    settleTried = true,
                    settleRefused = settled.refused,
                    headTried = entry.headTried,
                    stored = entry.stored,
                )
            }
            ArchiveScan.Entries(
                out,
                stagedArchiveBytes = scan.stagedArchiveBytes,
                skippedEntryNames = scan.entries
                    .filterNot { it.name.isSupportedInputName() && !it.name.isWiiuImageName() }
                    .map { it.name } + scan.skippedEntryNames,
            )
        }
    }
}

internal sealed interface ArchiveStaging {
    data class Staged(val file: File) : ArchiveStaging
    data class Refused(val reason: ArchiveRefusal) : ArchiveStaging
}

internal sealed interface ArchiveSource {
    data class Staged(val file: File) : ArchiveSource
    data object InPlace : ArchiveSource
    data class Refused(val reason: ArchiveRefusal) : ArchiveSource
}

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
        val deleted = runCatching { file.delete() }.getOrDefault(false) ||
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
        liveTempFiles.clear()
        staged.forEach { staging ->
            if (staging is ArchiveStaging.Staged) staging.file.delete()
        }
        zips.forEach { held -> runCatching { held.close() } }
    }
}

internal fun sweepArchiveTmpDir(ctx: Context) {
    val sparedPaths = LiveStagedArchiveSessions.liveFiles()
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
    session: StagedArchiveSession,
): ArchiveStaging {
    val tmpRoot = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME)
    tmpRoot.mkdirs()
    if (freeBytes == null) {
        Log.w(TAG, "archive staging refused: free space in cache cannot be measured")
        return ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
    }
    if (reportedSize > 0 && freeBytes < reportedSize) {
        Log.w(TAG, "archive staging refused: needs $reportedSize bytes, $freeBytes free in cache")
        return ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
    }
    val capBytes = if (reportedSize > 0) {
        minOf(freeBytes, reportedSize + 1024L * 1024L)
    } else {
        freeBytes
    }
    val stage = File(tmpRoot, UUID.randomUUID().toString() + ".stage")
    session.trackTempFile(stage)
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
            session.dropTempFile(stage)
            Log.w(
                TAG,
                "archive staging refused: provider reported $reportedSize bytes, staged $copied",
            )
            return ArchiveStaging.Refused(ArchiveRefusal.Unreadable)
        }
        ArchiveStaging.Staged(stage)
    } catch (t: ArchiveStageCapExceeded) {
        session.dropTempFile(stage)
        Log.w(
            TAG,
            "archive staging refused: needs more than $capBytes free bytes in cache",
        )
        ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
    } catch (t: CancellationException) {
        session.dropTempFile(stage)
        throw t
    } catch (t: Throwable) {
        session.dropTempFile(stage)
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
