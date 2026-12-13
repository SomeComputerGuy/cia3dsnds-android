package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.cia3ds.jni.NdsVerdict
import kotlinx.coroutines.CancellationException
import java.util.Locale

sealed interface SpaceCheckResult {
    data class Ok(val available: Long, val needed: Long) : SpaceCheckResult
    data class Low(val available: Long, val needed: Long) : SpaceCheckResult
    data object Unknown : SpaceCheckResult
}

private const val TAG = "cia3ds-space"

const val SPACE_HEADROOM_MULTIPLIER = 3.0
const val NDS_SPACE_HEADROOM_MULTIPLIER = 2.5
const val TWL_CIA_SPACE_HEADROOM_MULTIPLIER = 3.0
const val EXTRA_COPY_MULTIPLIER = 1.0

fun spaceHeadroomMultiplier(
    isNds: Boolean,
    isTwlCia: Boolean = false,
    needsStaging: Boolean = false,
    zipTemp: Boolean = false,
): Double {
    val base = when {
        isTwlCia -> TWL_CIA_SPACE_HEADROOM_MULTIPLIER
        isNds -> NDS_SPACE_HEADROOM_MULTIPLIER
        else -> SPACE_HEADROOM_MULTIPLIER
    }
    val extra = when {
        zipTemp -> EXTRA_COPY_MULTIPLIER
        needsStaging && !isNds && !isTwlCia -> EXTRA_COPY_MULTIPLIER
        else -> 0.0
    }
    return base + extra
}

fun spaceFlagsForVerdict(verdict: NdsVerdict, isCiaName: Boolean): Pair<Boolean, Boolean> =
    when (verdict) {
        NdsVerdict.NotNds -> false to false
        is NdsVerdict.Nds -> true to (verdict.info?.isTwlCia ?: isCiaName)
        NdsVerdict.Unknown -> false to false
    }

fun spaceChargeBytes(
    inputSizeBytes: Long,
    isNds: Boolean,
    isTwlCia: Boolean = false,
    needsStaging: Boolean = false,
    zipTemp: Boolean = false,
    stagedArchiveBytes: Long = 0L,
): Pair<Long, Long> {
    val staged = stagedArchiveBytes.coerceAtLeast(0L)
    if (inputSizeBytes < 0L) return staged to 0L
    val totalNeededBytes = (inputSizeBytes * spaceHeadroomMultiplier(
        isNds = isNds,
        isTwlCia = isTwlCia,
        needsStaging = needsStaging,
        zipTemp = zipTemp,
    )).toLong()
    val destNeededBytes = minOf(inputSizeBytes, totalNeededBytes).coerceAtLeast(0L)
    return (totalNeededBytes - destNeededBytes + staged) to destNeededBytes
}

internal data class SpaceVolume(val availableBytes: Long, val fsid: Long?)

private fun fsidOf(path: String): Long? =
    runCatching { Os.statvfs(path).f_fsid }.getOrNull()

private suspend fun openOrNull(ctx: Context, uri: Uri): ParcelFileDescriptor? =
    try {
        openFileDescriptorCancellable(ctx, uri)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.w(TAG, "fd open failed", t)
        null
    }

