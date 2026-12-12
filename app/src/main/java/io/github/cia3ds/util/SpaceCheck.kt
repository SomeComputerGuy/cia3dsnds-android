package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.Os
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.WiiuOp

sealed interface SpaceCheckResult {
    data class Ok(val available: Long, val needed: Long) : SpaceCheckResult
    data class Low(val available: Long, val needed: Long) : SpaceCheckResult
    data object Unknown : SpaceCheckResult
}

private const val TAG = "cia3ds-space"

const val SPACE_HEADROOM_MULTIPLIER = 2.5
const val NCSD_SPACE_HEADROOM_MULTIPLIER = 4.0
const val NDS_SPACE_HEADROOM_MULTIPLIER = 2.5
const val TWL_CIA_SPACE_HEADROOM_MULTIPLIER = 3.0
const val ZIP_TEMP_EXTRA_MULTIPLIER = 1.0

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
// 3.0; the 3DS/NCSD-rebuild jobs (nativeDecryptCia in
// native/jni/cia3ds_jni.cpp) hold their staged input, the extracted
// partitions and the rebuilt output at once, covered by the 2.5 and
// 4.0 bases. fromZip adds one extracted-zip temp copy of the input
// on top of the base peak in every branch -- false once that temp
// already exists (its bytes are already out of the free-space
// total). threeDsRomName + useNcsdRebuild pick the NCSD rebuild
// multiplier. spaceChargeBytes splits that total per volume (see
// below); the split sums back to the multiplier, so a job whose
// staging and destination share one volume is charged exactly the
// multiplier as before.
fun spaceHeadroomMultiplier(
    isNds: Boolean,
    isTwlCia: Boolean = false,
    fromZip: Boolean = false,
    threeDsRomName: Boolean = false,
    useNcsdRebuild: Boolean = false,
): Double {
    val base = when {
        isTwlCia -> TWL_CIA_SPACE_HEADROOM_MULTIPLIER
        isNds -> NDS_SPACE_HEADROOM_MULTIPLIER
        threeDsRomName && useNcsdRebuild -> NCSD_SPACE_HEADROOM_MULTIPLIER
        else -> SPACE_HEADROOM_MULTIPLIER
    }
    return if (fromZip) base + ZIP_TEMP_EXTRA_MULTIPLIER else base
}

// The one verdict-to-charge mapping, next to the multiplier it feeds:
// returns the (isNds, isTwlCia) pair for spaceHeadroomMultiplier. A
// settled verdict charges what it settled as -- a full sniff's info
// carries isTwlCia, a prefix-settled Nds carries none, so a .cia
// name is its only signal and is charged as DSiWare. Unknown charges
// its worst case by name: a .cia as DSiWare (the TWL multiplier wins
// in spaceHeadroomMultiplier), any other name at the plain base,
// which is also the NDS multiplier and still leaves a 3DS ROM name
// reaching the NCSD-rebuild branch.
fun spaceFlagsForVerdict(verdict: NdsVerdict, isCiaName: Boolean): Pair<Boolean, Boolean> =
    when (verdict) {
        NdsVerdict.NotNds -> false to false
        is NdsVerdict.Nds -> true to (verdict.info?.isTwlCia ?: isCiaName)
        NdsVerdict.Unknown -> false to isCiaName
    }

fun spaceNeededBytes(inputSizeBytes: Long, headroomMultiplier: Double): Long =
    (inputSizeBytes * headroomMultiplier).toLong()

