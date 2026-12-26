package io.github.cia3ds.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.IBinder
import android.os.PowerManager
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.R
import io.github.cia3ds.jni.ActualFormat
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.CiaProfile
import io.github.cia3ds.jni.CiaProfileAttempt
import io.github.cia3ds.jni.DecryptMetadata
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.DecryptUpdate
import io.github.cia3ds.jni.NdsInfo
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.PackPart
import io.github.cia3ds.jni.PackPartSource
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.WiiuBundleSource
import io.github.cia3ds.jni.WiiuFileFolderAccess
import io.github.cia3ds.jni.WiiuFolderAccess
import io.github.cia3ds.jni.WiiuFolderTitle
import io.github.cia3ds.jni.WiiuOp
import io.github.cia3ds.jni.WiiuProbe
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.alreadyDecryptedNoOp
import io.github.cia3ds.ui.MainActivity
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.util.ARCHIVE_TMP_DIR_NAME
import io.github.cia3ds.util.ArchiveExtract
import io.github.cia3ds.util.ArchiveKind
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.WiiuInputKind
import io.github.cia3ds.util.wiiuInputLine
import io.github.cia3ds.util.wiiuInputLineMulti
import io.github.cia3ds.util.wiiuOutputName
import io.github.cia3ds.util.wiiuInputKindForName
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.SpaceVolumes
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.sweepArchiveTmpDir
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.extractArchiveEntryToTemp
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.inputNeedsStaging
import io.github.cia3ds.util.isNoSpaceError
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.sanitiseUnpackFileName
import io.github.cia3ds.util.spaceChargeBytes
import io.github.cia3ds.util.spaceFlagsForVerdict
import io.github.cia3ds.util.takeUtf8Bytes
import io.github.cia3ds.util.wiiuChargedDestBytes
import io.github.cia3ds.util.WiiuFolderKind
import io.github.cia3ds.util.ArchiveScan
import io.github.cia3ds.util.buildWiiuFolderTitlePrep
import io.github.cia3ds.util.WiiuFolderPrep
import io.github.cia3ds.util.wiiuSpaceDestBytes
import io.github.cia3ds.util.scanArchive
import io.github.cia3ds.util.stageWiiuArchiveTitle
import io.github.cia3ds.util.WiiuZipFolderAccess
import io.github.cia3ds.util.readWiiuArchiveRootBytes
import io.github.cia3ds.util.wiiuArchiveRelPath
import io.github.cia3ds.util.wiiuZipOffsetsFor
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DecryptionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var batchJob: Job? = null
    @Volatile private var packJob: Job? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var cancelReason: CancelReason = CancelReason.User
    @Volatile private var stopping = false

    private val stoppingLock = Any()

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        serviceOwner = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancel()
            if (batchJob == null && packJob == null && !hasActiveJob()) {
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        if (batchJob == null && packJob == null && !hasActiveJob()) {
            try {
                startForegroundCompat(1, 0, 0)
                stopForegroundCompat()
                stopSelf(startId)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "startForeground on start failed", e)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, type: Int) {
        super.onTimeout(startId, type)
        android.util.Log.w(TAG, "dataSync time limit reached; cancelling job")
        cancel(CancelReason.ForegroundTimeLimit)
        stopForegroundCompat()
        stopSelf(startId)
    }

    inner class LocalBinder : android.os.Binder() {
        val service: DecryptionService get() = this@DecryptionService
    }

    private val _state = MutableStateFlow<BatchState>(BatchState.Idle)
    val state: StateFlow<BatchState> = _state.asStateFlow()

    private val _packState = MutableStateFlow<PackState>(PackState.Idle)
    val packState: StateFlow<PackState> = _packState.asStateFlow()

    private fun claimJobLog(): Any {
        val token = Any()
        synchronized(jobLogLock) { jobLogOwner = token }
        return token
    }

    private fun startJobLog(header: List<String>, token: Any?) {
        synchronized(jobLogLock) {
            if (token == null || jobLogOwner === token) {
                LogStream.start(this, header)
            }
        }
    }

    private fun stopJobLog(token: Any?) {
        synchronized(jobLogLock) {
            if (token == null || jobLogOwner === token) {
                LogStream.stop()
            }
        }
    }

    private fun appendJobLogToken(token: Any?, line: String) {
        synchronized(jobLogLock) {
            if (token == null || jobLogOwner === token) {
                LogStream.append(line)
            }
        }
    }

    private fun claimActiveJob(): Any? =
        synchronized(activeJobLock) {
            if (activeJobToken != null) {
                null
            } else {
                Any().also { activeJobToken = it }
            }
        }

    private fun releaseActiveJob(token: Any?) {
        val drained: List<() -> Unit> = synchronized(activeJobLock) {
            if (activeJobToken === token) {
                activeJobToken = null
                deferredGrantReleases.toList().also {
                    deferredGrantReleases.clear()
                }
            } else {
                emptyList()
            }
        }
        if (drained.isNotEmpty()) {
            Handler(Looper.getMainLooper()).post {
                drained.forEach { runCatching { it() } }
            }
        }
    }

    fun startBatch(
        items: List<BatchItem>,
        format: OutputFormat,
        ndsFormat: NdsOutputFormat = NdsOutputFormat.Nds,
        isBatch: Boolean,
        ignoreLowSpace: Boolean = false,
    ): BatchStart {
        val fallbackLine: (BatchResult) -> List<String> = { r ->
            if (r.result !is DecryptResult.Success) {
                emptyList()
            } else {
                buildList {
                    if (r.metadata.actualFormat == ActualFormat.Cia &&
                        format.useNcsdRebuild
                    ) {
                        add(getString(R.string.single_format_fallback, format.extension))
                    }
                    if (r.metadata.trimFallback) {
                        add(getString(R.string.single_trim_fallback))
                    }
                }
            }
        }
        var batchLogToken: Any? = null
        fun appendJobLog(line: String) = appendJobLogToken(batchLogToken, line)
        fun settleDone(
            results: List<BatchResult>,
            writeLogFile: Boolean = true,
            notify: Boolean = true,
        ) {
            val summary = AppLog.finishSummary(
                results,
                { ok, skipped, failed ->
                    getString(R.string.batch_done_summary, ok, skipped, failed)
                },
                fallbackLine,
                ::alreadyDecryptedWord,
                ::cancelledWord,
            )
            if (writeLogFile) {
                summary.forEach { appendJobLog(it) }
                stopJobLog(batchLogToken)
            }
            _state.value = BatchState.Done(results, format, ndsFormat, isBatch)
            stopForegroundIfOwner()
            if (notify) postDoneNotification(results)
            stopSelfIfOwner()
        }
        if (batchJob != null || packJob != null) {
            return BatchStart.Busy
        }
        val activeJob = claimActiveJob() ?: return BatchStart.Busy
        var lock: PowerManager.WakeLock? = null
        fun failStart(t: Throwable): BatchStart {
            try {
                if (t is CancellationException) throw t
                val msg = getString(R.string.error_service_start_failed)
                val failedResults = items.map {
                    BatchResult(it.displayName, DecryptResult.Failure(msg))
                }
                try {
                    settleDone(
                        failedResults,
                        writeLogFile = false, notify = false,
                    )
                } catch (s: Throwable) {
                    android.util.Log.e(TAG, "settling a failed start failed", s)
                }
                return BatchStart.StartFailed
            } finally {
                lock?.let { held ->
                    runCatching { if (held.isHeld) held.release() }
                    if (wakeLock === held) wakeLock = null
                }
                releaseActiveJob(activeJob)
            }
        }
        try {
            startForegroundCompat(items.size, 0, 0)
        } catch (e: Throwable) {
            android.util.Log.e(TAG, "startForeground failed", e)
            return failStart(e)
        }
        val completedCount = AtomicInteger(0)
        try {
            stopping = false
            cancelReason = CancelReason.User
            val newLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:batch")
            newLock.setReferenceCounted(false)
            newLock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = newLock
            lock = newLock
            _state.value = BatchState.Running(
                0, items.size, "",
                requestedFormat = format,
                requestedNdsFormat = ndsFormat,
                isBatch = isBatch,
            )
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "job start failed", t)
            return failStart(t)
        }
        val heldLock = lock!!
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val thisJob = coroutineContext[Job]!!
            val stagedSession = items.firstNotNullOfOrNull { item ->
                (item.source as? BatchSource.ArchiveEntry)?.session
            }
            var pendingStagedBytes = 0L
            val engine = try {
                Cia3ds.get(this@DecryptionService)
            } catch (t: Throwable) {
                if (!thisJob.isActive) {
                    throw CancellationException()
                }
                android.util.Log.e(TAG, "Cia3ds.get failed", t)
                val failure = DecryptResult.Failure(t.message ?: getString(R.string.error_engine_load_failed))
                val failedResults = items.map { BatchResult(it.displayName, failure) }
                val header = SessionInfo.header()
                val errLine = "ERR: failed to load native engine: ${t.message}"
                AppLog.append(errLine)
                startJobLog(header, batchLogToken)
                items.forEach { deleteOutput(it, logToken = batchLogToken) }
                appendJobLog(errLine)
                settleDone(failedResults)
                stagedSession?.close()
                return@launch
            }
            val tmpRoot = cacheDir.resolve(ARCHIVE_TMP_DIR_NAME).apply { mkdirs() }
            sweepArchiveTmpDir(this@DecryptionService)
            val results = mutableListOf<BatchResult>()
            val createdOutputUris = mutableMapOf<Int, Uri>()
            val partOutputNames = mutableMapOf<Int, String>()
            var failed = 0
            val header = SessionInfo.header()
            startJobLog(header, batchLogToken)
            appendJobLog("== batch start: ${items.size} item(s) ==")
            var spaceVolumes: SpaceVolumes? = null
            var spaceVolumesRefreshedForItem = -1
            try {
                items.forEachIndexed { index, item ->
                    ensureActive()
                    appendJobLog("")
                    appendJobLog("== ${index + 1}/${items.size} ${item.displayName} ==")
                    AppLog.beginItem(index, items.size, item.displayName)
                    fun addLog(line: String) {
                        AppLog.append(line)
                    }
                    var currentPercent = 0
                    var currentStatus = ""
                    var lastNotifiedOverall = 0
                    var currentMetadata = DecryptMetadata()
                    fun publish() {
                        if (!thisJob.isActive) return
                        _state.value = BatchState.Running(
                            index = index,
                            total = items.size,
                            currentName = item.displayName,
                            currentPercent = currentPercent,
                            currentMetadata = currentMetadata,
                            statusMessage = currentStatus,
                            requestedFormat = format,
                            requestedNdsFormat = ndsFormat,
                            isBatch = isBatch,
                            stopping = stopping,
                        )
                    }
                    publish()
                    updateNotification(items.size, index, failed)

                    fun lowSpaceFailure(needed: Long, available: Long): DecryptResult {
                        val err = spacePreflightLogLine("failed", item.inputSizeBytes, needed, available)
                        android.util.Log.e(TAG, err)
                        addLog("ERR: $err")
                        appendJobLog("ERR: $err")
                        publish()
                        return DecryptResult.Failure(
                            getString(
                                R.string.space_low_error,
                                io.github.cia3ds.util.formatBytes(item.inputSizeBytes),
                                io.github.cia3ds.util.formatBytes(needed),
                                io.github.cia3ds.util.formatBytes(available),
                            )
                        )
                    }

                    suspend fun spaceCharge(
                        verdict: NdsVerdict,
                        needsStaging: suspend () -> Boolean = { false },
                        zipTemp: Boolean = false,
                        stagedArchiveBytes: Long = 0L,
                    ): Pair<Long, Long> {
                        val (isNds, isTwlCia) = spaceFlagsForVerdict(verdict, item.isCia)
                        return spaceChargeBytes(
                            item.inputSizeBytes,
                            isNds = isNds,
                            isTwlCia = isTwlCia,
                            needsStaging = if (!isNds && !isTwlCia) needsStaging() else false,
                            zipTemp = zipTemp,
                            stagedArchiveBytes = stagedArchiveBytes,
                        )
                    }

                    suspend fun checkSpace(cacheNeededBytes: Long, destNeededBytes: Long): SpaceCheckResult {
                        var volumes = spaceVolumes
                        val outUri = createdOutputUris[index] ?: item.output
                        if (volumes == null) {
                            volumes = resolveSpaceVolumes(
                                this@DecryptionService,
                                outUri,
                            )
                            spaceVolumes = volumes
                            spaceVolumesRefreshedForItem = index
                        } else if (outUri != null && spaceVolumesRefreshedForItem != index) {
                            volumes = volumes.refreshed(outUri)
                            spaceVolumes = volumes
                            spaceVolumesRefreshedForItem = index
                        }
                        return volumes.checkFreeSpace(cacheNeededBytes, destNeededBytes)
                    }

                    suspend fun wiiuSpaceGate(destBytes: Long): DecryptResult? {
                        if (ignoreLowSpace) {
                            val msg = "space preflight skipped: user continued past the low-space warning"
                            android.util.Log.w(TAG, msg)
                            addLog(msg)
                            appendJobLog(msg)
                            return null
                        }
                        if (destBytes < 0L) {
                            return lowSpaceFailure(0L, 0L)
                        }
                        val space = checkSpace(0L, destBytes)
                        (space as? SpaceCheckResult.Low)?.let { low ->
                            return lowSpaceFailure(low.needed, low.available)
                        }
                        when (space) {
                            is SpaceCheckResult.Ok -> {
                                val msg = spacePreflightLogLine(
                                    "ok", item.inputSizeBytes, space.needed, space.available,
                                )
                                android.util.Log.i(TAG, msg)
                                addLog(msg)
                                appendJobLog(msg)
                            }
                            SpaceCheckResult.Unknown -> {
                                val msg =
                                    "space preflight unknown: inputBytes=${item.inputSizeBytes}"
                                android.util.Log.w(TAG, msg)
                                addLog(msg)
                                appendJobLog(msg)
                            }
                            is SpaceCheckResult.Low -> Unit
                        }
                        return null
                    }

                    var tempFile: java.io.File? = null

                    suspend fun collectEngineUpdates(
                        updates: Flow<DecryptUpdate>,
                        sniffedInfo: NdsInfo?,
                        profile: CiaProfile?,
                    ): DecryptResult {
                        var result: DecryptResult? = null
                        updates.collect { upd ->
                            when (upd) {
                                is DecryptUpdate.Progress -> {
                                    val changed = upd.percent != currentPercent ||
                                        (upd.message.isNotEmpty() && upd.message != currentStatus)
                                    currentPercent = upd.percent
                                    if (upd.message.isNotEmpty()) currentStatus = upd.message
                                    if (changed) publish()
                                    val overallPercent =
                                        (index * 100 + upd.percent.coerceIn(0, 100)) / items.size
                                    if (overallPercent != lastNotifiedOverall) {
                                        lastNotifiedOverall = overallPercent
                                        updateNotification(items.size, index, failed, upd.percent)
                                    }
                                }
                                is DecryptUpdate.Log -> {
                                    addLog(upd.line)
                                }
                                is DecryptUpdate.Metadata -> {
                                    currentMetadata = upd.metadata
                                    publish()
                                }
                                is DecryptUpdate.Finished -> result = upd.result
                            }
                        }
                        if (result is DecryptResult.Success &&
                            (sniffedInfo?.alreadyDecrypted == true ||
                                profile?.alreadyDecrypted == true ||
                                currentMetadata.alreadyDecrypted)
                        ) {
                            if (sniffedInfo != null || profile != null) {
                                currentMetadata =
                                    currentMetadata.copy(alreadyDecrypted = true)
                            }
                            val ext = if (sniffedInfo != null) {
                                ndsFormat.extension
                            } else if (currentMetadata.actualFormat == ActualFormat.Cia) {
                                "cia"
                            } else {
                                format.extension
                            }
                            val line = getString(R.string.already_decrypted_converted, ext)
                            addLog(line)
                            appendJobLog(line)
                            publish()
                        }
                        return result ?: DecryptResult.Failure(
                            getString(R.string.error_engine_no_result)
                        )
                    }

                    var tempSession: StagedArchiveSession? = null
                    suspend fun runItem(): DecryptResult {
                        fun alreadyDecryptedSkip(): DecryptResult {
                            val line = getString(R.string.error_already_decrypted)
                            addLog(line)
                            appendJobLog(line)
                            publish()
                            return DecryptResult.AlreadyDecrypted
                        }
                        item.prepFailure?.let { failure ->
                            val line = "ERR: ${failure.message}"
                            addLog(line)
                            appendJobLog(line)
                            publish()
                            return failure
                        }
                        if (item.output == null && item.outputName == null) {
                            return alreadyDecryptedSkip()
                        }
                        val inputName = item.inputName.ifEmpty { item.displayName }
                        val carriedAttempt = item.ciaProfile
                        var profileTried = carriedAttempt is CiaProfileAttempt.Settled
                        var settledProfile: CiaProfile? =
                            (carriedAttempt as? CiaProfileAttempt.Settled)?.profile
                        val directUri = (item.source as? BatchSource.Direct)?.uri
                        if (!profileTried && directUri != null &&
                            item.verdict == NdsVerdict.NotNds
                        ) {
                            settledProfile = engine.ciaProfile(directUri)
                            profileTried = true
                            ensureActive()
                        }
                        if (alreadyDecryptedNoOp(
                                item.verdict, inputName, format, ndsFormat,
                                settledProfile,
                            )
                        ) {
                            return alreadyDecryptedSkip()
                        }
                        val outputUri = item.output ?: createDeferredItemOutput(item, batchLogToken)
                            ?.let { (uri, isPart) ->
                                createdOutputUris[index] = uri
                                if (isPart) {
                                    partOutputNames[index] = item.outputName!!
                                }
                                uri
                            }
                            ?: run {
                                val err = getString(
                                    R.string.error_create_output, item.displayName,
                                )
                                android.util.Log.e(TAG, err)
                                addLog("ERR: $err")
                                appendJobLog("ERR: $err")
                                publish()
                                return DecryptResult.Failure(err)
                            }
                        val inputUri: Uri = when (val src = item.source) {
                            is BatchSource.Direct -> src.uri
                            is BatchSource.Folder -> src.treeUri
                            is BatchSource.ArchiveEntry -> {
                                pendingStagedBytes = maxOf(
                                    pendingStagedBytes,
                                    item.stagedArchiveBytes,
                                )
                                val stagedCharge =
                                    if (src.session.stagedBytesFor(src.archiveUri) > 0L) {
                                        0L
                                    } else {
                                        pendingStagedBytes
                                    }
                                val (preExtractCacheBytes, preExtractDestBytes) =
                                    spaceCharge(item.verdict, zipTemp = true, stagedArchiveBytes = stagedCharge)
                                val preExtractLow = if (ignoreLowSpace) {
                                    null
                                } else {
                                    checkSpace(
                                        preExtractCacheBytes,
                                        preExtractDestBytes,
                                    ) as? SpaceCheckResult.Low
                                }
                                if (preExtractLow != null) {
                                    return lowSpaceFailure(
                                        preExtractLow.needed,
                                        preExtractLow.available,
                                    )
                                }
                                currentStatus = getString(R.string.status_extracting_archive)
                                val extractingLine = getString(
                                    R.string.status_extracting_entry, src.entryName,
                                )
                                addLog(extractingLine)
                                appendJobLog(extractingLine)
                                publish()
                                val extracted = extractArchiveEntryToTemp(
                                    this@DecryptionService, src.archiveUri, src.archiveName,
                                    src.entryIndex, src.entryName, item.inputSizeBytes, tmpRoot,
                                    kind = src.kind, session = src.session,
                                )
                                if (src.session.stagedBytesFor(src.archiveUri) > 0L) {
                                    pendingStagedBytes = 0L
                                }
                                if (extracted is ArchiveExtract.Extracted) {
                                    tempFile = extracted.file
                                    tempSession = src.session
                                }
                                ensureActive()
                                if (extracted is ArchiveExtract.Refused) {
                                    val msg = archiveRefusalText(
                                        this@DecryptionService, extracted.reason,
                                        extracted.neededBytes, extracted.limitBytes,
                                    )
                                    val err = "archive extract refused for ${src.entryName}: $msg"
                                    android.util.Log.e(TAG, err)
                                    addLog("ERR: $err")
                                    appendJobLog("ERR: $err")
                                    publish()
                                    return DecryptResult.Failure(msg)
                                }
                                val tmp = (extracted as ArchiveExtract.Extracted).file
                                spaceVolumes = spaceVolumes?.refreshedCache()
                                Uri.fromFile(tmp)
                            }
                        }
                        val folderSource = item.source as? BatchSource.Folder
                        val wiiuOp = item.wiiuOp
                        if (folderSource != null || wiiuOp != null) {
                            return try {
                                val flow = if (folderSource != null) {
                                    val kind = folderSource.kind
                                        ?: return DecryptResult.Failure(
                                            getString(R.string.wiiu_folder_not_title),
                                        )
                                    val prep = withContext(Dispatchers.IO) {
                                        buildWiiuFolderTitlePrep(
                                            this@DecryptionService, folderSource.treeUri, kind,
                                        )
                                    }
                                    val titlePrep = when (prep) {
                                        is WiiuFolderPrep.Title -> prep
                                        WiiuFolderPrep.Failed -> return DecryptResult.Failure(
                                            getString(R.string.wiiu_folder_probe_failed),
                                        )
                                        WiiuFolderPrep.NotTitle,
                                        WiiuFolderPrep.SeveralTitles ->
                                            return DecryptResult.Failure(
                                                getString(R.string.wiiu_folder_not_title),
                                            )
                                    }
                                    val chargedDestBytes = wiiuChargedDestBytes(
                                        maxOf(
                                            item.wiiuOutputBytes,
                                            wiiuSpaceDestBytes(
                                                wiiuOp ?: WiiuOp.Wua, titlePrep.sizeBytes, 0L,
                                                fileCount = titlePrep.fileCount,
                                            ),
                                        ),
                                        item.inputSizeBytes,
                                    )
                                    val destBytes = if (chargedDestBytes == 0L &&
                                        titlePrep.sizeBytes < 0L
                                    ) {
                                        -1L
                                    } else {
                                        chargedDestBytes
                                    }
                                    wiiuSpaceGate(destBytes)?.let { return it }
                                    val candidates = WiiuKeyStore
                                        .get(this@DecryptionService).candidates()
                                    engine.wiiuFoldersAsFlow(
                                        output = outputUri,
                                        op = wiiuOp ?: WiiuOp.Wua,
                                        titles = listOf(titlePrep.title),
                                        candidates = candidates.keys,
                                        titleIds = candidates.titleIds,
                                        inputLabel = wiiuInputLine(
                                            this@DecryptionService,
                                            item.displayName,
                                            if (kind == WiiuFolderKind.Nus) {
                                                WiiuInputKind.NusFolder
                                            } else {
                                                WiiuInputKind.InstalledFolder
                                            },
                                        ),
                                        outputName = wiiuOutputName(
                                            this@DecryptionService, outputUri, item.outputName,
                                        ),
                                    )
                                } else {
                                    val candidates = WiiuKeyStore
                                        .get(this@DecryptionService).candidates()
                                    val probeInfo = (
                                        engine.wiiuProbe(
                                            inputUri, candidates.keys,
                                            candidates.titleIds,
                                        ) as? WiiuProbe.Parsed
                                        )?.info
                                    val probedBytes = probeInfo?.let { info ->
                                        wiiuSpaceDestBytes(
                                            wiiuOp!!, info.dataBytes, info.imageSize,
                                            info.titles.sumOf {
                                                it.fileCount.coerceAtLeast(0)
                                            },
                                        )
                                    } ?: 0L
                                    val chargedDestBytes = wiiuChargedDestBytes(
                                        maxOf(item.wiiuOutputBytes, probedBytes),
                                        item.inputSizeBytes,
                                    )
                                    val destBytes = if (chargedDestBytes == 0L &&
                                        item.inputSizeBytes < 0L
                                    ) {
                                        -1L
                                    } else {
                                        chargedDestBytes
                                    }
                                    wiiuSpaceGate(destBytes)?.let { return it }
                                    engine.wiiuProcessAsFlow(
                                        input = inputUri,
                                        output = outputUri,
                                        op = wiiuOp!!,
                                        candidates = candidates.keys,
                                        titleIds = candidates.titleIds,
                                        inputLabel = wiiuInputLine(
                                            this@DecryptionService,
                                            item.displayName,
                                            when (wiiuOp) {
                                                WiiuOp.Wux -> WiiuInputKind.Wud
                                                WiiuOp.Wud -> WiiuInputKind.Wux
                                                WiiuOp.Wua, WiiuOp.Ciso -> wiiuInputKindForName(
                                                    item.displayName,
                                                )
                                            },
                                        ),
                                        outputName = wiiuOutputName(
                                            this@DecryptionService, outputUri, item.outputName,
                                        ),
                                    )
                                }
                                collectEngineUpdates(flow, null, null)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                DecryptResult.Failure(t.message ?: "crash")
                            }
                        }
                        suspend fun itemNeedsStaging(): Boolean =
                            item.source is BatchSource.Direct &&
                                inputNeedsStaging(this@DecryptionService, inputUri)
                        val preSniffLow = if (!ignoreLowSpace && item.verdict != NdsVerdict.NotNds) {
                            val charge = spaceCharge(
                                item.verdict,
                                needsStaging = { itemNeedsStaging() },
                            )
                            checkSpace(charge.first, charge.second) as? SpaceCheckResult.Low
                        } else {
                            null
                        }
                        val carriedInfo = (item.verdict as? NdsVerdict.Nds)?.info
                        val sniffResult: NdsSniffResult? =
                            if (preSniffLow != null || carriedInfo != null) {
                                null
                            } else if (item.verdict != NdsVerdict.NotNds) {
                                engine.ndsInfo(inputUri)
                            } else {
                                null
                            }
                        ensureActive()
                        val sniffedInfo = carriedInfo ?: (sniffResult as? NdsSniffResult.Nds)?.info
                        val profile = if (profileTried) {
                            settledProfile
                        } else if (sniffedInfo == null &&
                            sniffResult !is NdsSniffResult.Failed
                        ) {
                            engine.ciaProfile(inputUri).also { ensureActive() }
                        } else {
                            null
                        }
                        if (sniffResult !is NdsSniffResult.Failed &&
                            alreadyDecryptedNoOp(
                                if (sniffedInfo != null) {
                                    NdsVerdict.Nds(sniffedInfo)
                                } else {
                                    NdsVerdict.NotNds
                                },
                                inputName, format, ndsFormat, profile,
                            )
                        ) {
                            return alreadyDecryptedSkip()
                        }
                        suspend fun runEngine(): DecryptResult {
                            val updates = if (sniffedInfo != null) {
                                engine.processNdsAsFlow(
                                    input = inputUri,
                                    output = outputUri,
                                    ops = ndsFormat.opsFor(sniffedInfo),
                                    originalName = item.displayName,
                                    inputSizeBytes = item.inputSizeBytes
                                        .takeIf { it > 0 } ?: -1L,
                                )
                            } else {
                                engine.decryptAsFlow(
                                    input = inputUri,
                                    output = outputUri,
                                    format = format,
                                    originalName = item.displayName,
                                    inputSizeBytes = item.inputSizeBytes
                                        .takeIf { it > 0 } ?: -1L,
                                )
                            }
                            return collectEngineUpdates(updates, sniffedInfo, profile)
                        }
                        suspend fun runEngineCancellable(): DecryptResult = try {
                            runEngine()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            DecryptResult.Failure(t.message ?: getString(R.string.error_unexpected))
                        }
                        return if (preSniffLow != null) {
                            lowSpaceFailure(preSniffLow.needed, preSniffLow.available)
                        } else if (sniffResult is NdsSniffResult.Failed) {
                            val err = getString(
                                R.string.error_nds_sniff_failed, sniffResult.reason,
                            )
                            addLog("ERR: $err")
                            appendJobLog("ERR: $err")
                            publish()
                            DecryptResult.Failure(err)
                        } else if (ignoreLowSpace) {
                            val msg = "space preflight skipped: user continued past the low-space warning"
                            android.util.Log.w(TAG, msg)
                            addLog(msg)
                            appendJobLog(msg)
                            runEngineCancellable()
                        } else {
                            val sniffed = spaceCharge(
                                if (sniffedInfo != null) NdsVerdict.Nds(sniffedInfo) else NdsVerdict.NotNds,
                                needsStaging = { itemNeedsStaging() },
                            )
                            when (val space = checkSpace(sniffed.first, sniffed.second)) {
                                is SpaceCheckResult.Low -> lowSpaceFailure(space.needed, space.available)
                                is SpaceCheckResult.Ok -> {
                                    val msg = spacePreflightLogLine("ok", item.inputSizeBytes, space.needed, space.available)
                                    android.util.Log.i(TAG, msg)
                                    addLog(msg)
                                    appendJobLog(msg)
                                    runEngineCancellable()
                                }
                                SpaceCheckResult.Unknown -> {
                                    val msg = "space preflight unknown: inputBytes=${item.inputSizeBytes}"
                                    android.util.Log.w(TAG, msg)
                                    addLog(msg)
                                    appendJobLog(msg)
                                    runEngineCancellable()
                                }
                            }
                        }
                    }
                    var r = try {
                        runItem()
                    } finally {
                        tempFile?.let { f ->
                            tempSession?.dropTempFile(f)
                        }
                    }
                    val partName = partOutputNames[index]
                    if (r is DecryptResult.Success && partName != null) {
                        val partUri = createdOutputUris[index]
                        val renamed = partUri?.let { uri ->
                            runCatching {
                                DocumentsContract.renameDocument(
                                    contentResolver, uri, partName,
                                )
                            }.getOrNull()
                        }
                        if (renamed != null) {
                            createdOutputUris[index] = renamed
                            partOutputNames.remove(index)
                        } else {
                            val err = getString(
                                R.string.error_rename_output, partName,
                            )
                            android.util.Log.e(TAG, err)
                            addLog("ERR: $err")
                            appendJobLog("ERR: $err")
                            publish()
                            r = DecryptResult.Failure(err)
                        }
                    }
                    if (shouldDeleteBatchOutput(r)) {
                        deleteOutput(item, createdOutputUris.remove(index), batchLogToken)
                        partOutputNames.remove(index)
                    }
                    if (r is DecryptResult.Failure) failed += 1
                    results += BatchResult(item.displayName, r, currentMetadata)
                    completedCount.incrementAndGet()
                    appendJobLog("== batch item ${index + 1} result: $r ==")
                    if (r is DecryptResult.Cancelled) throw CancellationException()
                    ensureActive()
                }
                ensureActive()
                settleDone(results.toList())
            } catch (e: CancellationException) {
                unfinishedItems(items, results.size).forEachIndexed { off, it ->
                    deleteOutput(it, createdOutputUris[results.size + off], batchLogToken)
                }
                AppLog.closeSections()
                if (cancelReason == CancelReason.ForegroundTimeLimit) {
                    val limitLine = getString(R.string.error_fg_limit)
                    AppLog.append(limitLine)
                    appendJobLog(limitLine)
                }
                AppLog.append("== batch cancelled ==")
                appendJobLog("== batch cancelled ==")
                stopJobLog(batchLogToken)
                _state.value = BatchState.Cancelled(
                    items.size, isBatch, cancelReason, results.toList(),
                )
                stopForegroundIfOwner()
                throw e
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "batch stopped unexpectedly", t)
                val failure = DecryptResult.Failure(t.message ?: getString(R.string.error_unexpected))
                val cutOff = unfinishedItems(items, results.size)
                cutOff.forEachIndexed { off, it ->
                    deleteOutput(it, createdOutputUris[results.size + off], batchLogToken)
                }
                val finalResults = results.toList() +
                    cutOff.map { BatchResult(it.displayName, failure) }
                AppLog.closeSections()
                val errLine =
                    "ERR: batch stopped unexpectedly: ${t.message ?: getString(R.string.error_unexpected)}"
                AppLog.append(errLine)
                appendJobLog(errLine)
                settleDone(finalResults)
            } finally {
                stagedSession?.close()
                if (batchJob === thisJob) {
                    stopSelfIfOwner()
                    batchJob = null
                }
            }
        }
        batchJob = job
        job.invokeOnCompletion {
            runCatching { if (heldLock.isHeld) heldLock.release() }
            if (wakeLock === heldLock) wakeLock = null
            if (batchJob === job) {
                val backstopStagedSession = items.firstNotNullOfOrNull { item ->
                    (item.source as? BatchSource.ArchiveEntry)?.session
                }
                val running = _state.value as? BatchState.Running
                if (running != null) {
                    cleanupScope.launch {
                        try {
                            withContext(NonCancellable + Dispatchers.IO) {
                                unfinishedItems(items, completedCount.get())
                                    .forEach { deleteOutput(it, logToken = null) }
                            }
                        } finally {
                            backstopStagedSession?.close()
                            _state.value = BatchState.Cancelled(
                                running.total, running.isBatch, cancelReason,
                                emptyList(),
                            )
                            stopForegroundIfOwner()
                            stopSelfIfOwner()
                            if (batchJob === job) batchJob = null
                            releaseActiveJob(activeJob)
                        }
                    }
                } else {
                    backstopStagedSession?.close()
                    batchJob = null
                    releaseActiveJob(activeJob)
                }
            } else {
                releaseActiveJob(activeJob)
            }
        }
        job.start()
        return BatchStart.Started
    }

    fun startPackJob(request: PackJobRequest): BatchStart {
        if (batchJob != null || packJob != null) {
            return BatchStart.Busy
        }
        val activeJob = claimActiveJob() ?: return BatchStart.Busy
        var lock: PowerManager.WakeLock? = null
        fun settleStartFailed() {
            val msg = getString(R.string.error_service_start_failed)
            val failure = DecryptResult.Failure(msg)
            val header = SessionInfo.header()
            AppLog.finishSummary(
                listOf(BatchResult(request.displayName, failure)),
                packSummaryLine(request, request.displayName),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            _packState.value = PackState.Done(failure, request.mode, request.displayName)
            stopSelfIfOwner()
        }
        fun failStart(t: Throwable): BatchStart {
            try {
                try {
                    settleStartFailed()
                } catch (s: Throwable) {
                    android.util.Log.e(TAG, "settling a failed start failed", s)
                }
                return BatchStart.StartFailed
            } finally {
                lock?.let { held ->
                    runCatching { if (held.isHeld) held.release() }
                    if (wakeLock === held) wakeLock = null
                }
                releaseActiveJob(activeJob)
            }
        }
        try {
            startForegroundCompat(1, 0, 0, 0, packRunningTitle(request.mode))
        } catch (e: Throwable) {
            android.util.Log.e(TAG, "startForeground failed", e)
            return failStart(e)
        }
        val packLogToken: Any
        try {
            stopping = false
            cancelReason = CancelReason.User
            lock = acquireWakeLock("pack")
            packLogToken = claimJobLog()
            _packState.value = PackState.Running(0, "", request.mode)
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "job start failed", t)
            return failStart(t)
        }
        val heldLock = lock!!
        fun liveStagedFile(uri: Uri?): File? = uri
            ?.takeIf { it.scheme == "file" }
            ?.path
            ?.let { File(it) }
            ?.takeIf { it.absoluteFile in LivePackPickTemps.liveFiles() }
        val packSessions = request.parts
            .mapNotNull { (it.source as? BatchSource.ArchiveEntry)?.session }
            .plus(request.wiiuParts.mapNotNull { it.archiveSession })
            .distinct()
        val stagedFiles = buildList {
            if (request.platform == PackPlatform.WiiU &&
                request.mode == PackJobMode.Unpack
            ) {
                liveStagedFile(request.bundleUri)?.let { add(it) }
            }
            if (request.mode == PackJobMode.Pack) {
                addAll(request.wiiuParts.mapNotNull { liveStagedFile(it.uri) })
            }
        }.distinct()
        if (request.mode == PackJobMode.Pack) {
            packSessions.forEach { LivePackPickTemps.acquireSession(it) }
        }
        stagedFiles.forEach { LivePackPickTemps.acquire(it) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runPackJob(request, coroutineContext[Job]!!, packLogToken, packSessions)
        }
        packJob = job
        job.invokeOnCompletion {
            stagedFiles.forEach { stagedFile ->
                if (LivePackPickTemps.release(stagedFile)) {
                    runCatching { stagedFile.delete() }
                    LivePackPickTemps.unregister(stagedFile)
                }
            }
            packSessions.forEach { session ->
                if (LivePackPickTemps.releaseSession(session)) {
                    runCatching { session.close() }
                }
            }
            runCatching { if (heldLock.isHeld) heldLock.release() }
            if (wakeLock === heldLock) wakeLock = null
            if (packJob === job) {
                if (_packState.value is PackState.Running) {
                    cleanupScope.launch {
                        try {
                            withContext(NonCancellable + Dispatchers.IO) {
                                if (request.mode == PackJobMode.Pack) {
                                    request.output?.let { deleteDocument(it, null) }
                                }
                            }
                        } finally {
                            packSessions.forEach { it.close() }
                            _packState.value =
                                PackState.Cancelled(request.mode, cancelReason)
                            stopForegroundIfOwner()
                            stopSelfIfOwner()
                            if (packJob === job) packJob = null
                            releaseActiveJob(activeJob)
                        }
                    }
                } else {
                    packSessions.forEach { it.close() }
                    packJob = null
                    releaseActiveJob(activeJob)
                }
            } else {
                releaseActiveJob(activeJob)
            }
        }
        job.start()
        return BatchStart.Started
    }

    private fun alreadyDecryptedWord(): String =
        getString(R.string.already_decrypted)

    private fun cancelledWord(): String =
        getString(R.string.progress_cancelled)

    private fun unpackCount(request: PackJobRequest): Int =
        if (request.platform == PackPlatform.WiiU) {
            request.wiiuUnpackTitles.size
        } else {
            request.unpackEntries.size
        }

    private fun packSummaryLine(
        request: PackJobRequest,
        outputLabel: String,
    ): (Int, Int, Int) -> String = { ok, _, _ ->
        when {
            ok <= 0 -> getString(R.string.progress_failed)
            request.mode == PackJobMode.Pack ->
                getString(R.string.pack_done_name, outputLabel)
            else -> {
                val count = unpackCount(request)
                resources.getQuantityString(
                    R.plurals.pack_unpack_done,
                    count,
                    count,
                )
            }
        }
    }

    private suspend fun runPackJob(
        request: PackJobRequest,
        thisJob: Job,
        logToken: Any,
        jobSessions: List<StagedArchiveSession>,
    ) {
        fun appendJobLog(line: String) = appendJobLogToken(logToken, line)
        val engine = try {
            Cia3ds.get(this@DecryptionService)
        } catch (t: Throwable) {
            if (!thisJob.isActive) {
                throw CancellationException()
            }
            android.util.Log.e(TAG, "Cia3ds.get failed", t)
            val failure = DecryptResult.Failure(t.message ?: getString(R.string.error_engine_load_failed))
            val header = SessionInfo.header()
            AppLog.append("ERR: failed to load native engine: ${t.message}")
            val summary = AppLog.finishSummary(
                listOf(BatchResult(request.displayName, failure)),
                packSummaryLine(request, request.displayName),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            startJobLog(header, logToken)
            appendJobLog("ERR: failed to load native engine: ${t.message}")
            summary.forEach { appendJobLog(it) }
            if (request.mode == PackJobMode.Pack) {
                request.output?.let { deleteDocument(it, logToken) }
            }
            stopJobLog(logToken)
            _packState.value = PackState.Done(
                failure, request.mode, request.displayName,
            )
            stopForegroundIfOwner()
            postPackFailedNotification(request, failure)
            stopSelfIfOwner()
            jobSessions.forEach { it.close() }
            if (packJob === thisJob) packJob = null
            return
        }

        val tmpRoot = cacheDir.resolve(ARCHIVE_TMP_DIR_NAME).apply { mkdirs() }
        val packTmpRoot = cacheDir.resolve("cia3ds-pack-tmp").apply { mkdirs() }
        sweepArchiveTmpDir(this@DecryptionService)
        packTmpRoot.listFiles()?.forEach { file ->
            if (file.absoluteFile in LivePackPickTemps.liveFiles()) return@forEach
            runCatching { file.deleteRecursively() }
        }

        val header = SessionInfo.header()
        startJobLog(header, logToken)
        val startLine = if (request.mode == PackJobMode.Pack) {
            "== bundle start: ${request.displayName} =="
        } else {
            "== unpack start: ${request.displayName} =="
        }
        appendJobLog(startLine)
        AppLog.beginItem(0, 1, request.displayName)

        fun addLog(line: String) {
            AppLog.append(line)
        }

        suspend fun collectFlow(
            flow: kotlinx.coroutines.flow.Flow<DecryptUpdate>,
            onProgress: (Int, String) -> Unit,
        ): Pair<DecryptResult, DecryptMetadata> {
            var result: DecryptResult? = null
            var metadata = DecryptMetadata()
            flow.collect { upd ->
                when (upd) {
                    is DecryptUpdate.Progress -> onProgress(upd.percent, upd.message)
                    is DecryptUpdate.Log -> addLog(upd.line)
                    is DecryptUpdate.Metadata -> metadata = upd.metadata
                    is DecryptUpdate.Finished -> result = upd.result
                }
            }
            return (result
                ?: DecryptResult.Failure(
                    getString(R.string.error_engine_no_result),
                )) to metadata
        }

        val temps = mutableListOf<File>()

        val tempSessions = mutableMapOf<File, StagedArchiveSession>()

        fun trackTemp(file: File) {
            temps += file
            LivePackPickTemps.register(file)
        }

        fun untrackTemp(file: File) {
            temps -= file
            LivePackPickTemps.unregister(file)
        }

        fun deleteTempChecked(file: File): Boolean {
            val session = tempSessions.remove(file)
            val deleted = if (session != null) {
                session.dropTempFile(file)
            } else {
                runCatching { file.delete() }.getOrNull() == true ||
                    !file.exists()
            }
            return deleted
        }
        var bundleOutPfd: ParcelFileDescriptor? = null
        fun closeBundleOut(): Boolean {
            val pfd = bundleOutPfd
            bundleOutPfd = null
            if (pfd == null) return true
            return runCatching { pfd.close() }.isSuccess
        }
        val completedUnpackNames = mutableListOf<String>()
        var currentUnpackUri: Uri? = null

        fun logKeptFiles() {
            for (name in completedUnpackNames) {
                val keptLine = getString(R.string.pack_unpack_kept_file, name)
                addLog(keptLine)
                appendJobLog(keptLine)
            }
        }

        var lastPercent = -1
        var lastStatus = ""
        var lastNotifiedPercent = -1
        fun publishPack(percent: Int, status: String) {
            if (!thisJob.isActive) return
            val pct = percent.coerceIn(0, 100)
            if (pct == lastPercent && status == lastStatus) return
            lastPercent = pct
            lastStatus = status
            synchronized(stoppingLock) {
                _packState.value = PackState.Running(pct, status, request.mode, stopping)
            }
            if (pct != lastNotifiedPercent) {
                lastNotifiedPercent = pct
                updateNotification(1, 0, 0, pct, packRunningTitle(request.mode))
            }
        }

        fun publishCancelled() {
            if (request.mode == PackJobMode.Pack) {
                closeBundleOut()
                request.output?.let { deleteDocument(it, logToken) }
            } else {
                currentUnpackUri?.let { deleteDocument(it, logToken) }
            }
            AppLog.closeSections()
            if (request.mode == PackJobMode.Unpack) {
                logKeptFiles()
            }
            if (cancelReason == CancelReason.ForegroundTimeLimit) {
                val limitLine = getString(R.string.error_fg_limit)
                AppLog.append(limitLine)
                appendJobLog(limitLine)
            }
            val line = if (request.mode == PackJobMode.Pack) {
                "== bundle cancelled =="
            } else {
                "== unpack cancelled =="
            }
            AppLog.append(line)
            appendJobLog(line)
            temps.forEach { deleteTempChecked(it) }
            stopJobLog(logToken)
            _packState.value = PackState.Cancelled(
                request.mode, cancelReason, completedUnpackNames.size,
            )
            stopForegroundIfOwner()
        }

        var settled = false
        fun settleFailure(result: DecryptResult) {
            if (settled) return
            settled = true
            if (!thisJob.isActive) {
                publishCancelled()
                return
            }
            if (request.mode == PackJobMode.Pack) {
                closeBundleOut()
                request.output?.let { deleteDocument(it, logToken) }
            } else {
                currentUnpackUri?.let { deleteDocument(it, logToken) }
                currentUnpackUri = null
                AppLog.closeSections()
                logKeptFiles()
            }
            val summary = AppLog.finishSummary(
                listOf(BatchResult(request.displayName, result)),
                packSummaryLine(request, request.displayName),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            summary.forEach { appendJobLog(it) }
            temps.forEach { deleteTempChecked(it) }
            stopJobLog(logToken)
            _packState.value = PackState.Done(
                result, request.mode, request.displayName,
                completedUnpackNames.size,
            )
            stopForegroundIfOwner()
            postPackFailedNotification(request, result)
        }

        fun settleSuccess(outputLabel: String) {
            if (settled) return
            if (!thisJob.isActive) {
                settled = true
                publishCancelled()
                return
            }
            if (request.mode == PackJobMode.Pack && !closeBundleOut()) {
                settleFailure(
                    DecryptResult.Failure(getString(R.string.pack_error_close_output))
                )
                return
            }
            settled = true
            val summary = AppLog.finishSummary(
                listOf(BatchResult(request.displayName, DecryptResult.Success)),
                packSummaryLine(request, outputLabel),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            summary.forEach { appendJobLog(it) }
            temps.forEach { deleteTempChecked(it) }
            stopJobLog(logToken)
            _packState.value = PackState.Done(
                DecryptResult.Success, request.mode, outputLabel,
                if (request.mode == PackJobMode.Unpack) {
                    completedUnpackNames.size
                } else {
                    0
                },
            )
            stopForegroundIfOwner()
            postPackDoneNotification(request, outputLabel)
        }

        try {
            if (request.platform == PackPlatform.WiiU &&
                request.mode == PackJobMode.Pack) {
                val output = request.output
                    ?: throw IllegalStateException("bundle job without output")
                val (cacheBytes, destBytes) =
                    wiiuPackSpaceCharges(request.wiiuParts)
                val volumes = resolveSpaceVolumes(this@DecryptionService, output)
                val spaceCheck = volumes.checkFreeSpace(
                    cacheBytes, destBytes.coerceAtLeast(0L),
                )
                if (!request.ignoreLowSpace &&
                    (spaceCheck is SpaceCheckResult.Low || destBytes < 0L)
                ) {
                    val low = spaceCheck as? SpaceCheckResult.Low
                    val neededBytes = low?.needed ?: destBytes
                    val availableBytes = low?.available ?: 0L
                    val err = "space preflight failed: " +
                        "neededBytes=$neededBytes availableBytes=$availableBytes"
                    android.util.Log.e(TAG, err)
                    addLog("ERR: $err")
                    appendJobLog("ERR: $err")
                    settleFailure(
                        DecryptResult.Failure(
                            getString(
                                R.string.pack_space_low_error,
                                formatBytes(neededBytes),
                                formatBytes(availableBytes),
                            ),
                        ),
                    )
                    return
                }
                val heldPfds = mutableListOf<android.os.ParcelFileDescriptor>()
                val stagedDirs = mutableListOf<File>()
                val stageSessions = mutableListOf<StagedArchiveSession>()
                stageSessions.addAll(
                    request.wiiuParts.mapNotNull { it.archiveSession }.distinct(),
                )
                fun readStagedSmall(dir: File, lowerName: String): ByteArray? =
                    try {
                        val f = dir.listFiles()?.firstOrNull {
                            it.isFile &&
                                it.name.lowercase(java.util.Locale.ROOT) == lowerName
                        }
                        if (f != null && f.length() in 1..1024 * 1024) {
                            f.readBytes()
                        } else {
                            null
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                suspend fun stageArchivedTitle(
                    part: WiiuPackPart,
                ): Pair<WiiuFolderTitle?, String?> {
                    val archiveUri = part.uri ?: return null to null
                    val archiveName = withContext(Dispatchers.IO) {
                        DocumentFile.fromSingleUri(this@DecryptionService, archiveUri)?.name
                    } ?: part.displayName
                    val session = part.archiveSession ?: StagedArchiveSession()
                    if (session !in stageSessions) stageSessions += session
                    val entries = when (
                        val scan = scanArchive(
                            this@DecryptionService, archiveUri, archiveName, session,
                        )
                    ) {
                        is ArchiveScan.Refused -> return null to archiveRefusalText(
                            this@DecryptionService, scan.reason,
                            scan.neededBytes, scan.limitBytes,
                        )
                        is ArchiveScan.Entries -> scan.entries
                    }
                    val dir = File(packTmpRoot, "wiiu-${UUID.randomUUID()}")
                        .apply { mkdirs() }
                    stagedDirs += dir
                    val zipOffsets = wiiuZipOffsetsFor(
                        this@DecryptionService, archiveUri, session, entries,
                        archiveName,
                    )
                    val compressedRels = if (zipOffsets != null) {
                        entries
                            .filter { !it.stored }
                            .mapNotNullTo(HashSet()) {
                                wiiuArchiveRelPath(it.name, part.archivePrefix)
                            }
                    } else {
                        null
                    }
                    val staged = stageWiiuArchiveTitle(
                        this@DecryptionService, archiveUri, archiveName,
                        session, entries, part.archivePrefix, dir,
                    ) { rel -> compressedRels?.contains(rel) ?: true }
                    if (staged is ArchiveExtract.Refused) {
                        return null to archiveRefusalText(
                            this@DecryptionService, staged.reason,
                            staged.neededBytes, staged.limitBytes,
                        )
                    }
                    val access: WiiuFolderAccess
                    val plainDirs: () -> Array<String>
                    val hasTmd: Boolean
                    val readRoot: suspend (String) -> ByteArray?
                    if (zipOffsets != null) {
                        val zipAccess = WiiuZipFolderAccess(
                            this@DecryptionService, archiveUri, session,
                            entries, part.archivePrefix, dir, zipOffsets,
                        )
                        access = zipAccess
                        plainDirs = { zipAccess.dirs() }
                        hasTmd = entries.any { entry ->
                            wiiuArchiveRelPath(entry.name, part.archivePrefix)
                                ?.equals("title.tmd", ignoreCase = true) == true
                        }
                        readRoot = { name ->
                            readWiiuArchiveRootBytes(
                                this@DecryptionService, archiveUri, archiveName,
                                session, entries, part.archivePrefix,
                                name, 1024 * 1024,
                            )
                        }
                    } else {
                        val fileAccess = WiiuFileFolderAccess(dir)
                        access = fileAccess
                        plainDirs = { fileAccess.dirs() }
                        hasTmd = dir.listFiles()?.any {
                            it.isFile && it.name.lowercase(
                                java.util.Locale.ROOT,
                            ) == "title.tmd"
                        } == true
                        readRoot = { name -> readStagedSmall(dir, name) }
                    }
                    return if (hasTmd) {
                        val tmd = readRoot("title.tmd") ?: return null to null
                        val ticket = readRoot("title.tik") ?: readRoot("cetk")
                        WiiuFolderTitle.nus(access, tmd, ticket) to null
                    } else {
                        WiiuFolderTitle.plain(access, dirs = plainDirs()) to null
                    }
                }
                try {
                    val candidates = WiiuKeyStore
                        .get(this@DecryptionService).candidates()
                    val sources = mutableListOf<WiiuBundleSource>()
                    var buildFailure: DecryptResult.Failure? = null
                    for (part in request.wiiuParts) {
                        currentCoroutineContext().ensureActive()
                        addLog("packing ${part.displayName}")
                        appendJobLog("packing ${part.displayName}")
                        val source = when (part.kind) {
                            WiiuPackSourceKind.Disc, WiiuPackSourceKind.Wua -> {
                                val uri = part.uri
                                val pfd = uri?.let {
                                    runCatching {
                                        contentResolver.openFileDescriptor(it, "r")
                                    }.getOrNull()
                                }
                                if (pfd == null) {
                                    buildFailure = DecryptResult.Failure(
                                        getString(R.string.pack_error_open_input),
                                    )
                                    null
                                } else {
                                    heldPfds += pfd
                                    if (part.kind == WiiuPackSourceKind.Disc) {
                                        WiiuBundleSource.disc(pfd.fd)
                                    } else {
                                        WiiuBundleSource.wua(pfd.fd)
                                    }
                                }
                            }
                            WiiuPackSourceKind.Folder -> {
                                val treeUri = part.treeUri
                                val folderKind = part.folderKind
                                val prep = if (treeUri == null || folderKind == null) {
                                    null
                                } else {
                                    withContext(Dispatchers.IO) {
                                        buildWiiuFolderTitlePrep(
                                            this@DecryptionService, treeUri, folderKind,
                                        )
                                    }
                                }
                                when (prep) {
                                    is WiiuFolderPrep.Title ->
                                        WiiuBundleSource.folder(prep.title)
                                    WiiuFolderPrep.Failed -> {
                                        buildFailure = DecryptResult.Failure(
                                            getString(R.string.wiiu_folder_probe_failed),
                                        )
                                        null
                                    }
                                    else -> {
                                        buildFailure = DecryptResult.Failure(
                                            getString(R.string.wiiu_folder_not_title),
                                        )
                                        null
                                    }
                                }
                            }
                            WiiuPackSourceKind.ArchivedFolder -> {
                                val (title, refusal) = stageArchivedTitle(part)
                                if (title == null) {
                                    buildFailure = DecryptResult.Failure(
                                        refusal ?: getString(R.string.pack_wiiu_refuse_corrupt),
                                    )
                                    null
                                } else {
                                    WiiuBundleSource.folder(title)
                                }
                            }
                        }
                        if (buildFailure != null) break
                        source?.let { sources += it }
                    }
                    val failure = buildFailure
                    if (failure != null) {
                        settleFailure(failure)
                        return
                    }
                    val bundleInputLabel = wiiuInputLineMulti(
                        this@DecryptionService,
                        request.wiiuParts.map { part ->
                            part.displayName to when (part.kind) {
                                WiiuPackSourceKind.Disc ->
                                    wiiuInputKindForName(part.displayName)
                                WiiuPackSourceKind.Wua -> WiiuInputKind.Wua
                                WiiuPackSourceKind.Folder,
                                WiiuPackSourceKind.ArchivedFolder ->
                                    if (part.folderKind == WiiuFolderKind.Installed) {
                                        WiiuInputKind.InstalledFolder
                                    } else {
                                        WiiuInputKind.NusFolder
                                    }
                            }
                        },
                    )
                    val bundleOutputName = wiiuOutputName(
                        this@DecryptionService, output, request.displayName,
                    )
                    val (result, _) = collectFlow(
                        engine.wiiuBundleToWuaAsFlow(
                            output = output,
                            sources = sources,
                            candidates = candidates.keys,
                            titleIds = candidates.titleIds,
                            inputLabel = bundleInputLabel,
                            outputName = bundleOutputName,
                        ),
                    ) { pct, _ ->
                        publishPack(
                            pct,
                            getString(R.string.pack_packing_part, request.displayName),
                        )
                    }
                    when (result) {
                        is DecryptResult.Success -> {
                            val label = DocumentFile.fromSingleUri(
                                this@DecryptionService, output,
                            )?.name ?: request.displayName
                            settleSuccess(label)
                        }
                        is DecryptResult.Cancelled ->
                            throw CancellationException()
                        else -> settleFailure(result)
                    }
                } finally {
                    for (pfd in heldPfds) {
                        runCatching { pfd.close() }
                    }
                    for (dir in stagedDirs) {
                        dir.deleteRecursively()
                    }
                    stageSessions.forEach { runCatching { it.close() } }
                }
                return
            }
            if (request.platform == PackPlatform.WiiU &&
                request.mode == PackJobMode.Unpack) {
                val bundleUri = request.bundleUri
                val treeUri = request.tree
                val createFileFailure = DecryptResult.Failure(
                    getString(R.string.pack_error_create_file),
                )
                if (bundleUri == null || treeUri == null) {
                    settleFailure(createFileFailure)
                    return
                }
                run {
                    val selectedBytes = request.wiiuUnpackTitles.fold(0L) { acc, t ->
                        saturatingAdd(
                            acc,
                            wiiuSpaceDestBytes(WiiuOp.Wua, t.dataBytes, 0L, t.fileCount),
                        )
                    }
                    val volumes = resolveSpaceVolumes(this@DecryptionService, treeUri)
                    val check = volumes.checkFreeSpace(0L, selectedBytes)
                    if (!request.ignoreLowSpace && check is SpaceCheckResult.Low) {
                        settleFailure(
                            DecryptResult.Failure(
                                getString(
                                    R.string.pack_unpack_space_low_error,
                                    formatBytes(check.needed),
                                    formatBytes(check.available),
                                ),
                            ),
                        )
                        return
                    }
                }
                val treeDoc = DocumentFile.fromTreeUri(this@DecryptionService, treeUri)
                if (treeDoc == null) {
                    settleFailure(createFileFailure)
                    return
                }
                val existingNames = listedOutNames(this@DecryptionService, treeDoc)
                val usedNames = mutableSetOf<String>()
                val totalWeight = request.wiiuUnpackTitles.fold(0L) { acc, t ->
                    saturatingAdd(acc, t.dataBytes.coerceAtLeast(0L))
                }.coerceAtLeast(1L)
                var weightsDone = 0L
                fun unpackPercent(sliceDone: Long): Int {
                    val pct = (saturatingMul(
                        saturatingAdd(weightsDone, sliceDone), 100L,
                    ) / totalWeight).coerceIn(0L, 100L).toInt()
                    return pct.coerceAtLeast(lastPercent.coerceAtLeast(0))
                }
                val bundleInputName = DocumentFile.fromSingleUri(
                    this@DecryptionService, bundleUri,
                )?.name ?: request.displayName
                for (titleReq in request.wiiuUnpackTitles) {
                    currentCoroutineContext().ensureActive()
                    val fileName = resolveBatchOutputName(
                        sanitiseUnpackFileName("${titleReq.root}.wua"),
                        usedNames,
                        existingNames,
                    )
                    val outFile = treeDoc.createFile(
                        "application/octet-stream", fileName,
                    )
                    if (outFile == null) {
                        settleFailure(createFileFailure)
                        return
                    }
                    val actualName = outFile.name ?: fileName
                    actualName.lowercase(Locale.ROOT).let { usedNames.add(it) }
                    currentUnpackUri = outFile.uri
                    addLog("unpacking $actualName")
                    appendJobLog("unpacking $actualName")
                    publishPack(
                        unpackPercent(0),
                        getString(R.string.pack_unpacking_entry, actualName),
                    )
                    val entrySize = titleReq.dataBytes.coerceAtLeast(0L)
                    val (result, _) = collectFlow(
                        engine.wiiuUnpackWuaAsFlow(
                            input = bundleUri,
                            output = outFile.uri,
                            root = titleReq.root,
                            inputLabel = wiiuInputLine(
                                this@DecryptionService,
                                bundleInputName,
                                WiiuInputKind.Wua,
                            ),
                            outputName = actualName,
                        ),
                    ) { pct, _ ->
                        publishPack(
                            unpackPercent(
                                saturatingMul(
                                    entrySize,
                                    pct.coerceIn(0, 100).toLong(),
                                ) / 100,
                            ),
                            getString(R.string.pack_unpacking_entry, actualName),
                        )
                    }
                    when (result) {
                        is DecryptResult.Success -> {
                            completedUnpackNames += actualName
                            currentUnpackUri = null
                            weightsDone = saturatingAdd(weightsDone, entrySize)
                            currentCoroutineContext().ensureActive()
                        }
                        is DecryptResult.Cancelled ->
                            throw CancellationException()
                        else -> {
                            settleFailure(result)
                            return
                        }
                    }
                }
                settleSuccess(request.displayName)
                return
            }
            if (request.mode == PackJobMode.Pack) {
                val output = request.output
                    ?: throw IllegalStateException("bundle job without output")
                val engineStagedParts = mutableSetOf<PackPartRequest>()
                for (part in request.parts) {
                    if (part.needsDecrypt && part.sizeBytes >= 0L &&
                        (part.source as? BatchSource.Direct)?.let { direct ->
                            inputNeedsStaging(this@DecryptionService, direct.uri)
                        } == true
                    ) {
                        engineStagedParts += part
                    }
                }
                run {
                    val (cacheBytes, destBytes) = packSpaceCharges(
                        request.parts,
                        request.metadata.size,
                    ) { it in engineStagedParts }
                    val volumes = resolveSpaceVolumes(this@DecryptionService, output)
                    val check = volumes.checkFreeSpace(cacheBytes, destBytes)
                    if (!request.ignoreLowSpace && check is SpaceCheckResult.Low) {
                        val err = "space preflight failed: " +
                            "neededBytes=${check.needed} availableBytes=${check.available}"
                        android.util.Log.e(TAG, err)
                        addLog("ERR: $err")
                        appendJobLog("ERR: $err")
                        settleFailure(
                            DecryptResult.Failure(
                                getString(
                                    R.string.pack_space_low_error,
                                    formatBytes(check.needed),
                                    formatBytes(check.available),
                                )
                            )
                        )
                        return
                    }
                }

                val producedEst = request.parts.map {
                    it.sizeBytes.coerceAtLeast(0L)
                }.toMutableList()
                val decryptInputsEst = request.parts
                    .filter { it.needsDecrypt }
                    .fold(0L) { acc, part ->
                        acc + part.sizeBytes.coerceAtLeast(0L)
                    }
                var totalWeight = decryptInputsEst +
                    bundleArchiveSize(producedEst, request.metadata.size)
                var weightsDone = 0L
                fun slicePercent(sliceDone: Long): Int {
                    val total = totalWeight.coerceAtLeast(1L)
                    val pct = ((weightsDone + sliceDone) * 100L / total)
                        .coerceIn(0L, 100L).toInt()
                    return pct.coerceAtLeast(lastPercent.coerceAtLeast(0))
                }

                fun onPartSizeResolved(index: Int, part: PackPartRequest, actual: Long) {
                    val estimate = part.sizeBytes.coerceAtLeast(0L)
                    if (actual == estimate) return
                    val oldArchive = bundleArchiveSize(
                        producedEst, request.metadata.size,
                    )
                    producedEst[index] = actual
                    val newArchive = bundleArchiveSize(
                        producedEst, request.metadata.size,
                    )
                    var delta = newArchive - oldArchive
                    if (part.needsDecrypt) {
                        delta += actual - estimate
                    }
                    if (delta != 0L) {
                        totalWeight += delta
                        lastPercent = -1
                    }
                }

                var archiveBytesWritten = 0L
                val resolvedSizes = mutableListOf<Long>()
                var packVolumes: SpaceVolumes? = null
                suspend fun recheckRemainingSpace(inFlightSize: Long = -1L): Boolean {
                    val (cacheBytes, destBytes) = packRemainingSpaceCharges(
                        request.parts, resolvedSizes, request.metadata.size,
                        inFlightSize, archiveBytesWritten,
                    ) { it in engineStagedParts }
                    val heldPfd = bundleOutPfd
                    val volumes = if (heldPfd != null) {
                        val base = packVolumes
                            ?: resolveSpaceVolumes(this@DecryptionService, heldPfd)
                                .also { packVolumes = it }
                        base.refreshedFromFd(heldPfd)
                    } else {
                        resolveSpaceVolumes(this@DecryptionService, output)
                    }
                    val check = volumes.checkFreeSpace(cacheBytes, destBytes)
                    if (!request.ignoreLowSpace && check is SpaceCheckResult.Low) {
                        val err = "space recheck failed: " +
                            "neededBytes=${check.needed} availableBytes=${check.available}"
                        android.util.Log.e(TAG, err)
                        addLog("ERR: $err")
                        appendJobLog("ERR: $err")
                        settleFailure(
                            DecryptResult.Failure(
                                getString(
                                    R.string.pack_space_low_error,
                                    formatBytes(check.needed),
                                    formatBytes(check.available),
                                )
                            )
                        )
                        return false
                    }
                    return true
                }

                fun blockOf(size: Long): Long {
                    val rem = size % 512
                    return 512 + if (rem == 0L) size else size + (512 - rem)
                }

                fun onProducedSizeResolved(index: Int, produced: Long) {
                    val oldArchive = bundleArchiveSize(
                        producedEst, request.metadata.size,
                    )
                    producedEst[index] = produced
                    val delta = bundleArchiveSize(
                        producedEst, request.metadata.size,
                    ) - oldArchive
                    if (delta != 0L) {
                        totalWeight += delta
                        lastPercent = -1
                    }
                }

                fun settleStepOk(result: DecryptResult): Boolean =
                    when (result) {
                        is DecryptResult.Success -> true
                        is DecryptResult.Cancelled ->
                            throw CancellationException()
                        is DecryptResult.Failure -> {
                            settleFailure(result)
                            false
                        }
                        is DecryptResult.AlreadyDecrypted -> {
                            settleFailure(
                                DecryptResult.Failure(
                                    getString(R.string.pack_error_no_output)
                                )
                            )
                            false
                        }
                    }

                val outPfd = runCatching {
                    contentResolver.openFileDescriptor(output, "rwt")
                }.getOrNull()
                if (outPfd == null) {
                    settleFailure(
                        DecryptResult.Failure(
                            getString(R.string.pack_error_open_output)
                        )
                    )
                    return
                }
                bundleOutPfd = outPfd
                val directToBundle = bundleFdSeekable(outPfd)
                val modeLine = if (directToBundle) {
                    "bundle: output is seekable; decrypting parts straight into the bundle"
                } else {
                    "bundle: output is not seekable; decrypting parts one at a time to cache temps"
                }
                addLog(modeLine)
                appendJobLog(modeLine)

                suspend fun appendEntry(
                    source: PackPartSource,
                    entryName: String,
                    entrySize: Long,
                    displayName: String,
                ): Boolean {
                    val (result, _) = collectFlow(
                        engine.bundleAppendAsFlow(
                            outPfd,
                            PackPart(source, entryName, entrySize),
                        ),
                    ) { pct, msg ->
                        publishPack(
                            slicePercent(
                                blockOf(entrySize) * pct.coerceIn(0, 100) / 100,
                            ),
                            if (msg.isNotEmpty()) {
                                getString(R.string.pack_packing_part, msg)
                            } else {
                                getString(
                                    R.string.pack_packing_part,
                                    displayName,
                                )
                            },
                        )
                    }
                    return settleStepOk(result)
                }

                val basePartForStatus = request.parts.firstOrNull()
                publishPack(
                    slicePercent(0),
                    getString(
                        R.string.pack_packing_part,
                        basePartForStatus?.displayName
                            ?: request.displayName,
                    ),
                )
                val (beginResult, _) = collectFlow(
                    engine.bundleBeginAsFlow(
                        outPfd, request.metadata, request.parts.size,
                    ),
                ) { _, _ -> }
                if (!settleStepOk(beginResult)) return
                weightsDone += blockOf(request.metadata.size.toLong())
                archiveBytesWritten +=
                    blockOf(request.metadata.size.toLong())

                for ((partIndex, part) in request.parts.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    publishPack(
                        slicePercent(0),
                        getString(R.string.pack_preparing_part, part.displayName),
                    )
                    var resolvedUri: Uri
                    var resolvedIsTempFile = false
                    when (val src = part.source) {
                        is BatchSource.Direct -> resolvedUri = src.uri
                        is BatchSource.Folder -> {
                            settleFailure(
                                DecryptResult.Failure(
                                    getString(R.string.wiiu_folder_not_title),
                                ),
                            )
                            return
                        }
                        is BatchSource.ArchiveEntry -> {
                            val extractingLine = getString(
                                R.string.status_extracting_entry, src.entryName,
                            )
                            addLog(extractingLine)
                            appendJobLog(extractingLine)
                            val extracted = extractArchiveEntryToTemp(
                                this@DecryptionService, src.archiveUri,
                                src.archiveName, src.entryIndex,
                                src.entryName, part.sizeBytes, tmpRoot,
                                kind = src.kind, session = src.session,
                            )
                            if (extracted is ArchiveExtract.Extracted) {
                                trackTemp(extracted.file)
                                tempSessions[extracted.file] = src.session
                            }
                            currentCoroutineContext().ensureActive()
                            if (extracted is ArchiveExtract.Refused) {
                                val msg = archiveRefusalText(
                                    this@DecryptionService, extracted.reason,
                                    extracted.neededBytes, extracted.limitBytes,
                                )
                                settleFailure(DecryptResult.Failure(msg))
                                return
                            }
                            resolvedUri = Uri.fromFile(
                                (extracted as ArchiveExtract.Extracted).file,
                            )
                            resolvedIsTempFile = true
                        }
                    }
                    var resolvedSize = if (resolvedIsTempFile) {
                        File(resolvedUri.path!!).length()
                    } else {
                        part.sizeBytes
                    }
                    if (resolvedIsTempFile) {
                        onPartSizeResolved(partIndex, part, resolvedSize)
                    }
                    suspend fun stageIfUnknownSize(): Boolean {
                        if (resolvedSize >= 0L) return true
                        val staged = File(
                            packTmpRoot, "pack-${UUID.randomUUID()}.bin",
                        )
                        trackTemp(staged)
                        publishPack(
                            slicePercent(0),
                            getString(R.string.pack_preparing_part, part.displayName),
                        )
                        var lastStagedReported = 0L
                        val stagedSize = try {
                            stageUriToTemp(
                                this@DecryptionService, resolvedUri, staged,
                            ) { copied ->
                                if (copied - lastStagedReported >= 16L * 1024 * 1024) {
                                    lastStagedReported = copied
                                    publishPack(
                                        slicePercent(0),
                                        getString(
                                            R.string.pack_preparing_part_copied,
                                            part.displayName,
                                            formatBytes(copied),
                                        ),
                                    )
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: IOException) {
                            settleFailure(
                                DecryptResult.Failure(
                                    if (isNoSpaceError(e)) {
                                        getString(
                                            R.string.pack_error_stage_no_space,
                                            part.displayName,
                                        )
                                    } else {
                                        getString(R.string.pack_error_stage, part.displayName)
                                    }
                                )
                            )
                            return false
                        }
                        currentCoroutineContext().ensureActive()
                        if (stagedSize < 0L) {
                            settleFailure(
                                DecryptResult.Failure(
                                    getString(R.string.pack_error_stage, part.displayName)
                                )
                            )
                            return false
                        }
                        resolvedUri = Uri.fromFile(staged)
                        resolvedIsTempFile = true
                        resolvedSize = stagedSize
                        onPartSizeResolved(partIndex, part, stagedSize)
                        return true
                    }

                    var producedSize = -1L
                    fun freeResolvedTemp() {
                        if (resolvedIsTempFile) {
                            val sourceFile = File(resolvedUri.path!!)
                            if (deleteTempChecked(sourceFile)) {
                                untrackTemp(sourceFile)
                            }
                        }
                    }
                    fun resolvedPartSource(): PackPartSource =
                        if (resolvedIsTempFile) {
                            PackPartSource.FileSource(
                                File(resolvedUri.path!!)
                            )
                        } else {
                            PackPartSource.UriSource(resolvedUri)
                        }
                    fun creditEntry(index: Int, produced: Long) {
                        weightsDone += blockOf(produced)
                        archiveBytesWritten += blockOf(produced)
                        onProducedSizeResolved(index, produced)
                    }
                    if (part.needsDecrypt) {
                        if (!stageIfUnknownSize()) return
                        if (!recheckRemainingSpace(resolvedSize)) return
                        val decryptSlice = resolvedSize
                        val format = part.decryptFormat
                        if (format == null) {
                            settleFailure(
                                DecryptResult.Failure(
                                    getString(R.string.pack_error_no_decrypt_format, part.displayName)
                                )
                            )
                            return
                        }
                        publishPack(
                            slicePercent(0),
                            getString(R.string.pack_decrypting_part, part.displayName),
                        )
                        if (directToBundle) {
                            val headerOffset = runCatching {
                                bundleFdTell(outPfd)
                            }.getOrNull()
                            if (headerOffset == null) {
                                settleFailure(
                                    DecryptResult.Failure(
                                        getString(R.string.pack_error_position_output)
                                    )
                                )
                                return
                            }
                            val (placeholderResult, _) = collectFlow(
                                engine.bundlePlaceholderAsFlow(outPfd),
                            ) { _, _ -> }
                            if (!settleStepOk(placeholderResult)) return
                            val positioned = runCatching {
                                bundleFdSeekTo(
                                    outPfd, headerOffset + 512,
                                )
                            }.isSuccess
                            if (!positioned) {
                                settleFailure(
                                    DecryptResult.Failure(
                                        getString(R.string.pack_error_position_output)
                                    )
                                )
                                return
                            }
                            val (result, decryptMetadata) = collectFlow(
                                engine.decryptToFdAsFlow(
                                    input = resolvedUri,
                                    outputPfd = outPfd,
                                    format = format,
                                    originalName = part.displayName,
                                    inputSizeBytes = resolvedSize
                                        .takeIf { it > 0 } ?: -1L,
                                ),
                            ) { pct, _ ->
                                publishPack(
                                    slicePercent(
                                        decryptSlice * pct.coerceIn(0, 100) / 100,
                                    ),
                                    getString(
                                        R.string.pack_decrypting_part,
                                        part.displayName,
                                    ),
                                )
                            }
                            when (result) {
                                is DecryptResult.Success -> {
                                    weightsDone += decryptSlice
                                    currentCoroutineContext().ensureActive()
                                    if (part.label == "base") {
                                        if (decryptMetadata.actualFormat != ActualFormat.Ncsd) {
                                            settleFailure(
                                                DecryptResult.Failure(
                                                    getString(R.string.pack_error_base_convert)
                                                )
                                            )
                                            return
                                        }
                                    }
                                    val end = runCatching {
                                        bundleFdTell(outPfd)
                                    }.getOrNull()
                                    if (end == null || end < headerOffset + 512) {
                                        settleFailure(
                                            DecryptResult.Failure(
                                                getString(R.string.pack_error_read_position)
                                            )
                                        )
                                        return
                                    }
                                    producedSize = end - (headerOffset + 512)
                                    val (patchResult, _) = collectFlow(
                                        engine.bundlePatchHeaderAsFlow(
                                            outPfd, headerOffset,
                                            part.entryName, producedSize,
                                        ),
                                    ) { _, _ -> }
                                    if (!settleStepOk(patchResult)) return
                                    val (padResult, _) = collectFlow(
                                        engine.bundlePadAsFlow(
                                            outPfd, producedSize,
                                        ),
                                    ) { _, _ -> }
                                    if (!settleStepOk(padResult)) return
                                    creditEntry(partIndex, producedSize)
                                    freeResolvedTemp()
                                }
                                is DecryptResult.AlreadyDecrypted -> {
                                    totalWeight -= decryptSlice
                                    lastPercent = -1
                                    val rewound = runCatching {
                                        bundleFdSeekTo(outPfd, headerOffset)
                                    }.isSuccess
                                    if (!rewound) {
                                        settleFailure(
                                            DecryptResult.Failure(
                                                getString(R.string.pack_error_position_output)
                                            )
                                        )
                                        return
                                    }
                                    if (!appendEntry(
                                            resolvedPartSource(),
                                            part.entryName,
                                            resolvedSize,
                                            part.displayName,
                                        )
                                    ) return
                                    producedSize = resolvedSize
                                    creditEntry(partIndex, producedSize)
                                    freeResolvedTemp()
                                }
                                is DecryptResult.Cancelled ->
                                    throw CancellationException()
                                is DecryptResult.Failure -> {
                                    settleFailure(result)
                                    return
                                }
                            }
                        } else {
                            val ext = part.producedExtension.lowercase()
                            val tmp = File(
                                packTmpRoot, "pack-${UUID.randomUUID()}.$ext",
                            )
                            trackTemp(tmp)
                            val (result, decryptMetadata) = collectFlow(
                                engine.decryptAsFlow(
                                    input = resolvedUri,
                                    output = Uri.fromFile(tmp),
                                    format = format,
                                    originalName = part.displayName,
                                    inputSizeBytes = resolvedSize
                                        .takeIf { it > 0 } ?: -1L,
                                ),
                            ) { pct, _ ->
                                publishPack(
                                    slicePercent(
                                        decryptSlice * pct.coerceIn(0, 100) / 100,
                                    ),
                                    getString(
                                        R.string.pack_decrypting_part,
                                        part.displayName,
                                    ),
                                )
                            }
                            when (result) {
                                is DecryptResult.Success -> {
                                    weightsDone += decryptSlice
                                    currentCoroutineContext().ensureActive()
                                    if (part.label == "base") {
                                        if (decryptMetadata.actualFormat != ActualFormat.Ncsd) {
                                            settleFailure(
                                                DecryptResult.Failure(
                                                    getString(R.string.pack_error_base_convert)
                                                )
                                            )
                                            return
                                        }
                                    }
                                    producedSize = tmp.length()
                                    freeResolvedTemp()
                                    if (!appendEntry(
                                            PackPartSource.FileSource(tmp),
                                            part.entryName,
                                            producedSize,
                                            part.displayName,
                                        )
                                    ) return
                                    if (deleteTempChecked(tmp)) untrackTemp(tmp)
                                    creditEntry(partIndex, producedSize)
                                }
                                is DecryptResult.AlreadyDecrypted -> {
                                    totalWeight -= decryptSlice
                                    lastPercent = -1
                                    if (deleteTempChecked(tmp)) untrackTemp(tmp)
                                    if (!appendEntry(
                                            resolvedPartSource(),
                                            part.entryName,
                                            resolvedSize,
                                            part.displayName,
                                        )
                                    ) return
                                    producedSize = resolvedSize
                                    creditEntry(partIndex, producedSize)
                                    freeResolvedTemp()
                                }
                                is DecryptResult.Cancelled ->
                                    throw CancellationException()
                                is DecryptResult.Failure -> {
                                    settleFailure(result)
                                    return
                                }
                            }
                        }
                    } else {
                        if (!stageIfUnknownSize()) return
                        if (!recheckRemainingSpace(resolvedSize)) return
                        if (!appendEntry(
                                resolvedPartSource(),
                                part.entryName,
                                resolvedSize,
                                part.displayName,
                            )
                        ) return
                        producedSize = resolvedSize
                        creditEntry(partIndex, producedSize)
                        freeResolvedTemp()
                    }
                    resolvedSizes += producedSize
                    if (!recheckRemainingSpace()) return
                }

                totalWeight = weightsDone + 1024
                lastPercent = -1
                publishPack(
                    slicePercent(0),
                    getString(
                        R.string.pack_packing_part,
                        basePartForStatus?.displayName
                            ?: request.displayName,
                    ),
                )
                val (writeResult, _) = collectFlow(
                    engine.bundleFinishAsFlow(
                        outPfd, archiveBytesWritten + 1024,
                    ),
                ) { _, _ -> }
                when (writeResult) {
                    is DecryptResult.Success -> {
                        val label = runCatching {
                            DocumentFile.fromSingleUri(this@DecryptionService, output)?.name
                        }.getOrNull() ?: request.displayName
                        settleSuccess(label)
                    }
                    is DecryptResult.Cancelled -> throw CancellationException()
                    is DecryptResult.Failure -> settleFailure(writeResult)
                    is DecryptResult.AlreadyDecrypted -> settleFailure(
                        DecryptResult.Failure(
                            getString(R.string.pack_error_no_output)
                        )
                    )
                }
                return
            }

            val bundleUri = request.bundleUri
            val treeUri = request.tree
            if (bundleUri == null || treeUri == null) {
                settleFailure(
                    DecryptResult.Failure(
                        getString(R.string.pack_error_create_file)
                    )
                )
                return
            }
            val bundlePfd = runCatching {
                contentResolver.openFileDescriptor(bundleUri, "r")
            }.getOrNull()
            if (bundlePfd == null) {
                settleFailure(
                    DecryptResult.Failure(
                        getString(R.string.pack_error_open_input)
                    )
                )
                return
            }
            try {
                val regular = runCatching {
                    Os.fstat(bundlePfd.fileDescriptor)
                }.getOrNull()?.let { OsConstants.S_ISREG(it.st_mode) } ?: false
                currentCoroutineContext().ensureActive()
                if (!regular) {
                    val msg = getString(R.string.pack_error_bundle_not_regular)
                    addLog("ERR: $msg")
                    appendJobLog("ERR: $msg")
                    settleFailure(DecryptResult.Failure(msg))
                    return
                }
                run {
                    val selectedBytes = request.unpackEntries.sumOf { it.size }
                    val (cacheBytes, destBytes) = unpackSpaceCharges(
                        selectedBytes = selectedBytes,
                    )
                    val volumes = resolveSpaceVolumes(this@DecryptionService, treeUri)
                    val check = volumes.checkFreeSpace(cacheBytes, destBytes)
                    if (!request.ignoreLowSpace && check is SpaceCheckResult.Low) {
                        val err = "space preflight failed: " +
                            "neededBytes=${check.needed} availableBytes=${check.available}"
                        android.util.Log.e(TAG, err)
                        addLog("ERR: $err")
                        appendJobLog("ERR: $err")
                        settleFailure(
                            DecryptResult.Failure(
                                getString(
                                    R.string.pack_unpack_space_low_error,
                                    formatBytes(check.needed),
                                    formatBytes(check.available),
                                )
                            )
                        )
                        return
                    }
                }
                val treeDoc = DocumentFile.fromTreeUri(this@DecryptionService, treeUri)
                if (treeDoc == null) {
                    settleFailure(
                        DecryptResult.Failure(getString(R.string.pack_error_create_file))
                    )
                    return
                }
                val existingNames = listedOutNames(this@DecryptionService, treeDoc)
                val usedNames = mutableSetOf<String>()
                val totalWeight = request.unpackEntries.sumOf { it.size }.coerceAtLeast(1L)
                var weightsDone = 0L
                fun unpackPercent(sliceDone: Long): Int {
                    val pct = ((weightsDone + sliceDone) * 100L / totalWeight)
                        .coerceIn(0L, 100L).toInt()
                    return pct.coerceAtLeast(lastPercent.coerceAtLeast(0))
                }

                for (entry in request.unpackEntries) {
                    currentCoroutineContext().ensureActive()
                    val fileName = resolveBatchOutputName(
                        sanitiseUnpackFileName(entry.entryName),
                        usedNames,
                        existingNames,
                    )
                    val outFile = treeDoc.createFile(
                        "application/octet-stream", fileName,
                    )
                    if (outFile == null) {
                        settleFailure(
                            DecryptResult.Failure(
                                getString(R.string.pack_error_create_file)
                            )
                        )
                        return
                    }
                    val actualName = outFile.name ?: fileName
                    actualName.lowercase(Locale.ROOT).let { usedNames.add(it) }
                    currentUnpackUri = outFile.uri
                    val unpackingLine = getString(R.string.pack_unpacking_entry, actualName)
                    addLog(unpackingLine)
                    appendJobLog(unpackingLine)
                    publishPack(
                        unpackPercent(0),
                        getString(R.string.pack_unpacking_entry, actualName),
                    )
                    val entrySize = entry.size
                    val (result, _) = collectFlow(
                        engine.unpackEntryAsFlow(
                            bundlePfd,
                            entry.offset,
                            entrySize,
                            outFile.uri,
                        ),
                    ) { pct, _ ->
                        publishPack(
                            unpackPercent(
                                entrySize * pct.coerceIn(0, 100) / 100L,
                            ),
                            getString(R.string.pack_unpacking_entry, actualName),
                        )
                    }
                    when (result) {
                        is DecryptResult.Success -> {
                            completedUnpackNames += actualName
                            currentUnpackUri = null
                            weightsDone += entrySize
                            currentCoroutineContext().ensureActive()
                        }
                        is DecryptResult.Cancelled -> throw CancellationException()
                        is DecryptResult.Failure -> {
                            settleFailure(result)
                            return
                        }
                        else -> Unit
                    }
                }
                settleSuccess(request.displayName)
            } finally {
                runCatching { bundlePfd.close() }
            }
        } catch (e: CancellationException) {
            publishCancelled()
            throw e
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "bundle job stopped unexpectedly", t)
            val failure = DecryptResult.Failure(t.message ?: getString(R.string.error_unexpected))
            if (!settled) {
                val errLine = "ERR: bundle job stopped unexpectedly: ${t.message ?: getString(R.string.error_unexpected)}"
                AppLog.closeSections()
                AppLog.append(errLine)
                appendJobLog(errLine)
                settleFailure(failure)
            }
        } finally {
            closeBundleOut()
            jobSessions.forEach { it.close() }
            temps.forEach { deleteTempChecked(it) }
            temps.forEach { LivePackPickTemps.unregister(it) }
            if (packJob === thisJob) {
                stopSelfIfOwner()
                packJob = null
            }
        }
    }

    private fun deleteDocument(uri: Uri, logToken: Any?) {
        val result = runCatching {
            DocumentFile.fromSingleUri(this, uri)?.delete()
        }
        if (result.getOrNull() != true) {
            val failure = result.exceptionOrNull()
            android.util.Log.e(
                TAG,
                "failed to delete document $uri: " +
                    (failure?.message ?: "delete refused"),
                failure,
            )
            if (logToken != null) {
                appendJobLogToken(logToken, "ERR: could not delete document $uri")
            } else {
                LogStream.appendUiLine(this, "ERR: could not delete document $uri")
            }
        }
    }

    private fun deleteOutput(item: BatchItem, createdUri: Uri? = null, logToken: Any?) {
        val out = createdUri ?: item.output ?: return
        deleteDocument(out, logToken)
    }

    private fun createDeferredItemOutput(
        item: BatchItem,
        logToken: Any?,
    ): Pair<Uri, Boolean>? {
        val dirUri = item.outputDirUri ?: return null
        val finalName = item.outputName ?: return null
        val dir = runCatching { DocumentFile.fromTreeUri(this, dirUri) }.getOrNull()
            ?: runCatching { DocumentFile.fromSingleUri(this, dirUri) }.getOrNull()
            ?: return null
        val part = dir.createFile("application/octet-stream", batchOutputPartName(finalName))
            ?: return null
        if (documentSupportsRename(part.uri)) {
            return part.uri to true
        }
        deleteDocument(part.uri, logToken)
        val direct = dir.createFile("application/octet-stream", finalName) ?: return null
        return direct.uri to false
    }

    private fun documentSupportsRename(documentUri: Uri): Boolean {
        val flags = try {
            contentResolver.query(
                documentUri,
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            } ?: 0
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            android.util.Log.w(TAG, "rename-support probe failed for $documentUri", t)
            0
        }
        return flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME != 0
    }

    fun cancel(reason: CancelReason = CancelReason.User) {
        synchronized(stoppingLock) {
            if (!stopping) {
                cancelReason = reason
            }
            stopping = true
            (_state.value as? BatchState.Running)?.let {
                _state.value = it.copy(stopping = true)
            }
            (_packState.value as? PackState.Running)?.let {
                _packState.value = it.copy(stopping = true)
            }
        }
        Cia3ds.cancelIfLoaded()
        batchJob?.cancel()
        packJob?.cancel()
    }

    private fun acquireWakeLock(name: String): PowerManager.WakeLock {
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:$name")
        lock.setReferenceCounted(false)
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        wakeLock = lock
        return lock
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
    }

    private fun startForegroundCompat(
        total: Int, done: Int, failed: Int, percent: Int = 0,
        title: String = getString(R.string.notif_title),
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification(total, done, failed, percent, title), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, buildNotification(total, done, failed, percent, title))
        }
    }

    private fun updateNotification(
        total: Int, done: Int, failed: Int, percent: Int = 0,
        title: String = getString(R.string.notif_title),
    ) {
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (nm.areNotificationsEnabled()) {
            try {
                nm.notify(NOTIF_ID, buildNotification(total, done, failed, percent, title))
            } catch (_: SecurityException) {
            }
        }
    }

    private fun buildNotification(
        total: Int, done: Int, failed: Int, percent: Int = 0,
        title: String = getString(R.string.notif_title),
    ): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelPi = PendingIntent.getService(
            this, NOTIF_ID,
            Intent(this, DecryptionService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val single = total == 1
        val itemPercent = percent.coerceIn(0, 100)
        val overallPercent = if (single) itemPercent else (done * 100 + itemPercent) / total.coerceAtLeast(1)
        val current = (done + 1).coerceIn(1, total.coerceAtLeast(1))
        val shownTitle = if (single) title else getString(R.string.notif_batch_title, current, total, overallPercent)
        val text = when {
            single -> getString(R.string.notif_text_percent, itemPercent)
            failed > 0 -> getString(R.string.notif_batch_failed, failed)
            else -> ""
        }
        return NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(shownTitle)
            .setContentText(text)
            .setProgress(if (single) 100 else total * 100, if (single) itemPercent else done * 100 + itemPercent, false)
            .setOngoing(true)
            .setContentIntent(pi)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.batch_cancel),
                cancelPi,
            )
            .build()
    }

    private fun packRunningTitle(mode: PackJobMode): String =
        getString(
            if (mode == PackJobMode.Pack) {
                R.string.notif_pack_title
            } else {
                R.string.notif_unpack_title
            }
        )

    private fun postPackDoneNotification(request: PackJobRequest, outputLabel: String) {
        val (title, text) = if (request.mode == PackJobMode.Pack) {
            getString(R.string.notif_pack_done_title) to
                getString(R.string.notif_pack_done_text, outputLabel)
        } else {
            val count = unpackCount(request)
            getString(R.string.notif_unpack_done_title) to
                resources.getQuantityString(
                    R.plurals.notif_unpack_done_text,
                    count,
                    count,
                )
        }
        postDoneNotification(title, text)
    }

    private fun postPackFailedNotification(request: PackJobRequest, result: DecryptResult) {
        val title = getString(
            if (request.mode == PackJobMode.Pack) {
                R.string.notif_pack_failed_title
            } else {
                R.string.notif_unpack_failed_title
            }
        )
        val text = (result as? DecryptResult.Failure)?.message
            ?: getString(R.string.progress_failed)
        postDoneNotification(title, text)
    }

    private fun postDoneNotification(results: List<BatchResult>) {
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.count { it.result is DecryptResult.Failure }
        postDoneNotification(
            getString(R.string.notif_done_title),
            getString(R.string.notif_done_text, ok, skipped, failed),
        )
    }

    private fun postDoneNotification(title: String, text: String) {
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try {
            nm.notify(NOTIF_DONE_ID, notif)
        } catch (_: SecurityException) {
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun isServiceOwner(): Boolean = serviceOwner === this

    private fun stopForegroundIfOwner() {
        if (isServiceOwner()) stopForegroundCompat()
    }

    private fun stopSelfIfOwner() {
        if (isServiceOwner()) stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private val jobLogLock = Any()
        private var jobLogOwner: Any? = null

        private val activeJobLock = Any()
        @Volatile private var activeJobToken: Any? = null

        internal fun hasActiveJob(): Boolean = activeJobToken != null

        private val deferredGrantReleases = mutableListOf<() -> Unit>()

        internal fun releaseTransferredGrant(release: () -> Unit) {
            val deferred = synchronized(activeJobLock) {
                if (activeJobToken != null) {
                    deferredGrantReleases += release
                    true
                } else {
                    false
                }
            }
            if (!deferred) release()
        }

        @Volatile private var serviceOwner: DecryptionService? = null

        private const val NOTIF_ID = 0xC1A
        private const val NOTIF_DONE_ID = 0xC1B
        const val ACTION_CANCEL = "io.github.cia3ds.action.CANCEL_JOB"
        fun bindIntent(ctx: Context) = Intent(ctx, DecryptionService::class.java)

        fun launch(ctx: Context): Boolean = try {
            ContextCompat.startForegroundService(ctx, bindIntent(ctx))
            true
        } catch (e: Exception) {
            android.util.Log.e(TAG, "failed to start foreground service", e)
            false
        }
    }
}

enum class BatchStart {
    Started,
    Busy,
    StartFailed,
}

data class BatchItem(
    val source: BatchSource,
    val output: Uri?,
    val outputName: String? = null,
    val outputDirUri: Uri? = null,
    val displayName: String,
    val inputSizeBytes: Long = -1L,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
    val isCia: Boolean = false,
    val wiiuOp: WiiuOp? = null,
    val wiiuOutputBytes: Long = 0L,
    val inputName: String = "",
    val ciaProfile: CiaProfileAttempt = CiaProfileAttempt.NotTried,
    val prepFailure: DecryptResult.Failure? = null,
    val stagedArchiveBytes: Long = 0L,
    val createdDirUri: Uri? = null,
    val groupedFolderSeq: Long = 0L,
)

sealed interface BatchSource {
    data class Direct(val uri: Uri) : BatchSource
    data class Folder(val treeUri: Uri, val kind: WiiuFolderKind?) : BatchSource
    data class ArchiveEntry(
        val archiveUri: Uri,
        val archiveName: String,
        val entryName: String,
        val entryIndex: Int,
        val kind: ArchiveKind,
        val session: StagedArchiveSession,
    ) : BatchSource
}

data class BatchResult(
    val name: String,
    val result: DecryptResult,
    val metadata: DecryptMetadata = DecryptMetadata(),
)

enum class CancelReason {
    User,
    ForegroundTimeLimit,
}

sealed interface BatchState {
    data object Idle : BatchState
    data class Cancelled(
        val total: Int = 0,
        val isBatch: Boolean = false,
        val reason: CancelReason = CancelReason.User,
        val results: List<BatchResult> = emptyList(),
    ) : BatchState
    data class Running(
        val index: Int,
        val total: Int,
        val currentName: String,
        val currentPercent: Int = 0,
        val currentMetadata: DecryptMetadata = DecryptMetadata(),
        val statusMessage: String = "",
        val requestedFormat: OutputFormat,
        val requestedNdsFormat: NdsOutputFormat,
        val isBatch: Boolean,
        val stopping: Boolean = false,
    ) : BatchState
    data class Done(
        val results: List<BatchResult>,
        val requestedFormat: OutputFormat,
        val requestedNdsFormat: NdsOutputFormat,
        val isBatch: Boolean,
    ) : BatchState
}

private fun spacePreflightLogLine(verdict: String, inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight $verdict: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

internal fun batchOutputPartName(finalName: String): String {
    val stem = finalName.substringBeforeLast('.', finalName)
    val ext = finalName.substringAfterLast('.', "")
    val suffix = if (ext.isEmpty()) ".part" else ".$ext.part"
    val cappedStem = stem.takeUtf8Bytes(
        (255 - suffix.toByteArray(Charsets.UTF_8).size).coerceAtLeast(0),
    )
    return cappedStem + suffix
}

private const val WAKE_LOCK_TIMEOUT_MS = 86_400_000L
private const val TAG = "cia3ds-service"
