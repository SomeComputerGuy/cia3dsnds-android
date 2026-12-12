// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import android.content.Context
import android.net.Uri
import android.system.Os
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.OutputFormat
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// The Pack job's wire types (PackUiState builds a PackJobRequest,
// DecryptionService runs it) and its pure space-charge math. One
// job at a time across both tabs: DecryptionService refuses a pack
// job while a decrypt runs and vice versa, and Pack is never a
// batch -- PackState carries the one job's own outcome, mirroring
// BatchState's single-job shape without BatchItems.

// Which console family a Pack job targets. The platform follows
// the base pick (a 3DS base packs a .bcci bundle, a Wii U base
// one .wua); slot and unpack-row models are platform-neutral so
// a platform's slot can set this without reshaping them.
enum class PackPlatform { ThreeDs, WiiU }

enum class PackJobMode { Pack, Unpack }

// One part of a pack job, as the service needs it. label is the
// log-line name ("base" | "update" | "dlc"). source reuses the
// decrypt job's Direct/ArchiveEntry, so an archive part extracts exactly
// as a decrypt archive entry does. needsDecrypt/decryptFormat are the
// job-build decision (encrypted parts are decrypted one at a
// time into the bundle -- straight at the entry's data offset on
// a seekable output, else via a temp appended and deleted before
// the next part; a base conversion asks for the CCI rebuild, an
// update/DLC for a decrypted CIA); entryName is the tar name
// already fixed at job-build; producedExtension the lowercase
// entry extension.
data class PackPartRequest(
    val label: String,
    val source: BatchSource,
    val displayName: String,
    val sizeBytes: Long,
    val needsDecrypt: Boolean,
    val decryptFormat: OutputFormat?,
    val entryName: String,
    val producedExtension: String,
    // A pipe-backed Direct input (measured at pick time, on IO):
    // the job's Kotlin staging is skipped for a known-size part,
    // so the native engine stages the pipe input itself beside
    // its decrypt work dir -- a standing 1.0x copy the space
    // charges must carry for such a part when it decrypts (see
    // packPartCachePeak). A passthrough part never decrypts and
    // is appended from its resolved uri, so it is never staged
    // and charges no copy.
    // False for archive parts (their extract temp is the charged
    // source temp) and for regular-file Direct parts.
    val inputNeedsStaging: Boolean = false,
)

data class UnpackEntryRequest(
    val entryName: String,
    val offset: Long,
    val size: Long,
)

// No hand-written equals/hashCode: nothing compares requests, and
// the generated ones compare the metadata ByteArray by reference
// (the data-class default for an array field) -- that is fine
// because no caller relies on request equality.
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

    // Wii U pack parts (platform WiiU; `parts` stays empty then):
    // the job builds one engine call over them in list order.
    val wiiuParts: List<WiiuPackPart> = emptyList(),
    // Wii U unpack titles (platform WiiU, mode Unpack): each is
    // written as its own single-title .wua into `tree`.
    val wiiuUnpackTitles: List<WiiuUnpackTitleRequest> = emptyList(),

    // The user's low-space Continue (the Decrypt tab's
    // ignoreLowSpace): the UI preflight already warned about this
    // job's charge and the user chose to go ahead, so the service
    // skips its own Low refusals for the job instead of refusing
    // the identical charge again. Only a low-space Continue sets
    // it, never a check that cleared.
    val ignoreLowSpace: Boolean = false,
)

// How one Wii U pack part's title is reached at run time.
enum class WiiuPackSourceKind { Disc, Wua, Folder, ArchivedFolder }

