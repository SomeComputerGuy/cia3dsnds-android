// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import android.content.Context
import android.net.Uri
import android.system.Os
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.OsConstants
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.util.openInputStreamCancellable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class PackPlatform { ThreeDs, WiiU }

enum class PackJobMode { Pack, Unpack }

data class PackPartRequest(
    val label: String,
    val source: BatchSource,
    val displayName: String,
    val sizeBytes: Long,
    val needsDecrypt: Boolean,
    val decryptFormat: OutputFormat?,
    val entryName: String,
    val producedExtension: String,
)

data class UnpackEntryRequest(
    val entryName: String,
    val offset: Long,
    val size: Long,
)

data class PackJobRequest(
    val mode: PackJobMode,
    val output: Uri? = null,
    val tree: Uri? = null,
    val displayName: String,
    val platform: PackPlatform = PackPlatform.ThreeDs,
    val parts: List<PackPartRequest> = emptyList(),
    val metadata: ByteArray = ByteArray(0),
    val bundleUri: Uri? = null,
    val unpackEntries: List<UnpackEntryRequest> = emptyList(),

    val wiiuParts: List<WiiuPackPart> = emptyList(),
    val wiiuUnpackTitles: List<WiiuUnpackTitleRequest> = emptyList(),

    val ignoreLowSpace: Boolean = false,
)

enum class WiiuPackSourceKind { Disc, Wua, Folder, ArchivedFolder }

data class WiiuPackPart(
    val kind: WiiuPackSourceKind,
    val uri: Uri? = null,
    val treeUri: Uri? = null,
    val folderKind: io.github.cia3ds.util.WiiuFolderKind? = null,
    val archivePrefix: String = "",
    val displayName: String,
    val sizeBytes: Long,
    val stagedBytes: Long = 0L,
    val dataBytes: Long = 0L,
    val fileCount: Int = 0,
    val inputSizeBytes: Long = 0L,
    val archiveSession: io.github.cia3ds.util.StagedArchiveSession? = null,
)

fun refreshedArchiveSession(
    current: io.github.cia3ds.util.StagedArchiveSession?,
): io.github.cia3ds.util.StagedArchiveSession? =
    current?.let { io.github.cia3ds.util.StagedArchiveSession() }

data class WiiuUnpackTitleRequest(
    val root: String,
    val dataBytes: Long,
    val fileCount: Int = 0,
)

sealed interface PackState {
    data object Idle : PackState
    data class Running(
        val percent: Int,
        val status: String,
        val mode: PackJobMode,
        val stopping: Boolean = false,
    ) : PackState

    data class Done(
        val result: DecryptResult,
        val mode: PackJobMode,
        val outputLabel: String,
        val unpackedCount: Int = 0,
    ) : PackState

    data class Cancelled(
        val mode: PackJobMode,
        val reason: CancelReason = CancelReason.User,
        val unpackedCount: Int = 0,
    ) : PackState
}

fun bundleArchiveSize(sizes: List<Long>, metadataSize: Int): Long {
    fun block(size: Long): Long {
        val rem = size % 512
        val padded = if (rem == 0L) size else size + (512 - rem)
        return 512L + padded
    }
    var total = block(metadataSize.toLong())
    for (size in sizes) total += block(size)
    return total + 1024L
}

private fun packPartCachePeak(
    size: Long,
    needsDecrypt: Boolean,
    sourceTemp: Boolean,
): Long {
    var peak = 0L
    if (needsDecrypt) peak += size * 2L
    if (sourceTemp) peak += size
    return peak
}

internal fun saturatingAdd(a: Long, b: Long): Long =
    try {
        Math.addExact(a, b)
    } catch (_: ArithmeticException) {
        Long.MAX_VALUE
    }

internal fun saturatingMul(a: Long, b: Long): Long =
    try {
        Math.multiplyExact(a, b)
    } catch (_: ArithmeticException) {
        Long.MAX_VALUE
    }

fun packSpaceCharges(
    parts: List<PackPartRequest>,
    metadataSize: Int,
    needsEngineStaging: (PackPartRequest) -> Boolean = { false },
): Pair<Long, Long> {
    var cache = 0L
    val producedSizes = mutableListOf<Long>()
    for (part in parts) {
        val size = part.sizeBytes.coerceAtLeast(0L)
        producedSizes += size
        cache = maxOf(
            cache,
            packPartCachePeak(
                size,
                part.needsDecrypt,
                part.source is BatchSource.ArchiveEntry ||
                    needsEngineStaging(part),
            ),
        )
    }
    val dest = bundleArchiveSize(producedSizes, metadataSize)
    return if (parts.all { it.sizeBytes < 0L }) {
        0L to 0L
    } else {
        cache to dest
    }
}

