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

// The one headroom chooser, beside the constants it selects among.
// isNds is the caller's sniff verdict for the input (never a name
// guess where a sniff has run); isTwlCia is the DSiWare-CIA case of
// that verdict (NdsInfo.isTwlCia, native "container=twl-cia") and
// wins over plain isNds. The base multipliers cover the peaks of
// the native jobs, as multiples of the input size, by what the job
// holds at once per volume: a plain ROM job (nativeProcessNds in
// native/jni/nds_jni.cpp) stages a copy of the input and writes the
// output next to it, an exact 2x the 2.5 keeps a margin over; a
// DSiWare CIA job additionally holds the staged CIA and the SRL
// that extract_twl_srl (native/jni/nds_jni.cpp, using
// native/jni/twl_cia.cpp) pulled out of it while the output is
// written, roughly CIA + SRL + output, each at most the CIA, so
// 3.0; the 3DS jobs (nativeDecryptCia in native/jni/cia3ds_jni.cpp)
// hold at their cache peak the extracted partitions plus the
// makerom output being written -- region files are freed as each
// partition is spliced and the partitions as soon as makerom
// finishes, so neither stacks on top of that peak, and an
// already-decrypted conversion skips the region pass entirely.
// Measured on real dumps (direct fd, no staging copy) the work
// dir peaks at ~2.0x the input for the makerom rebuilds and for
// the NCSD streaming rebuild alike (the same partitions + one
// partition's regions), so cache ~2.0x + destination output
// 1.0x = 3.0 covers both 3DS cases (plain and NCSD rebuild).
//
// needsStaging charges the one staged input copy the native side
// makes -- and retains for the whole job -- whenever it cannot be
// handed the input fd directly (try_fd_path in
// native/jni/jni_util.h: a pipe or otherwise non-seekable /
// non-regular fd; see inputNeedsStaging): +1.0x in cache, on top
// of the direct-fd peaks above. It is charged only where the base
// excludes that copy (plain 3DS and NCSD): the NDS base already
// counts its staged copy (nativeProcessNds stages a regular fd
// too whenever an op applies, and the pipe stage is that same
// copy), and the TWL base already counts the staged CIA beside
// the extracted SRL, so charging it again there would double-count
// the same bytes. zipTemp is the extracted-entry temp copy at the
// pre-extract peak (a zip entry's temp, or any archive entry's
// staged temp): it exists alongside the whole job peak (the
// native side stages its own copy from it where it stages at
// all), so it adds +1.0x in every branch -- false once that temp
// already exists (its bytes are already out of the free-space
// total). spaceChargeBytes splits that total per volume (see
// below); the split sums back to the multiplier, so a job whose
// staging and destination share one volume is charged exactly the
// multiplier as before (plus any stagedArchiveBytes the caller
// passes, which rides on the cache side on top of the split).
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

// The one verdict-to-charge mapping, next to the multiplier it feeds:
// returns the (isNds, isTwlCia) pair for spaceHeadroomMultiplier. A
// settled verdict charges what it settled as -- a full sniff's info
// carries isTwlCia, a prefix-settled Nds carries none, so a .cia
// name is its only signal and is charged as DSiWare. Unknown charges
// its true worst case: false-to-false, the plain base with the
// staging probe eligible. It must not charge a .cia name as DSiWare:
// the TWL base already counts its staged CIA, so it suppresses both
// the staging extra and the callers' staging probe -- and an Unknown
// pipe-backed plain .cia then reads 3.0x while its settled peak (base
// + staged copy) is 4.0x. As false-to-false it reads the same 3.0x
// without staging and the true 4.0x with it, which also covers every
// other way an Unknown can settle (TWL 3.0x, NDS 2.5x, plain 3.0x).
fun spaceFlagsForVerdict(verdict: NdsVerdict, isCiaName: Boolean): Pair<Boolean, Boolean> =
    when (verdict) {
        NdsVerdict.NotNds -> false to false
        is NdsVerdict.Nds -> true to (verdict.info?.isTwlCia ?: isCiaName)
        NdsVerdict.Unknown -> false to false
    }