// One Wii U pack part as the service needs it. `uri` serves the
// Disc/Wua/ArchivedFolder kinds (a document), `treeUri` +
// `folderKind` the Folder kind (an installed/NUS tree the user
// picked). An ArchivedFolder part carries the archive document
// and the entry prefix of its title root inside it ("" for the
// archive root); the job stages that title's entries into cache
// (space preflight on `stagedBytes`) and deletes them at job end.
// `sizeBytes` is the part's estimated decrypted size (the
// destination charge basis and the job's progress weight),
// `stagedBytes` its cache charge. The destination charge itself
// is wiiuPackSpaceCharges' business: it bounds `dataBytes` (the
// probe's plaintext bytes, 0 when unknown) at the WUA layout via
// wiiuSpaceDestBytes, falling back to `inputSizeBytes` (the
// picked input's own size) through wiiuChargedDestBytes -- the
// Decrypt tab's charge, so a compressed .wux is charged for its
// plaintext, never its compressed size. `archiveSession` is the
// pick's one staged-archive session for an ArchivedFolder part,
// handed to the job so its staging reuses the scan's staged
// copy; the job closes it at job end and the pack state refreshes
// the landed part with a fresh session at start (see
// refreshedArchiveSession), so a re-run never hands over the
// closed one.
data class WiiuPackPart(
    val label: String,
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

// The session a landed archived part carries after its job
// started: the job took the pick session on the request and
// closes it at job end, so the part is refreshed with a fresh
// one for its next run (a closed session refuses every stage as
// unreadable). No session stays no session.
fun refreshedArchiveSession(
    current: io.github.cia3ds.util.StagedArchiveSession?,
): io.github.cia3ds.util.StagedArchiveSession? =
    current?.let { io.github.cia3ds.util.StagedArchiveSession() }

// One checked .wua title to unpack: its archive root folder.
data class WiiuUnpackTitleRequest(
    val root: String,
    val dataBytes: Long,
)

sealed interface PackState {
    data object Idle : PackState
    data class Running(
        val percent: Int,
        val status: String,
        val mode: PackJobMode,
        // True between cancel() and this job's terminal publish:
        // the native call it stopped is still returning, so the
        // job is still Running -- its pill shows "Stopping…"
        // and offers no second Stop -- until its collect returns
        // and the terminal state is published. The batch twin's
        // flag (BatchState.Running.stopping), cleared only on an
        // accepted startPackJob.
        val stopping: Boolean = false,
    ) : PackState

    data class Done(
        val result: DecryptResult,
        val mode: PackJobMode,
        val outputLabel: String,
        val unpackedCount: Int = 0,
    ) : PackState

    data class Cancelled(val mode: PackJobMode) : PackState
}

// Saturating add/multiply for every space charge in this file
// and the pack job's percent weights in DecryptionService: a
// forged or archive-declared size can at most read as an enormous
// charge, never wrap into a small one that passes the space gate
// (or a negative percent).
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

// Exact archive size, the Kotlin twin of the native writer's
// formula: one 512 header + data padded to a 512 multiple per
// entry (metadata first), plus the two zero end blocks. Sums
// saturate at Long.MAX_VALUE instead of wrapping -- a forged size
// can at most read as an enormous charge, never a small one.
fun bundleArchiveSize(sizes: List<Long>, metadataSize: Int): Long {
    fun block(size: Long): Long {
        val padded = if (size <= 0L) {
            0L
        } else {
            val rem = size % 512
            if (rem == 0L) size else saturatingAdd(size, 512 - rem)
        }
        return saturatingAdd(512L, padded)
    }
    var total = block(metadataSize.toLong())
    for (size in sizes) total = saturatingAdd(total, block(size))
    return saturatingAdd(total, 1024L)
}

// One part's cache-volume peak, the unit both pack charges below
// are built from. Parts are produced into the bundle one at a
// time (decrypt straight into the bundle at its data offset on a
// seekable output, or decrypt to a temp, append it, and delete
// the temp before the next part), so no produced temp outlives
// its part: a part's cache peak is its own decrypt-phase peak --
// the native work dir's measured 2.0x the input (SpaceCheck.kt's
// multiplier comment; the produced bytes land on the destination
// volume inside the bundle in the direct mode, and in the temp
// mode the temp's growth during the engine's final copy is inside
// that same measured 2.0x, partitions/output.bin on one side and
// the growing temp on the other) -- plus its source temp when the
// input itself must stand in cache beside the decrypt (an archive
// extract; a pipe-backed direct input the native engine stages
// whole itself, identified at the charge callers below by
// needsEngineStaging or carried on the part as
// inputNeedsStaging (measured at pick time) -- a Kotlin staged
// copy of an unknown-size part is charged the same way once
// its size resolves, by the caller passing sourceTemp for the
// in-flight part only before its temp exists -- in practice
// the service rechecks after staging, when the temp is already
// out of the free total, and passes false there). A known-size
// pipe-backed Direct part that decrypts passes sourceTemp too,
// for the copy the native engine stages itself beside the
// decrypt work dir
// (the job's own staging is skipped at a known size): its temp
// does not exist at either charge, in-flight or not, so the
// in-flight exception below never drops it. A part that needs
// no decrypt and no source temp charges nothing.
private fun packPartCachePeak(
    size: Long,
    needsDecrypt: Boolean,
    sourceTemp: Boolean,
): Long {
    var peak = 0L
    if (needsDecrypt) peak = saturatingAdd(peak, saturatingMul(size, 2L))
    if (sourceTemp) peak = saturatingAdd(peak, size)
    return peak
}

// The (cache, destination) charges for SpaceVolumes.checkFreeSpace.
// Estimates use input sizes: a produced part is about its input
// (a rebuilt NCSD streams same-size partitions, a CIA->CCI is at
// most the CIA, a decrypted CIA is about the CIA). A negative
// (unknown) input size contributes 0, the spaceChargeBytes
// sentinel rule, so an all-unknown charge reads Unknown and
// proceeds exactly like a decrypt charge does. Unknowns are only
// an estimate gap at this preflight: the service rechecks with
// actual sizes once each part has resolved (see
// packRemainingSpaceCharges), before its decrypt starts. Cache
// is the largest single part's peak (packPartCachePeak): parts
// are appended to the bundle and their temps deleted one at a
// time, so peaks never stack -- the sum of standing decrypted
// temps this charge used to carry is gone. Destination is the
// exact archive size (bundleArchiveSize).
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
                    needsEngineStaging(part) ||
                    (part.needsDecrypt && part.inputNeedsStaging &&
                        part.sizeBytes >= 0L),
            ),
        )
    }
    val dest = bundleArchiveSize(producedSizes, metadataSize)
    // An all-zero charge must read Unknown, never Ok: mirror the
    // decrypt rule so a job whose sizes are all unknown proceeds
    // to the service's authoritative recheck instead of passing a
    // fabricated empty charge.
    return if (cache == 0L && parts.all { it.sizeBytes < 0L }) {
        0L to 0L
    } else {
        cache to dest
    }
}