fun packRemainingSpaceCharges(
    parts: List<PackPartRequest>,
    resolvedSizes: List<Long>,
    metadataSize: Int,
    inFlightSize: Long = -1L,
    archiveBytesWritten: Long = 0L,
    needsEngineStaging: (PackPartRequest) -> Boolean = { false },
): Pair<Long, Long> {
    var cache = 0L
    val producedSizes = resolvedSizes.toMutableList()
    for ((index, part) in parts.drop(resolvedSizes.size).withIndex()) {
        val inFlight = index == 0 && inFlightSize >= 0L
        val size = if (inFlight) {
            inFlightSize
        } else {
            part.sizeBytes.coerceAtLeast(0L)
        }
        producedSizes += size
        cache = maxOf(
            cache,
            packPartCachePeak(
                size,
                part.needsDecrypt,
                (!inFlight && part.source is BatchSource.ArchiveEntry) ||
                    needsEngineStaging(part),
            ),
        )
    }
    val dest = bundleArchiveSize(producedSizes, metadataSize)
    val remainingDest = dest - archiveBytesWritten
    return cache to remainingDest
}

fun unpackSpaceCharges(selectedBytes: Long): Pair<Long, Long> =
    0L to selectedBytes

internal object LivePackPickTemps {
    private val files = mutableSetOf<File>()
    private val inUse = mutableSetOf<File>()
    private val deferredDeletes = mutableSetOf<File>()
    private val sessionsInUse =
        mutableSetOf<io.github.cia3ds.util.StagedArchiveSession>()
    private val deferredSessionCloses =
        mutableSetOf<io.github.cia3ds.util.StagedArchiveSession>()

    fun register(file: File) {
        synchronized(files) { files.add(file.absoluteFile) }
    }

    fun unregister(file: File) {
        synchronized(files) { files.remove(file.absoluteFile) }
    }

    fun liveFiles(): Set<File> = synchronized(files) { files.toSet() }

    fun acquire(file: File) {
        synchronized(files) { inUse.add(file.absoluteFile) }
    }

    fun release(file: File): Boolean = synchronized(files) {
        val key = file.absoluteFile
        inUse.remove(key)
        deferredDeletes.remove(key)
    }

    fun deferDelete(file: File): Boolean = synchronized(files) {
        val key = file.absoluteFile
        if (key in inUse) {
            deferredDeletes.add(key)
            true
        } else {
            false
        }
    }

    fun acquireSession(session: io.github.cia3ds.util.StagedArchiveSession) {
        synchronized(files) { sessionsInUse.add(session) }
    }

    fun releaseSession(
        session: io.github.cia3ds.util.StagedArchiveSession,
    ): Boolean = synchronized(files) {
        sessionsInUse.remove(session)
        deferredSessionCloses.remove(session)
    }

    fun deferCloseSession(
        session: io.github.cia3ds.util.StagedArchiveSession,
    ): Boolean = synchronized(files) {
        if (session in sessionsInUse) {
            deferredSessionCloses.add(session)
            true
        } else {
            false
        }
    }
}

fun wiiuPackSpaceCharges(parts: List<WiiuPackPart>): Pair<Long, Long> {
    var cache = 0L
    var dest = 0L
    var unknownCharge = false
    for (part in parts) {
        cache = saturatingAdd(cache, part.stagedBytes.coerceAtLeast(0L))
        val fallback = if (part.inputSizeBytes > 0L) {
            part.inputSizeBytes
        } else {
            part.sizeBytes
        }
        val charge = io.github.cia3ds.util.wiiuChargedDestBytes(
            io.github.cia3ds.util.wiiuSpaceDestBytes(
                io.github.cia3ds.jni.WiiuOp.Wua,
                part.dataBytes, 0L, part.fileCount,
            ),
            fallback,
        )
        if (charge == 0L && fallback < 0L) unknownCharge = true
        dest = saturatingAdd(dest, charge)
    }
    return cache to if (unknownCharge) -1L else dest
}

suspend fun stageUriToTemp(
    ctx: Context,
    uri: Uri,
    dest: File,
    onCopied: (Long) -> Unit = {},
): Long {
    dest.parentFile?.mkdirs()
    val capBytes = runCatching {
        StatFs((dest.parentFile ?: ctx.cacheDir).path).availableBytes
    }.getOrNull()
        ?: throw IOException("pack staging: could not measure cache free space")
    val input = openInputStreamCancellable(ctx, uri) ?: return -1L
    var copied = 0L
    val cancelJob = currentCoroutineContext()[Job]?.let { Job(it) }
    val cancelClose = cancelJob?.invokeOnCompletion {
        runCatching { input.close() }
    }
    try {
        input.use { ins ->
            dest.outputStream().use { out ->
                val buf = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = ins.read(buf)
                    if (read <= 0) break
                    if (read > capBytes - copied) {
                        throw IOException(
                            "pack staging exceeds cache free space (ENOSPC)",
                        )
                    }
                    out.write(buf, 0, read)
                    copied += read
                    onCopied(copied)
                }
            }
        }
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        cancelClose?.dispose()
        cancelJob?.cancel()
    }
    return copied
}

internal fun bundleFdSeekable(pfd: ParcelFileDescriptor): Boolean =
    try {
        Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
        true
    } catch (t: Throwable) {
        false
    }

internal fun bundleFdTell(pfd: ParcelFileDescriptor): Long =
    Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)

internal fun bundleFdSeekTo(pfd: ParcelFileDescriptor, offset: Long): Long =
    Os.lseek(pfd.fileDescriptor, offset, OsConstants.SEEK_SET)