class SpaceVolumes internal constructor(
    private val cacheVolume: SpaceVolume?,
    private val destVolume: SpaceVolume?,
    private val cachePath: String? = null,
    private val destCtx: Context? = null,
) {
    private fun refreshedCacheVolume(): SpaceVolume? {
        val path = cachePath ?: return cacheVolume
        val availableBytes = runCatching { StatFs(path).availableBytes }
            .onFailure { Log.w(TAG, "refreshed() cache StatFs failed", it) }
            .getOrNull() ?: return null
        return SpaceVolume(availableBytes, fsidOf(path))
    }

    suspend fun refreshed(destinationUri: Uri): SpaceVolumes {
        val ctx = destCtx
        val freshDest = if (ctx == null) {
            destVolume
        } else {
            openOrNull(ctx, destinationUri)?.use { volumeFromFd(it) }
        }
        return SpaceVolumes(refreshedCacheVolume(), freshDest, cachePath, destCtx)
    }

    fun refreshedCache(): SpaceVolumes =
        SpaceVolumes(refreshedCacheVolume(), destVolume, cachePath, destCtx)

    fun refreshedFromFd(destPfd: ParcelFileDescriptor): SpaceVolumes =
        SpaceVolumes(refreshedCacheVolume(), volumeFromFd(destPfd), cachePath, destCtx)

    fun checkFreeSpace(
        cacheNeededBytes: Long,
        destNeededBytes: Long,
    ): SpaceCheckResult {
        val totalNeededBytes = cacheNeededBytes + destNeededBytes
        if (totalNeededBytes <= 0L) return SpaceCheckResult.Unknown

        val cache = cacheVolume
        val dest = destVolume

        if ((cache == null && cacheNeededBytes > 0L) ||
            (dest == null && destNeededBytes > 0L)
        ) {
            return SpaceCheckResult.Unknown
        }

        if (cache != null && dest != null &&
            cache.fsid != null && dest.fsid != null &&
            cache.fsid != dest.fsid
        ) {
            if (cache.availableBytes < cacheNeededBytes) {
                return SpaceCheckResult.Low(cache.availableBytes, cacheNeededBytes)
            }
            if (dest.availableBytes < destNeededBytes) {
                return SpaceCheckResult.Low(dest.availableBytes, destNeededBytes)
            }
            val availableBytes = totalNeededBytes + minOf(
                cache.availableBytes - cacheNeededBytes,
                dest.availableBytes - destNeededBytes,
            )
            return SpaceCheckResult.Ok(availableBytes, totalNeededBytes)
        }

        val limiting = listOfNotNull(cache?.availableBytes, dest?.availableBytes).minOrNull()
            ?: return SpaceCheckResult.Unknown

        return if (limiting < totalNeededBytes) SpaceCheckResult.Low(limiting, totalNeededBytes)
        else SpaceCheckResult.Ok(limiting, totalNeededBytes)
    }
}

private fun cacheVolumeOf(ctx: Context): SpaceVolume? =
    runCatching { StatFs(ctx.cacheDir.path).availableBytes }
        .onFailure { Log.w(TAG, "StatFs(cache) failed", it) }
        .getOrNull()?.let { SpaceVolume(it, fsidOf(ctx.cacheDir.path)) }

suspend fun resolveSpaceVolumes(ctx: Context, destinationUri: Uri?): SpaceVolumes {
    val cacheVolume = cacheVolumeOf(ctx)
    val appCtx = ctx.applicationContext
    val destVolume = destinationUri?.let { uri ->
        openOrNull(appCtx, uri)?.use { volumeFromFd(it) }
    }
    return SpaceVolumes(cacheVolume, destVolume, ctx.cacheDir.path, appCtx)
}

fun resolveSpaceVolumes(ctx: Context, destPfd: ParcelFileDescriptor): SpaceVolumes {
    val appCtx = ctx.applicationContext
    val destVolume = volumeFromFd(destPfd)
    return SpaceVolumes(cacheVolumeOf(ctx), destVolume, ctx.cacheDir.path, appCtx)
}

private fun volumeFromFd(pfd: ParcelFileDescriptor): SpaceVolume? {
    val path = "/proc/self/fd/${pfd.fd}"
    val avail = runCatching { StatFs(path).availableBytes }.getOrNull() ?: return null
    return SpaceVolume(avail, fsidOf(path))
}

suspend fun inputNeedsStaging(ctx: Context, uri: Uri): Boolean {
    val pfd = openOrNull(ctx, uri) ?: return true
    pfd.use { pfd ->
        val stat = runCatching { Os.fstat(pfd.fileDescriptor) }.getOrNull()
            ?: return true
        if (!OsConstants.S_ISREG(stat.st_mode)) return true
        runCatching { Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_CUR) }
            .getOrElse { return true }
        val dupPfd = runCatching { pfd.dup() }.getOrNull() ?: return true
        try {
            val probe = runCatching {
                Os.open("/proc/self/fd/${dupPfd.fd}", OsConstants.O_RDONLY, 0)
            }.getOrNull() ?: return true
            runCatching { Os.close(probe) }
        } finally {
            runCatching { dupPfd.close() }
        }
        return false
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024.0 && i < units.lastIndex) {
        v /= 1024.0
        i++
    }
    return if (i == 0) "${bytes} B" else String.format(Locale.US, "%.1f %s", v, units[i])
}
