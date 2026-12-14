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
import io.github.cia3ds.R
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.openInputStreamCancellable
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
        inputSizeHint: Long,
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

    private val nativeJobMutex = Mutex()

    private suspend fun decrypt(
        input: Uri,
        output: Uri? = null,
        outputPfd: ParcelFileDescriptor? = null,
        format: OutputFormat,
        originalName: String,
        inputSizeBytes: Long = -1L,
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
                inputSizeBytes,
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

    fun isTwlCia(prefix: ByteArray): Int = nativeIsTwlCia(prefix)

    fun isNdsRomPrefix(prefix: ByteArray): Boolean = nativeIsNdsRomPrefix(prefix)

    fun ndsTileInfo(header: ByteArray, banner: ByteArray?): NdsInfo? {
        val result = nativeNdsTileInfo(header, banner)
            ?: return null
        if (result.failed) return null
        val info = NdsInfo.fromNative(result.text) ?: return null
        val icon = result.icon?.takeIf { it.size == 32 * 32 }?.let { px ->
            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                setPixels(px, 0, 32, 0, 0, 32, 32)
            }
        }
        return info.copy(icon = icon)
    }

    fun ciaTileInfo(prefix: ByteArray): GamePreview? {
        val r = nativeCiaTileInfo(prefix) ?: return null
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

    suspend fun ndsInfo(input: Uri): NdsSniffResult = withContext(Dispatchers.IO) {
        try {
            val tmpDir = appCtx.cacheDir.resolve("cia3ds-work").apply { mkdirs() }
            val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                ?: return@withContext NdsSniffResult.Failed("cannot open input")
            pfd.use { pfd ->
                val callerJob = currentCoroutineContext().job
                nativeJobMutex.lock()
                try {
                    nativeClearCancel()
                    if (callerJob.isCancelled) {
                        throw CancellationException()
                    }
                } finally {
                    nativeJobMutex.unlock()
                }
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

    suspend fun ciaProfile(input: Uri): CiaProfile? = withContext(Dispatchers.IO) {
        try {
            currentCoroutineContext().ensureActive()
            val pfd = appCtx.contentResolver.openFileDescriptor(input, "r")
                ?: return@withContext null
            pfd.use { pfd ->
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
            null
        }
    }

    private suspend fun processNds(
        input: Uri,
        output: Uri,
        ops: Int,
        originalName: String,
        inputSizeBytes: Long = -1L,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit = {},
    ): DecryptResult {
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
                    inputSizeBytes,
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
        inputSizeBytes: Long = -1L,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        processNds(input, output, ops, originalName, inputSizeBytes, progressEmit, logEmit)
    }

    suspend fun listBundle(input: Uri): BundleList? {
        val callerJob = currentCoroutineContext().job
        val listed = withContext(Dispatchers.IO) {
            val pfd = try {
                appCtx.contentResolver.openFileDescriptor(input, "r")
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                return@withContext null
            } ?: return@withContext null
            pfd.use { opened ->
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
                        r == null -> BundleList(emptyList(), 34)
                        r.error == 13 && callerJob.isCancelled ->
                            throw CancellationException()
                        r.error != 0 -> BundleList(emptyList(), r.error)
                        else -> {
                            val names = r.names!!
                            val sizes = r.sizes!!
                            val offsets = r.offsets!!
                            val titleIds = r.titleIds!!
                            val kinds = r.kinds!!
                            val versions = r.versions!!
                            val containers = r.containers!!
                            val decrypted = r.decrypted!!
                            val isTwls = r.isTwls!!
                            BundleList(
                                names.indices.map { i ->
                                    BundleEntry(
                                        name = names[i],
                                        size = sizes[i],
                                        offset = offsets[i],
                                        titleId = titleIds[i],
                                        kind = TitleKind.fromNative(kinds[i]),
                                        version = versions[i],
                                        alreadyDecrypted = decrypted[i],
                                        isTwl = isTwls[i],
                                        container = containers[i],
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
                currentCoroutineContext().ensureActive()
                Log.e("Cia3ds", "bundle prefix probe failed", t)
                null
            }
        }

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
            openInputs = {
                val pfd = when (val src = part.source) {
                    is PackPartSource.UriSource -> runCatching {
                        appCtx.contentResolver.openFileDescriptor(src.uri, "r")
                    }.getOrNull()
                    is PackPartSource.FileSource -> runCatching {
                        ParcelFileDescriptor.open(
                            src.file,
                            ParcelFileDescriptor.MODE_READ_ONLY,
                        )
                    }.getOrNull()
                }
                pfd?.let { listOf(it) }
            },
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

    fun unpackEntryAsFlow(
        bundle: ParcelFileDescriptor,
        offset: Long,
        size: Long,
        output: Uri,
    ): Flow<DecryptUpdate> = engineFlow { progressEmit, logEmit ->
        runNativeJob(
            output = output,
            errorLabel = "Native unpack threw",
            progressEmit = progressEmit,
            logEmit = logEmit,
            openInputs = { listOf(bundle) },
            closeInputs = false,
            nativeCall = { inFds, outFd, pcb, lcb ->
                nativeUnpackEntry(inFds[0], outFd, offset, size, pcb, lcb)
            },
            mapResult = { rc -> bundleResult(rc) },
        )
    }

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

    private fun flattenKeys(candidates: List<ByteArray>): ByteArray {
        val out = ByteArray(candidates.size * 16)
        candidates.forEachIndexed { i, key ->
            if (key.size == 16) key.copyInto(out, i * 16)
        }
        return out
    }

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

    fun wiiuUnwrapTicketKey(
        encryptedTitleKey: ByteArray,
        titleId: ByteArray,
    ): ByteArray? = try {
        nativeWiiuUnwrapTicketKey(encryptedTitleKey, titleId)
    } catch (e: Throwable) {
        null
    }

    suspend fun wiiuProbeFolder(
        title: WiiuFolderTitle,
        candidates: List<ByteArray>,
        titleIds: LongArray,
    ): WiiuProbe =
        withContext(Dispatchers.IO) {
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

    private suspend fun runNativeJob(
        output: Uri?,
        errorLabel: String,
        progressEmit: (Int, String) -> Unit,
        logEmit: (String) -> Unit,
        openInputs: () -> List<ParcelFileDescriptor>?,
        closeInputs: Boolean = true,
        borrowedOutput: ParcelFileDescriptor? = null,
        nativeCall: (IntArray, Int, NativeProgressCallback, NativeLogCallback) -> Int,
        mapResult: (Int) -> DecryptResult,
    ): DecryptResult {
        nativeJobMutex.lock()
        try {
            val callerJob = currentCoroutineContext().job
            val cancelJob = Job(callerJob)
            val cancelHandle = cancelJob.invokeOnCompletion {
                runCatching { nativeCancel() }
            }
            try {
                return withContext(NonCancellable + Dispatchers.IO) {
                    val cr = appCtx.contentResolver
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
                                LogStream.append(line)
                                logEmit(line)
                            }
                            nativeClearCancel()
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
                        if (borrowedOutput == null) {
                            outCloseFailure = outPfd?.let {
                                runCatching { it.close() }.exceptionOrNull()
                            }
                        }
                        if (closeInputs) {
                            owned.forEach { runCatching { it.close() } }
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
                cancelJob.cancel()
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

    private fun engineFlow(
        call: suspend (progressEmit: (Int, String) -> Unit, logEmit: (String) -> Unit) -> DecryptResult,
    ): Flow<DecryptUpdate> = callbackFlow {
        var meta = DecryptMetadata()
        val result = call(
            { pct, msg -> trySend(DecryptUpdate.Progress(pct, msg)) },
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
                val callerJob = currentCoroutineContext().job
                val sniffCancel = NativeSniffCancelCallback { callerJob.isCancelled }
                val r = nativePreview(
                    it.fd, seedDbFile().absolutePath, tmpDir, sniffCancel,
                )
                if (callerJob.isCancelled) {
                    throw CancellationException()
                }
                r ?: return@use PreviewSniffResult.Not3ds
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

    private fun seedDbFile(): File =
        appCtx.noBackupFilesDir.resolve("seeddb.bin")

    private fun ensureSeedDb() {
        synchronized(seedDbLock) {
            val target = seedDbFile()
            val asset = appCtx.assets.open(SEEDDB_ASSET).use { it.readBytes() }
            if (target.exists() && target.length() == asset.size.toLong()) return
            target.writeBytes(asset)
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
        @JvmField var container: String = ""
        @JvmField var ncchVersion: Int = 0
        @JvmField var contentSize: Long = 0
    }

    class CiaProfileResult {
        @JvmField var kind: String = ""
        @JvmField var alreadyDecrypted: Boolean = false
        @JvmField var isNcsd: Boolean = false
        @JvmField var container: String = ""
    }

    class NdsInfoResult {
        @JvmField var text: String = ""
        @JvmField var icon: IntArray? = null
        @JvmField var failed: Boolean = false
    }

    class WiiuProbeResult {
        @JvmField var text: String = ""
        @JvmField var icon: ByteArray? = null
        @JvmField var failed: Boolean = false
    }

    class BundleListResult {
        @JvmField var error: Int = 0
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
        private val seedDbLock = Any()

        fun version(): String = "cia3ds ${BuildConfig.VERSION_NAME} (ctrtool+makerom+ndstool)"

        const val NDS_OP_SECURE_DECRYPT = 1
        const val NDS_OP_MODCRYPT_DECRYPT = 4
        const val NDS_OP_TRIM = 16

        @Volatile private var instance: Cia3ds? = null

        fun get(context: Context): Cia3ds =
            instance ?: synchronized(this) {
                instance ?: Cia3ds(context.applicationContext).also { instance = it }
            }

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
    val isNcsd: Boolean = false,
    val container: String = "",
    val ncchVersion: Int = 0,
    val contentSize: Long = 0,
)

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

data class BundleList(
    val entries: List<BundleEntry>,
    val error: Int,
    val hasMoreThan50: Boolean = false,
)

const val BUNDLE_LIST_NOT_REGULAR_ERROR = 37

sealed interface PackPartSource {
    data class UriSource(val uri: Uri) : PackPartSource
    data class FileSource(val file: File) : PackPartSource
}

data class PackPart(
    val source: PackPartSource,
    val entryName: String,
    val size: Long,
)

data class CiaProfile(
    val kind: TitleKind = TitleKind.Unknown,
    val alreadyDecrypted: Boolean = false,
    val isNcsd: Boolean = false,
    val container: String = "",
)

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
            "unknown" -> Unknown
            "decrypted" -> Decrypted
            "none" -> None
            else -> Unknown
        }
    }
}

sealed interface PreviewSniffResult {
    data class Preview(val preview: GamePreview) : PreviewSniffResult
    data object Not3ds : PreviewSniffResult
    data class Failed(val reason: String) : PreviewSniffResult
}

sealed interface NdsSniffResult {
    data class Nds(val info: NdsInfo) : NdsSniffResult
    data object NotNds : NdsSniffResult
    data class Failed(val reason: String) : NdsSniffResult
}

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
    val isTwlCia: Boolean = false,
    val icon: Bitmap? = null,
) {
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
        if (info.family.isDsi &&
            (info.modcrypt == NdsAreaState.Encrypted ||
                info.modcrypt == NdsAreaState.Decrypted)) {
            ops = ops or Cia3ds.NDS_OP_MODCRYPT_DECRYPT
        }
        if (trimmed) ops = ops or Cia3ds.NDS_OP_TRIM
        return ops
    }

    fun isNoOp(info: NdsInfo, inputExtension: String): Boolean {
        if (info.isTwlCia) return false
        if (!info.alreadyDecrypted || extension != inputExtension) {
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

sealed interface WiiuProbe {
    data class Failed(val reason: String) : WiiuProbe
    data class Parsed(val info: WiiuInfo) : WiiuProbe
}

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

class WiiuFolderAccessException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

interface WiiuFolderAccess {
    fun openContent(contentId: Int): Int

    fun openH3(contentId: Int): Int = -1

    fun contentOffset(contentId: Int): Long = 0L

    fun contentSize(contentId: Int): Long = -1L

    fun h3Offset(contentId: Int): Long = 0L

    fun h3Size(contentId: Int): Long = -1L

    fun fileCount(): Int

    fun filePath(index: Int): String

    fun fileSize(index: Int): Long

    fun openFile(index: Int): Int

    fun fileOffset(index: Int): Long = 0L
}

class WiiuFolderTitle(
    @JvmField val access: WiiuFolderAccess,
    @JvmField val isNus: Boolean,
    @JvmField val tmd: ByteArray?,
    @JvmField val ticket: ByteArray?,
    @JvmField val titleId: Long = 0,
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

class WiiuTreeFolderAccess(
    context: Context,
    treeUri: Uri,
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
            val roots = seededRootChildren
                ?: rootId()?.let { listSafChildren(appCtx, treeUri, it) }
            var failed = roots == null
            if (roots != null) {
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
        if (p.container == "ncch") {
            false
        } else {
            format.isNoOp(p.isNcsd, p.kind, p.alreadyDecrypted)
        }
    } ?: false
    NdsVerdict.Unknown -> false
}