// The destination-side charge of one Wii U job, the Wii U twin of
// spaceChargeBytes: a Wii U job stages nothing in cache (no temp
// copies -- the engine streams through pread), so its whole charge
// is the output file, derived from each writer's own layout:
// a WUD is exactly the image size; a WUX is the 0x20 header plus
// one u32 index entry per 0x8000 sector, the sector array aligned
// up to a sector, plus one full sector per disc sector in the
// worst case (processWudToWux, native/wiiu/wiiu_ops.cpp); a WUA
// stores each 64 KiB block at most at its input size (incompressible
// blocks go in raw) including the final block padded to 64 KiB,
// plus 40-byte offset records per 16 blocks, at most 7 bytes of
// 8-byte alignment padding and the 144-byte footer
// (ZArchiveWriter::StoreBlock/Finalize, zarchivecommon.h),
// plus a stated allowance of 273 bytes per file for its 16-byte
// tree entry and a name of up to 255 bytes with its length prefix
// (directory entries are not separately counted, so the WUA
// charge is a bound on the data section plus that allowance, not
// an exact size).
fun wiiuSpaceDestBytes(
    op: WiiuOp,
    dataBytes: Long,
    imageSizeBytes: Long,
    fileCount: Int = 0,
): Long = when (op) {
    WiiuOp.Wua -> {
        val data = dataBytes.coerceAtLeast(0L)
        if (data == 0L) {
            0L
        } else {
            val blocks = (data + WUA_BLOCK_BYTES - 1) / WUA_BLOCK_BYTES
            blocks * WUA_BLOCK_BYTES +
                ((blocks + WUA_OFFSET_ENTRIES - 1) / WUA_OFFSET_ENTRIES) *
                WUA_OFFSET_RECORD_BYTES +
                fileCount.coerceAtLeast(0) * WUA_PER_FILE_ALLOWANCE_BYTES +
                WUA_FOOTER_BYTES + 7L
        }
    }
    WiiuOp.Wux -> {
        val image = imageSizeBytes.coerceAtLeast(0L)
        if (image == 0L) {
            0L
        } else {
            val sector = WUX_SECTOR_BYTES
            val count = (image + sector - 1) / sector
            val arrayStart = ((0x20L + 4L * count + sector - 1) / sector) * sector
            arrayStart + count * sector
        }
    }
    WiiuOp.Wud -> imageSizeBytes.coerceAtLeast(0L)
}

// ZArchive layout constants (native/third_party/zarchive:
// COMPRESSED_BLOCK_SIZE and ENTRIES_PER_OFFSETRECORD in
// zarchivecommon.h, the 40-byte CompressionOffsetRecord and the
// 144-byte Footer beside them).
private const val WUA_BLOCK_BYTES = 64L * 1024L
private const val WUA_OFFSET_ENTRIES = 16L
private const val WUA_OFFSET_RECORD_BYTES = 40L
private const val WUA_FOOTER_BYTES = 144L

// Stated per-file allowance for a WUA tree entry (16 bytes) plus
// its name-table entry (a name of at most 255 bytes plus its
// 1-2 byte length prefix); see wiiuSpaceDestBytes.
private const val WUA_PER_FILE_ALLOWANCE_BYTES = 273L

// The sector the WUX writer always writes (kWuxSectorSize,
// native/wiiu/wiiu_ops.cpp), whatever the input container was.
private const val WUX_SECTOR_BYTES = 0x8000L

// The charge both Wii U space checks actually gate on, from an
// estimate: a zero estimate (no settled probe sizes, or a probe that
// reported none) means "unknown", charged as the picked file's own
// size -- the same fallback the service has always applied -- so the
// UI preflight and the service preflight never charge two different
// amounts for one job, and a zero estimate can never sail through
// checkFreeSpace(0, 0) silently.
fun wiiuChargedDestBytes(estimateBytes: Long, inputSizeBytes: Long): Long =
    if (estimateBytes > 0L) estimateBytes else inputSizeBytes.coerceAtLeast(0L)

// The one per-volume charge, beside the total it splits: returns
// the (cacheBytes, destinationBytes) pair SpaceVolumes gates on.
// The destination side is one input-sized output file -- a trimmed
// NDS output is smaller, a rebuilt NCSD streamed to the destination
// is the input's own size, a rebuilt CIA is about the input CIA
// (native/jni/nds_jni.cpp:525, cia3ds_jni.cpp:1021,1122) -- and the
// cache side takes the rest of the multiplier total: the staged
// copies, extracted partitions and makerom output the multiplier
// comment above counts, plus the zip temp when fromZip (a cache
// copy, already inside that rest).
fun spaceChargeBytes(
    inputSizeBytes: Long,
    isNds: Boolean,
    isTwlCia: Boolean = false,
    fromZip: Boolean = false,
    threeDsRomName: Boolean = false,
    useNcsdRebuild: Boolean = false,
): Pair<Long, Long> {
    val totalNeededBytes = spaceNeededBytes(
        inputSizeBytes,
        spaceHeadroomMultiplier(
            isNds = isNds,
            isTwlCia = isTwlCia,
            fromZip = fromZip,
            threeDsRomName = threeDsRomName,
            useNcsdRebuild = useNcsdRebuild,
        ),
    )
    val destNeededBytes = minOf(inputSizeBytes, totalNeededBytes).coerceAtLeast(0L)
    return (totalNeededBytes - destNeededBytes) to destNeededBytes
}

