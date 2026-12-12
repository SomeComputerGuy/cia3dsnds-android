package io.github.cia3ds.jni

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.cia3ds.BuildConfig
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.SafChild
import io.github.cia3ds.util.listSafChildren
import io.github.cia3ds.util.inputExtensionOf
import io.github.cia3ds.util.TreeFileRead
import io.github.cia3ds.util.WIIU_INSTALLED_ICON_CAP
import io.github.cia3ds.util.WIIU_INSTALLED_META_CAP
import io.github.cia3ds.util.WiiuInstalledProbe
import io.github.cia3ds.util.readTreeFileCapped
import io.github.cia3ds.util.wiiuInstalledProbeFromReads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale

class Cia3ds private constructor(private val appCtx: Context) {

    init {
        System.loadLibrary("cia3ds")
    }

    private external fun nativeDecryptCia(
        inFd: Int,
        outFd: Int,
        seedDbPath: String,
        tmpDir: String,
        originalName: String,
        wantCci: Boolean,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativePreview(
        inFd: Int,
        seedDbPath: String,
        tmpDir: String,
        sniffCancel: NativeSniffCancelCallback,
    ): PreviewResult?

    private external fun nativeNdsInfo(
        inFd: Int,
        tmpDir: String,
        sniffCancel: NativeSniffCancelCallback,
    ): NdsInfoResult?

    private external fun nativeCiaProfile(inFd: Int): CiaProfileResult?

    private external fun nativeIsTwlCia(prefix: ByteArray): Int

    private external fun nativeIsNdsRomPrefix(prefix: ByteArray): Boolean

    private external fun nativeNdsTileInfo(
        header: ByteArray, banner: ByteArray?,
    ): NdsInfoResult?

    private external fun nativeCiaTileInfo(prefix: ByteArray): PreviewResult?

    private external fun nativeProcessNds(
        inFd: Int,
        outFd: Int,
        tmpDir: String,
        originalName: String,
        ops: Int,
        inputSizeHint: Long,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    // The bundle session writer's steps (native/jni/bundle_jni.cpp):
    // one borrowed output fd held by the caller across the whole
    // pack job, one call per step, so each part is decrypted (or
    // streamed) straight into the bundle and its temp deleted
    // before the next part starts.
    private external fun nativeBundleBegin(
        outFd: Int,
        metadata: ByteArray,
        entryCount: Int,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeBundleAppend(
        outFd: Int,
        inFd: Int,
        entryName: String,
        size: Long,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeBundlePlaceholder(
        outFd: Int,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeBundlePatch(
        outFd: Int,
        headerOffset: Long,
        entryName: String,
        size: Long,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeBundlePad(
        outFd: Int,
        size: Long,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeBundleFinish(
        outFd: Int,
        totalWritten: Long,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeListBundle(
        inFd: Int,
        listCancel: NativeSniffCancelCallback,
    ): BundleListResult?

    private external fun nativeIsBundlePrefix(prefix: ByteArray): Boolean

    private external fun nativeUnpackEntry(
        inFd: Int,
        outFd: Int,
        offset: Long,
        size: Long,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeWiiuProbe(
        inFd: Int,
        flatKeys: ByteArray,
        candidateTitleIds: LongArray,
    ): WiiuProbeResult?

    private external fun nativeWiiuProcess(
        inFd: Int,
        outFd: Int,
        op: Int,
        flatKeys: ByteArray,
        candidateTitleIds: LongArray,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeWiiuUnwrapTicketKey(
        encryptedTitleKey: ByteArray,
        titleId: ByteArray,
    ): ByteArray?

    private external fun nativeWiiuProbeFolder(
        title: WiiuFolderTitle,
        flatKeys: ByteArray,
        candidateTitleIds: LongArray,
    ): WiiuProbeResult?

    private external fun nativeWiiuFoldersToWua(
        outFd: Int,
        titles: Array<WiiuFolderTitle>,
        flatKeys: ByteArray,
        candidateTitleIds: LongArray,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeWiiuBundleToWua(
        outFd: Int,
        sources: Array<WiiuBundleSource>,
        flatKeys: ByteArray,
        candidateTitleIds: LongArray,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeWiiuListWua(
        inFd: Int,
    ): WiiuProbeResult?

    private external fun nativeWiiuUnpackWua(
        inFd: Int,
        outFd: Int,
        root: String,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeCancel()

    private external fun nativeClearCancel()

    fun cancel() {
        runCatching { nativeCancel() }
    }

    // Serializes native engine jobs and orders the native cancel
    // flag's clear against the native call it precedes: runNative
    // holds it across its clear and native call, so the brief
    // lock-and-clear ndsInfo takes cannot land between that clear
    // and the call and clear away a stop meant for the job. The
    // native side serializes its entry points the same way
    // (g_process_mutex); this mutex is the part the Kotlin layer
    // can see.
    private val nativeJobMutex = Mutex()

    // The output is either a document the runner opens "rwt" (the
    // Decrypt tab) or a borrowed fd positioned by the caller (the
    // pack job's bundle session: the engine's final copy streams
    // sequentially from the fd's current offset, which the caller
    // set to the entry's data offset; an AlreadyDecrypted result
    // writes nothing there). One of the two must be given.
    private suspend fun decrypt(
        input: Uri,
        output: Uri? = null,
        outputPfd: ParcelFileDescriptor? = null,
        format: OutputFormat,
        originalName: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult {
        val nativeCall: (
            Int, Int, NativeProgressCallback, NativeLogCallback,
        ) -> Int = { inFd, outFd, pcb, lcb ->
            ensureSeedDb()
            val tmpDir = appCtx.cacheDir.resolve("cia3ds-work").apply { mkdirs() }.absolutePath
            nativeDecryptCia(
                inFd,
                outFd,
                seedDbFile().absolutePath,
                tmpDir,
                originalName,
                format.useNcsdRebuild,
                pcb,
                lcb,
            )
        }
        val mapResult: (Int) -> DecryptResult = { rc ->
            when (rc) {
                0 -> DecryptResult.Success
                10 -> DecryptResult.AlreadyDecrypted
                11 -> DecryptResult.Failure("ctrtool extracted no contents from this file (corrupt or unsupported file)")
                12 -> DecryptResult.Failure("Not a recognised CIA/3DS/CCI (wrong file type, or corrupt)")
                13 -> DecryptResult.Cancelled
                6 -> DecryptResult.Failure("Could not find any NCCH partitions in this file (malformed, truncated, or unusual layout)")
                5 -> DecryptResult.Failure("ctrtool could not extract partitions (file may be corrupt, truncated, or missing keys/seed)")
                1 -> DecryptResult.Failure("Could not create the engine's work directory (out of storage, or app cache unwritable)")
                2 -> DecryptResult.Failure("Could not stage the input file (out of storage, or source no longer reachable)")
                4 -> DecryptResult.Failure("Could not write the result to the chosen output (out of storage, or destination unwritable)")
                7 -> DecryptResult.Failure("makerom could not rebuild the CIA (out of storage, corrupt partitions, or unusual title metadata)")
                8 -> DecryptResult.Failure("Decrypted, but writing the result to your chosen output failed (out of storage, or destination unwritable)")
                9 -> DecryptResult.Failure("Could not decrypt or splice an NCCH region (file may be corrupt, truncated, or missing keys/seed)")
                25 -> DecryptResult.Failure("This is a DSiWare CIA; it is decrypted as a DS/DSi title (pick the .nds/.dsi output)")
                else -> DecryptResult.Failure("Engine error code $rc")
            }
        }
        return if (outputPfd != null) {
            runNative(
                input = input,
                outputPfd = outputPfd,
                errorLabel = "Native decrypt threw",
                progressEmit = progressEmit,
                logEmit = logEmit,
                nativeCall = nativeCall,
                mapResult = mapResult,
            )
        } else {
            runNative(
                input = input,
                output = output!!,
                errorLabel = "Native decrypt threw",
                progressEmit = progressEmit,
                logEmit = logEmit,
                nativeCall = nativeCall,
                mapResult = mapResult,
            )
        }
    }

    fun decryptAsFlow(
        input: Uri,
        output: Uri,
        format: OutputFormat,
        originalName: String,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        decrypt(
            input = input,
            output = output,
            format = format,
            originalName = originalName,
            progressEmit = progressEmit,
            logEmit = logEmit,
        )
    }

    // The borrowed-output twin of decryptAsFlow (the pack job's
    // direct-into-the-bundle mode): the output fd stays the
    // caller's to position and close; the engine writes its
    // result sequentially from the fd's current offset and writes
    // nothing at all for an AlreadyDecrypted result.
    fun decryptToFdAsFlow(
        input: Uri,
        outputPfd: ParcelFileDescriptor,
        format: OutputFormat,
        originalName: String,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        decrypt(
            input = input,
            outputPfd = outputPfd,
            format = format,
            originalName = originalName,
            progressEmit = progressEmit,
            logEmit = logEmit,
        )
    }

    // TWL test on a CIA's leading bytes: 1 = DSiWare (TWL) CIA,
    // 0 = CIA but not TWL, -1 = too short / not a CIA.
    fun isTwlCia(prefix: ByteArray): Int = nativeIsTwlCia(prefix)

    // Header-only ROM test on a file's leading bytes (the logo-CRC and
    // unitcode checks the full sniff applies first): lets naming and
    // space checks tell an NDS/DSi ROM from anything else without
    // sniffing -- or, for an archive entry, extracting -- the whole file.
    fun isNdsRomPrefix(prefix: ByteArray): Boolean = nativeIsNdsRomPrefix(prefix)

    // Display-only tile info from an archive entry's retained header
    // and banner bytes (see nds_core.h nds_info_from_header_banner):
    // the header/banner fields an archive tile shows, parsed from
    // buffers alone. The secure/modcrypt/trim fields are forced
    // unknown here -- no area pass ran on these bytes -- so this info
    // is for the tile only and must never decide an op or a no-op
    // (the full sniff of the extracted ROM, carried on the verdict,
    // decides those). Null when the header is not a ROM header.
    // A pure buffer parse; callers run it on their scan threads.
    fun ndsTileInfo(header: ByteArray, banner: ByteArray?): NdsInfo? {
        val result = runCatching {
            nativeNdsTileInfo(header, banner?.takeIf { it.isNotEmpty() })
        }.getOrNull() ?: return null
        if (result.failed) return null
        val info = NdsInfo.fromNative(result.text) ?: return null
        val icon = result.icon?.takeIf { it.size == 32 * 32 }?.let { px ->
            runCatching {
                Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                    setPixels(px, 0, 32, 0, 0, 32, 32)
                }
            }.getOrNull()
        }
        return info.copy(
            secure = NdsAreaState.Unknown,
            modcrypt = NdsAreaState.Unknown,
            trimAvailable = false,
            icon = icon,
        )
    }

    // Display-only 3DS tile fields from an archive entry's retained
    // prefix (see metadata_sniff.h sniff_tile_prefix): title id,
    // version and kind for the tile subtitle, with no name/icon (the
    // SMDH lives deep in the encrypted ExeFS; preview's ctrtool run
    // reads it from a whole extracted entry, which a scan does not
    // buy per entry). Null when the prefix settles nothing or is a
    // TWL CIA (an NDS-family input: its tile comes from the NDS
    // side). A pure buffer parse; callers run it on scan threads.
    fun ciaTileInfo(prefix: ByteArray): GamePreview? {
        val r = runCatching { nativeCiaTileInfo(prefix) }.getOrNull() ?: return null
        return GamePreview(
            name = r.name.takeIf { n -> n.isNotBlank() },
            titleId = r.titleId,
            kind = TitleKind.fromNative(r.kind),
            version = r.version,
            icon = null,
            alreadyDecrypted = r.alreadyDecrypted,
            isNcsd = r.isNcsd,
        )
    }

    // Tri-state sniff: the native call settles NDS vs not-NDS, and
    // anything that stopped the sniff from settling (unreadable
    // input, a failed DSiWare extraction inside the
    // native call) is Failed -- never folded into NotNds, which
    // callers cache and dispatch on. Cancellation propagates.
    suspend fun ndsInfo(input: Uri): NdsSniffResult = withContext(Dispatchers.IO) {
        try {
            val tmpDir = appCtx.cacheDir.resolve("cia3ds-work").apply { mkdirs() }
            val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                ?: return@withContext NdsSniffResult.Failed("cannot open input")
            pfd.use { pfd ->
                // The sniff's own token polls the caller job's
                // cancellation, never g_cancel.
                val callerJob = currentCoroutineContext().job
                // Drop any stale job cancel flag before the
                // native call, under nativeJobMutex and with the
                // isCancelled check after it, exactly as runNative
                // does for jobs: nativeNdsInfo's slow paths poll
                // the flag but never clear it (a clear after
                // g_process_mutex would steal a stop pressed for
                // a job queued behind this sniff). Only the clear
                // needs the mutex -- runNative holds it across its
                // own clear and native call, so this clear can
                // never land in between; a service stop landing
                // after it sets g_cancel and aborts the sniff
                // through the same polls, without clearing it
                // away from the job. The sniff token needs no
                // clearing: it starts clear with every call.
                nativeJobMutex.lock()
                try {
                    runCatching { nativeClearCancel() }
                    if (callerJob.isCancelled) {
                        throw CancellationException()
                    }
                } finally {
                    nativeJobMutex.unlock()
                }
                // Info and banner icon arrive from the one native call
                // that sniffed the ROM (for a DSiWare CIA, from the one
                // extraction it made). A native null is the settled
                // not-NDS verdict; the failed flag is a sniff that
                // could not settle either way.
                val sniffCancel = NativeSniffCancelCallback { callerJob.isCancelled }
                val result = nativeNdsInfo(
                    pfd.fd, tmpDir.absolutePath, sniffCancel,
                )
                if (callerJob.isCancelled) {
                    throw CancellationException()
                }
                result ?: return@use NdsSniffResult.NotNds
                if (result.failed) {
                    return@use NdsSniffResult.Failed("native NDS sniff failed")
                }
                val info = NdsInfo.fromNative(result.text)
                    ?: return@use NdsSniffResult.Failed("native NDS sniff returned no info")
                // A missing or failed banner icon never fails the
                // sniff itself: the info above is the verdict.
                val icon = result.icon?.takeIf { it.size == 32 * 32 }?.let { px ->
                    runCatching {
                        Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                            setPixels(px, 0, 32, 0, 0, 32, 32)
                        }
                    }.getOrNull()
                }
                NdsSniffResult.Nds(if (icon != null) info.copy(icon = icon) else info)
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            NdsSniffResult.Failed(t.message ?: "NDS sniff failed")
        }
    }

    // The 3DS counterpart of ndsInfo: the header-only profile the
    // already-decrypted decision needs (kind, decrypted state and
    // whether the container is an NCSD image), from pread-only
    // header reads -- no staging copy, no ctrtool run and no seed
    // fetch, unlike preview. Null when the sniff cannot settle
    // (a pipe fd cannot be pread, the file is not a CIA/NCSD, or
    // the native call failed): callers then fall through to the
    // engine, whose own sniff settles the same question. A TWL
    // CIA settles null here too -- it is an NDS-family input, and
    // the NDS sniff decides for it. Cancellation propagates as a
    // plain coroutine check before the call: nativeCiaProfile
    // never reads the job cancel flag (g_cancel), so there is no
    // stale flag to clear and no nativeJobMutex to take for it --
    // and it takes no native process lock either: a pure pread
    // sniff touching none of the shared job state (see
    // cancel_flag.h).
    suspend fun ciaProfile(input: Uri): CiaProfile? = withContext(Dispatchers.IO) {
        try {
            currentCoroutineContext().ensureActive()
            val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                ?: run {
                    Log.e("Cia3ds", "ciaProfile: cannot open input")
                    return@withContext null
                }
            pfd.use { pfd ->
                val r = nativeCiaProfile(pfd.fd) ?: return@use null
                currentCoroutineContext().ensureActive()
                CiaProfile(
                    kind = TitleKind.fromNative(r.kind),
                    alreadyDecrypted = r.alreadyDecrypted,
                    isNcsd = r.isNcsd,
                )
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.e("Cia3ds", "ciaProfile failed", t)
            null
        }
    }

    // inputSizeBytes is the size the caller already knows for this
    // input (the BatchItem's inputSizeBytes: the pick-time provider
    // query for a direct file, the archive entry's recorded size
    // for an archive item), handed to nativeProcessNds as its
    // pipe-staging progress hint: a pipe-backed (non-regular) fd
    // carries no size fstat can read, so the staging leg has no
    // denominator unless a known size supplies one. -1 (or any
    // non-positive value) means unknown: native then posts no
    // staging percentage at all instead of inventing movement for
    // a stream of unknown length. A hint only -- native never
    // checks the streamed byte count against it, so a size that
    // drifted cannot fail a good copy, and a regular file (an
    // extracted archive temp, say) never consults it at all.
    // Re-querying the provider here, per item, would only repeat
    // the pick's query -- and answer nothing at all for a file://
    // archive temp no provider serves.
    private suspend fun processNds(
        input: Uri,
        output: Uri,
        ops: Int,
        originalName: String,
        inputSizeBytes: Long = -1L,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult {
        val sizeHint = inputSizeBytes.takeIf { it > 0 } ?: -1L
        return runNative(
            input = input,
            output = output,
            errorLabel = "Native NDS process threw",
            progressEmit = progressEmit,
            logEmit = logEmit,
            nativeCall = { inFd, outFd, pcb, lcb ->
                val tmpDir = appCtx.cacheDir.resolve("cia3ds-work").apply { mkdirs() }.absolutePath
                nativeProcessNds(
                    inFd,
                    outFd,
                    tmpDir,
                    originalName,
                    ops,
                    sizeHint,
                    pcb,
                    lcb,
                )
            },
        ) { rc ->
            when (rc) {
                0 -> DecryptResult.Success
                13 -> DecryptResult.Cancelled
                20 -> DecryptResult.Failure("Not a Nintendo DS/DSi ROM (wrong file type, or corrupt)")
                21 -> DecryptResult.Failure("This operation does not apply to this ROM")
                22 -> DecryptResult.Failure("Could not read or write the file (out of storage, or source no longer reachable)")
                23 -> DecryptResult.Failure("Secure area could not be verified, or the file is truncated (may be corrupt)")
                24 -> DecryptResult.Failure("Could not extract the DSiWare title from this CIA (file may be corrupt, truncated, or missing keys)")
                else -> DecryptResult.Failure("Engine error code $rc")
            }
        }
    }

    fun processNdsAsFlow(
        input: Uri,
        output: Uri,
        ops: Int,
        originalName: String,
        // The caller-known input size for native's pipe-staging
        // progress hint (see processNds): the batch service passes
        // its item's inputSizeBytes, -1 when no size is known.
        inputSizeBytes: Long = -1L,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        processNds(input, output, ops, originalName, inputSizeBytes, progressEmit, logEmit)
    }

    // Lists a ROM bundle's entries (Azahar's GetFileList rules,
    // enforced natively, widened to every entry rather than
    // Azahar's first 50 -- see BundleList.hasMoreThan50) with a
    // container sniff enrichment per entry. Tar errors come back
    // in BundleList.error (30 not a bundle, 31 corrupt, 32 out of
    // bounds, 34 could not read, 36 too many entries to list),
    // plus the Kotlin-originated
    // BUNDLE_LIST_NOT_REGULAR_ERROR for a pipe-backed input --
    // pack mode never stages a whole bundle just to list it, the
    // same refusal the unpack job applies -- and null only when
    // the input cannot be opened at all. A caller cancellation
    // throws CancellationException, before and during the native
    // walk alike: the walk polls this call's own token (below),
    // never the global g_cancel, so a native error 13 is this
    // caller's cancellation only when its own job is cancelled --
    // with a live caller job it is returned as the list error,
    // never read as this caller's cancellation.
    // This wrapper bypasses runNative like preview does: native
    // serialises on g_process_mutex.
    suspend fun listBundle(input: Uri): BundleList? {
        // The list's own token polls the caller job's
        // cancellation, never g_cancel (the ndsInfo pattern): the
        // walk blocks on g_process_mutex behind a running job,
        // and polling the global flag would let that job's stop
        // -- or a stale flag a cancelled job left set -- abort
        // this uncancelled pick, while routing the caller's
        // cancel through nativeCancel would set the global flag
        // under a running job and kill it. No nativeClearCancel
        // either: nothing here polls the flag, and a stop pressed
        // for a job queued behind this list must stay set for
        // that job.
        val callerJob = currentCoroutineContext().job
        val listed = withContext(Dispatchers.IO) {
            val pfd = try {
                appCtx.contentResolver.openFileDescriptor(input, "r")
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                null
            } ?: return@withContext null
            pfd.use { opened ->
                // The held fd's own stat decides regular-ness
                // (Os.fstat + S_ISREG, the inputNeedsStaging
                // pattern): a /proc/self/fd path probe fails on
                // an unlinked provider temp ("... (deleted)") or
                // an untraversable directory even though the fd
                // preads fine -- and this very list accepts the
                // same file through the unpack door. The native
                // fstat backstops it. A pipe-backed fd cannot be
                // walked without staging a full copy first, which
                // pack mode refuses outright (one rule, zero
                // copies).
                val stat = runCatching {
                    Os.fstat(opened.fileDescriptor)
                }.getOrNull()
                if (stat == null || !OsConstants.S_ISREG(stat.st_mode)) {
                    BundleList(emptyList(), BUNDLE_LIST_NOT_REGULAR_ERROR)
                } else {
                    val listCancel =
                        NativeSniffCancelCallback { callerJob.isCancelled }
                    val r = nativeListBundle(opened.fd, listCancel)
                    when {
                        r == null -> {
                            // Native result construction failed
                            // outright; report the IO error it
                            // is rather than "cannot open".
                            BundleList(emptyList(), 34)
                        }
                        r.error == 13 && callerJob.isCancelled ->
                            throw CancellationException()
                        r.error != 0 -> BundleList(emptyList(), r.error)
                        else -> {
                            val names = r.names ?: emptyArray()
                            val sizes = r.sizes ?: LongArray(0)
                            val offsets = r.offsets ?: LongArray(0)
                            val titleIds = r.titleIds ?: emptyArray()
                            val kinds = r.kinds ?: emptyArray()
                            val versions = r.versions ?: emptyArray()
                            val containers = r.containers ?: emptyArray()
                            val decrypted = r.decrypted ?: BooleanArray(0)
                            val isTwls = r.isTwls ?: BooleanArray(0)
                            BundleList(
                                names.indices.map { i ->
                                    BundleEntry(
                                        name = names[i],
                                        size = sizes.getOrElse(i) { 0L },
                                        offset = offsets.getOrElse(i) { 0L },
                                        titleId = titleIds.getOrElse(i) { "" },
                                        kind = TitleKind.fromNative(kinds.getOrElse(i) { "" }),
                                        version = versions.getOrElse(i) { "" },
                                        alreadyDecrypted = decrypted.getOrElse(i) { false },
                                        isTwl = isTwls.getOrElse(i) { false },
                                        container = containers.getOrElse(i) { "" },
                                    )
                                },
                                0,
                                r.hasMoreThan50,
                            )
                        }
                    }
                }
            }
        }
        if (callerJob.isCancelled) {
            throw CancellationException()
        }
        return listed
    }

    // Bounded first-block bundle test for the incoming-VIEW probe:
    // reads only the leading 512 bytes (pipe-backed inputs
    // included, nothing staged) and asks nativeIsBundlePrefix
    // whether they parse as a tar header that is not the end
    // record. Whether the whole archive then lists cleanly is
    // the Pack pick's one full list to settle. A probe that
    // cannot be read reads as not a bundle, keeping the
    // caller's old behaviour for everything it cannot settle.
    // CancellationException propagates.
    suspend fun isBundlePrefix(input: Uri): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val prefix = ByteArray(512)
                var read = 0
                val ins = appCtx.contentResolver.openInputStream(input)
                    ?: return@withContext false
                ins.use { ins ->
                    while (read < prefix.size) {
                        val n = ins.read(prefix, read, prefix.size - read)
                        if (n <= 0) break
                        read += n
                    }
                }
                read == prefix.size && nativeIsBundlePrefix(prefix)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                false
            }
        }

    // The one rc table for both bundle jobs: user strings live
    // here, not in the native layer, exactly as the decrypt rc
    // mapping above.
    private fun bundleResult(rc: Int): DecryptResult = when (rc) {
        0 -> DecryptResult.Success
        13 -> DecryptResult.Cancelled
        30 -> DecryptResult.Failure("Not a ROM bundle (this file is not a .bcci/.bcxi/.bcia bundle)")
        31 -> DecryptResult.Failure("Bundle is corrupt (bad tar header, truncated, or duplicate entry names)")
        32 -> DecryptResult.Failure("Bundle entry runs past the end of the file (corrupt bundle)")
        34 -> DecryptResult.Failure("Could not read or write the file (out of storage, or source no longer reachable)")
        35 -> DecryptResult.Failure("Bundle entry name is invalid or too long")
        36 -> DecryptResult.Failure("Too many files for one bundle (Azahar reads at most 50 entries)")
        else -> DecryptResult.Failure("Engine error code $rc")
    }

    // The bundle session writer (bundle.h's session steps): one
    // output fd the service opens once ("rwt") and holds borrowed
    // across the whole pack job, one native call per step, so
    // each part is produced and appended (or decrypted straight
    // into the bundle at its data offset) and its temp deleted
    // before the next part starts -- the decrypted parts never
    // stand side by side in cache. The runner core opens no
    // output here (borrowedOutput) and closes no input it did not
    // open the append's part fd, which it opens and closes per
    // step exactly as the old multi-input pack opened every part.
    private suspend fun bundleStep(
        outputPfd: ParcelFileDescriptor,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
        openInputs: () -> List<ParcelFileDescriptor>? = { emptyList() },
        nativeCall: (IntArray, Int, NativeProgressCallback, NativeLogCallback) -> Int,
    ): DecryptResult = runNativeJob(
        output = null,
        errorLabel = "Native pack threw",
        progressEmit = progressEmit,
        logEmit = logEmit,
        openInputs = openInputs,
        borrowedOutput = outputPfd,
        nativeCall = nativeCall,
    ) { rc -> bundleResult(rc) }

    private fun openPackPart(part: PackPart): ParcelFileDescriptor? =
        when (val src = part.source) {
            is PackPartSource.UriSource ->
                runCatching {
                    appCtx.contentResolver.openFileDescriptor(src.uri, "r")
                }.getOrNull()
            is PackPartSource.FileSource ->
                runCatching {
                    ParcelFileDescriptor.open(
                        src.file,
                        ParcelFileDescriptor.MODE_READ_ONLY,
                    )
                }.getOrNull()
        }

    fun bundleBeginAsFlow(
        outputPfd: ParcelFileDescriptor,
        metadata: ByteArray,
        entryCount: Int,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        bundleStep(outputPfd, progressEmit, logEmit) { _, outFd, pcb, lcb ->
            nativeBundleBegin(outFd, metadata, entryCount, pcb, lcb)
        }
    }

    fun bundleAppendAsFlow(
        outputPfd: ParcelFileDescriptor,
        part: PackPart,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        bundleStep(
            outputPfd,
            progressEmit,
            logEmit,
            openInputs = { openPackPart(part)?.let { listOf(it) } },
        ) { inFds, outFd, pcb, lcb ->
            nativeBundleAppend(
                outFd, inFds[0], part.entryName, part.size, pcb, lcb,
            )
        }
    }

    fun bundlePlaceholderAsFlow(
        outputPfd: ParcelFileDescriptor,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        bundleStep(outputPfd, progressEmit, logEmit) { _, outFd, pcb, lcb ->
            nativeBundlePlaceholder(outFd, pcb, lcb)
        }
    }

    fun bundlePatchHeaderAsFlow(
        outputPfd: ParcelFileDescriptor,
        headerOffset: Long,
        entryName: String,
        size: Long,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        bundleStep(outputPfd, progressEmit, logEmit) { _, outFd, pcb, lcb ->
            nativeBundlePatch(outFd, headerOffset, entryName, size, pcb, lcb)
        }
    }

    fun bundlePadAsFlow(
        outputPfd: ParcelFileDescriptor,
        size: Long,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        bundleStep(outputPfd, progressEmit, logEmit) { _, outFd, pcb, lcb ->
            nativeBundlePad(outFd, size, pcb, lcb)
        }
    }

    fun bundleFinishAsFlow(
        outputPfd: ParcelFileDescriptor,
        totalWritten: Long,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        bundleStep(outputPfd, progressEmit, logEmit) { _, outFd, pcb, lcb ->
            nativeBundleFinish(outFd, totalWritten, pcb, lcb)
        }
    }

    // Unpacks one entry from a bundle fd the caller owns and keeps
    // open across the whole unpack job: the borrowed fd is never
    // closed by the shared runner core (it closes only fds it
    // opened itself), so a 100-entry unpack opens the bundle once,
    // not once per entry through the provider. The caller must
    // keep the fd open until this flow's collection has ended --
    // by then the native call has returned, so closing is safe.
    // Native unpack reads with pread (copy_file.h), leaving the
    // shared offset alone between entries.
    fun unpackEntryAsFlow(
        bundle: ParcelFileDescriptor,
        offset: Long,
        size: Long,
        output: Uri,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        runNative(
            input = bundle,
            output = output,
            errorLabel = "Native unpack threw",
            progressEmit = progressEmit,
            logEmit = logEmit,
            nativeCall = { inFd, outFd, pcb, lcb ->
                nativeUnpackEntry(inFd, outFd, offset, size, pcb, lcb)
            },
            mapResult = { rc -> bundleResult(rc) },
        )
    }

    // Tiered Wii U probe (RESEARCH.md 5+9): with no candidates it
    // settles at tier 0 (container, sizes, product code); native
    // then matches the disc key and each GM title's key from the
    // candidates (titleIds[i] is candidate i's stored title ID, or
    // 0 when it has none), and the matching indices come back in
    // the info. A settled probe is always Parsed -- "not a Wii U
    // image" and "no key matches" are info states, not failures;
    // Failed is only a probe that could not settle (unreadable
    // input).
    suspend fun wiiuProbe(
        input: Uri,
        candidates: List<ByteArray>,
        titleIds: LongArray,
    ): WiiuProbe =
        withContext(Dispatchers.IO) {
            try {
                val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                    ?: return@withContext WiiuProbe.Failed("cannot open input")
                pfd.use { pfd ->
                    clearStaleCancel()
                    val result = withFlattenedKeys(candidates) { flat ->
                        nativeWiiuProbe(pfd.fd, flat, titleIds)
                    } ?: return@use WiiuProbe.Failed("native Wii U probe failed")
                    if (result.failed) {
                        return@use WiiuProbe.Failed("native Wii U probe failed")
                    }
                    val info = WiiuInfo.fromNative(result.text, result.icon)
                        ?: return@use WiiuProbe.Failed("native Wii U probe returned no info")
                    WiiuProbe.Parsed(info)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WiiuProbe.Failed(t.message ?: "Wii U probe failed")
            }
        }

    // Candidate keys travel to native as one flat blob (16 bytes
    // per candidate, in list order) beside the parallel title-ID
    // array, so staging is two bulk copies however many rows the
    // key database holds. A malformed (non-16-byte) entry becomes
    // zeros that simply never match.
    private fun flattenKeys(candidates: List<ByteArray>): ByteArray {
        val out = ByteArray(candidates.size * 16)
        candidates.forEachIndexed { i, key ->
            if (key.size == 16) key.copyInto(out, i * 16)
        }
        return out
    }

    // Runs `block` with the flattened candidate keys and zeroes
    // the flat copy as soon as the native call returns: the copy
    // is cleartext key material and must not linger in the Java
    // heap waiting for GC. Every native call site goes through
    // here so a new entry point cannot forget the wipe.
    private inline fun <T> withFlattenedKeys(
        candidates: List<ByteArray>,
        block: (ByteArray) -> T,
    ): T {
        val flat = flattenKeys(candidates)
        try {
            return block(flat)
        } finally {
            flat.fill(0)
        }
    }

    // Drop any stale cancel flag before a bypassing native call
    // (ndsInfo, the Wii U probes), under nativeJobMutex and with
    // the isCancelled check after it, exactly as runNative does
    // for jobs: native polls the flag but never clears it, and a
    // clear after g_process_mutex would steal a stop pressed for
    // a job queued behind this call. Only the clear needs the
    // mutex -- runNative holds it across its own clear and native
    // call, so this clear can never land in between; a stop
    // landing after it is seen by the call's polls. Throws
    // CancellationException when the caller job is cancelled.
    private suspend fun clearStaleCancel() {
        nativeJobMutex.lock()
        try {
            runCatching { nativeClearCancel() }
            if (currentCoroutineContext().job.isCancelled) {
                throw CancellationException()
            }
        } finally {
            nativeJobMutex.unlock()
        }
    }

    // The one rc -> result mapping for every Wii U native entry
    // point (0 ok, 13 cancelled, 30-35 and 37 the process codes of
    // RESEARCH.md 6.1); the disc and folder paths share it so their
    // user-visible errors cannot drift apart.
    private fun wiiuResultFor(rc: Int): DecryptResult = when (rc) {
        0 -> DecryptResult.Success
        13 -> DecryptResult.Cancelled
        30 -> DecryptResult.Failure("Not a Wii U disc image, or this output does not apply to this input")
        31 -> DecryptResult.Failure("Disc key missing or does not match this disc")
        32 -> DecryptResult.Failure("No title key matches this disc: add the game's title key in Settings")
        33 -> DecryptResult.Failure("Could not read or write the file (out of storage, or source no longer reachable)")
        34 -> DecryptResult.Failure("Disc data is corrupt (hash or structure check failed)")
        35 -> DecryptResult.Failure("Output file does not support seeking, which WUX writing needs")
        37 -> DecryptResult.Failure("code/app.xml names a different title than this title's title.tmd/ticket")
        else -> DecryptResult.Failure("Engine error code $rc")
    }

    private suspend fun processWiiu(
        input: Uri,
        output: Uri,
        op: WiiuOp,
        candidates: List<ByteArray>,
        titleIds: LongArray,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult = runNative(
        input = input,
        output = output,
        errorLabel = "Native Wii U process threw",
        progressEmit = progressEmit,
        logEmit = logEmit,
        nativeCall = { inFd, outFd, pcb, lcb ->
            withFlattenedKeys(candidates) { flat ->
                nativeWiiuProcess(
                    inFd,
                    outFd,
                    op.code,
                    flat,
                    titleIds,
                    pcb,
                    lcb,
                )
            }
        },
    ) { rc -> wiiuResultFor(rc) }

    fun wiiuProcessAsFlow(
        input: Uri,
        output: Uri,
        op: WiiuOp,
        candidates: List<ByteArray>,
        titleIds: LongArray,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        processWiiu(input, output, op, candidates, titleIds, progressEmit, logEmit)
    }

    // Unwrap one ticket's title key under the bundled common key
    // (the vault importer's per-ticket step): `encryptedTitleKey` is
    // 16 bytes and `titleId` the title ID as 8 big-endian bytes.
    // The decrypted title key comes back as a fresh array for the
    // caller to hex-encode and wipe; null on malformed input. The
    // bundled common key itself never leaves native.
    fun wiiuUnwrapTicketKey(
        encryptedTitleKey: ByteArray,
        titleId: ByteArray,
    ): ByteArray? = try {
        nativeWiiuUnwrapTicketKey(encryptedTitleKey, titleId)
    } catch (e: Throwable) {
        null
    }

    // Probe one title folder (an encrypted NUS folder or an
    // installed/decrypted one; see WiiuFolderTitle). The same
    // contract as wiiuProbe: a settled probe is Parsed (its
    // info.state says how far it got), Failed only when the probe
    // could not settle. The stale cancel flag is dropped under
    // nativeJobMutex exactly as in wiiuProbe; the folder access
    // callbacks run on this call's IO thread inside native.
    suspend fun wiiuProbeFolder(
        title: WiiuFolderTitle,
        candidates: List<ByteArray>,
        titleIds: LongArray,
    ): WiiuProbe =
        withContext(Dispatchers.IO) {
            // An installed folder is probed by the one Kotlin
            // shallow probe over its access (three identity files,
            // no whole-tree walk, no native probe); only a NUS
            // folder goes to native. Pack takes its charges from
            // its own build enumeration, as the shallow probe
            // reports none.
            if (!title.isNus) {
                val probe = when (val access = title.access) {
                    is WiiuTreeFolderAccess -> access.probeInstalledShallow()
                    is WiiuFileFolderAccess -> access.probeInstalledShallow()
                    else -> WiiuInstalledProbe.Failed
                }
                return@withContext when (probe) {
                    is WiiuInstalledProbe.Settled -> WiiuProbe.Parsed(probe.info)
                    WiiuInstalledProbe.Failed ->
                        WiiuProbe.Failed("native Wii U folder probe failed")
                }
            }
            try {
                clearStaleCancel()
                val result = withFlattenedKeys(candidates) { flat ->
                    nativeWiiuProbeFolder(title, flat, titleIds)
                } ?: return@withContext WiiuProbe.Failed("native Wii U folder probe failed")
                if (result.failed) {
                    return@withContext WiiuProbe.Failed("native Wii U folder probe failed")
                }
                val info = WiiuInfo.fromNative(result.text, result.icon)
                    ?: return@withContext WiiuProbe.Failed("native Wii U folder probe returned no info")
                WiiuProbe.Parsed(info)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WiiuProbe.Failed(t.message ?: "Wii U folder probe failed")
            }
        }

    // Write one WUA holding every title folder in `titles` (a
    // single picked folder today; several titles per call is the
    // Pack shape, each landing under its own root folder). There
    // is no input fd to open -- files come through each title's
    // folder access -- so runNative runs with a null input and
    // the native call receives inFd -1.
    private suspend fun processWiiuFolders(
        output: Uri,
        titles: List<WiiuFolderTitle>,
        candidates: List<ByteArray>,
        titleIds: LongArray,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult = runNativeNoInput(
        input = null,
        output = output,
        errorLabel = "Native Wii U folders process threw",
        progressEmit = progressEmit,
        logEmit = logEmit,
        nativeCall = { _, outFd, pcb, lcb ->
            withFlattenedKeys(candidates) { flat ->
                nativeWiiuFoldersToWua(
                    outFd,
                    titles.toTypedArray(),
                    flat,
                    titleIds,
                    pcb,
                    lcb,
                )
            }
        },
    ) { rc -> wiiuResultFor(rc) }

    fun wiiuFoldersToWuaAsFlow(
        output: Uri,
        titles: List<WiiuFolderTitle>,
        candidates: List<ByteArray>,
        titleIds: LongArray,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        processWiiuFolders(output, titles, candidates, titleIds, progressEmit, logEmit)
    }

    // List one .wua's titles (Bundle unpack): a settled list is
    // the titles (empty when the file is no .wua), null only when
    // the listing could not settle (unreadable input). The stale
    // cancel flag is dropped under nativeJobMutex exactly as in
    // wiiuProbe; the listing is pure reads over the input fd.
    suspend fun wiiuListWua(input: Uri): List<WuaTitleInfo>? =
        withContext(Dispatchers.IO) {
            try {
                val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                    ?: return@withContext null
                pfd.use { pfd ->
                    clearStaleCancel()
                    val result = nativeWiiuListWua(pfd.fd)
                        ?: return@use null
                    if (result.failed) {
                        return@use null
                    }
                    WuaTitleInfo.fromNative(result.text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                null
            }
        }

    // Write one .wua holding every source (disc images, title
    // folders and single-title .wuas mixed, in list order) -- the
    // Bundle job's one engine call. Source fds (disc/.wua kinds)
    // are detached by the caller, who closes them after this
    // flow ends; native never closes them.
    private suspend fun processWiiuBundle(
        output: Uri,
        sources: List<WiiuBundleSource>,
        candidates: List<ByteArray>,
        titleIds: LongArray,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult = runNativeNoInput(
        input = null,
        output = output,
        errorLabel = "Native Wii U bundle process threw",
        progressEmit = progressEmit,
        logEmit = logEmit,
        nativeCall = { _, outFd, pcb, lcb ->
            withFlattenedKeys(candidates) { flat ->
                nativeWiiuBundleToWua(
                    outFd,
                    sources.toTypedArray(),
                    flat,
                    titleIds,
                    pcb,
                    lcb,
                )
            }
        },
    ) { rc -> wiiuResultFor(rc) }

    fun wiiuBundleToWuaAsFlow(
        output: Uri,
        sources: List<WiiuBundleSource>,
        candidates: List<ByteArray>,
        titleIds: LongArray,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        processWiiuBundle(output, sources, candidates, titleIds, progressEmit, logEmit)
    }

    // Unpack one title of a .wua into its own single-title .wua
    // (the Bundle unpack job writes one title per call).
    fun wiiuUnpackWuaAsFlow(
        input: Uri,
        output: Uri,
        root: String,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        runNative(
            input = input,
            output = output,
            errorLabel = "Native Wii U unpack threw",
            progressEmit = progressEmit,
            logEmit = logEmit,
            nativeCall = { inFd, outFd, pcb, lcb ->
                nativeWiiuUnpackWua(inFd, outFd, root, pcb, lcb)
            },
        ) { rc -> wiiuResultFor(rc) }
    }

    // Runs one blocking native job on an IO thread. Cancelling the
    // caller must still reach native, which polls the cancel flag
    // nativeCancel sets between steps and then returns 13: a bare
    // child job has no body to wait for, so it completes the moment
    // the caller is cancelled and its completion handler fires while
    // native is still running (registered before the NonCancellable
    // shield below takes over, which the caller job's cancellation
    // would otherwise not reach). The shield keeps this thread inside
    // nativeCall until it returns, so the runner closes the
    // descriptors only after the native call is done with their fd
    // numbers -- and a cancelled job still delivers its cancelled
    // result (rc 13) instead of the shield completing into a
    // cancelled job. The flag is cleared here, under nativeJobMutex
    // immediately before nativeCall, with the isCancelled check
    // after it (so a cancel landing before the clear is still
    // caught and one landing after it sets the flag the job polls):
    // the native jobs never clear it, so a stop pressed while a job
    // waits behind a preview/sniff on the native mutex cannot be
    // stolen by that job's own entry clear. The trailing
    // isCancelled check covers a cancel after native returned
    // without seeing the flag. nativeJobMutex is held across all
    // of this. This is the one runner core: the runNative
    // overloads below differ only in how their input/output fds
    // are opened (and, for a borrowed fd on either side, whether
    // the core closes it).
    private suspend fun runNativeJob(
        output: Uri?,
        errorLabel: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
        // Opens the input fds, inside the NonCancellable IO block;
        // null is the same "Cannot open input" literal every
        // caller has always reported. An opener that fails partway
        // closes what it already opened itself.
        openInputs: () -> List<ParcelFileDescriptor>?,
        // Borrowed inputs (the unpack job's one bundle fd, opened
        // once by the caller for the whole job) are handed to
        // native but never closed here; the caller closes them
        // after collection ends.
        closeInputs: Boolean = true,
        // A borrowed output (the pack job's one bundle fd, opened
        // once by the caller and positioned between steps) is
        // handed to native in place of the "rwt" open below and
        // never closed here; output is null exactly then. The
        // caller closes it after the session's last collection
        // has ended.
        borrowedOutput: ParcelFileDescriptor? = null,
        nativeCall: (IntArray, Int, NativeProgressCallback, NativeLogCallback) -> Int,
        mapResult: (Int) -> DecryptResult,
    ): DecryptResult {
        // Wait for any finishing native job before entering native.
        // Waiting is cancellable (a cancel here never reaches
        // native); the isCancelled checks below still cover a
        // cancel landing after the lock is taken.
        nativeJobMutex.lock()
        try {
            val callerJob = currentCoroutineContext().job
            val cancelJob = Job(callerJob)
            val cancelHandle = cancelJob.invokeOnCompletion { runCatching { nativeCancel() } }
            try {
                return withContext(NonCancellable + Dispatchers.IO) {
                    val cr = appCtx.contentResolver
                    // Both opens inside one try/finally, as at the
                    // ndsInfo and preview call sites:
                    // openFileDescriptor throws (deleted/revoked
                    // file, ejected volume) rather than returning
                    // null, so an output open that throws must
                    // still close the input fds -- and reads as
                    // "Cannot open output", not a raw exception
                    // escaping the job. Opened fds close in reverse
                    // order (output first, then inputs) in the
                    // finally, after the shielded native call has
                    // returned.
                    val owned = openInputs()
                        ?: return@withContext DecryptResult.Failure("Cannot open input")
                    var outPfd: ParcelFileDescriptor? = borrowedOutput
                    try {
                        if (outPfd == null) {
                            outPfd = runCatching {
                                cr.openFileDescriptor(output!!, "rwt")
                            }.getOrNull()
                                ?: return@withContext DecryptResult.Failure("Cannot open output")
                        }
                        try {
                            val pcb = NativeProgressCallback { pct, msg -> progressEmit(pct, msg) }
                            val lcb = NativeLogCallback { line ->
                                LogStream.append(line)
                                logEmit(line)
                            }
                            // Drop any stale flag left by a finished
                            // job before the isCancelled check, so a
                            // stop for this job (before the clear:
                            // caught by the check; after it: seen by
                            // native's polls) is never cleared away.
                            runCatching { nativeClearCancel() }
                            val inFds = IntArray(owned.size) { owned[it].fd }
                            val rc = if (callerJob.isCancelled) {
                                13
                            } else {
                                val code = nativeCall(inFds, outPfd.fd, pcb, lcb)
                                if (callerJob.isCancelled) 13 else code
                            }
                            mapResult(rc)
                        } catch (t: Throwable) {
                            Log.e("Cia3ds", errorLabel, t)
                            DecryptResult.Failure(t.message ?: "Unknown native error")
                        }
                    } finally {
                        // Output first, then inputs in reverse --
                        // and borrowed fds on either side (a
                        // closeInputs=false input, the borrowed
                        // output) never: their owner closes them.
                        if (borrowedOutput == null) {
                            outPfd?.let { runCatching { it.close() } }
                        }
                        if (closeInputs) {
                            owned.asReversed().forEach { runCatching { it.close() } }
                        }
                    }
                }
            } finally {
                cancelHandle.dispose()
                cancelJob.cancel()
            }
        } finally {
            nativeJobMutex.unlock()
        }
    }

    private suspend fun runNative(
        input: Uri,
        output: Uri,
        errorLabel: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
        nativeCall: (Int, Int, NativeProgressCallback, NativeLogCallback) -> Int,
        mapResult: (Int) -> DecryptResult,
    ): DecryptResult = runNativeJob(
        output = output,
        errorLabel = errorLabel,
        progressEmit = progressEmit,
        logEmit = logEmit,
        openInputs = {
            runCatching {
                appCtx.contentResolver.openFileDescriptor(input, "r")
            }.getOrNull()?.let { listOf(it) }
        },
        nativeCall = { inFds, outFd, pcb, lcb ->
            nativeCall(inFds[0], outFd, pcb, lcb)
        },
        mapResult = mapResult,
    )

    // The borrowed-fd twin of the Uri overload above: the input fd
    // is already open (the unpack job opens its bundle once) and
    // stays the caller's to close; only the per-entry output fd is
    // opened and closed by the runner core. See
    // unpackEntryAsFlow for the ownership contract.
    private suspend fun runNative(
        input: ParcelFileDescriptor,
        output: Uri,
        errorLabel: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
        nativeCall: (Int, Int, NativeProgressCallback, NativeLogCallback) -> Int,
        mapResult: (Int) -> DecryptResult,
    ): DecryptResult = runNativeJob(
        output = output,
        errorLabel = errorLabel,
        progressEmit = progressEmit,
        logEmit = logEmit,
        openInputs = { listOf(input) },
        closeInputs = false,
        nativeCall = { inFds, outFd, pcb, lcb ->
            nativeCall(inFds[0], outFd, pcb, lcb)
        },
        mapResult = mapResult,
    )

    // The borrowed-output twin of the Uri overload above (the
    // pack job's decrypts straight into the bundle): the output
    // fd is already open and positioned by the caller and stays
    // the caller's to close; only the per-call input fd is opened
    // and closed by the runner core. See decryptToFdAsFlow for
    // the ownership contract.
    private suspend fun runNative(
        input: Uri,
        outputPfd: ParcelFileDescriptor,
        errorLabel: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
        nativeCall: (Int, Int, NativeProgressCallback, NativeLogCallback) -> Int,
        mapResult: (Int) -> DecryptResult,
    ): DecryptResult = runNativeJob(
        output = null,
        errorLabel = errorLabel,
        progressEmit = progressEmit,
        logEmit = logEmit,
        openInputs = {
            runCatching {
                appCtx.contentResolver.openFileDescriptor(input, "r")
            }.getOrNull()?.let { listOf(it) }
        },
        borrowedOutput = outputPfd,
        nativeCall = { inFds, outFd, pcb, lcb ->
            nativeCall(inFds[0], outFd, pcb, lcb)
        },
        mapResult = mapResult,
    )

    // The no-input twin of the Uri overload above: the job has no
    // input file (title-folder WUA export, whose files arrive
    // through folder callbacks), so nativeCall receives inFd -1
    // and no input fd opens. See wiiuFoldersToWuaAsFlow. Named
    // apart from the Uri overloads: a Uri? parameter erases to
    // the same JVM signature.
    private suspend fun runNativeNoInput(
        input: Uri?,
        output: Uri,
        errorLabel: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
        nativeCall: (Int, Int, NativeProgressCallback, NativeLogCallback) -> Int,
        mapResult: (Int) -> DecryptResult,
    ): DecryptResult = runNativeJob(
        output = output,
        errorLabel = errorLabel,
        progressEmit = progressEmit,
        logEmit = logEmit,
        openInputs = {
            if (input == null) {
                emptyList()
            } else {
                runCatching {
                    appCtx.contentResolver.openFileDescriptor(input, "r")
                }.getOrNull()?.let { listOf(it) }
            }
        },
        nativeCall = { inFds, outFd, pcb, lcb ->
            nativeCall(inFds.firstOrNull() ?: -1, outFd, pcb, lcb)
        },
        mapResult = mapResult,
    )

    // The unlimited buffer matters: native emits log and META lines
    // in bursts, so callbackFlow's default 64-slot channel could
    // fill and the bare trySend below would silently drop lines --
    // including a Metadata the finished result is read back from.
    // Fused into the callback channel, UNLIMITED means trySend only
    // fails once collection is already gone, where dropping is the
    // right thing. (The service collector now appends each line to
    // its BatchLog in O(1) with no publish, and the UI mirror pulls
    // new lines by cursor on a conflated version flow, so a burst
    // is one catch-up read rather than one full-state pass per line.)
    private fun engineFlow(
        call: suspend (progressEmit: (Int, String) -> Unit, logEmit: (String) -> Unit) -> DecryptResult,
    ): Flow<DecryptUpdate> = callbackFlow {
        var meta = DecryptMetadata()
        // The native side posts progress per chunk (~256 KiB, so
        // ~16k posts for a 4 GiB file onto 101 percents): only a
        // percent or message change is forwarded, so the
        // UNLIMITED channel below cannot flood with repeats the
        // collector would only publish and discard.
        var lastPercent = -1
        var lastMessage = ""
        val result = call(
            { pct, msg ->
                if (pct != lastPercent || msg != lastMessage) {
                    lastPercent = pct
                    lastMessage = msg
                    trySend(DecryptUpdate.Progress(pct, msg))
                }
            },
            { line ->
                trySend(DecryptUpdate.Log(line))
                if (line.trim().startsWith("META:")) {
                    val updated = meta.mergedWith(line)
                    if (updated != meta) {
                        meta = updated
                        trySend(DecryptUpdate.Metadata(meta))
                    }
                }
            },
        )
        send(DecryptUpdate.Finished(result))
        close()
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    // A failure (seed-db setup, open, native) is logged before the
    // null it settles as: a swallowed failure reads exactly like the
    // settled not-a-3DS null this returns for a non-3DS input (the
    // ndsInfo shape: explicit failure, never folded into the
    // settled verdict). Cancellation propagates: the per-call sniff
    // token below carries this call's job cancellation into the
    // native icon run, and the isCancelled recheck after it throws
    // instead of returning a preview for a caller already gone.
    suspend fun preview(input: Uri): GamePreview? = withContext(Dispatchers.IO) {
        try {
            ensureSeedDb()
            currentCoroutineContext().ensureActive()
            val tmpDir = appCtx.cacheDir.resolve("cia3ds-preview")
                .apply { mkdirs() }.absolutePath
            val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                ?: run {
                    Log.e("Cia3ds", "preview: cannot open input")
                    return@withContext null
                }
            pfd.use {
                // The job collecting this preview: its cancellation
                // is what the sniff token polls for the native icon
                // run.
                val callerJob = currentCoroutineContext().job
                // The preview's own token polls the caller job,
                // never g_cancel (the ndsInfo pattern): a cancelled
                // preview skips its icon run without poisoning a
                // job queued behind it, and a stale g_cancel cannot
                // skip this preview's icon run either.
                val sniffCancel = NativeSniffCancelCallback { callerJob.isCancelled }
                val r = nativePreview(
                    it.fd, seedDbFile().absolutePath, tmpDir, sniffCancel,
                )
                    ?: return@use null
                if (callerJob.isCancelled) {
                    throw CancellationException()
                }
                val icon = r.iconRgba?.takeIf { bytes -> bytes.size == 48 * 48 * 4 }?.let { bytes ->
                    Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply {
                        copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
                    }
                }
                GamePreview(
                    name = r.name.takeIf { n -> n.isNotBlank() },
                    titleId = r.titleId,
                    kind = TitleKind.fromNative(r.kind),
                    version = r.version,
                    icon = icon,
                    alreadyDecrypted = r.alreadyDecrypted,
                    isNcsd = r.isNcsd,
                    container = r.container,
                    ncchVersion = r.ncchVersion,
                    contentSize = r.contentSize,
                )
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.e("Cia3ds", "preview failed", t)
            null
        }
    }

    // In noBackupFilesDir, not cacheDir and not filesDir: the
    // system trims cacheDir under low storage (and the user can
    // clear it) without killing the process, which would leave
    // seedDbEnsured set while the file is gone and every native
    // job failing on a missing --seeddb; but filesDir is swept
    // into every cloud backup / device transfer (the backup rules
    // exclude only cache), and this is vendored data re-created
    // from the bundled asset on every install. noBackupFilesDir
    // is neither trimmed nor backed up.
    private fun seedDbFile(): File =
        appCtx.noBackupFilesDir.resolve("seeddb.bin")

    // Take back the pre-move home: seeddb.bin used to live in
    // filesDir, where cloud backup / device transfer would carry
    // this vendored data appliance-to-appliance for as long as the
    // stale copy sat there. The copy in noBackupFilesDir above is
    // the one native reads. Run on every path that verifies or
    // installs the current copy, never only the install path: a
    // process death between the install rename and this delete
    // leaves the stale copy for the next process's verified-match
    // return, which used to skip this cleanup and strand it in
    // filesDir (backed up/transferred) forever.
    private fun deleteLegacySeedDb() {
        runCatching { appCtx.filesDir.resolve(SEEDDB_ASSET).delete() }
    }

    // One-time seed-db setup, safe under the overlapping IO jobs
    // that call it (sniff, preview and engine entry points race on
    // a freshly picked file): the lock serialises writers, the
    // content comparison rejects a same-length corrupt file the old
    // length-only check accepted forever, and writing to a temp
    // file plus an atomic rename means a native reader opening
    // seeddb.bin only ever sees the old file or the complete new
    // one, never a half-written database. Once a process has
    // verified (or written) the file, later calls return on the
    // volatile flag instead of re-reading and re-comparing the
    // asset on every decrypt and preview -- but the flag is only
    // trusted while the file is still there, so even a removal the
    // noBackupFilesDir home cannot prevent (storage surgery, a
    // restore) re-runs the setup instead of handing native a
    // missing path.
    private fun ensureSeedDb() {
        val target = seedDbFile()
        if (seedDbEnsured && target.exists()) return
        synchronized(seedDbLock) {
            if (seedDbEnsured && target.exists()) return
            val asset = appCtx.assets.open(SEEDDB_ASSET).use { it.readBytes() }
            if (target.exists() && runCatching { target.readBytes().contentEquals(asset) }.getOrDefault(false)) {
                seedDbEnsured = true
                // The verified copy stands; the pre-move home is
                // still taken back here, as on the install path
                // below (see deleteLegacySeedDb).
                deleteLegacySeedDb()
                return
            }
            val tmp = File(target.parentFile, SEEDDB_TMP_NAME)
            // A failed install fails the caller, exactly as a
            // failed primary write above it always has: no
            // in-place copy fallback (it would break the
            // never-half-written guarantee the temp plus rename
            // exists for), the staging file is dropped, and
            // seedDbEnsured is set only once the rename has put
            // the complete file in place, so a later call retries
            // the setup instead of trusting the flag over a
            // wrong-or-absent database.
            try {
                tmp.writeBytes(asset)
                if (!tmp.renameTo(target)) {
                    throw IOException("could not install seeddb.bin")
                }
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
            seedDbEnsured = true
            deleteLegacySeedDb()
        }
    }

    class PreviewResult {
        @JvmField var name: String = ""
        @JvmField var titleId: String = ""
        @JvmField var kind: String = ""
        @JvmField var version: String = ""
        @JvmField var iconRgba: ByteArray? = null
        @JvmField var alreadyDecrypted: Boolean = false
        @JvmField var isNcsd: Boolean = false
        // The sniff the preview already ran, whole: container
        // ("cia"/"ncsd"/"ncch"), the raw NCCH header version at
        // +0x12 (the bundle-metadata field, never a display title
        // version) and that NCCH's content size in bytes.
        @JvmField var container: String = ""
        @JvmField var ncchVersion: Int = 0
        @JvmField var contentSize: Long = 0
    }

    class CiaProfileResult {
        @JvmField var kind: String = ""
        @JvmField var alreadyDecrypted: Boolean = false
        @JvmField var isNcsd: Boolean = false
    }

    class NdsInfoResult {
        @JvmField var text: String = ""
        @JvmField var icon: IntArray? = null
        // Set by the native side when the sniff itself failed (as
        // opposed to settling "not NDS", which returns null).
        @JvmField var failed: Boolean = false
    }

    class WiiuProbeResult {
        @JvmField var text: String = ""
        @JvmField var icon: ByteArray? = null
        // Set by the native side when the probe itself failed
        // (unreadable input, or cancelled), as opposed to a settled
        // probe that merely found no matching key.
        @JvmField var failed: Boolean = false
    }

    class BundleListResult {
        @JvmField var error: Int = 0
        // True when the bundle holds more than 50 Azahar-visible
        // entries: every one is still listed here (unpacking wants
        // them all), but Azahar reads only the first 50 when booting.
        @JvmField var hasMoreThan50: Boolean = false
        @JvmField var names: Array<String>? = null
        @JvmField var sizes: LongArray? = null
        @JvmField var offsets: LongArray? = null
        @JvmField var titleIds: Array<String>? = null
        @JvmField var kinds: Array<String>? = null
        @JvmField var versions: Array<String>? = null
        @JvmField var containers: Array<String>? = null
        @JvmField var decrypted: BooleanArray? = null
        @JvmField var isTwls: BooleanArray? = null
    }

    companion object {
        private const val SEEDDB_ASSET = "seeddb.bin"
        private const val SEEDDB_TMP_NAME = "seeddb.bin.tmp"
        private val seedDbLock = Any()

        // The engine version is the app version, so it cannot drift from
        // the release the user installed. A companion function, not an
        // instance method: reading it must not load the native engine
        // (the instance init does System.loadLibrary).
        fun version(): String = "cia3ds ${BuildConfig.VERSION_NAME} (ctrtool+makerom+ndstool)"

        @Volatile private var seedDbEnsured = false

        const val NDS_OP_SECURE_DECRYPT = 1
        const val NDS_OP_MODCRYPT_DECRYPT = 4
        const val NDS_OP_TRIM = 16

        @Volatile private var instance: Cia3ds? = null

        fun get(context: Context): Cia3ds =
            instance ?: synchronized(this) {
                instance ?: Cia3ds(context.applicationContext).also { instance = it }
            }

        // The peek-only cancel signal: sets the native stop flag
        // when the engine is already loaded, and does nothing when
        // it is not -- a never-loaded engine has nothing to stop.
        // Unlike get() this must never load the library: cancel
        // reaches here on the main thread (the notification's
        // Cancel action, a stop tap), and get-or-create would run
        // System.loadLibrary there just to set a process-global
        // flag, possibly before any job started.
        fun cancelIfLoaded() {
            instance?.cancel()
        }
    }
}

data class GamePreview(
    val name: String?,
    val titleId: String,
    val kind: TitleKind,
    val version: String,
    val icon: Bitmap?,
    val alreadyDecrypted: Boolean = false,
    // The sniffed container is an NCSD image (.3ds/.cci), as
    // opposed to a CIA: half of the already-decrypted same-type
    // decision (see OutputFormat.isNoOp).
    val isNcsd: Boolean = false,
    // The preview sniff's container ("cia"/"ncsd"/"ncch", empty
    // when a caller built the preview without one), the raw NCCH
    // header version at +0x12 and that NCCH's content size.
    val container: String = "",
    val ncchVersion: Int = 0,
    val contentSize: Long = 0,
)

// One listed bundle entry (Cia3ds.listBundle): the tar name/size and
// data offset, plus the sniff enrichment (empty titleId and
// container "none" when the entry sniffed as no ROM container;
// container "metadata" for the bundle bookkeeping entry).
data class BundleEntry(
    val name: String,
    val size: Long,
    val offset: Long,
    val titleId: String,
    val kind: TitleKind,
    val version: String,
    val alreadyDecrypted: Boolean,
    val isTwl: Boolean,
    val container: String,
)

// The listBundle verdict: entries when error is 0, else the native
// empty list with the BUNDLE_* code (30/31/32/34/36) in error.
// hasMoreThan50 is set on success when the bundle holds more than
// 50 Azahar-visible entries (all of them are still in entries).
data class BundleList(
    val entries: List<BundleEntry>,
    val error: Int,
    val hasMoreThan50: Boolean = false,
)

// listBundle's Kotlin-originated refusal for a pipe-backed input:
// the next free value in the native table (native/jni/bundle.h),
// returned instead of staging a full copy of the bundle just to
// list it. Native never returns it; callers map it to the same
// not-a-regular-file refusal the unpack job gives.
const val BUNDLE_LIST_NOT_REGULAR_ERROR = 37

// Where one pack part's bytes come from: a picked document, or a
// cache temp the job produced (a decrypted part, a staged copy).
sealed interface PackPartSource {
    data class UriSource(val uri: Uri) : PackPartSource
    data class FileSource(val file: File) : PackPartSource
}

data class PackPart(
    val source: PackPartSource,
    val entryName: String,
    val size: Long,
)

// The header-only 3DS profile ciaProfile settles: the same fields
// preview carries for the decision, without the icon/name work.
data class CiaProfile(
    val kind: TitleKind = TitleKind.Unknown,
    val alreadyDecrypted: Boolean = false,
    val isNcsd: Boolean = false,
)

// The tri-state of a carried 3DS header profile (the 3DS twin of
// NdsVerdict's carrying of NdsInfo): not tried yet, or settled --
// including settled to null, which is a legitimate result (a pipe
// fd the header sniff cannot pread, or a file that is not a
// CIA/NCSD) that a second sniff on the same uri would only repeat.
// Callers unwrap with (attempt as? Settled)?.profile for the
// already-decrypted decision, which reads null either way, and
// use the Settled arm itself to tell "already sniffed" from
// "sniff it now".
sealed interface CiaProfileAttempt {
    data object NotTried : CiaProfileAttempt
    data class Settled(val profile: CiaProfile?) : CiaProfileAttempt
}

fun interface NativeProgressCallback {
    fun onProgress(percent: Int, message: String)
}

fun interface NativeLogCallback {
    fun onLine(line: String)
}

// Polled by nativeNdsInfo's slow paths between chunks, by
// nativePreview's icon run, and by nativeListBundle's walk alike:
// the call's own token polls the caller job's cancellation, never
// g_cancel.
fun interface NativeSniffCancelCallback {
    fun isCancelled(): Boolean
}

sealed interface DecryptResult {
    data object Success : DecryptResult
    data object AlreadyDecrypted : DecryptResult
    data object Cancelled : DecryptResult
    data class Failure(val message: String) : DecryptResult
}

data class DecryptMetadata(
    val titleId: String? = null,
    val kind: TitleKind? = null,
    val version: String? = null,
    val actualFormat: ActualFormat? = null,
    val ndsFamily: NdsFamily? = null,
    val trimFallback: Boolean = false,
    // The input was already decrypted and this run only converted
    // its container (native "META: already_decrypted=1").
    val alreadyDecrypted: Boolean = false,
) {
    fun mergedWith(line: String): DecryptMetadata {
        val m = META_RE.matchEntire(line.trim()) ?: return this
        val key = m.groupValues[1]
        val value = m.groupValues[2]
        return when (key) {
            "title_id" -> copy(titleId = value.takeIf { it.isNotEmpty() })
            "kind" -> copy(kind = TitleKind.fromNative(value))
            "version" -> copy(version = value.takeIf { it.isNotEmpty() })
            "format_actual" -> copy(actualFormat = ActualFormat.fromNative(value))
            "trim_actual" -> copy(trimFallback = value == "untrimmed")
            "already_decrypted" -> copy(alreadyDecrypted = value == "1")
            "family" -> copy(ndsFamily = NdsFamily.fromNative(value))
            else -> this
        }
    }

    companion object {
        private val META_RE = Regex("""META:\s*([a-z_]+)=(.*)""")
    }
}

enum class TitleKind(val display: String) {
    Game("Game"),
    Demo("Demo"),
    System("System"),
    DLC("DLC"),
    Patch("Update"),
    TWL("DSiWare"),
    Unknown("Unknown");

    companion object {
        fun fromNative(s: String): TitleKind = when (s) {
            "Game" -> Game
            "Demo" -> Demo
            "System" -> System
            "DLC" -> DLC
            "Patch" -> Patch
            "TWL" -> TWL
            else -> Unknown
        }
    }
}

enum class ActualFormat {
    Cia,
    Ncsd;
    companion object {
        fun fromNative(s: String): ActualFormat? = when (s) {
            "cia" -> Cia
            "ncsd" -> Ncsd
            else -> null
        }
    }
}

sealed interface DecryptUpdate {
    data class Progress(val percent: Int, val message: String) : DecryptUpdate
    data class Log(val line: String) : DecryptUpdate
    data class Metadata(val metadata: DecryptMetadata) : DecryptUpdate
    data class Finished(val result: DecryptResult) : DecryptUpdate
}

enum class OutputFormat(val extension: String, val useNcsdRebuild: Boolean) {
    Cia("cia", false),
    Cci("cci", true),
    ThreeDs("3ds", true);

    // The 3DS twin of NdsOutputFormat.isNoOp: true when this
    // format would only reproduce the input container -- the
    // input is already decrypted and the container this format
    // produces is the container the input already is. Mirrors
    // the native produced_is_ncsd rule (cia3ds_jni.cpp) exactly:
    // an NCSD is produced for a rebuild format when the input
    // already is an NCSD or the title is a Game, and a CIA
    // otherwise (a non-Game title asked for CCI/3DS is rebuilt
    // as a CIA, so its same-type exit is CIA -> CCI/3DS too).
    // .cci and .3ds are the same NCSD container here -- both
    // rebuild formats carry useNcsdRebuild and the native side
    // writes the same image for either name -- so either one
    // against an NCSD input is a no-op.
    fun isNoOp(inputIsNcsd: Boolean, kind: TitleKind, alreadyDecrypted: Boolean): Boolean {
        if (!alreadyDecrypted) return false
        val producedIsNcsd = useNcsdRebuild && (inputIsNcsd || kind == TitleKind.Game)
        return producedIsNcsd == inputIsNcsd
    }
}

enum class NdsFamily(val display: String) {
    Nds("NDS"),
    DsiEnhanced("DSi-enhanced"),
    DsiOnly("DSi-only");

    val isDsi: Boolean get() = this != Nds

    companion object {
        fun fromNative(s: String): NdsFamily? = when (s) {
            "nds" -> Nds
            "dsi-enhanced" -> DsiEnhanced
            "dsi-only" -> DsiOnly
            else -> null
        }
    }
}

enum class NdsAreaState {
    Encrypted,
    Decrypted,
    None,
    Unknown;

    companion object {
        fun fromNative(s: String): NdsAreaState = when (s) {
            "encrypted" -> Encrypted
            // DSi digests match neither form, so the modcrypt state
            // cannot be verified: opsFor never requests the modcrypt
            // op for it, and the engine refuses it (21) if asked.
            "unknown" -> Unknown
            "decrypted" -> Decrypted
            "none" -> None
            else -> Unknown
        }
    }
}

// The tri-state result of Cia3ds.ndsInfo: a settled NDS verdict
// (with its info), a settled not-NDS verdict, or a sniff that
// failed to settle either way. Callers cache the settled two and
// must re-sniff or surface Failed -- never treat it as NotNds.
sealed interface NdsSniffResult {
    data class Nds(val info: NdsInfo) : NdsSniffResult
    data object NotNds : NdsSniffResult
    data class Failed(val reason: String) : NdsSniffResult
}

// The one stored NDS verdict, shared by the UI state, the pick-time
// archive index and batch items: Unknown until a classification has
// settled it, then Nds or NotNds. A prefix classification (an archive
// entry's retained header bytes) settles Nds with no info; a full
// sniff carries the NdsInfo it produced. A Failed sniff never lands
// here -- callers surface it and the next classification retries.
sealed interface NdsVerdict {
    data object Unknown : NdsVerdict
    data object NotNds : NdsVerdict
    data class Nds(val info: NdsInfo? = null) : NdsVerdict
}

data class NdsInfo(
    val family: NdsFamily,
    val title: String = "",
    val gamecode: String = "",
    val maker: String = "",
    val bannerTitle: String = "",
    val secure: NdsAreaState = NdsAreaState.Unknown,
    val modcrypt: NdsAreaState = NdsAreaState.Unknown,
    val trimAvailable: Boolean = false,
    // True when the ROM came out of a DSiWare CIA container
    // (native "container=twl-cia"): the native job then holds the
    // staged CIA and the extracted SRL next to the output, which
    // the space check charges for.
    val isTwlCia: Boolean = false,
    val icon: Bitmap? = null,
) {
    // The secure area is decrypted and, for a DSi family, its
    // modcrypt areas are absent. Modcrypt Decrypted does not
    // count as done: that state exists only with header 0x1C bit1
    // still set over plain areas, which bit-keyed readers would
    // re-encrypt; opsFor requests the modcrypt op for it so the
    // flag gets cleared (the output then re-sniffs modcrypt None,
    // which does count). An unknown anywhere applicable is no
    // finding of decrypted, and a DSi ROM with no secure area and
    // no modcrypt areas is treated like homebrew -- not "already
    // decrypted": it has no decryptable area at all.
    val alreadyDecrypted: Boolean
        get() = secure == NdsAreaState.Decrypted &&
            (!family.isDsi || modcrypt == NdsAreaState.None)

    companion object {
        fun fromNative(raw: String?): NdsInfo? {
            if (raw.isNullOrBlank()) return null
            val kv = mutableMapOf<String, String>()
            for (line in raw.lines()) {
                val cut = line.indexOf('=')
                if (cut <= 0) continue
                kv[line.substring(0, cut).trim()] = line.substring(cut + 1).trim()
            }
            val family = NdsFamily.fromNative(kv["family"] ?: return null) ?: return null
            // Native flags a ROM shorter than the 0x4000 header
            // truncated=1: its secure/modcrypt fields are the
            // provisional defaults (none / not-checked), not
            // findings, so report them unknown instead of a real
            // "no secure area". A DS-mode dump (dsi_area_missing=1)
            // keeps its native verdict as-is: not-checked when its
            // header describes areas this file does not hold (the
            // fromNative default below maps it to Unknown), or the
            // checked none when the header alone proves there are
            // no areas.
            val truncated = kv["truncated"] == "1"
            return NdsInfo(
                family = family,
                title = kv["title"] ?: "",
                gamecode = kv["gamecode"] ?: "",
                maker = kv["maker"] ?: "",
                bannerTitle = kv["banner_title"] ?: "",
                secure = if (truncated) NdsAreaState.Unknown
                    else NdsAreaState.fromNative(kv["secure"] ?: ""),
                modcrypt = if (truncated) NdsAreaState.Unknown
                    else NdsAreaState.fromNative(kv["modcrypt"] ?: ""),
                trimAvailable = kv["trim_available"] == "1",
                isTwlCia = kv["container"] == "twl-cia",
            )
        }
    }
}

enum class NdsOutputFormat(val extension: String, val trimmed: Boolean) {
    Nds("nds", false),
    NdsTrimmed("nds", true),
    Dsi("dsi", false),
    DsiTrimmed("dsi", true);

    fun token(): String = if (trimmed) "$extension-trim" else extension

    fun withExtension(extension: String): NdsOutputFormat =
        entries.first { it.extension == extension && it.trimmed == trimmed }

    fun withTrimmed(trimmed: Boolean): NdsOutputFormat =
        entries.first { it.extension == extension && it.trimmed == trimmed }

    fun opsFor(info: NdsInfo): Int {
        var ops = 0
        if (info.secure != NdsAreaState.None && info.secure != NdsAreaState.Decrypted) {
            ops = ops or Cia3ds.NDS_OP_SECURE_DECRYPT
        }
        // Encrypted needs the area XOR; Decrypted (plain areas with
        // 0x1C bit1 still set) needs only the header-flag clear the
        // native side runs for that state. An unknown state cannot
        // be verified from the header digests, so its areas must
        // not be toggled.
        if (info.family.isDsi &&
            (info.modcrypt == NdsAreaState.Encrypted ||
                info.modcrypt == NdsAreaState.Decrypted)) {
            ops = ops or Cia3ds.NDS_OP_MODCRYPT_DECRYPT
        }
        if (trimmed) ops = ops or Cia3ds.NDS_OP_TRIM
        return ops
    }

    // True when processing this (already decrypted) ROM into this
    // format would only reproduce the input: no decrypt op applies,
    // the requested trim (if any) cannot actually trim this ROM, and
    // the output extension is the input's own. A trimmed output whose
    // trim is available, or an extension change (.nds -> .dsi), is a
    // conversion the user asked for and still runs. A DSiWare CIA
    // input never qualifies: its extension is the container's, not
    // the ROM's.
    fun isNoOp(info: NdsInfo, inputExtension: String): Boolean {
        // A DSiWare CIA never qualifies, whatever name it arrived
        // under: renamed to the ROM's own extension (game.nds) the
        // extension test below would pass, and the already-decrypted
        // SRL inside still has to be extracted from its container.
        if (info.isTwlCia) return false
        if (!info.alreadyDecrypted || extension != inputExtension.lowercase(Locale.ROOT)) {
            return false
        }
        val decryptOps = opsFor(info) and
            (Cia3ds.NDS_OP_SECURE_DECRYPT or Cia3ds.NDS_OP_MODCRYPT_DECRYPT)
        return decryptOps == 0 && (!trimmed || !info.trimAvailable)
    }
}

enum class WiiuOp(val code: Int, val extension: String) {
    Wua(1, "wua"),
    Wux(2, "wux"),
    Wud(3, "wud"),
}

// The result of Cia3ds.wiiuProbe: a settled probe (whose info.state
// says how far key matching got), or a probe that could not settle
// at all.
sealed interface WiiuProbe {
    data class Failed(val reason: String) : WiiuProbe
    data class Parsed(val info: WiiuInfo) : WiiuProbe
}

// The input's container (native "container=..."): a disc image's
// wud/wux, a picked title folder's nus (encrypted) or folder
// (installed/decrypted); Unknown when the probe found neither.
enum class WiiuContainer {
    Wud,
    Wux,
    Nus,
    Folder,
    Unknown;

    companion object {
        fun fromNative(s: String?): WiiuContainer = when (s) {
            "wud" -> Wud
            "wux" -> Wux
            "nus" -> Nus
            "folder" -> Folder
            else -> Unknown
        }
    }
}

// How far a settled probe got (native "state=..."): NotWiiu found
// no disc image, NoDiscKey/NoTitleKey settled the disc but matched
// no key at that tier, Ready matched every key it needs, Corrupt
// settled a disc whose structure failed past tier 0. Unknown covers
// a native value this build does not know: callers treat it as
// settled-but-not-ready, never as ready or corrupt.
enum class WiiuProbeState {
    NotWiiu,
    NoDiscKey,
    NoTitleKey,
    Ready,
    Corrupt,
    Unknown;

    companion object {
        fun fromNative(s: String?): WiiuProbeState = when (s) {
            "notwiiu" -> NotWiiu
            "nodisckey" -> NoDiscKey
            "notitlekey" -> NoTitleKey
            "ready" -> Ready
            "corrupt" -> Corrupt
            else -> Unknown
        }
    }
}

// Where a title's key came from (native "title.<i>.keySource=..."):
// TitleKey is a TID-matched candidate used directly, Common the
// bundled common key unwrapping the ticket, None no match. An
// unrecognized native value is None, so it can never be recorded as a match.
enum class WiiuKeySource {
    TitleKey,
    Common,
    None;

    companion object {
        fun fromNative(s: String?): WiiuKeySource = when (s) {
            "titlekey" -> TitleKey
            "common" -> Common
            else -> None
        }
    }
}

data class WiiuTitle(
    val titleId: String = "",
    val version: Int = 0,
    // keyIndex is the matched candidate, -1 when keySource is Common
    // (the bundled common key is no candidate) or None.
    val keySource: WiiuKeySource = WiiuKeySource.None,
    val keyIndex: Int = -1,
    val name: String = "",
    val shortName: String = "",
    val dataBytes: Long = 0,
    val fileCount: Int = 0,
)

data class WiiuInfo(
    val container: WiiuContainer = WiiuContainer.Unknown,
    val fileSize: Long = 0,
    val imageSize: Long = 0,
    val productCode: String = "",
    val regionHint: String = "",
    val state: WiiuProbeState = WiiuProbeState.Unknown,
    val discKeyIndex: Int = -1,
    val titles: List<WiiuTitle> = emptyList(),
    val dataBytes: Long = 0,
    // Raw bytes of the first GM title's meta/iconTex.tga (tier 2
    // only); decoding it is the caller's job.
    val iconBytes: ByteArray? = null,
) {
    val isWiiu: Boolean
        get() = container != WiiuContainer.Unknown
    val ready: Boolean get() = state == WiiuProbeState.Ready

    companion object {
        fun fromNative(raw: String?, iconBytes: ByteArray? = null): WiiuInfo? {
            if (raw.isNullOrBlank()) return null
            val kv = mutableMapOf<String, String>()
            for (line in raw.lines()) {
                val cut = line.indexOf('=')
                if (cut <= 0) continue
                kv[line.substring(0, cut).trim()] = line.substring(cut + 1).trim()
            }
            val state = kv["state"] ?: return null
            val titles = mutableListOf<WiiuTitle>()
            var i = 0
            while (true) {
                val titleId = kv["title.$i.titleId"] ?: break
                titles += WiiuTitle(
                    titleId = titleId,
                    version = kv["title.$i.version"]?.toIntOrNull() ?: 0,
                    keySource = WiiuKeySource.fromNative(kv["title.$i.keySource"]),
                    keyIndex = kv["title.$i.keyIndex"]?.toIntOrNull() ?: -1,
                    name = kv["title.$i.name"] ?: "",
                    shortName = kv["title.$i.shortName"] ?: "",
                    dataBytes = kv["title.$i.dataBytes"]?.toLongOrNull() ?: 0,
                    fileCount = kv["title.$i.fileCount"]?.toIntOrNull() ?: 0,
                )
                i++
            }
            return WiiuInfo(
                container = WiiuContainer.fromNative(kv["container"]),
                fileSize = kv["fileSize"]?.toLongOrNull() ?: 0,
                imageSize = kv["imageSize"]?.toLongOrNull() ?: 0,
                productCode = kv["productCode"] ?: "",
                regionHint = kv["regionHint"] ?: "",
                state = WiiuProbeState.fromNative(state),
                discKeyIndex = kv["discKeyIndex"]?.toIntOrNull() ?: -1,
                titles = titles,
                dataBytes = kv["dataBytes"]?.toLongOrNull() ?: 0,
                iconBytes = iconBytes,
            )
        }
    }

    // ByteArray field: keep generated equals/hashCode out of it.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WiiuInfo) return false
        return container == other.container &&
            fileSize == other.fileSize &&
            imageSize == other.imageSize &&
            productCode == other.productCode && regionHint == other.regionHint &&
            state == other.state && discKeyIndex == other.discKeyIndex &&
            titles == other.titles &&
            dataBytes == other.dataBytes &&
            (iconBytes?.contentEquals(other.iconBytes) ?: (other.iconBytes == null))
    }

    override fun hashCode(): Int {
        var r = container.hashCode()
        r = 31 * r + fileSize.hashCode()
        r = 31 * r + imageSize.hashCode()
        r = 31 * r + productCode.hashCode()
        r = 31 * r + regionHint.hashCode()
        r = 31 * r + state.hashCode()
        r = 31 * r + discKeyIndex
        r = 31 * r + titles.hashCode()
        r = 31 * r + dataBytes.hashCode()
        r = 31 * r + (iconBytes?.contentHashCode() ?: 0)
        return r
    }
}

/* One title folder's files, as the native folder engine reaches
 * them (RESEARCH.md 10.4). Native calls these methods on its job
 * thread, one file open at a time, and closes every fd returned
 * here after use: openers must be thread-safe and must not keep
 * the returned fd. A document that is simply absent reports -1;
 * a provider failure (revoked grant, IO error) throws
 * WiiuFolderAccessException instead, so native can tell "the
 * provider failed" (rc 33) from "the dump is incomplete"
 * (rc 34) -- and CancellationException always propagates. For
 * a NUS folder only openContent is used; for an installed folder
 * the file list (fileCount/filePath/fileSize/openFile) is
 * enumerated once up front by native, in index order, and
 * fileCount reports -1 (not 0) when that enumeration failed. */
// A folder-access provider failure (the SAF provider would not
// list or open the document), distinct from a document that is
// merely absent. Native maps it to rc 33.
class WiiuFolderAccessException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

interface WiiuFolderAccess {
    /* Open one content's `<contentId>.app` (the 8-hex-digit
     * content ID from the TMD, as the Int of its bits), detached
     * fd or -1. */
    fun openContent(contentId: Int): Int

    /* Open one content's `<contentId>.h3`, detached fd or -1.
     * Only the Bundle verification reads these; the default (-1)
     * is an access that cannot supply them, which that check
     * refuses for hashed contents. */
    fun openH3(contentId: Int): Int = -1

    fun fileCount(): Int

    /* Relative path of file `index`, '/'-separated (installed
     * folders: under code/, content/ or meta/); "" when unknown. */
    fun filePath(index: Int): String

    /* Byte size of file `index`, or -1 when unknown. */
    fun fileSize(index: Int): Long

    /* Open the file at `index`: detached fd or -1. */
    fun openFile(index: Int): Int
}

/* One folder title for wiiuProbeFolder / wiiuFoldersToWuaAsFlow.
 * A NUS title carries its TMD bytes and ticket bytes (title.tik
 * or cetk; null/empty ticket means the title key can only come
 * from a TID-matched candidate) beside the access that opens its
 * .app files. An installed title carries the access enumerating
 * its code/ content/ meta/ files; `dirs` names its relative
 * directories (empty ones included, so they survive into the
 * WUA), and titleId/version are the caller's fallback identity
 * (0 = none; native prefers code/app.xml, then meta/meta.xml).
 * The fields are read from native code, so they are @JvmField
 * and proguard-kept. */
class WiiuFolderTitle(
    @JvmField val access: WiiuFolderAccess,
    @JvmField val isNus: Boolean,
    @JvmField val tmd: ByteArray?,
    @JvmField val ticket: ByteArray?,
    @JvmField val titleId: Long = 0,
    // -1 = caller supplied no version (0 is a legitimate title
    // version, so it cannot mark "none"); see WiiuPlainTitle in
    // wiiu_folders.h.
    @JvmField val version: Int = -1,
    @JvmField val dirs: Array<String> = emptyArray(),
) {
    companion object {
        fun nus(
            access: WiiuFolderAccess,
            tmd: ByteArray,
            ticket: ByteArray?,
        ): WiiuFolderTitle = WiiuFolderTitle(access, true, tmd, ticket)

        fun plain(
            access: WiiuFolderAccess,
            dirs: Array<String> = emptyArray(),
            titleId: Long = 0,
            version: Int = -1,
        ): WiiuFolderTitle =
            WiiuFolderTitle(access, false, null, null, titleId, version, dirs)
    }
}

/* WiiuFolderAccess over a SAF tree the user picked as one title
 * folder. Root children are listed once (name -> document id,
 * case-insensitive, because dumpers disagree on hex case); the
 * installed enumeration walks code/ content/ meta/ with the
 * shared one-query SAF listing (never DocumentFile.listFiles,
 * which queries per property). All listing runs lazily on the
 * calling (native job) thread and successes are cached for the
 * life of this access object. A listing/open failure is never
 * cached as an empty result: it throws
 * WiiuFolderAccessException (fileCount reports -1), so a revoked
 * grant reads as a provider failure, never as an empty folder. */
class WiiuTreeFolderAccess(
    context: Context,
    treeUri: Uri,
    // The root listing the caller already took for this probe or
    // run, handed in so the root is listed once, not again here:
    // it seeds the root map and the plain walk below. Null lists
    // the root on first use, as before.
    rootChildren: List<SafChild>? = null,
) : WiiuFolderAccess {
    private val appCtx = context.applicationContext
    private val treeUri = treeUri
    private val seededRootChildren = rootChildren

    private data class PlainEntry(val path: String, val id: String, val size: Long)

    private val lock = Any()
    private var rootByLowerName: Map<String, String>? =
        seededRootChildren?.associate { it.name.lowercase(Locale.ROOT) to it.id }
    private var rootFailed = false
    private var plainEntries: List<PlainEntry>? = null
    private var plainDirs: List<String> = emptyList()
    private var plainFailed = false

    private fun rootId(): String? = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        null
    }

    private fun ensureRootMap(): Map<String, String> {
        rootByLowerName?.let { return it }
        return synchronized(lock) {
            rootByLowerName?.let { return@synchronized it }
            val root = rootId()
            // listSafChildren: null is "the query failed", an
            // empty list is an empty folder -- keep them apart.
            val children = root?.let { listSafChildren(appCtx, treeUri, it) }
            if (children == null) {
                rootFailed = true
                return@synchronized emptyMap()
            }
            rootFailed = false
            val map = children.associate {
                it.name.lowercase(Locale.ROOT) to it.id
            }
            rootByLowerName = map
            map
        }
    }

    private fun openDocument(docId: String): Int {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val pfd = try {
            appCtx.contentResolver.openFileDescriptor(docUri, "r")
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            throw WiiuFolderAccessException("cannot open folder document", t)
        }
        // A null descriptor is an absent document; a throwing open
        // above is a provider failure. They are not the same.
        return pfd?.detachFd() ?: -1
    }

    override fun openContent(contentId: Int): Int {
        val map = ensureRootMap()
        if (rootFailed) {
            throw WiiuFolderAccessException("cannot list title folder")
        }
        val docId = map["%08x.app".format(Locale.ROOT, contentId)]
            ?: return -1
        return openDocument(docId)
    }

    override fun openH3(contentId: Int): Int {
        val map = ensureRootMap()
        if (rootFailed) {
            throw WiiuFolderAccessException("cannot list title folder")
        }
        val docId = map["%08x.h3".format(Locale.ROOT, contentId)]
            ?: return -1
        return openDocument(docId)
    }

    /* The one installed-folder probe (RESEARCH.md 10.4): list
     * code/ and meta/ beside the root and read the three identity
     * files under the engine caps -- never the whole-tree walk
     * the run streams. Assembly (caps, identity, corrupt vs
     * failed) is wiiuInstalledProbeFromReads, shared with the
     * staged-file access. Call on an IO thread. */
    internal fun probeInstalledShallow(): WiiuInstalledProbe {
        val roots = seededRootChildren
            ?: rootId()?.let { listSafChildren(appCtx, treeUri, it) }
            ?: return WiiuInstalledProbe.Failed

        fun dirLower(name: String): SafChild? =
            roots.firstOrNull { it.isDir && it.name.equals(name, ignoreCase = true) }

        val codeDir = dirLower("code")
        val codeChildren = if (codeDir != null) {
            listSafChildren(appCtx, treeUri, codeDir.id)
                ?: return WiiuInstalledProbe.Failed
        } else {
            emptyList()
        }
        val metaDir = dirLower("meta") ?: return WiiuInstalledProbe.Failed
        val metaChildren = listSafChildren(appCtx, treeUri, metaDir.id)
            ?: return WiiuInstalledProbe.Failed

        fun readListed(
            children: List<SafChild>,
            name: String,
            capBytes: Int,
        ): TreeFileRead? {
            val child = children.firstOrNull {
                !it.isDir && it.name.equals(name, ignoreCase = true)
            } ?: return null
            return readTreeFileCapped(appCtx, treeUri, child.id, capBytes)
        }

        return wiiuInstalledProbeFromReads(
            readListed(codeChildren, "app.xml", WIIU_INSTALLED_META_CAP),
            readListed(metaChildren, "meta.xml", WIIU_INSTALLED_META_CAP),
            readListed(metaChildren, "iconTex.tga", WIIU_INSTALLED_ICON_CAP),
        )
    }

    private fun ensurePlain() {
        if (plainEntries != null) return
        synchronized(lock) {
            if (plainEntries != null) return@synchronized
            val files = mutableListOf<PlainEntry>()
            val dirs = mutableListOf<String>()
            // The seeded root listing (when handed in) stands in
            // for a fresh root query; null here is a failed
            // listing (or no root id), never an empty folder.
            val roots = seededRootChildren
                ?: rootId()?.let { listSafChildren(appCtx, treeUri, it) }
            var failed = roots == null
            if (roots != null) {
                // Returns false when any listing in the walk
                // failed; a partial enumeration is never cached.
                fun walk(dirId: String, rel: String): Boolean {
                    val children = listSafChildren(appCtx, treeUri, dirId)
                        ?: return false
                    dirs += rel
                    for (child in children) {
                        val childRel = "$rel/${child.name}"
                        if (child.isDir) {
                            if (!walk(child.id, childRel)) return false
                        } else {
                            files += PlainEntry(childRel, child.id, child.size)
                        }
                    }
                    return true
                }
                for (child in roots) {
                    val lower = child.name.lowercase(Locale.ROOT)
                    if (child.isDir && (lower == "code" ||
                            lower == "content" || lower == "meta")) {
                        if (!walk(child.id, child.name)) {
                            failed = true
                            break
                        }
                    }
                }
            }
            plainFailed = failed
            if (!failed) {
                files.sortBy { it.path }
                plainDirs = dirs
                plainEntries = files
            }
        }
    }

    /* The relative directories under code/ content/ meta/
     * (including empty ones), for WiiuFolderTitle.plain. Listing
     * runs on the calling thread; call off the main thread. Empty
     * when the enumeration failed -- the failure itself surfaces
     * to native through fileCount/openFile. */
    fun dirs(): Array<String> {
        ensurePlain()
        return if (plainFailed) emptyArray() else plainDirs.toTypedArray()
    }

    override fun fileCount(): Int {
        ensurePlain()
        // -1 (not 0) when the enumeration failed: native stages a
        // failed probe/job from it instead of reading the folder
        // as empty.
        return if (plainFailed) -1 else plainEntries?.size ?: 0
    }

    override fun filePath(index: Int): String {
        ensurePlain()
        return plainEntries?.getOrNull(index)?.path ?: ""
    }

    override fun fileSize(index: Int): Long {
        ensurePlain()
        return plainEntries?.getOrNull(index)?.size ?: -1L
    }

    override fun openFile(index: Int): Int {
        ensurePlain()
        if (plainFailed) {
            throw WiiuFolderAccessException("cannot list title folder")
        }
        val entry = plainEntries?.getOrNull(index) ?: return -1
        return openDocument(entry.id)
    }
}

/* One Bundle title source for nativeWiiuBundleToWua: a disc
 * image (kind 0, its GM title), a title folder (kind 1, through
 * its WiiuFolderTitle), or a single-title .wua (kind 2). The fd
 * kinds carry a detached fd the caller owns and closes after the
 * job; native never closes it. The fields are read from native
 * code, so they are @JvmField and proguard-kept. */
class WiiuBundleSource(
    @JvmField val kind: Int,
    @JvmField val fd: Int,
    @JvmField val folder: WiiuFolderTitle?,
) {
    companion object {
        fun disc(fd: Int): WiiuBundleSource = WiiuBundleSource(0, fd, null)
        fun folder(title: WiiuFolderTitle): WiiuBundleSource =
            WiiuBundleSource(1, -1, title)
        fun wua(fd: Int): WiiuBundleSource = WiiuBundleSource(2, fd, null)
    }
}

/* One title of a listed .wua (Bundle unpack rows): the archive
 * root folder, its title ID (16 lowercase hex) and version, the
 * meta.xml names, and the tree's total size and file count.
 * `appTitleId`/`appVersion` are the code/app.xml identity (blank /
 * -1 when app.xml carried none): the ID the engine packs the
 * title under, which a mismatching root can disagree with. */
data class WuaTitleInfo(
    val root: String,
    val titleId: String,
    val version: Int,
    val name: String,
    val shortName: String,
    val dataBytes: Long,
    val fileCount: Int,
    val appTitleId: String = "",
    val appVersion: Int = -1,
) {
    companion object {
        fun fromNative(raw: String?): List<WuaTitleInfo>? {
            if (raw.isNullOrBlank()) return null
            val kv = mutableMapOf<String, String>()
            for (line in raw.lines()) {
                val cut = line.indexOf('=')
                if (cut <= 0) continue
                kv[line.substring(0, cut).trim()] = line.substring(cut + 1).trim()
            }
            val titles = mutableListOf<WuaTitleInfo>()
            var i = 0
            while (true) {
                val root = kv["title.$i.root"] ?: break
                titles += WuaTitleInfo(
                    root = root,
                    titleId = kv["title.$i.titleId"] ?: "",
                    version = kv["title.$i.version"]?.toIntOrNull() ?: 0,
                    name = kv["title.$i.name"] ?: "",
                    shortName = kv["title.$i.shortName"] ?: "",
                    dataBytes = kv["title.$i.dataBytes"]?.toLongOrNull() ?: 0L,
                    fileCount = kv["title.$i.fileCount"]?.toIntOrNull() ?: 0,
                    appTitleId = kv["title.$i.appTitleId"] ?: "",
                    appVersion = kv["title.$i.appVersion"]?.toIntOrNull() ?: -1,
                )
                i++
            }
            return titles
        }
    }
}

/* WiiuFolderAccess over a plain directory (a title folder staged
 * into app cache from an archive): content and .h3 files by
 * their `%08x` names in the directory root, installed files by a
 * recursive walk of code/ content/ meta/. Root children are
 * enumerated once into a lowercase-name map (dumpers disagree on
 * hex case, and the common mixed form "0000000C.app" must match),
 * and the plain walk matches its subdirectories case-insensitively
 * while preserving their actual names in relative paths -- the
 * same filename semantics as the tree access above. Openers return
 * detached mid-file descriptors (FileInputStream's fd, detached
 * exactly as the tree access detaches provider fds). */
class WiiuFileFolderAccess(private val root: java.io.File) : WiiuFolderAccess {
    private data class PlainEntry(val path: String, val file: java.io.File)

    private val lock = Any()
    private var rootByLowerName: Map<String, java.io.File>? = null
    private var plainEntries: List<PlainEntry>? = null
    private var plainDirs: List<String> = emptyList()
    private var plainFailed = false

    private fun ensureRootMap(): Map<String, java.io.File> {
        rootByLowerName?.let { return it }
        return synchronized(lock) {
            rootByLowerName?.let { return@synchronized it }
            val children = root.listFiles()
                ?: throw WiiuFolderAccessException("cannot list staged folder")
            val map = children.associateBy {
                it.name.lowercase(Locale.ROOT)
            }
            rootByLowerName = map
            map
        }
    }

    private fun openNamed(lowerName: String): Int {
        val target = ensureRootMap()[lowerName] ?: return -1
        if (!target.isFile) return -1
        return try {
            ParcelFileDescriptor.open(
                target, ParcelFileDescriptor.MODE_READ_ONLY,
            ).detachFd()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw WiiuFolderAccessException("cannot open staged file", t)
        }
    }

    override fun openContent(contentId: Int): Int =
        openNamed("%08x.app".format(Locale.ROOT, contentId))

    override fun openH3(contentId: Int): Int =
        openNamed("%08x.h3".format(Locale.ROOT, contentId))

    /* The one installed-folder probe (RESEARCH.md 10.4), over
     * staged files: list code/ and meta/ in the staged root and
     * read the three identity files under the engine caps --
     * never the whole-tree walk the run streams. Assembly is
     * wiiuInstalledProbeFromReads, shared with the tree access.
     * Call on an IO thread. */
    internal fun probeInstalledShallow(): WiiuInstalledProbe {
        if (!root.isDirectory) return WiiuInstalledProbe.Failed

        val rootChildren = root.listFiles()
            ?: return WiiuInstalledProbe.Failed

        fun dirLower(name: String): java.io.File? =
            rootChildren.firstOrNull {
                it.isDirectory && it.name.equals(name, ignoreCase = true)
            }

        val metaDir = dirLower("meta") ?: return WiiuInstalledProbe.Failed
        val codeDir = dirLower("code")

        fun readListed(
            dir: java.io.File?,
            name: String,
            capBytes: Int,
        ): TreeFileRead? {
            if (dir == null) return null
            val children = dir.listFiles() ?: return null
            val file = children.firstOrNull {
                it.isFile && it.name.equals(name, ignoreCase = true)
            } ?: return null
            return readFileCapped(file, capBytes)
        }

        return wiiuInstalledProbeFromReads(
            readListed(codeDir, "app.xml", WIIU_INSTALLED_META_CAP),
            readListed(metaDir, "meta.xml", WIIU_INSTALLED_META_CAP),
            readListed(metaDir, "iconTex.tga", WIIU_INSTALLED_ICON_CAP),
        )
    }

    private fun readFileCapped(
        file: java.io.File,
        capBytes: Int,
    ): TreeFileRead = try {
        file.inputStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > capBytes) return TreeFileRead.TooLarge
                out.write(buf, 0, n)
            }
            TreeFileRead.Ok(out.toByteArray())
        }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        TreeFileRead.Unreadable
    }

    private fun ensurePlain() {
        if (plainEntries != null) return
        synchronized(lock) {
            if (plainEntries != null) return@synchronized
            val files = mutableListOf<PlainEntry>()
            val dirs = mutableListOf<String>()
            var failed = !root.isDirectory
            if (!failed) {
                fun walk(dir: java.io.File, rel: String) {
                    dirs += rel
                    val children = dir.listFiles()
                    if (children == null) {
                        failed = true
                        return
                    }
                    for (child in children) {
                        val childRel = "$rel/${child.name}"
                        if (child.isDirectory) {
                            walk(child, childRel)
                        } else {
                            files += PlainEntry(childRel, child)
                        }
                        if (failed) return
                    }
                }
                val children = root.listFiles()
                if (children == null) {
                    failed = true
                } else {
                    for (child in children) {
                        val lower = child.name.lowercase(Locale.ROOT)
                        if (child.isDirectory && (lower == "code" ||
                                lower == "content" || lower == "meta")) {
                            walk(child, child.name)
                            if (failed) break
                        }
                    }
                }
            }
            plainFailed = failed
            if (!failed) {
                files.sortBy { it.path }
                plainDirs = dirs
                plainEntries = files
            }
        }
    }

    /* Relative directories under code/ content/ meta/ (empty
     * ones included), for WiiuFolderTitle.plain. */
    fun dirs(): Array<String> {
        ensurePlain()
        return if (plainFailed) emptyArray() else plainDirs.toTypedArray()
    }

    override fun fileCount(): Int {
        ensurePlain()
        return if (plainFailed) -1 else plainEntries?.size ?: 0
    }

    override fun filePath(index: Int): String {
        ensurePlain()
        return plainEntries?.getOrNull(index)?.path ?: ""
    }

    override fun fileSize(index: Int): Long {
        ensurePlain()
        return plainEntries?.getOrNull(index)?.file?.length() ?: -1L
    }

    override fun openFile(index: Int): Int {
        ensurePlain()
        if (plainFailed) {
            throw WiiuFolderAccessException("cannot list staged folder")
        }
        val entry = plainEntries?.getOrNull(index) ?: return -1
        return try {
            ParcelFileDescriptor.open(
                entry.file, ParcelFileDescriptor.MODE_READ_ONLY,
            ).detachFd()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw WiiuFolderAccessException("cannot open staged file", t)
        }
    }
}

// The one already-decrypted decision, shared by batch prep (no
// output file is created for a no-op item), the service (no
// extraction beyond the deciding sniff, no space charge and no
// engine run), the single-file UI (no output picker for a no-op)
// and the pick-time space preflights (a no-op charges nothing):
// processing this input into the requested formats would only
// reproduce the input. An NDS verdict decides from its carried
// info (null info -- a prefix-settled verdict -- decides
// nothing); a NotNds verdict decides from the 3DS profile when
// one has been sniffed (null profile decides nothing, and the
// service's authoritative sniff gets the last word). Anything
// undecidable returns false and runs, exactly as before.
fun alreadyDecryptedNoOp(
    verdict: NdsVerdict,
    inputName: String,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    profile: CiaProfile?,
): Boolean = when (verdict) {
    is NdsVerdict.Nds -> verdict.info?.let { info ->
        ndsFormat.isNoOp(info, inputExtensionOf(inputName))
    } ?: false
    NdsVerdict.NotNds -> profile?.let { p ->
        format.isNoOp(p.isNcsd, p.kind, p.alreadyDecrypted)
    } ?: false
    NdsVerdict.Unknown -> false
}
