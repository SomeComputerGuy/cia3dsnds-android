// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.cia3ds.jni.ArchiveCallback
import io.github.cia3ds.jni.ArchiveExtractResult
import io.github.cia3ds.jni.ArchiveNative
import io.github.cia3ds.jni.ArchiveScanResult
import io.github.cia3ds.jni.ArchiveStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

// The libarchive reader behind Archives: the 7z/RAR/tar/compressed
// formats through ArchiveNative, over the picked file's own
// descriptor. A reader that needs seek on a pipe-backed source
// (7z) answers NEEDS_SEEK; the copy is then staged to a cache file
// (stageArchiveToCache, after its space check), the same call
// retried on the staged file, and deleted when the StagedArchive-
// Session holding it ends -- or, with no session, in this call's
// finally. Cancellation is the calling coroutine's own job
// (keepGoing), never the engine's global cancel: a pick-time scan
// must neither stop nor be stopped by a decrypt job beside it.

// Entry names cross JNI as UTF-8 bytes and are decoded here with
// replacement (never NewStringUTF on archive bytes, where invalid
// or 4-byte UTF-8 aborts the VM); the raw single-file format
// reports one empty name, derived from the archive name instead.
private fun decodeNativeEntryName(nameBytes: ByteArray, archiveName: String?): String {
    if (nameBytes.isEmpty()) return rawArchiveEntryName(archiveName ?: "archive")
    return String(nameBytes, Charsets.UTF_8)
}

private fun sanitizedNativeEntryName(nameBytes: ByteArray, archiveName: String?): String =
    sanitizeArchiveEntryName(
        decodeNativeEntryName(nameBytes, archiveName),
        archiveGroupedBaseName(archiveName ?: "archive"),
    )

// The scan callback: prefixBytesFor is asked once per entry with
// its raw name bytes, and answers from the same name policy the
// zip scan uses (a raw entry derives its name first);
// tileWindowFor answers the same entry's banner window from its
// retained prefix under the scan's tile budget (see Archives.kt);
// keepGoing polls the calling coroutine's job, about every MiB.
private class NativeScanCallback(
    private val job: Job?,
    private val archiveName: String?,
    private val tileBudget: TileCaptureBudget,
) : ArchiveCallback {
    // The previous window ask's time: the elapsed since it (this
    // entry's window read-ahead inside the native scan, plus the
    // next prefix read) is what a proxy capture cost, charged to
    // the budget here since the native loop cannot be timed from
    // inside. Local scans charge nothing (noteCaptureTime no-ops).
    private var lastWindowAskNanos = 0L

    override fun prefixBytesFor(name: ByteArray): Int =
        keepBytesFor(decodeNativeEntryName(name, archiveName))

    override fun tileWindowFor(name: ByteArray, prefix: ByteArray): IntArray? {
        val now = System.nanoTime()
        if (lastWindowAskNanos != 0L) {
            tileBudget.noteCaptureTime((now - lastWindowAskNanos) / 1_000_000L)
        }
        lastWindowAskNanos = now
        if (!decodeNativeEntryName(name, archiveName).isNdsRomName()) return null
        return tileBudget.windowFor(prefix, -1L)
    }

    override fun keepGoing(bytesDone: Long): Boolean = job?.isActive ?: true
}

// The extract callback: no prefixes are read while extracting, so
// prefixBytesFor answers 0 and no tile window is asked; keepGoing
// is the calling job, as on a scan.
private class NativeExtractCallback(private val job: Job?) : ArchiveCallback {
    override fun prefixBytesFor(name: ByteArray): Int = 0
    override fun tileWindowFor(name: ByteArray, prefix: ByteArray): IntArray? = null
    override fun keepGoing(bytesDone: Long): Boolean = job?.isActive ?: true
}

