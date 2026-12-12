package io.github.cia3ds.jni

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import io.github.cia3ds.BuildConfig
import io.github.cia3ds.seed.SeedFetcher
import io.github.cia3ds.util.LogStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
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

    private external fun nativeNdsInfo(inFd: Int, tmpDir: String): NdsInfoResult?

    private external fun nativeIsTwlCia(prefix: ByteArray): Int

    private external fun nativeIsNdsRomPrefix(prefix: ByteArray): Boolean

    private external fun nativeProcessNds(
        inFd: Int,
        outFd: Int,
        tmpDir: String,
        originalName: String,
        ops: Int,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeWiiuProbe(
        inFd: Int,
        candidateKeys: Array<ByteArray>,
        candidateTitleIds: LongArray,
    ): WiiuProbeResult?

    private external fun nativeWiiuProcess(
        inFd: Int,
        outFd: Int,
        op: Int,
        candidateKeys: Array<ByteArray>,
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
        candidateKeys: Array<ByteArray>,
        candidateTitleIds: LongArray,
    ): WiiuProbeResult?

    private external fun nativeWiiuFoldersToWua(
        outFd: Int,
        titles: Array<WiiuFolderTitle>,
        candidateKeys: Array<ByteArray>,
        candidateTitleIds: LongArray,
        progress: NativeProgressCallback?,
        log: NativeLogCallback?,
    ): Int

    private external fun nativeCancel()

    private external fun nativeClearCancel()

    fun cancel() {
        runCatching { nativeCancel() }
    }

    // Serializes native engine jobs and tells the service when one
    // is still finishing (isNativeBusy). Held across the whole
    // native call in runNative, so it is released only after native
    // returns -- unlike the collector job, which a cancel can
    // complete while the NonCancellable producer thread is still
    // inside native. The native side serializes its entry points
    // the same way (g_process_mutex); this mutex is the part the
    // Kotlin/service layer can see.
    private val nativeJobMutex = Mutex()

    val isNativeBusy: Boolean get() = nativeJobMutex.isLocked

    private suspend fun decrypt(
        input: Uri,
        output: Uri,
        format: OutputFormat,
        originalName: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult = runNative(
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
                runBlocking { fetcher.fetch(tid) { line ->
                    LogStream.append(line)
                    logEmit(line)
                } }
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
    // sniffing -- or, for a zip entry, extracting -- the whole file.
    fun isNdsRomPrefix(prefix: ByteArray): Boolean = nativeIsNdsRomPrefix(prefix)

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
                // Drop any stale cancel flag before the native call,
                // under nativeJobMutex and with the isCancelled check
                // after it, exactly as runNative does for jobs: this
                // wrapper bypasses runNative, and nativeNdsInfo's
                // slow paths poll the flag but never clear it (a
                // clear after g_process_mutex would steal a stop
                // pressed for a job queued behind this sniff). Only
                // the clear needs the mutex -- runNative holds it
                // across its own clear and native call, so this
                // clear can never land in between; a stop landing
                // after it is seen by the sniff's polls, which abort
                // the sniff without clearing it away from the job.
                nativeJobMutex.lock()
                try {
                    runCatching { nativeClearCancel() }
                    if (currentCoroutineContext().job.isCancelled) {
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
                val result = nativeNdsInfo(
                    pfd.fd, tmpDir.absolutePath,
                ) ?: return@use NdsSniffResult.NotNds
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

    private suspend fun processNds(
        input: Uri,
        output: Uri,
        ops: Int,
        originalName: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult = runNative(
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

    fun processNdsAsFlow(
        input: Uri,
        output: Uri,
        ops: Int,
        originalName: String,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        processNds(input, output, ops, originalName, progressEmit, logEmit)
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
                    // Drop any stale cancel flag before the native
                    // call, under nativeJobMutex and with the
                    // isCancelled check after it, exactly as ndsInfo
                    // does: nativeWiiuProbe never clears it itself.
                    nativeJobMutex.lock()
                    try {
                        runCatching { nativeClearCancel() }
                        if (currentCoroutineContext().job.isCancelled) {
                            throw CancellationException()
                        }
                    } finally {
                        nativeJobMutex.unlock()
                    }
                    val result = nativeWiiuProbe(
                        pfd.fd,
                        candidates.toTypedArray(),
                        titleIds,
                    ) ?: return@use WiiuProbe.Failed("native Wii U probe failed")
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

    // The one rc -> result mapping for every Wii U native entry
    // point (0 ok, 13 cancelled, 30-35 the process codes of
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
            nativeWiiuProcess(
                inFd,
                outFd,
                op.code,
                candidates.toTypedArray(),
                titleIds,
                pcb,
                lcb,
            )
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
            try {
                nativeJobMutex.lock()
                try {
                    runCatching { nativeClearCancel() }
                    if (currentCoroutineContext().job.isCancelled) {
                        throw CancellationException()
                    }
                } finally {
                    nativeJobMutex.unlock()
                }
                val result = nativeWiiuProbeFolder(
                    title,
                    candidates.toTypedArray(),
                    titleIds,
                ) ?: return@withContext WiiuProbe.Failed("native Wii U folder probe failed")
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
    // folder access -- so this follows runNative's job shape
    // (nativeJobMutex, the cancel job, the flag clear under the
    // lock, NonCancellable IO) around the output fd only.
    private suspend fun processWiiuFolders(
        output: Uri,
        titles: List<WiiuFolderTitle>,
        candidates: List<ByteArray>,
        titleIds: LongArray,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult {
        nativeJobMutex.lock()
        try {
            val callerJob = currentCoroutineContext().job
            val cancelJob = Job(callerJob)
            val cancelHandle = cancelJob.invokeOnCompletion { runCatching { nativeCancel() } }
            try {
                return withContext(NonCancellable + Dispatchers.IO) {
                    val outPfd = runCatching {
                        appCtx.contentResolver.openFileDescriptor(output, "rwt")
                    }.getOrNull()
                        ?: return@withContext DecryptResult.Failure("Cannot open output")
                    outPfd.use { outPfd ->
                        try {
                            val pcb = NativeProgressCallback { pct, msg -> progressEmit(pct, msg) }
                            val lcb = NativeLogCallback { line ->
                                LogStream.append(line)
                                logEmit(line)
                            }
                            runCatching { nativeClearCancel() }
                            val rc = if (callerJob.isCancelled) {
                                13
                            } else {
                                val code = nativeWiiuFoldersToWua(
                                    outPfd.fd,
                                    titles.toTypedArray(),
                                    candidates.toTypedArray(),
                                    titleIds,
                                    pcb,
                                    lcb,
                                )
                                if (callerJob.isCancelled) 13 else code
                            }
                            wiiuResultFor(rc)
                        } catch (t: Throwable) {
                            Log.e("Cia3ds", "Native Wii U folders process threw", t)
                            DecryptResult.Failure(t.message ?: "Unknown native error")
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

    fun wiiuFoldersToWuaAsFlow(
        output: Uri,
        titles: List<WiiuFolderTitle>,
        candidates: List<ByteArray>,
        titleIds: LongArray,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        processWiiuFolders(output, titles, candidates, titleIds, progressEmit, logEmit)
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
    // of this, and isNativeBusy stays true for the service gate
    // throughout.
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
    // in bursts while both collectors do full-state work per update
    // (the service republishes its whole log, the UI recomposes), so
    // callbackFlow's default 64-slot channel could fill and the bare
    // trySend below would silently drop lines -- including a Metadata
    // the finished result is read back from. Fused into the callback
    // channel, UNLIMITED means trySend only fails once collection is
    // already gone, where dropping is the right thing.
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
                val fetcher = SeedFetcher(appCtx)
                val scb = NativeSeedFetcherCallback { tid ->
                    runBlocking { fetcher.fetch(tid) {} }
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
                )
            }
        }.getOrNull()
    }

    // In filesDir, not cacheDir: the system trims cacheDir under low
    // storage (and the user can clear it) without killing the process,
    // which would leave seedDbEnsured set while the file is gone and
    // every native job failing on a missing --seeddb.
    private fun seedDbFile(): File =
        appCtx.filesDir.resolve("seeddb.bin")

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
    // filesDir home cannot prevent (storage surgery, a restore)
    // re-runs the setup instead of handing native a missing path.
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
        }
    }

    class PreviewResult {
        @JvmField var name: String = ""
        @JvmField var titleId: String = ""
        @JvmField var kind: String = ""
        @JvmField var version: String = ""
        @JvmField var iconRgba: ByteArray? = null
        @JvmField var alreadyDecrypted: Boolean = false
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
    }
}

data class GamePreview(
    val name: String?,
    val titleId: String,
    val kind: TitleKind,
    val version: String,
    val icon: Bitmap?,
    val alreadyDecrypted: Boolean = false,
)

fun interface NativeProgressCallback {
    fun onProgress(percent: Int, message: String)
}

fun interface NativeLogCallback {
    fun onLine(line: String)
}

fun interface NativeSeedFetcherCallback {
    fun onFetch(titleIdHex: String): ByteArray?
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
    ThreeDs("3ds", true),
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
// zip index and batch items: Unknown until a classification has
// settled it, then Nds or NotNds. A prefix classification (a zip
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
            // provisional "none" defaults, not findings, so report
            // them unknown instead of a real "no secure area".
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

// The disc image's container (native "container=wud|wux"); Unknown
// when the probe found no disc image. Folder probes report
// "nus"/"folder" here as Unknown for now: the native string stays
// available verbatim in WiiuInfo.containerRaw, and the enum gains
// its folder values together with the DecryptScreen branches that
// consume them (that exhaustive `when` lives with the folder UI).
enum class WiiuContainer {
    Wud,
    Wux,
    Unknown;

    companion object {
        fun fromNative(s: String?): WiiuContainer = when (s) {
            "wud" -> Wud
            "wux" -> Wux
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
    val publisher: String = "",
    val dataBytes: Long = 0,
    val fileCount: Int = 0,
)

data class WiiuInfo(
    val container: WiiuContainer = WiiuContainer.Unknown,
    // The native container string verbatim ("wud", "wux", "nus" or
    // "folder"; "" when none): folder probes read "nus"/"folder"
    // here until WiiuContainer grows those values with their UI
    // branches.
    val containerRaw: String = "",
    val fileSize: Long = 0,
    val imageSize: Long = 0,
    val sectorSize: Int = 0,
    val productCode: String = "",
    val regionHint: String = "",
    val state: WiiuProbeState = WiiuProbeState.Unknown,
    val discKeyIndex: Int = -1,
    val partitions: List<String> = emptyList(),
    val titles: List<WiiuTitle> = emptyList(),
    val dataBytes: Long = 0,
    // Raw bytes of the first GM title's meta/iconTex.tga (tier 2
    // only); decoding it is the caller's job.
    val iconBytes: ByteArray? = null,
) {
    val isWiiu: Boolean
        get() = container != WiiuContainer.Unknown ||
            containerRaw == "nus" || containerRaw == "folder"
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
                    publisher = kv["title.$i.publisher"] ?: "",
                    dataBytes = kv["title.$i.dataBytes"]?.toLongOrNull() ?: 0,
                    fileCount = kv["title.$i.fileCount"]?.toIntOrNull() ?: 0,
                )
                i++
            }
            return WiiuInfo(
                container = WiiuContainer.fromNative(kv["container"]),
                containerRaw = kv["container"] ?: "",
                fileSize = kv["fileSize"]?.toLongOrNull() ?: 0,
                imageSize = kv["imageSize"]?.toLongOrNull() ?: 0,
                sectorSize = kv["sectorSize"]?.toIntOrNull() ?: 0,
                productCode = kv["productCode"] ?: "",
                regionHint = kv["regionHint"] ?: "",
                state = WiiuProbeState.fromNative(state),
                discKeyIndex = kv["discKeyIndex"]?.toIntOrNull() ?: -1,
                partitions = kv["partitions"]
                    ?.split(',')?.filter { it.isNotEmpty() } ?: emptyList(),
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
        return container == other.container && containerRaw == other.containerRaw &&
            fileSize == other.fileSize &&
            imageSize == other.imageSize && sectorSize == other.sectorSize &&
            productCode == other.productCode && regionHint == other.regionHint &&
            state == other.state && discKeyIndex == other.discKeyIndex &&
            partitions == other.partitions && titles == other.titles &&
            dataBytes == other.dataBytes &&
            (iconBytes?.contentEquals(other.iconBytes) ?: (other.iconBytes == null))
    }

    override fun hashCode(): Int {
        var r = container.hashCode()
        r = 31 * r + containerRaw.hashCode()
        r = 31 * r + fileSize.hashCode()
        r = 31 * r + imageSize.hashCode()
        r = 31 * r + sectorSize
        r = 31 * r + productCode.hashCode()
        r = 31 * r + regionHint.hashCode()
        r = 31 * r + state.hashCode()
        r = 31 * r + discKeyIndex
        r = 31 * r + partitions.hashCode()
        r = 31 * r + titles.hashCode()
        r = 31 * r + dataBytes.hashCode()
        r = 31 * r + (iconBytes?.contentHashCode() ?: 0)
        return r
    }
}

/* One title folder's files, as the native folder engine reaches
 * them (RESEARCH.md 10.4). Native calls these methods on its job
 * thread, one file open at a time, and closes every fd returned
 * here after use: openers must be thread-safe, must not keep the
 * returned fd, and report failure as -1 (never by throwing). For
 * a NUS folder only openContent is used; for an installed folder
 * the file list (fileCount/filePath/fileSize/openFile) is
 * enumerated once up front by native, in index order. */
interface WiiuFolderAccess {
    /* Open one content's `<contentId>.app` (the 8-hex-digit
     * content ID from the TMD, as the Int of its bits), detached
     * fd or -1. */
    fun openContent(contentId: Int): Int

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
    @JvmField val version: Int = 0,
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
            version: Int = 0,
        ): WiiuFolderTitle =
            WiiuFolderTitle(access, false, null, null, titleId, version, dirs)
    }
}

/* WiiuFolderAccess over a SAF tree the user picked as one title
 * folder. Root children are listed once (name -> document id,
 * case-insensitive, because dumpers disagree on hex case); the
 * installed enumeration walks code/ content/ meta/ with one
 * DocumentsContract child query per directory (never
 * DocumentFile.listFiles, which queries per property). All
 * listing runs lazily on the calling (native job) thread and is
 * cached for the life of this access object. */
class WiiuTreeFolderAccess(context: Context, treeUri: Uri) : WiiuFolderAccess {
    private val appCtx = context.applicationContext
    private val treeUri = treeUri

    private data class Child(val name: String, val id: String, val isDir: Boolean, val size: Long)

    private data class PlainEntry(val path: String, val id: String, val size: Long)

    private val lock = Any()
    private var rootByLowerName: Map<String, String>? = null
    private var plainEntries: List<PlainEntry>? = null
    private var plainDirs: List<String> = emptyList()

    private fun rootId(): String? =
        runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()

    private fun children(parentId: String): List<Child> {
        val childrenUri =
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        return try {
            appCtx.contentResolver.query(childrenUri, projection, null, null, null)
                ?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(projection[0])
                    val nameCol = cursor.getColumnIndexOrThrow(projection[1])
                    val mimeCol = cursor.getColumnIndexOrThrow(projection[2])
                    val sizeCol = cursor.getColumnIndexOrThrow(projection[3])
                    val out = mutableListOf<Child>()
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameCol) ?: continue
                        val id = cursor.getString(idCol) ?: continue
                        val isDir =
                            cursor.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR
                        val size = if (cursor.isNull(sizeCol)) -1L else cursor.getLong(sizeCol)
                        out += Child(name, id, isDir, size)
                    }
                    out
                } ?: emptyList()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            emptyList()
        }
    }

    private fun ensureRootMap(): Map<String, String> {
        rootByLowerName?.let { return it }
        return synchronized(lock) {
            rootByLowerName?.let { return@synchronized it }
            val root = rootId()
            val map = if (root == null) {
                emptyMap()
            } else {
                children(root).associate { it.name.lowercase(Locale.ROOT) to it.id }
            }
            rootByLowerName = map
            map
        }
    }

    private fun openDocument(docId: String): Int = try {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val pfd = appCtx.contentResolver.openFileDescriptor(docUri, "r")
        pfd?.detachFd() ?: -1
    } catch (t: Throwable) {
        -1
    }

    override fun openContent(contentId: Int): Int {
        val map = ensureRootMap()
        val lower = "%08x".format(Locale.ROOT, contentId)
        val upper = "%08X".format(Locale.ROOT, contentId)
        val docId = map[lower] ?: map[upper.lowercase(Locale.ROOT)]
            ?: return -1
        return openDocument(docId)
    }

    private fun ensurePlain() {
        if (plainEntries != null) return
        synchronized(lock) {
            if (plainEntries != null) return@synchronized
            val root = rootId()
            val files = mutableListOf<PlainEntry>()
            val dirs = mutableListOf<String>()
            if (root != null) {
                fun walk(dirId: String, rel: String) {
                    dirs += rel
                    for (child in children(dirId)) {
                        val childRel = "$rel/${child.name}"
                        if (child.isDir) {
                            walk(child.id, childRel)
                        } else {
                            files += PlainEntry(childRel, child.id, child.size)
                        }
                    }
                }
                for (child in children(root)) {
                    val lower = child.name.lowercase(Locale.ROOT)
                    if (child.isDir && (lower == "code" || lower == "content" || lower == "meta")) {
                        walk(child.id, child.name)
                    }
                }
            }
            files.sortBy { it.path }
            plainDirs = dirs
            plainEntries = files
        }
    }

    /* The relative directories under code/ content/ meta/
     * (including empty ones), for WiiuFolderTitle.plain. Listing
     * runs on the calling thread; call off the main thread. */
    fun dirs(): Array<String> {
        ensurePlain()
        return plainDirs.toTypedArray()
    }

    override fun fileCount(): Int {
        ensurePlain()
        return plainEntries?.size ?: 0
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
        val entry = plainEntries?.getOrNull(index) ?: return -1
        return openDocument(entry.id)
    }
}
