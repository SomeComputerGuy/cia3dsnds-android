package io.github.cia3ds.jni

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import io.github.cia3ds.BuildConfig
import io.github.cia3ds.seed.SeedFetcher
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.inputExtensionOf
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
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
        seedFetcher: NativeSeedFetcherCallback?,
    ): Int

    private external fun nativePreview(
        inFd: Int,
        seedDbPath: String,
        tmpDir: String,
        seedFetcher: NativeSeedFetcherCallback?,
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

    private suspend fun decrypt(
        input: Uri,
        output: Uri,
        format: OutputFormat,
        originalName: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult {
        // The job collecting this decrypt's flow: its cancellation
        // is what the seed callback below polls between CDN
        // attempts (see there).
        val callerJob = currentCoroutineContext().job
        return runNative(
            input = input,
            output = output,
            errorLabel = "Native decrypt threw",
            progressEmit = progressEmit,
            logEmit = logEmit,
            nativeCall = { inFd, outFd, pcb, lcb ->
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
                                    LogStream.append(line)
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
                    pcb,
                    lcb,
                    scb,
                )
            },
        ) { rc ->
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
    }

    fun decryptAsFlow(
        input: Uri,
        output: Uri,
        format: OutputFormat,
        originalName: String,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        decrypt(input, output, format, originalName, progressEmit, logEmit)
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
                ?: return@withContext null
            pfd.use { pfd ->
                val r = nativeCiaProfile(pfd.fd) ?: return@use null
                CiaProfile(
                    kind = TitleKind.fromNative(r.kind),
                    alreadyDecrypted = r.alreadyDecrypted,
                    isNcsd = r.isNcsd,
                )
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            null
        }
    }

    // The provider-reported size of a picked input, handed to
    // nativeProcessNds as its pipe-staging progress hint: a
    // pipe-backed (non-regular) fd carries no size fstat can read,
    // so the staging leg has no denominator unless the provider's
    // OpenableColumns.SIZE supplies one. -1 when the provider
    // reports no size (or the query fails): native then posts no
    // staging percentage at all instead of inventing movement for a
    // stream of unknown length. A hint only -- native never checks
    // the streamed byte count against it, so a provider whose size
    // drifted cannot fail a good copy. Callers run this on IO.
    private fun inputSizeHint(input: Uri): Long {
        val queried = try {
            appCtx.contentResolver.query(
                input, arrayOf(OpenableColumns.SIZE), null, null, null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                    cursor.getLong(index)
                } else {
                    -1L
                }
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            null
        }
        return queried?.takeIf { it > 0 } ?: -1L
    }

    private suspend fun processNds(
        input: Uri,
        output: Uri,
        ops: Int,
        originalName: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult {
        val sizeHint = inputSizeHint(input)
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
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        processNds(input, output, ops, originalName, progressEmit, logEmit)
    }

    // Runs one blocking native job on an IO thread. Cancelling the
    // caller must still reach native, which polls the cancel flag
    // nativeCancel sets between steps and then returns 13: a bare
    // child job has no body to wait for, so it completes the moment
    // the caller is cancelled and its completion handler fires while
    // native is still running (registered before the NonCancellable
    // shield below takes over, which the caller job's cancellation
    // would otherwise not reach). The shield keeps this thread inside
    // nativeCall until it returns, so the finally closes the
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
    // of this.
    private suspend fun runNative(
        input: Uri,
        output: Uri,
        errorLabel: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
        nativeCall: (Int, Int, NativeProgressCallback, NativeLogCallback) -> Int,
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
                    // Both opens inside nested use, as at the ndsInfo
                    // and preview call sites: openFileDescriptor
                    // throws (deleted/revoked file, ejected volume)
                    // rather than returning null, so an output open
                    // that throws must still close the input fd --
                    // and reads as "Cannot open output", not a raw
                    // exception escaping the job.
                    val inPfd = runCatching { cr.openFileDescriptor(input, "r") }.getOrNull()
                        ?: return@withContext DecryptResult.Failure("Cannot open input")
                    inPfd.use { inPfd ->
                        val outPfd = runCatching { cr.openFileDescriptor(output, "rwt") }.getOrNull()
                            ?: return@withContext DecryptResult.Failure("Cannot open output")
                        outPfd.use { outPfd ->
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
                                val rc = if (callerJob.isCancelled) {
                                    13
                                } else {
                                    val code = nativeCall(inPfd.fd, outPfd.fd, pcb, lcb)
                                    if (callerJob.isCancelled) 13 else code
                                }
                                mapResult(rc)
                            } catch (t: Throwable) {
                                Log.e("Cia3ds", errorLabel, t)
                                DecryptResult.Failure(t.message ?: "Unknown native error")
                            }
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

    suspend fun preview(input: Uri): GamePreview? = withContext(Dispatchers.IO) {
        runCatching {
            ensureSeedDb()
            val tmpDir = appCtx.cacheDir.resolve("cia3ds-preview")
                .apply { mkdirs() }.absolutePath
            val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                ?: return@runCatching null
            pfd.use {
                // The job collecting this preview: its cancellation
                // is what the seed callback below polls between CDN
                // attempts (see decrypt's callback for the same wiring).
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
                val r = nativePreview(it.fd, seedDbFile().absolutePath, tmpDir, scb)
                    ?: return@use null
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
                )
            }
        }.getOrNull()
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
                return
            }
            val tmp = File(target.parentFile, SEEDDB_TMP_NAME)
            tmp.writeBytes(asset)
            if (!tmp.renameTo(target)) {
                // Rename is atomic on this filesystem; only if it
                // refuses do we fall back to copying in place,
                // still under the lock, and drop the staging file.
                runCatching { tmp.copyTo(target, overwrite = true) }
                runCatching { tmp.delete() }
            }
            seedDbEnsured = true
            // Take back the pre-move home: seeddb.bin used to live
            // in filesDir, where cloud backup / device transfer
            // would carry this vendored data appliance-to-appliance
            // for as long as the stale copy sat there. The copy in
            // noBackupFilesDir above is the one native reads.
            runCatching { appCtx.filesDir.resolve(SEEDDB_ASSET).delete() }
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

fun interface NativeSeedFetcherCallback {
    fun onFetch(titleIdHex: String): ByteArray?
}

// Polled by nativeNdsInfo's slow paths between chunks: the sniff's
// own token polls the caller job's cancellation, never g_cancel.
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
    // Every area the sniff can judge is already decrypted (or has
    // no area to decrypt) and at least one area actually is
    // decrypted: the secure area is decrypted or absent, and a
    // DSi family's modcrypt areas are decrypted or absent. An
    // unknown anywhere applicable is no finding of decrypted, and
    // a ROM with no decryptable area at all (homebrew) does not
    // count either.
    val alreadyDecrypted: Boolean
        get() = (secure == NdsAreaState.Decrypted || secure == NdsAreaState.None) &&
            (!family.isDsi || modcrypt == NdsAreaState.Decrypted ||
                modcrypt == NdsAreaState.None) &&
            (secure == NdsAreaState.Decrypted || modcrypt == NdsAreaState.Decrypted)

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
            // likewise had no modcrypt detect run -- its areas are
            // not in the file -- so its modcrypt is unknown too,
            // never the checked "none".
            val truncated = kv["truncated"] == "1"
            val dsiAreaMissing = kv["dsi_area_missing"] == "1"
            return NdsInfo(
                family = family,
                title = kv["title"] ?: "",
                gamecode = kv["gamecode"] ?: "",
                maker = kv["maker"] ?: "",
                bannerTitle = kv["banner_title"] ?: "",
                secure = if (truncated) NdsAreaState.Unknown
                    else NdsAreaState.fromNative(kv["secure"] ?: ""),
                modcrypt = if (truncated || dsiAreaMissing) NdsAreaState.Unknown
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
        // Encrypted only: an unknown state cannot be verified from
        // the header digests, so its areas must not be toggled.
        if (info.family.isDsi && info.modcrypt == NdsAreaState.Encrypted) {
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
        format.isNoOp(p.isNcsd, p.kind, p.alreadyDecrypted)
    } ?: false
    NdsVerdict.Unknown -> false
}