fun spaceNeededBytes(inputSizeBytes: Long, headroomMultiplier: Double): Long =
    (inputSizeBytes * headroomMultiplier).toLong()

// The one per-volume charge, beside the total it splits: returns
// the (cacheBytes, destinationBytes) pair SpaceVolumes gates on.
// The destination side is one input-sized output file -- a trimmed
// NDS output is smaller, a rebuilt NCSD streamed to the destination
// is the input's own size, a rebuilt CIA is about the input CIA
// (the nativeDecryptCia / nativeProcessNds jobs write the output) --
// and the
// cache side takes the rest of the multiplier total: the staged
// copies, extracted partitions and makerom output the multiplier
// comment above counts (region files and, after makerom, the
// partitions are freed as consumed, so they are not on top of
// that peak), plus the extracted-entry temp when zipTemp and
// the pipe-staged input copy where needsStaging (cache copies,
// already inside that rest), plus stagedArchiveBytes when the
// caller staged its archive to a cache file to read it (the
// stage copy's real length, on the cache side on top of the
// split). A negative input size is the unknown sentinel (the
// provider reported no size): it charges nothing for the input,
// so the check reads Unknown and proceeds -- never a fabricated
// 0-byte input the gate would pass as measured; a staged length
// is a measured copy either way, so it still charges.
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
    val totalNeededBytes = spaceNeededBytes(
        inputSizeBytes,
        spaceHeadroomMultiplier(
            isNds = isNds,
            isTwlCia = isTwlCia,
            needsStaging = needsStaging,
            zipTemp = zipTemp,
        ),
    )
    val destNeededBytes = minOf(inputSizeBytes, totalNeededBytes).coerceAtLeast(0L)
    return (totalNeededBytes - destNeededBytes + staged) to destNeededBytes
}

// One volume's free bytes and filesystem id (statvfs f_fsid, null
// when that call failed): paths on one filesystem share an fsid,
// which is how SpaceVolumes tells a shared pool from two volumes.
internal data class SpaceVolume(val availableBytes: Long, val fsid: Long?)

private fun fsidOf(path: String): Long? =
    runCatching { Os.statvfs(path).f_fsid }.getOrNull()

