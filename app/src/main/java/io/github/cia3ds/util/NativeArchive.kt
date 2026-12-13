// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.cia3ds.jni.ArchiveCallback
import io.github.cia3ds.jni.ArchiveNative
import io.github.cia3ds.jni.ArchiveStatus
import io.github.cia3ds.jni.NdsVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

private fun sanitizedNativeEntryName(nameBytes: ByteArray, archiveName: String?): String {
    val decoded = if (nameBytes.isEmpty()) {
        rawArchiveEntryName(archiveName ?: "archive")
    } else {
        String(nameBytes, Charsets.UTF_8)
    }
    return sanitizeArchiveEntryName(
        decoded,
        archiveGroupedBaseName(archiveName ?: "archive"),
    )
}

private class NativeScanCallback(
    private val ctx: Context,
    private val job: Job?,
    private val archiveName: String?,
    private val tileBudget: TileCaptureBudget,
    private val settledHeads: MutableMap<Int, NdsVerdict>,
    private val triedHeads: MutableSet<Int>,
    private val settledHeadTiles: MutableMap<Int, ArchiveEntryTile>,
) : ArchiveCallback {
    private var lastWindowAskNanos = 0L

    override fun prefixBytesFor(name: ByteArray): Int =
        keepBytesFor(sanitizedNativeEntryName(name, archiveName))

    override fun entryHead(
        name: ByteArray, head: ByteArray, entryIndex: Int, entrySize: Long,
    ): Boolean {
        triedHeads.add(entryIndex)
        val entryName = sanitizedNativeEntryName(name, archiveName)
        val verdict = classifyArchiveEntryHead(
            ctx, entryName, head, entrySize,
            ArchiveKind.Native, entryIndex,
        )
        if (verdict != NdsVerdict.Unknown) {
            settledHeads[entryIndex] = verdict
            val tileEntry = ArchiveEntryInfo(
                entryName, entrySize, entryIndex, prefix = head,
                kind = ArchiveKind.Native,
            )
            settledHeadTiles[entryIndex] =
                buildArchiveEntryTile(ctx, tileEntry, verdict)
        }
        return verdict != NdsVerdict.Unknown
    }

    override fun tileWindowFor(name: ByteArray, prefix: ByteArray): IntArray? {
        val now = System.nanoTime()
        if (lastWindowAskNanos != 0L) {
            tileBudget.noteCaptureTime((now - lastWindowAskNanos) / 1_000_000L)
        }
        lastWindowAskNanos = now
        if (!sanitizedNativeEntryName(name, archiveName).isNdsRomName()) return null
        return tileBudget.windowFor(prefix, -1L)
    }

    override fun keepGoing(bytesDone: Long): Boolean = job?.isActive ?: true
}

private class NativeExtractCallback(private val job: Job?) : ArchiveCallback {
    override fun prefixBytesFor(name: ByteArray): Int = 0
    override fun tileWindowFor(name: ByteArray, prefix: ByteArray): IntArray? = null
    override fun keepGoing(bytesDone: Long): Boolean = job?.isActive ?: true
}

internal suspend fun scanNativeArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
): ArchiveScan {
    val job = currentCoroutineContext()[Job]
    val settledHeads = mutableMapOf<Int, NdsVerdict>()
    val triedHeads = mutableSetOf<Int>()
    val settledHeadTiles = mutableMapOf<Int, ArchiveEntryTile>()
    val stagedFile = session.stagedFileFor(uri)
    val scanUri = if (stagedFile != null) Uri.fromFile(stagedFile) else uri
    val result = try {
        openFileDescriptorCancellable(ctx, scanUri)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }?.use { pfd ->
        ArchiveNative.nativeScan(
            pfd.fd,
            NativeScanCallback(
                ctx, job, archiveName,
                TileCaptureBudget(proxy = classifyPickFd(pfd) == PickFdKind.Proxy),
                settledHeads, triedHeads, settledHeadTiles,
            ),
            MAX_ARCHIVE_ENTRIES.toLong(), MAX_ARCHIVE_ENTRY_BYTES,
            MAX_ARCHIVE_TOTAL_BYTES,
            MAX_RETAINED_PREFIX_BYTES.toLong(), MAX_RETAINED_NAME_BYTES.toLong(),
        )
    } ?: return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    if (result.status == ArchiveStatus.CANCELLED) {
        currentCoroutineContext().ensureActive()
        return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    refusalForArchiveStatus(result.status)?.let { refusal ->
        return ArchiveScan.Refused(refusal, result.neededBytes, result.limitBytes)
    }
    val entries = result.names.mapIndexed { index, nameBytes ->
        val headVerdict = settledHeads[index]
        ArchiveEntryInfo(
            name = sanitizedNativeEntryName(nameBytes, archiveName),
            size = result.sizes[index],
            index = index,
            prefix = result.prefixes[index],
            banner = result.windows[index],
            tile = settledHeadTiles[index],
            kind = ArchiveKind.Native,
            verdict = headVerdict ?: NdsVerdict.Unknown,
            settleTried = headVerdict != null,
            headTried = index in triedHeads,
        )
    }
    val droppedNames = result.droppedNames
        .filter { it.isNotEmpty() }
        .map { sanitizedNativeEntryName(it, archiveName) }
    return ArchiveScan.Entries(entries, skippedEntryNames = droppedNames)
}

internal suspend fun extractNativeEntryToTemp(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entryIndex: Int,
    entryName: String,
    expectedSize: Long,
    tmpRoot: File,
    session: StagedArchiveSession,
    maxBytes: Long = Long.MAX_VALUE,
): ArchiveExtract {
    val job = currentCoroutineContext()[Job]
    val callback = NativeExtractCallback(job)
    val tmp = archiveEntryTempFile(tmpRoot, entryName)
    session.trackTempFile(tmp)
    archiveExtractSpaceRefusal(tmpRoot, expectedSize, maxBytes)?.let { reason ->
        session.untrackTempFile(tmp)
        return ArchiveExtract.Refused(reason)
    }
    val result = try {
        tmpRoot.mkdirs()
        val stagedFile = session.stagedFileFor(archiveUri)
        val inUri = if (stagedFile != null) Uri.fromFile(stagedFile) else archiveUri
        val inPfd = openFileDescriptorCancellable(ctx, inUri)
        if (inPfd == null) {
            session.untrackTempFile(tmp)
            return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
        }
        inPfd.use { descriptor ->
            ParcelFileDescriptor.open(
                tmp,
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            ).use { outPfd ->
                ArchiveNative.nativeExtract(
                    descriptor.fd, entryIndex, expectedSize, outPfd.fd, callback,
                    MAX_ARCHIVE_ENTRIES.toLong(), MAX_ARCHIVE_ENTRY_BYTES,
                    MAX_ARCHIVE_TOTAL_BYTES,
                    if (maxBytes == Long.MAX_VALUE) -1L else maxBytes,
                )
            }
        }
    } catch (t: CancellationException) {
        session.dropTempFile(tmp)
        throw t
    } catch (t: Exception) {
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(
            if (isNoSpaceError(t)) ArchiveRefusal.NotEnoughSpace else ArchiveRefusal.Unreadable,
        )
    }
    if (result == null) {
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
    }
    if (result.status == ArchiveStatus.CANCELLED) {
        session.dropTempFile(tmp)
        currentCoroutineContext().ensureActive()
        return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
    }
    if (result.status != ArchiveStatus.OK) {
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(
            refusalForArchiveStatus(result.status) ?: ArchiveRefusal.Unreadable,
            result.neededBytes, result.limitBytes,
        )
    }
    return ArchiveExtract.Extracted(tmp)
}