// The (cache, destination) charges still ahead of a pack job whose
// first resolvedSizes.size parts have resolved with those actual
// (produced) sizes: the service's post-staging recheck. The caller
// re-resolves the volumes first, so the resolved parts' temps --
// deleted right after each part was appended to the bundle --
// charge nothing here; what remains is the largest unresolved
// part's peak (estimated exactly as packSpaceCharges estimates
// it, so an unknown-size future part still contributes 0 until
// its own staging resolves it and the next recheck sees the
// actual size) plus the not-yet-written remainder of the
// destination bundle: the full archive size minus
// archiveBytesWritten, the bytes already appended (the metadata
// entry and each finished part's block), which are already out
// of the free total and must not be charged again -- charging
// the whole archive demanded roughly twice the archive size
// free and failed fitting bundles after every part decrypted.
// The remainder is the future blocks plus the two end blocks.
// resolvedSizes must be a prefix of parts, in order. inFlightSize
// is the one exception to the estimate rule: the part currently
// being staged or decrypted (the first unresolved one) has just
// resolved its input size, so the caller passes that actual size
// to price its decrypt peak (and the destination estimate) at
// the real size instead of its -1 estimate, before the decrypt
// starts; its source temp, if any (archive extract or staged
// copy), is already written and so already out of the free
// total, and charges nothing -- except a known-size
// pipe-backed direct part the native engine stages itself
// (needsEngineStaging at the callers, or the part's
// inputNeedsStaging flag): that copy is written by the
// decrypt this recheck precedes, so it has yet to be staged
// and charges its standing 1.0x here like any future part's.
// A negative inFlightSize (the default) prices it by estimate
// as before.
fun packRemainingSpaceCharges(
    parts: List<PackPartRequest>,
    resolvedSizes: List<Long>,
    metadataSize: Int,
    inFlightSize: Long = -1L,
    archiveBytesWritten: Long = 0L,
    needsEngineStaging: (PackPartRequest) -> Boolean = { false },
): Pair<Long, Long> {
    require(resolvedSizes.size <= parts.size) {
        "resolvedSizes must be a prefix of parts"
    }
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
                // An archive extract's temp is already written for
                // the in-flight part (out of the free total), but a
                // pipe-backed direct part the native engine stages
                // itself is charged even in flight: that staging
                // happens inside the decrypt this recheck precedes,
                // so its bytes are not out of the free total yet.
                // needsEngineStaging (probed at the callers) and
                // inputNeedsStaging (measured at pick time) name
                // that same copy; either alone charges it, once,
                // through this one boolean.
                (!inFlight && part.source is BatchSource.ArchiveEntry) ||
                    needsEngineStaging(part) ||
                    (part.needsDecrypt && part.inputNeedsStaging &&
                        part.sizeBytes >= 0L),
            ),
        )
    }
    val dest = bundleArchiveSize(producedSizes, metadataSize)
    val remainingDest =
        (dest - archiveBytesWritten.coerceAtLeast(0L)).coerceAtLeast(0L)
    return cache to remainingDest
}

