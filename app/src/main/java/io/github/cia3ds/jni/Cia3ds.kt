package io.github.cia3ds.jni

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.cia3ds.BuildConfig
import io.github.cia3ds.R
import io.github.cia3ds.seed.SeedFetcher
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.inputExtensionOf
import io.github.cia3ds.util.openInputStreamCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.runBlocking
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
        inputSizeHint: Long,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
        seedFetcher: NativeSeedFetcherCallback?,
    ): Int

    private external fun nativePreview(
        inFd: Int,
        seedDbPath: String,
        tmpDir: String,
        seedFetcher: NativeSeedFetcherCallback?,
        sniffCancel: NativeSniffCancelCallback,
    ): PreviewResult?

    private external fun nativeNdsInfo(
        inFd: Int,
        tmpDir: String,
        sniffCancel: NativeSniffCancelCallback,
    ): NdsInfoResult?

    private external fun nativeCiaProfile(
        inFd: Int,
        sniffCancel: NativeSniffCancelCallback,
    ): CiaProfileResult?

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
        // The caller-known input size (see processNds), handed to
        // native for its pipe-backed staging count check: non-positive
        // means unknown and native verifies no count.
        inputSizeBytes: Long = -1L,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult {
        // The job collecting this decrypt's flow: its cancellation
        // is what the seed callback below polls between CDN
        // attempts (see there).
        val callerJob = currentCoroutineContext().job
        // The log generation live at this call's start, stamped on
        // the seed callback's file lines below: a callback from a
        // job unwinding after a newer job claimed the log (its
        // start bumped the generation) drops its lines instead of
        // splicing them into the new job's saved log.
        val logGeneration = LogStream.currentJobGeneration()
        val nativeCall: (
            Int, Int, NativeProgressCallback, NativeLogCallback,
        ) -> Int = { inFd, outFd, pcb, lcb ->
            ensureSeedDb()
            val tmpDir = appCtx.cacheDir.resolve("cia3ds-work").apply { mkdirs() }.absolutePath
            val fetcher = SeedFetcher(appCtx)
            val scb = NativeSeedFetcherCallback { tid ->
                // The CDN lookup can take tens of seconds; wire
                // this call's own job into it so a cancel lands
                // between its country attempts (native polls its
                // cancel flag only after this callback returns).
                // Cancellation folds to null at this JNI boundary:
                // native then falls back as it would for no seed.
                try {
                    runBlocking {
                        fetcher.fetch(
                            tid,
                            { line ->
                                LogStream.append(line, logGeneration)
                                logEmit(line)
                            },
                            isCancelled = { callerJob.isCancelled },
                        )
                    }
                } catch (e: CancellationException) {
                    null
                }
            }
            nativeDecryptCia(
                inFd,
                outFd,
                seedDbFile().absolutePath,
                tmpDir,
                originalName,
                format.useNcsdRebuild,
                inputSizeBytes.takeIf { it > 0 } ?: -1L,
                pcb,
                lcb,
                scb,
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
        // The caller-known input size for native's pipe staging
        // (see decrypt): the batch service passes its item's
        // inputSizeBytes, -1 when no size is known.
        inputSizeBytes: Long = -1L,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        decrypt(
            input = input,
            output = output,
            format = format,
            originalName = originalName,
            inputSizeBytes = inputSizeBytes,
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
        inputSizeBytes: Long = -1L,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        decrypt(
            input = input,
            outputPfd = outputPfd,
            format = format,
            originalName = originalName,
            inputSizeBytes = inputSizeBytes,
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
    // the NDS sniff decides for it. Cancellation propagates through
    // the per-call token into the native walk -- a crafted
    // all-clear CIA answers null at the first poll after the
    // caller stops instead of pread-ing every content header --
    // and as a plain coroutine check before and after the call:
    // nativeCiaProfile never reads the job cancel flag (g_cancel),
    // so there is no stale flag to clear and no nativeJobMutex to
    // take for it -- and it takes no native process lock either: a
    // pure pread sniff touching none of the shared job state (see
    // cancel_flag.h). The token polls this call's job, never
    // g_cancel, so a cancelled profile cannot poison a queued job.
    suspend fun ciaProfile(input: Uri): CiaProfile? = withContext(Dispatchers.IO) {
        try {
            currentCoroutineContext().ensureActive()
            val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                ?: run {
                    Log.e("Cia3ds", "ciaProfile: cannot open input")
                    return@withContext null
                }
            pfd.use { pfd ->
                // The profile's own token polls the caller job,
                // never g_cancel (the ndsInfo/preview pattern).
                val callerJob = currentCoroutineContext().job
                val sniffCancel =
                    NativeSniffCancelCallback { callerJob.isCancelled }
                val r = nativeCiaProfile(pfd.fd, sniffCancel)
                currentCoroutineContext().ensureActive()
                val profile = r ?: return@use null
                CiaProfile(
                    kind = TitleKind.fromNative(profile.kind),
                    alreadyDecrypted = profile.alreadyDecrypted,
                    isNcsd = profile.isNcsd,
                    container = profile.container,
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
    // for an archive item), handed to nativeProcessNds for its
    // pipe-backed staging: a pipe-backed (non-regular) fd carries
    // no size fstat can read, so the staging leg has no progress
    // denominator unless a known size supplies one -- and native
    // also verifies the streamed byte count against it, failing the
    // staging as a read error when the provider ends early or runs
    // past the size it reported, instead of staging a truncated
    // file under a success verdict. A size that drifted since the
    // pick therefore fails the copy (re-pick the input) where it
    // once silently truncated; a regular file (an extracted archive
    // temp, say) never consults it at all, verifying against its
    // fstat size instead. -1 (or any non-positive value) means
    // unknown: native posts no staging percentage and verifies no
    // count (the staging copy is still capped at the cache volume's
    // measured free space). Re-querying the provider here, per item,
    // would only repeat the pick's query -- and answer nothing at
    // all for a file:// archive temp no provider serves.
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
        // The caller-known input size for native's pipe staging
        // (see processNds): the batch service passes its item's
        // inputSizeBytes, -1 when no size is known.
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
    // the input cannot be opened at all (the failure logged).
    // A caller cancellation throws CancellationException, before
    // and during the native walk alike: the walk polls this call's
    // own token (below), never the global g_cancel, so a native
    // error 13 is this caller's cancellation only when its own job
    // is cancelled -- with a live caller job it is returned as the
    // list error, never read as this caller's cancellation.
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
                Log.e("Cia3ds", "listBundle: cannot open input", t)
                return@withContext null
            } ?: run {
                // A provider serving no fd at all (null, no
                // throw) is the same cannot-open, logged the
                // same way preview logs its null fd.
                Log.e("Cia3ds", "listBundle: cannot open input")
                return@withContext null
            }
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
    // the Pack pick's one full list to settle. True and false are
    // settled verdicts; null settles nothing (the input could not
    // be opened or read, the failure logged): a transient provider
    // error must not read as a settled not-a-bundle, or a renamed
    // bundle under a ROM name refuses as that ROM and a VIEW bundle
    // forwards to Decrypt as a non-bundle -- callers fall through
    // to their preview/archive routing on null instead.
    // CancellationException propagates.
    suspend fun isBundlePrefix(input: Uri): Boolean? =
        withContext(Dispatchers.IO) {
            try {
                val prefix = ByteArray(512)
                var read = 0
                val ins = openInputStreamCancellable(appCtx, input)
                if (ins == null) {
                    Log.e("Cia3ds", "bundle prefix probe: cannot open input")
                    return@withContext null
                }
                // Close the tracked stream on cancellation: the
                // read loop below has no poll of its own, so a
                // stalled SAF pipe would wedge it past Stop. The
                // open above is cancellable the same way
                // (openInputStreamCancellable): a cancel while the
                // provider's open itself is blocked lands there. The
                // close hangs off a bare child job of this
                // coroutine's job, never the job itself: a
                // completion handler on the job itself fires only
                // once that job completes -- after the blocked
                // read it is meant to break -- while the child is
                // cancelled (and completes) the moment its parent
                // is, which is what breaks the read. The
                // IOException the close breaks the read with is
                // re-checked in the catch below, so a cancel
                // still surfaces as CancellationException.
                val cancelJob = currentCoroutineContext()[Job]?.let { Job(it) }
                val cancelClose = cancelJob?.invokeOnCompletion {
                    runCatching { ins.close() }
                }
                try {
                    ins.use { ins ->
                        while (read < prefix.size) {
                            val n = ins.read(prefix, read, prefix.size - read)
                            if (n <= 0) break
                            read += n
                        }
                    }
                } finally {
                    cancelClose?.dispose()
                    cancelJob?.cancel()
                }
                read == prefix.size && nativeIsBundlePrefix(prefix)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                Log.e("Cia3ds", "bundle prefix probe failed", t)
                null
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
    // of this -- and across the cancel-handler latch in the finally
    // below: dispose() alone cannot prove the handler will never
    // run (it is already selected on the canceller thread, merely
    // preempted before nativeCancel()), so the finally cancels the
    // child and awaits the handler's own completion latch under
    // NonCancellable before the unlock; no late handler can then
    // land inside the next job's native call and abort it. The
    // handler's nativeCancel on a normally-finished job only sets
    // the flag the next entry clears under this same mutex. This
    // is the one runner core: the runNative overloads below differ
    // only in how their input/output fds are opened (and, for a
    // borrowed fd on either side, whether the core closes it).
    private suspend fun runNativeJob(
        output: Uri?,
        errorLabel: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
        // Opens the input fds, inside the NonCancellable IO block;
        // null is the same cannot-open-input failure every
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
        // The log generation live at this call's start, stamped on
        // the native log callback's file lines below: a callback
        // from a job unwinding after a newer job claimed the log
        // (its start bumped the generation) drops its lines
        // instead of splicing them into the new job's saved log.
        val logGeneration = LogStream.currentJobGeneration()
        // Wait for any finishing native job before entering native.
        // Waiting is cancellable (a cancel here never reaches
        // native); the isCancelled checks below still cover a
        // cancel landing after the lock is taken.
        nativeJobMutex.lock()
        try {
            val callerJob = currentCoroutineContext().job
            val cancelJob = Job(callerJob)
            // Latch the handler: completing it only after
            // nativeCancel() has run lets the finally below wait
            // until no late handler can still set the flag.
            val handlerDone = CompletableDeferred<Unit>()
            val cancelHandle = cancelJob.invokeOnCompletion {
                try {
                    runCatching { nativeCancel() }
                } finally {
                    handlerDone.complete(Unit)
                }
            }
            try {
                return withContext(NonCancellable + Dispatchers.IO) {
                    val cr = appCtx.contentResolver
                    // Both opens inside one try/finally, as at the
                    // ndsInfo and preview call sites:
                    // openFileDescriptor throws (deleted/revoked
                    // file, ejected volume) rather than returning
                    // null, so an output open that throws must
                    // still close the input fds -- and reads as
                    // the cannot-open-output failure, not a raw
                    // exception escaping the job. Opened fds close in reverse
                    // order (output first, then inputs) in the
                    // finally, after the shielded native call has
                    // returned.
                    val owned = openInputs()
                        ?: return@withContext DecryptResult.Failure(appCtx.getString(R.string.error_open_input))
                    var outPfd: ParcelFileDescriptor? = borrowedOutput
                    var result: DecryptResult? = null
                    var outCloseFailure: Throwable? = null
                    try {
                        if (outPfd == null) {
                            outPfd = runCatching {
                                cr.openFileDescriptor(output!!, "rwt")
                            }.getOrNull()
                                ?: return@withContext DecryptResult.Failure(appCtx.getString(R.string.error_open_output))
                        }
                        try {
                            val pcb = NativeProgressCallback { pct, msg -> progressEmit(pct, msg) }
                            val lcb = NativeLogCallback { line ->
                                LogStream.append(line, logGeneration)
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
                            result = mapResult(rc)
                        } catch (t: Throwable) {
                            Log.e("Cia3ds", errorLabel, t)
                            result = DecryptResult.Failure(t.message ?: appCtx.getString(R.string.error_unknown_native))
                        }
                    } finally {
                        // Output first, then inputs in reverse --
                        // and borrowed fds on either side (a
                        // closeInputs=false input, the borrowed
                        // output) never: their owner closes them.
                        // The output close is checked, like the
                        // bundle closes in DecryptionService: a
                        // provider close that fails flushing
                        // (delayed ENOSPC at SAF/FUSE close) must not
                        // leave Success over a possibly incomplete
                        // file, so the failure is kept for the
                        // downgrade below.
                        if (borrowedOutput == null) {
                            outCloseFailure = outPfd?.let {
                                runCatching { it.close() }.exceptionOrNull()
                            }
                        }
                        if (closeInputs) {
                            owned.asReversed().forEach { runCatching { it.close() } }
                        }
                    }
                    val settled = result!!
                    if (outCloseFailure != null) {
                        Log.e("Cia3ds", errorLabel, outCloseFailure)
                        if (settled is DecryptResult.Success
                            || settled is DecryptResult.AlreadyDecrypted) {
                            return@withContext DecryptResult.Failure(
                                outCloseFailure.message
                                    ?: appCtx.getString(R.string.error_unknown_native))
                        }
                    }
                    settled
                }
            } finally {
                // Cancel first, then await the handler latch, and
                // only then dispose: dispose() before the handler
                // runs would leave the latch uncompleted (and a
                // selected-but-preempted handler still free to set
                // the flag inside the next job). NonCancellable so
                // this job's own cancellation cannot short-circuit
                // the wait; the outer finally unlocks after it.
                cancelJob.cancel()
                withContext(NonCancellable) { handlerDone.await() }
                cancelHandle.dispose()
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

    // The tri-state result of Cia3ds.preview: a settled 3DS preview,
    // a settled not-3DS verdict, or a sniff that failed to settle
    // either way (seed-db setup, open or native failure). A failure
    // is explicit, never folded into the settled not-a-3DS verdict
    // (the ndsInfo shape): the single and multi-pick preview caches
    // settle only the two settled arms, so a folded failure would
    // read as fetched forever for that selection, and the Pack
    // tab folds both Not3ds and Failed to its fall-through. Callers
    // must re-sniff or surface Failed -- never treat it as Not3ds.
    // Cancellation still propagates: the per-call sniff token below
    // carries this call's job cancellation into the native sniff
    // walk and icon run, and the isCancelled recheck after it throws
    // instead of returning a preview for a caller already gone.
    suspend fun preview(input: Uri): PreviewSniffResult = withContext(Dispatchers.IO) {
        try {
            ensureSeedDb()
            currentCoroutineContext().ensureActive()
            val tmpDir = appCtx.cacheDir.resolve("cia3ds-preview")
                .apply { mkdirs() }.absolutePath
            val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                ?: run {
                    Log.e("Cia3ds", "preview: cannot open input")
                    return@withContext PreviewSniffResult.Failed("cannot open input")
                }
            pfd.use {
                // The job collecting this preview: its cancellation
                // is what the seed callback below polls between CDN
                // attempts (see decrypt's callback for the same
                // wiring) and what the sniff token polls during the
                // native sniff walk and icon run.
                val callerJob = currentCoroutineContext().job
                val fetcher = SeedFetcher(appCtx)
                val scb = NativeSeedFetcherCallback { tid ->
                    try {
                        runBlocking {
                            fetcher.fetch(
                                tid,
                                log = {},
                                isCancelled = { callerJob.isCancelled },
                            )
                        }
                    } catch (e: CancellationException) {
                        null
                    }
                }
                // The preview's own token polls the caller job,
                // never g_cancel (the ndsInfo pattern): it bounds
                // the sniff walk and skips the icon run without
                // poisoning a job queued behind it, and a stale
                // g_cancel cannot skip this preview either.
                val sniffCancel = NativeSniffCancelCallback { callerJob.isCancelled }
                val r = nativePreview(
                    it.fd, seedDbFile().absolutePath, tmpDir, scb, sniffCancel,
                )
                if (callerJob.isCancelled) {
                    throw CancellationException()
                }
                r ?: return@use PreviewSniffResult.Not3ds
                // A missing or failed icon never fails the preview
                // itself: the metadata above is the verdict.
                val icon = r.iconRgba?.takeIf { bytes -> bytes.size == 48 * 48 * 4 }?.let { bytes ->
                    runCatching {
                        Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply {
                            copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
                        }
                    }.getOrNull()
                }
                PreviewSniffResult.Preview(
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
                )
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.e("Cia3ds", "preview failed", t)
            PreviewSniffResult.Failed(t.message ?: "3DS preview failed")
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
            // exists for -- the sibling writeCachedSeed in
            // SeedFetcher throws on rename failure for the same
            // reason), the staging file is dropped, and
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
        // The sniffed container ("cia"/"ncsd"), carried whole like
        // PreviewResult's: the no-op decision reads it so a bare
        // NCCH can never settle as a same-container skip.
        @JvmField var container: String = ""
    }

    class NdsInfoResult {
        @JvmField var text: String = ""
        @JvmField var icon: IntArray? = null
        // Set by the native side when the sniff itself failed (as
        // opposed to settling "not NDS", which returns null).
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
    // The sniffed container ("cia"/"ncsd"/"ncch", empty when a
    // caller built the profile without one): a bare NCCH is
    // refused by the decrypt pipeline, so it must never read as a
    // same-container no-op on isNcsd alone (see OutputFormat.isNoOp
    // and alreadyDecryptedNoOp).
    val container: String = "",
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

fun interface NativeSeedFetcherCallback {
    fun onFetch(titleIdHex: String): ByteArray?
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

// The tri-state result of Cia3ds.preview, the 3DS twin of
// NdsSniffResult below: a settled preview, a settled not-3DS
// verdict, or a sniff that failed to settle either way. Callers
// cache the settled two and must re-sniff or surface Failed --
// never treat it as Not3ds.
sealed interface PreviewSniffResult {
    data class Preview(val preview: GamePreview) : PreviewSniffResult
    data object Not3ds : PreviewSniffResult
    data class Failed(val reason: String) : PreviewSniffResult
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
        // A bare NCCH is refused by the decrypt pipeline (native
        // rc 12), however NoCrypto it reads: it is never a
        // same-container no-op, whatever format was asked for.
        // Deciding isNoOp from isNcsd alone read a decrypted NCCH
        // to .cia as same-container and skipped it with no output.
        if (p.container == "ncch") {
            false
        } else {
            format.isNoOp(p.isNcsd, p.kind, p.alreadyDecrypted)
        }
    } ?: false
    NdsVerdict.Unknown -> false
}