// The (cache, destination) volumes resolved once, so every space
// check for one batch -- the service checks pre-extract, pre-sniff
// and post-sniff for every item -- reuses the same resolution
// instead of paying it per check or per item. Checking is then
// just arithmetic on the snapshot. The snapshots go stale only
// where bytes move: an archive extraction writes its temp into the
// cache volume, each finished item's output shrinks the
// destination, and each item's temp deletion frees cache again.
// refreshed(uri) re-reads both: the cache side is a local path, so
// its StatFs is a plain local read; the destination side is a SAF
// uri (no trustworthy local path exists for one -- a document id
// is not a filesystem path), so refreshed(uri) re-opens the uri
// it is handed read-only and StatFs'es the fd through
// /proc/self/fd, exactly as the initial resolution did. The
// caller hands it the current item's output uri -- its output
// document, created at the item's start and nothing deleted yet
// -- never a stored
// resolution uri: a failed, skipped or cancelled item's output is
// taken back (deleted), so re-opening an earlier item's output
// would fail and the stale destination snapshot would silently
// survive the batch. A refresh that changed only the cache side
// (an archive extraction wrote only its temp there; the destination
// snapshot cannot have moved) uses refreshedCache() instead of
// re-opening the destination at all. The service refreshes the
// cache side after an extract and both sides at an item's first
// space check, so later items gate on the free space the earlier
// ones left, never on the batch-start snapshot.
class SpaceVolumes internal constructor(
    private val cacheVolume: SpaceVolume?,
    private val destVolume: SpaceVolume?,
    private val cachePath: String? = null,
    private val destCtx: Context? = null,
) {
    // The cache side of these volumes with its free space re-read
    // from its path; null (Unknown) when that read fails -- a
    // failed refresh must not silently reuse the stale snapshot
    // an earlier item's consumption has already moved past. With
    // no path no refresh can be attempted and the snapshot stands
    // as it was; with a path but no snapshot (a transient StatFs
    // failure at resolve left the side null) the re-read mints the
    // volume, so one failed resolve does not leave the cache side
    // Unknown for the whole batch.
    private fun refreshedCacheVolume(): SpaceVolume? {
        val path = cachePath ?: return cacheVolume
        val availableBytes = runCatching { StatFs(path).availableBytes }
            .onFailure {
                Log.w(TAG, "refreshed() cache StatFs failed", it)
            }
            .getOrNull() ?: return null
        val snapshot = cacheVolume
        return if (snapshot != null) {
            snapshot.copy(availableBytes = availableBytes)
        } else {
            SpaceVolume(availableBytes, fsidOf(path))
        }
    }

    // A copy of these volumes with free space re-read: cache from
    // its path, destination by re-opening destinationUri read-only
    // and StatFs'ing the fd. A side whose refresh fails downgrades
    // to null (Unknown) instead of keeping its stale snapshot;
    // a side no refresh was attempted on (no context/path) keeps
    // the snapshot it had.
    suspend fun refreshed(destinationUri: Uri): SpaceVolumes {
        val ctx = destCtx
        val freshDest = if (ctx == null) {
            destVolume
        } else {
            // The cancellable fd open (openFileDescriptorCancellable):
            // a plain openFileDescriptor here parks a stalled
            // provider's open past Stop with nothing to break it.
            val pfd = try {
                openFileDescriptorCancellable(ctx, destinationUri)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "refreshed() destination fd open failed", t)
                null
            }
            pfd?.use { volumeFromFd(it) }
        }
        return SpaceVolumes(refreshedCacheVolume(), freshDest, cachePath, destCtx)
    }

    // A copy of these volumes with only the cache side re-read:
    // the destination snapshot is handed back untouched (see the
    // class comment).
    fun refreshedCache(): SpaceVolumes =
        SpaceVolumes(refreshedCacheVolume(), destVolume, cachePath, destCtx)

    // A copy of these volumes with free space re-read from an
    // already-held destination fd: the destination side StatFs'es
    // the fd through /proc/self/fd (exactly as volumeFromFd
    // resolved it), with no provider re-open. For a job that
    // holds its output open for its whole run (the pack job's
    // bundle fd): the destination volume's identity cannot change
    // while that fd is held, so re-resolving it per recheck would
    // only re-open the same document to re-read the same volume.
    // A destination side that no longer resolves downgrades to
    // null (Unknown), like refreshed()'s.
    fun refreshedFromFd(destPfd: ParcelFileDescriptor): SpaceVolumes {
        val freshDest = volumeFromFd(destPfd)
        return SpaceVolumes(refreshedCacheVolume(), freshDest, cachePath, destCtx)
    }

    fun checkFreeSpace(
        cacheNeededBytes: Long,
        destNeededBytes: Long,
    ): SpaceCheckResult {
        // Saturate like the pack charges feeding this gate: an
        // enormous (forged-size) pair must stay an enormous need,
        // never wrap past zero into the Unknown reading below.
        val totalNeededBytes = try {
            Math.addExact(cacheNeededBytes, destNeededBytes)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        if (totalNeededBytes <= 0L) return SpaceCheckResult.Unknown

        val cache = cacheVolume
        val dest = destVolume

        // A side carrying a nonzero charge that did not resolve --
        // its StatFs read failed, or a refreshed() re-read
        // downgraded it to null above -- reads Unknown, never the
        // summed total charged against the one known pool: the
        // known side's free space says nothing about the other
        // volume, so the single-pool gate below would refuse a
        // job neither side is short for. A side carrying no charge
        // needs no measurement and falls through to that gate.
        if ((cache == null && cacheNeededBytes > 0L) ||
            (dest == null && destNeededBytes > 0L)
        ) {
            return SpaceCheckResult.Unknown
        }

        // A charged side whose fsid could not be read cannot be told
        // same-volume from distinct-volume (fsidOf is a separate
        // statvfs call that can fail while StatFs succeeds): charging
        // the summed need against the smaller pool below would refuse
        // a job distinct volumes each have room for, so a charged
        // null-fsid side reads Unknown like a charged null volume
        // above. An uncharged side needs no measurement either way.
        if ((cache != null && cache.fsid == null && cacheNeededBytes > 0L) ||
            (dest != null && dest.fsid == null && destNeededBytes > 0L)
        ) {
            return SpaceCheckResult.Unknown
        }

        // The two sides on different volumes (both fsids known and
        // unequal) are gated against their own pools: the staging
        // peak against cache, the output against the destination.
        // A Low reports the failing side's own available/needed.
        // Anything else -- same volume, or an uncharged side whose
        // fsid could not be read -- charges the summed total
        // against the smaller reported pool, as the single-pool
        // gate always has.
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
            // Report headroom, not either pool alone: available is
            // the total need plus the tighter side's slack, so
            // available >= needed exactly when the check passes --
            // the same reading the same-volume branch below gives
            // its single pool.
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

    // The destination side resolves through an fd on the uri
    // itself, StatFs'ed through /proc/self/fd: a SAF uri's document
    // id is not a filesystem path, so no local-path guess can name
    // its volume. The application context rides on SpaceVolumes
    // so refreshed() can re-open uris; the uri itself is not
    // stored -- every refresh hands in the current item's output,
    // because this resolution uri (the first checked item's
    // output) may already have been taken back -- deleted on
    // its failure, or renamed to its final name on its success --
    // by the time a later item refreshes.
    val appCtx = ctx.applicationContext
    val destVolume = destinationUri?.let { uri ->
        // The cancellable fd open (openFileDescriptorCancellable),
        // as in refreshed(): a plain openFileDescriptor parks a
        // stalled provider's open past Stop.
        val pfd = try {
            openFileDescriptorCancellable(appCtx, uri)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "destination fd open failed", t)
            null
        } ?: return@let null
        pfd.use { volumeFromFd(it) }
    }

    return SpaceVolumes(cacheVolume, destVolume, ctx.cacheDir.path, appCtx)
}