// The native scan over a SAF-readable archive uri. The descriptor
// is read from its current position and stays the caller's; the
// same call runs again on a staged file when the first answers
// NEEDS_SEEK -- staged for this call alone, or held by session for
// the caller's whole pick (deleted when the pick/job ends, not here;
// its length rides back as stagedArchiveBytes for the space
// charges). A CANCELLED answer re-throws the caller's
// cancellation; every other non-OK status refuses whole.
internal suspend fun scanNativeArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession? = null,
): ArchiveScan {
    val job = currentCoroutineContext()[Job]
    // One tile budget per scan pass: a proxy fd takes the time
    // budget, a staged local copy never does (its reads are the
    // cache's own).
    fun scanFd(fd: Int, proxy: Boolean): ArchiveScanResult {
        val callback = NativeScanCallback(
            job, archiveName, TileCaptureBudget(proxy = proxy),
        )
        return ArchiveNative.nativeScan(
            fd, callback, MAX_ARCHIVE_ENTRIES.toLong(), MAX_ARCHIVE_ENTRY_BYTES,
            MAX_RETAINED_PREFIX_BYTES.toLong(),
        )
    }
    var stagedArchiveBytes = 0L
    var stageRefusal: ArchiveRefusal? = null
    // A session that already holds the staged copy for this uri
    // serves the scan from it directly: no provider open, and no
    // native peek to learn NEEDS_SEEK again -- the copy exists
    // precisely because an earlier call in this pick needed seek.
    val alreadyStaged = session?.stagedFileFor(uri)
    val result = if (alreadyStaged != null) {
        stagedArchiveBytes = alreadyStaged.length()
        val stagedPfd = try {
            ctx.contentResolver.openFileDescriptor(Uri.fromFile(alreadyStaged), "r")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
        stagedPfd.use { scanFd(it.fd, proxy = false) }
    } else {
        val pfd = try {
            ctx.contentResolver.openFileDescriptor(uri, "r")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
        pfd.use { descriptor ->
            var scan = scanFd(
                descriptor.fd,
                proxy = classifyPickFd(descriptor) == PickFdKind.Proxy,
            )
            if (scan.status == ArchiveStatus.NEEDS_SEEK) {
                val staged = session?.stageFor(ctx, uri) ?: stageArchiveToCache(ctx, uri)
                when (staged) {
                    is ArchiveStaging.Staged -> {
                        stagedArchiveBytes = staged.file.length()
                        fun scanStaged(file: File): ArchiveScanResult? {
                            val stagedPfd = ctx.contentResolver.openFileDescriptor(
                                Uri.fromFile(file), "r",
                            ) ?: return null
                            return stagedPfd.use { scanFd(it.fd, proxy = false) }
                        }
                        val stagedResult = if (session != null) {
                            scanStaged(staged.file)
                        } else {
                            try {
                                scanStaged(staged.file)
                            } finally {
                                runCatching { staged.file.delete() }
                            }
                        }
                        scan = stagedResult ?: return@use null
                    }
                    is ArchiveStaging.Refused -> stageRefusal = staged.reason
                }
            }
            scan
        }
    } ?: return ArchiveScan.Refused(stageRefusal ?: ArchiveRefusal.Unreadable)
    stageRefusal?.let { return ArchiveScan.Refused(it) }
    if (result.status == ArchiveStatus.CANCELLED) {
        currentCoroutineContext().ensureActive()
        return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    refusalForArchiveStatus(result.status)?.let { refusal ->
        if (result.message != null) {
            Log.w(TAG, "native archive scan refused ($refusal): ${result.message}")
        }
        return ArchiveScan.Refused(refusal, result.neededBytes, result.limitBytes)
    }
    if (result.status != ArchiveStatus.OK) {
        return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    val entries = result.names.mapIndexed { index, nameBytes ->
        ArchiveEntryInfo(
            name = sanitizedNativeEntryName(nameBytes, archiveName),
            size = result.sizes.getOrElse(index) { -1L },
            index = index,
            prefix = result.prefixes.getOrNull(index),
            banner = result.windows.getOrNull(index),
        )
    }
    return ArchiveScan.Entries(entries, stagedArchiveBytes = stagedArchiveBytes)
}

// Extracts one native entry to a fresh temp under tmpRoot, the
// twin of the zip reader's extract: same shared temp naming, same
// refused-on-failure with no temp left behind, the NEEDS_SEEK
// staging retry while the one entry is decoded once into the temp.
// expectedSize is the scanned size (-1 when unknown); the native
// reader stops CORRUPT on data longer or shorter than a known
// expectation. Every failure other than the caller's cancellation
// reads as a refusal (the stage's own reason when staging refused,
// the mapped status -- with its needed/limit figures -- for a
// native refusal, Unreadable otherwise) and deletes the temp;
// cancelling the caller aborts through keepGoing, deletes the
// partial temp and propagates.
internal suspend fun extractNativeEntryToTemp(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entryIndex: Int,
    entryName: String,
    expectedSize: Long,
    tmpRoot: File,
    session: StagedArchiveSession? = null,
): ArchiveExtract {
    val job = currentCoroutineContext()[Job]
    val callback = NativeExtractCallback(job)
    fun extractFd(fd: Int, outFd: Int): ArchiveExtractResult =
        ArchiveNative.nativeExtract(
            fd, entryIndex, expectedSize, outFd, callback,
            MAX_ARCHIVE_ENTRIES.toLong(), MAX_ARCHIVE_ENTRY_BYTES,
        )
    val tmp = archiveEntryTempFile(tmpRoot, entryName)
    var stageRefusal: ArchiveRefusal? = null
    val result = try {
        tmpRoot.mkdirs()
        // A session that already holds the staged copy for this uri
        // serves the extract from it directly: the provider uri is
        // not reopened (its pipe stays closed -- indeed, never
        // opened here) and no native peek re-learns NEEDS_SEEK.
        val alreadyStaged = session?.stagedFileFor(archiveUri)
        if (alreadyStaged != null) {
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_WRITE_ONLY)
                .use { outPfd ->
                    ctx.contentResolver.openFileDescriptor(Uri.fromFile(alreadyStaged), "r")
                        ?.use { extractFd(it.fd, outPfd.fd) }
                }
        } else {
            val inPfd = ctx.contentResolver.openFileDescriptor(archiveUri, "r")
                ?: return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
            inPfd.use { descriptor ->
                ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_WRITE_ONLY)
                    .use { outPfd ->
                        var extract = extractFd(descriptor.fd, outPfd.fd)
                        if (extract.status == ArchiveStatus.NEEDS_SEEK) {
                            val staged = session?.stageFor(ctx, archiveUri)
                                ?: stageArchiveToCache(ctx, archiveUri)
                            when (staged) {
                                is ArchiveStaging.Staged -> {
                                    fun extractStaged(file: File) =
                                        ctx.contentResolver.openFileDescriptor(Uri.fromFile(file), "r")
                                            ?.use { stagedPfd ->
                                                extractFd(stagedPfd.fd, outPfd.fd)
                                            }
                                    extract = if (session != null) {
                                        extractStaged(staged.file)
                                    } else {
                                        try {
                                            extractStaged(staged.file)
                                        } finally {
                                            runCatching { staged.file.delete() }
                                        }
                                    } ?: return@use null
                                }
                                is ArchiveStaging.Refused -> stageRefusal = staged.reason
                            }
                        }
                        extract
                    }
            }
        }
    } catch (t: CancellationException) {
        runCatching { tmp.delete() }
        throw t
    } catch (t: Throwable) {
        runCatching { tmp.delete() }
        Log.w(TAG, "native archive extract failed", t)
        return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
    }
    stageRefusal?.let { refusal ->
        runCatching { tmp.delete() }
        return ArchiveExtract.Refused(refusal)
    }
    if (result == null) {
        runCatching { tmp.delete() }
        return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
    }
    if (result.status == ArchiveStatus.CANCELLED) {
        runCatching { tmp.delete() }
        currentCoroutineContext().ensureActive()
        return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
    }
    if (result.status != ArchiveStatus.OK) {
        if (result.message != null) {
            Log.w(TAG, "native archive extract refused: ${result.message}")
        }
        runCatching { tmp.delete() }
        val reason = refusalForArchiveStatus(result.status) ?: ArchiveRefusal.Unreadable
        return ArchiveExtract.Refused(reason, result.neededBytes, result.limitBytes)
    }
    return ArchiveExtract.Extracted(tmp)
}

private const val TAG = "cia3ds-archive"