// One volume's free bytes and filesystem id (statvfs f_fsid, null
// when that call failed): paths on one filesystem share an fsid,
// which is how SpaceVolumes tells a shared pool from two volumes.
internal data class SpaceVolume(val availableBytes: Long, val fsid: Long?)

private fun fsidOf(path: String): Long? =
    runCatching { Os.statvfs(path).f_fsid }.getOrNull()

// The (cache, destination) volumes resolved once, so every space
// check for one item -- the service checks pre-extract, pre-sniff
// and post-sniff -- reuses the same StatFs / DocumentsProvider /
// fd resolution instead of paying it per check. Resolving is the
// expensive part (see resolveSpaceVolumes); checking is then just
// arithmetic on the snapshot. The one case a snapshot goes stale
// mid-item is a zip extraction writing its temp into the cache
// volume; the service drops and re-resolves after a successful
// extract, so no check ever gates on free space the temp already
// took.
class SpaceVolumes internal constructor(
    private val cacheVolume: SpaceVolume?,
    private val destVolume: SpaceVolume?,
) {
    fun checkFreeSpace(
        cacheNeededBytes: Long,
        destNeededBytes: Long,
    ): SpaceCheckResult {
        val totalNeededBytes = cacheNeededBytes + destNeededBytes
        if (totalNeededBytes <= 0L) return SpaceCheckResult.Unknown

        val cache = cacheVolume
        val dest = destVolume

        // The two sides on different volumes (both fsids known and
        // unequal) are gated against their own pools: the staging
        // peak against cache, the output against the destination.
        // A Low reports the failing side's own available/needed.
        // Anything else -- same volume, or an fsid that could not
        // be read on either side -- charges the summed total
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

fun resolveSpaceVolumes(ctx: Context, destinationUri: Uri?): SpaceVolumes {
    val cacheVolume = runCatching { StatFs(ctx.cacheDir.path).availableBytes }
        .onFailure { Log.w(TAG, "StatFs(cache) failed", it) }
        .getOrNull()?.let { SpaceVolume(it, fsidOf(ctx.cacheDir.path)) }

    val destVolume = destinationUri?.let { volumeForUri(ctx, it) }

    return SpaceVolumes(cacheVolume, destVolume)
}

private fun volumeForUri(ctx: Context, uri: Uri): SpaceVolume? {
    runCatching {
        val doc = if (DocumentsContractTreeId(uri)) {
            DocumentFile.fromTreeUri(ctx, uri)
        } else {
            DocumentFile.fromSingleUri(ctx, uri)
        }
        val parent = doc?.parentFile ?: doc
        val raw = parent?.uri?.path
        if (raw != null) {
            val cut = raw.indexOf(':')
            val candidate = if (cut >= 0) raw.substring(cut + 1) else raw
            val f = java.io.File(candidate)
            if (f.exists()) {
                val avail = StatFs(f.path).availableBytes
                if (avail > 0) return SpaceVolume(avail, fsidOf(f.path))
            }
        }
    }.onFailure { Log.w(TAG, "volumeForUri tree path failed", it) }

    runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            return volumeFromFd(pfd)
        }
    }.onFailure { Log.w(TAG, "volumeForUri fd path failed", it) }

    return null
}

private fun volumeFromFd(pfd: ParcelFileDescriptor): SpaceVolume? {
    val path = "/proc/self/fd/${pfd.fd}"
    val avail = runCatching { StatFs(path).availableBytes }.getOrNull() ?: return null
    return SpaceVolume(avail, fsidOf(path))
}

private fun DocumentsContractTreeId(uri: Uri): Boolean {
    val segments = uri.pathSegments
    return segments.size >= 2 && segments[0] == "tree"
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
    return if (i == 0) "${bytes} B" else String.format("%.1f %s", v, units[i])
}