// The destination side resolved from an already-held fd on the
// destination document instead of a fresh open of its uri: the
// pack job holds its bundle output fd open for the whole run, so
// its volume is resolved once from that fd and later rechecks
// refresh only the StatFs numbers (refreshedFromFd), never
// re-opening the document per part. The context still rides on
// the result for refreshed(uri) callers.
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

// Whether the native side will stage a whole copy of this input
// into the cache work dir instead of reading it by fd: the same
// checks its try_fd_path makes (native/jni/jni_util.h) -- the fd
// must be a regular file, seekable, and its /proc/self/fd path
// must reopen (dup, then open the dup's path) -- so a pipe, a
// streaming-provider fd, or a regular fd served over an unlinked
// temp ("... (deleted)", whose fd path will not reopen) is
// staged, while an ordinary regular file is read by fd without
// a copy. Mirroring the probe exactly matters: the space charges
// fed by this verdict must fire precisely when the engine
// stages, or a staged copy lands uncharged and the job settles
// mid-copy on ENOSPC instead of the clean preflight refusal. An
// input that cannot be opened or stat'ed here is charged as
// staging (the safe side: the job fails to open it anyway, and
// an uncharged staged copy is the ENOSPC-mid-job failure this
// charge exists to prevent). Callers run this on IO: opening the
// input is a provider round-trip, and once per item (its result
// goes into the space charge), never per check.
suspend fun inputNeedsStaging(ctx: Context, uri: Uri): Boolean {
    // The cancellable fd open (openFileDescriptorCancellable): a
    // plain openFileDescriptor here parks before any probe step
    // can run, so a stalled provider hangs the scan past Stop --
    // this probe is reached on the archive scan path
    // (StagedArchiveSession.sourceFor).
    val pfd = try {
        openFileDescriptorCancellable(ctx, uri)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    } ?: return true
    pfd.use { pfd ->
        val stat = runCatching { Os.fstat(pfd.fileDescriptor) }.getOrNull()
            ?: return true
        if (!OsConstants.S_ISREG(stat.st_mode)) return true
        runCatching { Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_CUR) }
            .getOrElse { return true }
        // try_fd_path's reopen probe: dup the fd and open
        // /proc/self/fd/<dup> by path. A failed dup or open is
        // staging, exactly as the engine reads it.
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