// Unpack charges: no cache side (pack mode refuses a pipe-backed
// bundle instead of staging it -- see DecryptionService -- so an
// unpack never stages the bundle), and the selected entries' bytes
// at the destination. Selected bytes are the exact entry sizes
// from the listing, never estimates.
fun unpackSpaceCharges(selectedBytes: Long): Pair<Long, Long> =
    0L to selectedBytes.coerceAtLeast(0L)

// Wii U pack charges: destination is the bounded WUA size of
// the parts' plaintext (wiiuSpaceDestBytes over each part's
// probed dataBytes/fileCount, the Decrypt tab's bound), with the
// picked input's own size as the unknown-probe fallback through
// wiiuChargedDestBytes; cache is what the job stages for
// archived title folders (deleted at job end). Unknown (-1)
// sizes charge 0, the pack rule above; sums saturate like every
// charge here.
fun wiiuPackSpaceCharges(parts: List<WiiuPackPart>): Pair<Long, Long> {
    var cache = 0L
    var dest = 0L
    for (part in parts) {
        cache = saturatingAdd(cache, part.stagedBytes.coerceAtLeast(0L))
        val fallback = if (part.inputSizeBytes > 0L) {
            part.inputSizeBytes
        } else {
            part.sizeBytes.coerceAtLeast(0L)
        }
        val charge = io.github.cia3ds.util.wiiuChargedDestBytes(
            io.github.cia3ds.util.wiiuSpaceDestBytes(
                io.github.cia3ds.jni.WiiuOp.Wua,
                part.dataBytes, 0L, part.fileCount,
            ),
            fallback,
        )
        dest = saturatingAdd(dest, charge)
    }
    return cache to dest
}

// Stages one part's bytes into dest (a fresh cache temp the caller
// owns and deletes): the chunked, cancellable copy a pipe-backed
// direct part with no reported size needs before the writer can
// know its tar header size. Returns the staged length, or -1 when
// the input cannot be opened; a copy failure (cache full, the
// provider stream dying mid-copy) throws IOException for the
// caller to settle cleanly -- isNoSpaceError tells an ENOSPC
// failure from any other -- and a cancellation propagates and the
// caller deletes the partial temp. A read of 0 or less is EOF,
// like every other copy loop here (the InputStream contract):
// retrying a 0-byte read would spin at full CPU on a provider
// stream that ended without signalling -1. onCopied, when given,
// hears the running byte count for the job's percent.
suspend fun stageUriToTemp(
    ctx: Context,
    uri: Uri,
    dest: File,
    onCopied: (Long) -> Unit = {},
): Long {
    val input = ctx.contentResolver.openInputStream(uri) ?: return -1L
    dest.parentFile?.mkdirs()
    var copied = 0L
    input.use { ins ->
        dest.outputStream().use { out ->
            val buf = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = ins.read(buf)
                if (read <= 0) break
                out.write(buf, 0, read)
                copied += read
                onCopied(copied)
            }
        }
    }
    return copied
}

// Seekability probe for the pack job's held output fd: a real
// (regular-file) provider fd answers lseek(SEEK_CUR) with its
// current offset without moving; a pipe-backed one fails ESPIPE.
// Only a seekable fd can take the placeholder+patch entry writes
// that let a decrypt stream straight into the bundle; anything
// else takes the sequential append path.
internal fun bundleFdSeekable(pfd: ParcelFileDescriptor): Boolean =
    try {
        Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
        true
    } catch (t: Throwable) {
        false
    }

// The held output fd's current position (the produced-size
// measure after a direct-into-the-bundle decrypt, and the next
// entry's header offset). Throws ErrnoException when the fd
// cannot be positioned; the caller settles the job on it.
internal fun bundleFdTell(pfd: ParcelFileDescriptor): Long =
    Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)

// Positions the held output fd absolutely (to an entry's data
// start before its decrypt stream, or back to its header for the
// already-decrypted append over a placeholder). Throws
// ErrnoException when the fd cannot be positioned.
internal fun bundleFdSeekTo(pfd: ParcelFileDescriptor, offset: Long): Long =
    Os.lseek(pfd.fileDescriptor, offset, OsConstants.SEEK_SET)
