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
import io.github.cia3ds.jni.NdsVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

// The libarchive reader behind Archives: the 7z/RAR/tar/compressed
// formats through ArchiveNative, over the picked file's own
// descriptor. Archives decides a pipe-backed archive's staging up
// front when a session is carried (StagedArchiveSession.sourceFor:
// a 7z staged to a copy, a streamable format only with twice its
// size free, and this reader seated on the staged copy by
// session.stagedFileFor below); a NEEDS_SEEK answer from this
// reader therefore cannot be retried here and refuses Unreadable
// (see refusalForArchiveStatus). Cancellation is the calling
// coroutine's own job (keepGoing), never the engine's global
// cancel: a pick-time scan must neither stop nor be stopped by a
// decrypt job beside it.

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
// its sanitised entry name (the streaming zip scan asks with the
// sanitised name too, so a "game.nds." entry asks for its header
// bytes on both readers), and answers from the same name policy
// the zip scan uses (a raw entry derives its name first);
// tileWindowFor answers the same entry's banner window from its
// retained prefix under the scan's tile budget (see Archives.kt);
// keepGoing polls the calling coroutine's job, about every MiB.
private class NativeScanCallback(
    private val ctx: Context,
    private val job: Job?,
    private val archiveName: String?,
    private val tileBudget: TileCaptureBudget,
    // Verdicts settled from transient heads past the retained
    // prefix budget, by counted entry index: stamped on the scan
    // entries by scanNativeArchive so the pick-time settle reads
    // them instead of re-extracting each entry's head.
    private val settledHeads: MutableMap<Int, NdsVerdict>,
    // Every entry index a transient head was classified for,
    // settled or not: stamped headTried on the scan entries so
    // the settle skips re-reading the identical head bytes for
    // the Unknown ones (see Archives.kt's ArchiveEntryInfo).
    private val triedHeads: MutableSet<Int>,
    // Tiles built from transient heads that settled their entry,
    // by counted entry index: the head bytes are not retained, so
    // a tile rebuilt later from the entry's (null) prefix would
    // read Placeholder forever.
    private val settledHeadTiles: MutableMap<Int, ArchiveEntryTile>,
) : ArchiveCallback {
    // The previous window ask's time: the elapsed since it (this
    // entry's window read-ahead inside the native scan, plus the
    // next prefix read) is what a proxy capture cost, charged to
    // the budget here since the native loop cannot be timed from
    // inside. Local scans charge nothing (noteCaptureTime no-ops).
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

// The extract callback: no prefixes are read while extracting, so
// prefixBytesFor answers 0 and no tile window is asked; keepGoing
// is the calling job, as on a scan.
private class NativeExtractCallback(private val job: Job?) : ArchiveCallback {
    override fun prefixBytesFor(name: ByteArray): Int = 0
    override fun tileWindowFor(name: ByteArray, prefix: ByteArray): IntArray? = null
    override fun keepGoing(bytesDone: Long): Boolean = job?.isActive ?: true
}

// The native scan over a SAF-readable archive uri, seated on the
// session's staged copy when sourceFor staged one (the pipe-backed
// case: no provider open, and no native peek to learn NEEDS_SEEK
// again -- the copy exists precisely because an earlier decision
// in this pick needed seek). The descriptor is read from its
// current position and stays the caller's. A CANCELLED answer
// re-throws the caller's cancellation; every other non-OK status
// refuses whole, NEEDS_SEEK included (see refusalForArchiveStatus:
// the session already staged or refused every seek-only format
// before this reader ran).
internal suspend fun scanNativeArchive(
    ctx: Context,
    uri: Uri,
    archiveName: String?,
    session: StagedArchiveSession,
): ArchiveScan {
    val job = currentCoroutineContext()[Job]
    // Verdicts settled from transient heads during the scan (see
    // NativeScanCallback.entryHead), stamped on the entries below,
    // with every head-tried index beside them.
    val settledHeads = mutableMapOf<Int, NdsVerdict>()
    val triedHeads = mutableSetOf<Int>()
    val settledHeadTiles = mutableMapOf<Int, ArchiveEntryTile>()
    // One tile budget per scan pass: a proxy fd takes the time
    // budget, a staged local copy never does (its reads are the
    // cache's own).
    fun scanFd(fd: Int, proxy: Boolean): ArchiveScanResult? =
        ArchiveNative.nativeScan(
            fd,
            NativeScanCallback(
                ctx, job, archiveName, TileCaptureBudget(proxy = proxy),
                settledHeads, triedHeads, settledHeadTiles,
            ),
            MAX_ARCHIVE_ENTRIES.toLong(), MAX_ARCHIVE_ENTRY_BYTES,
            MAX_ARCHIVE_TOTAL_BYTES,
            MAX_RETAINED_PREFIX_BYTES.toLong(), MAX_RETAINED_NAME_BYTES.toLong(),
        )
    suspend fun scanUri(scanUri: Uri): ArchiveScanResult? {
        // The cancellable fd open (openFileDescriptorCancellable):
        // a plain openFileDescriptor here blocks before nativeScan's
        // keepGoing polling ever starts, so a provider stall in the
        // open parks the scan past Stop with nothing to break it.
        val pfd = try {
            openFileDescriptorCancellable(ctx, scanUri)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return null
        return pfd.use {
            scanFd(it.fd, proxy = classifyPickFd(it) == PickFdKind.Proxy)
        }
    }
    val stagedFile = session.stagedFileFor(uri)
    val result = scanUri(
        if (stagedFile != null) Uri.fromFile(stagedFile) else uri,
    ) ?: return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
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
        // A verdict settled from this entry's transient head in
        // the scan's one pass stands on the entry (settleTried),
        // so the pick-time settle never re-reads the archive
        // from its start for it; a head that settled nothing
        // still stands (headTried), so the settle never
        // re-reads the identical head bytes either.
        val headVerdict = settledHeads[index]
        ArchiveEntryInfo(
            name = sanitizedNativeEntryName(nameBytes, archiveName),
            size = result.sizes.getOrElse(index) { -1L },
            index = index,
            prefix = result.prefixes.getOrNull(index),
            banner = result.windows.getOrNull(index),
            tile = settledHeadTiles[index],
            kind = ArchiveKind.Native,
            verdict = headVerdict ?: NdsVerdict.Unknown,
            settleTried = headVerdict != null,
            headTried = index in triedHeads,
        )
    }
    // The entries the native scan did not count (hardlinks,
    // symlinks and other non-regular, non-directory entries),
    // sanitised like the counted names: carried as this scan's
    // skipped names so the pick names them instead of quietly
    // counting fewer files than the archive holds. scanSettledArchive
    // folds in the counted-but-unsupported names beside these.
    val droppedNames = result.droppedNames
        .filter { it.isNotEmpty() }
        .map { sanitizedNativeEntryName(it, archiveName) }
    return ArchiveScan.Entries(entries, skippedEntryNames = droppedNames)
}

// Extracts one native entry to a fresh temp under tmpRoot, at most
// maxBytes of it when the caller only needs a bounded head (the
// native reader stops inflating at the head and answers
// OK-truncated, as the zip reader does), the
// twin of the zip reader's extract: same shared temp naming, same
// refused-on-failure with no temp left behind, seated on the
// session's staged copy when sourceFor staged one.
// expectedSize is the scanned size (-1 when unknown); the native
// reader stops CORRUPT on data longer or shorter than a known
// expectation, and the extracted entry's own returned name is
// verified against the scanned entryName here (the zip readers'
// expectedName guard). Every failure other than the caller's
// cancellation
// reads as a refusal (the mapped status -- with its needed/limit
// figures -- for a native refusal, Unreadable otherwise, NEEDS_SEEK
// included: the session already staged or refused every seek-only
// format before this reader ran) and deletes the temp;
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
    session: StagedArchiveSession,
    maxBytes: Long = Long.MAX_VALUE,
): ArchiveExtract {
    val job = currentCoroutineContext()[Job]
    val callback = NativeExtractCallback(job)
    fun extractFd(fd: Int, outFd: Int): ArchiveExtractResult? =
        ArchiveNative.nativeExtract(
            fd, entryIndex, expectedSize, outFd, callback,
            MAX_ARCHIVE_ENTRIES.toLong(), MAX_ARCHIVE_ENTRY_BYTES,
            // The run-up aggregate the native extract charges its
            // skipped remainders against, as its scan charges:
            // the same total the zip extract charges skips to.
            MAX_ARCHIVE_TOTAL_BYTES,
            // The native cap crosses signed: the unbounded default
            // (Long.MAX_VALUE on this side) reads whole there.
            if (maxBytes == Long.MAX_VALUE) -1L else maxBytes,
        )
    val tmp = archiveEntryTempFile(tmpRoot, entryName)
    // Registered before the extract starts, not after it lands:
    // the extract can run for minutes, and a sweep on another tab
    // spares only tracked temps -- registering on return left the
    // whole in-flight extraction deletable under its writer.
    session.trackTempFile(tmp)
    // The temp volume checked before a byte is written (see
    // archiveExtractSpaceRefusal): a whole-entry extract that
    // cannot fit refuses NotEnoughSpace here instead of filling
    // the cache volume mid-extract.
    archiveExtractSpaceRefusal(tmpRoot, expectedSize, maxBytes)?.let { reason ->
        session.untrackTempFile(tmp)
        return ArchiveExtract.Refused(reason)
    }
    val result = try {
        tmpRoot.mkdirs()
        // A session that already holds the staged copy for this uri
        // serves the extract from it directly: the provider uri is
        // not reopened (its pipe stays closed -- indeed, never
        // opened here) and no native peek re-learns NEEDS_SEEK.
        val stagedFile = session.stagedFileFor(archiveUri)
        val inUri = if (stagedFile != null) Uri.fromFile(stagedFile) else archiveUri
        // The cancellable fd open (openFileDescriptorCancellable),
        // as at the scan: a provider stall in a plain
        // openFileDescriptor here parks before the native
        // extract's keepGoing polling starts, past Stop.
        val inPfd = openFileDescriptorCancellable(ctx, inUri)
        if (inPfd == null) {
            session.untrackTempFile(tmp)
            return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
        }
        inPfd.use { descriptor ->
            // archiveEntryTempFile only builds the (UUID-named, so
            // never pre-existing) path: MODE_CREATE|MODE_TRUNCATE
            // makes this open create it, the same create-and-truncate
            // semantics the zip reader's tmp.outputStream() has.
            ParcelFileDescriptor.open(
                tmp,
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            ).use { outPfd -> extractFd(descriptor.fd, outPfd.fd) }
        }
    } catch (t: CancellationException) {
        session.dropTempFile(tmp)
        throw t
    } catch (t: Throwable) {
        session.dropTempFile(tmp)
        Log.w(TAG, "native archive extract failed", t)
        // A volume filling on a write (open/truncate here, the
        // native write itself reports ENOSPC as its own status)
        // is the not-enough-space refusal, not Unreadable.
        val reason = if (isNoSpaceError(t)) {
            ArchiveRefusal.NotEnoughSpace
        } else {
            ArchiveRefusal.Unreadable
        }
        return ArchiveExtract.Refused(reason)
    }
    // A null native result (even the IO_ERROR result could not
    // be built across JNI) is the designed Unreadable refusal,
    // never a null dereference against a non-null type.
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
        if (result.message != null) {
            Log.w(TAG, "native archive extract refused: ${result.message}")
        }
        session.dropTempFile(tmp)
        val reason = refusalForArchiveStatus(result.status) ?: ArchiveRefusal.Unreadable
        return ArchiveExtract.Refused(reason, result.neededBytes, result.limitBytes)
    }
    // The extracted entry's own name against the scanned name the
    // index was counted under (the zip readers' expectedName
    // guard): an archive changed since the scan -- a provider
    // file rewritten in place -- must not deliver a different
    // entry's bytes under the scanned one's name. The raw
    // format's empty name derives from the archive name on both
    // sides, as at the scan.
    if (sanitizedNativeEntryName(result.entryName, archiveName) != entryName) {
        Log.w(TAG, "native archive extract refused: entry name mismatch")
        session.dropTempFile(tmp)
        return ArchiveExtract.Refused(ArchiveRefusal.Unreadable)
    }
    return ArchiveExtract.Extracted(tmp)
}

private const val TAG = "cia3ds-archive"
