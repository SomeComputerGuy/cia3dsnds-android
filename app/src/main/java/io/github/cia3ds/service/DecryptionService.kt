package io.github.cia3ds.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.R
import io.github.cia3ds.jni.ActualFormat
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptMetadata
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.DecryptUpdate
import io.github.cia3ds.jni.NdsInfo
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.WiiuOp
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.ui.MainActivity
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.SpaceVolumes
import io.github.cia3ds.util.extractZipEntryToTemp
import io.github.cia3ds.util.inputExtensionOf
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.spaceChargeBytes
import io.github.cia3ds.util.spaceFlagsForVerdict
import io.github.cia3ds.util.wiiuChargedDestBytes
import io.github.cia3ds.util.WiiuFolderKind
import io.github.cia3ds.util.buildWiiuFolderTitle
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    @Volatile private var batchJob: Job? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancel()
            return START_NOT_STICKY
        }
        // startForegroundService imposes a ~5 s deadline: enter the
        // foreground here, not in the binder call behind it, whose
        // active-job guard could return without ever calling
        // startForeground. The placeholder counts are replaced by
        // startBatch's own startForeground call right behind this
        // one; a job already running is in the foreground already.
        if (batchJob == null) {
            try {
                startForegroundCompat(1, 0, 0)
            } catch (e: Exception) {
                // Entering the foreground failed here; the binder
                // call behind it surfaces that as a failed job.
                android.util.Log.e(TAG, "startForeground on start failed", e)
            }
        }
        return START_NOT_STICKY
    }

    // Android 15 caps dataSync foreground-service time (6 h per
    // app per day at targetSdk 35); when the budget is spent the
    // system calls this and expects the service to stop. Cancel
    // the job so its completion path cleans up and leaves the
    // foreground, then stop being a started service.
    override fun onTimeout(startId: Int, type: Int) {
        super.onTimeout(startId, type)
        android.util.Log.w(TAG, "dataSync time limit reached; cancelling job")
        LogStream.append("${getString(R.string.error_fg_limit)}; cancelling job")
        cancel()
        stopForegroundCompat()
        stopSelf(startId)
    }

    inner class LocalBinder : android.os.Binder() {
        val service: DecryptionService get() = this@DecryptionService
    }

    private val _state = MutableStateFlow<BatchState>(BatchState.Idle)
    val state: StateFlow<BatchState> = _state.asStateFlow()

    // One job model: every decrypt is a list of items here -- a
    // batch is many zip entries, a single decrypt (file or single
    // zip entry) is a one-item list -- so every job runs in this
    // foreground service and keeps running in the background.
    // The outcome of a startBatch call, handed back to the binder
    // caller: Started means the service owns these items from
    // here; Busy
    // and StartFailed are refusals -- no job was started for these
    // items, so the caller still owns their prep-created outputs
    // and must take them back and tell the user. The service
    // publishes the failed Done itself on StartFailed, but does not
    // delete the outputs there: startBatch runs on the caller's
    // (main) thread, each delete is a DocumentsProvider binder
    // call, and the caller already takes them back on either
    // refusal (on IO). Returning Unit here would drop the request
    // silently: the caller could neither clean up nor say
    // anything.
    fun startBatch(items: List<BatchItem>, format: OutputFormat, ndsFormat: NdsOutputFormat = NdsOutputFormat.Nds): BatchStart {
        // Refuse while a batch collector has not finished (batchJob
        // is non-null from launch until its finally clears it: a
        // cancelled job is no longer active but still owns the
        // state, log and foreground cleanup) and while the engine's
        // native call is still finishing after its collector
        // completed (see the finally at the end of the job): a
        // second loop started then would share the log, the state
        // flow and the work directory with the finishing call. The
        // busy refusal stops the placeholder foreground
        // onStartCommand just started; no collector owns it then.
        // The running-job refusal must not stop it: the job will.
        if (batchJob != null) return BatchStart.Busy
        if (runCatching { Cia3ds.get(this).isNativeBusy }.getOrDefault(false)) {
            stopForegroundCompat()
            stopSelf()
            return BatchStart.Busy
        }
        try {
            startForegroundCompat(items.size, 0, 0)
        } catch (e: Exception) {
            // Could not enter the foreground (background-start
            // limits, OEM kills, ...): surface it as a failed job
            // the UI can show instead of crashing on startForeground.
            // The cause stays in the log; the Android 15 daily
            // budget has its own path in onTimeout.
            android.util.Log.e(TAG, "startForeground failed", e)
            // No job will run for these items. The prep-created
            // outputs stay the caller's to take back on this
            // refusal (see the startBatch doc): deleting them here
            // would run provider binder deletes on the caller's
            // main thread, and the caller does it on IO anyway.
            val msg = getString(R.string.error_service_start_failed)
            val failedResults = items.map { BatchResult(it.displayName, DecryptResult.Failure(msg)) }
            val batchLog = BatchLog(SessionInfo.header(), MAX_PER_FILE_LOG)
            batchLog.finish(failedResults, { ok, skipped, failed ->
                getString(R.string.batch_done_summary, ok, skipped, failed)
            })
            _state.value = BatchState.Done(
                failedResults,
                format,
                ndsFormat,
                batchLog = batchLog.snapshot,
            )
            stopSelf()
            return BatchStart.StartFailed
        }
        // Hold the CPU for the job: a foreground service alone does
        // not stop the device suspending with the screen off, which
        // would freeze a long batch mid-item. Released when the job
        // completes (or in onDestroy).
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:batch")
        lock.setReferenceCounted(false)
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        wakeLock = lock
        _state.value = BatchState.Running(
            0, items.size, "", emptyList(), emptyList(),
            requestedFormat = format,
            requestedNdsFormat = ndsFormat,
        )
        // Items whose result has landed, counted outside the job
        // body so the completion backstop below can tell (for a
        // job cancelled before its body ever ran) how many leading
        // outputs are already settled and take back only the rest.
        val completedCount = AtomicInteger(0)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val thisJob = coroutineContext[Job]!!
            val engine = try {
                Cia3ds.get(this@DecryptionService)
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "Cia3ds.get failed", t)
                val failure = DecryptResult.Failure(t.message ?: "load failed")
                val failedResults = items.map { BatchResult(it.displayName, failure) }
                val batchLog = BatchLog(SessionInfo.header(), MAX_PER_FILE_LOG)
                batchLog.append("ERR: failed to load native engine: ${t.message}")
                val summary = batchLog.finish(failedResults, { ok, skipped, failed ->
                    getString(R.string.batch_done_summary, ok, skipped, failed)
                })
                LogStream.start(this@DecryptionService)
                LogStream.append("ERR: failed to load native engine: ${t.message}")
                summary.forEach { LogStream.append(it) }
                LogStream.stop()
                // Nothing ran for any item: take back every
                // prep-created output.
                items.forEach { deleteOutput(it) }
                _state.value = BatchState.Done(failedResults, format, ndsFormat, batchLog = batchLog.snapshot)
                stopForegroundCompat()
                postDoneNotification(failedResults)
                stopSelf()
                return@launch
            }
            val tmpRoot = cacheDir.resolve("cia3ds-zip-tmp").apply { mkdirs() }
            // Sweep temps orphaned by a process death mid-job,
            // which nothing else deletes. Everything present is
            // stale here: startBatch's guards mean no batch or
            // native job is active, and pick-time entry temps are
            // deleted by their own finally before the batch they
            // feed can start.
            tmpRoot.listFiles()?.forEach { runCatching { it.delete() } }
            val results = mutableListOf<BatchResult>()
            var failed = 0
            val batchLog = BatchLog(SessionInfo.header(), MAX_PER_FILE_LOG)
            // The single view's format/trim fallback notices, per
            // item, shared by the finished and unexpected-failure
            // summaries below: a batch success saved as .cia instead
            // of the requested rebuild format, or saved untrimmed,
            // must not read as plain ok in the summary. Same
            // conditions as FormatFallbackWarning in the UI.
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
            LogStream.start(this@DecryptionService)
            LogStream.append("== batch start: ${items.size} item(s) ==")
            try {
                items.forEachIndexed { index, item ->
                    ensureActive()
                    LogStream.append("")
                    LogStream.append("== ${index + 1}/${items.size} ${item.displayName} ==")
                    batchLog.beginItem(index, items.size, item.displayName)
                    // An ArrayDeque, not a list: at the per-file cap
                    // each new line evicts the oldest with
                    // removeFirst() instead of shifting the whole
                    // retained log.
                    val currentLog = ArrayDeque<String>()
                    // One line, three homes: this item's log (the
                    // BatchResult and the single-job mirror), the
                    // whole-batch log published in BatchState, and
                    // -- at the call sites below -- the log file.
                    var logVersion = 0
                    fun addLog(line: String) {
                        currentLog += line
                        logVersion++
                        batchLog.append(line)
                    }
                    var currentPercent = 0
                    var currentStatus = ""
                    var lastNotifiedPercent = 0
                    var currentMetadata = DecryptMetadata()
                    // The last published list snapshots, reused
                    // while the thing they copy has not changed:
                    // batchLog.snapshot already returns its cached
                    // instance until a line is appended, and the
                    // finished results and this item's log only
                    // change at an append (results grows between
                    // items, the log by logVersion). Reusing the
                    // instances means a progress-only publish copies
                    // nothing and StateFlow/Compose equality on the
                    // unchanged lists short-circuits, instead of
                    // deep-comparing the whole batch log per tick.
                    var publishedResults: List<BatchResult>? = null
                    var publishedResultsSize = -1
                    var publishedLog: List<String>? = null
                    var publishedLogVersion = -1
                    fun publish() {
                        // A cancelled job must never resurrect Running:
                        // cancel() leaves the state to this job's own
                        // completion below, and late progress/log emits
                        // from a native call that is finishing under the
                        // NonCancellable shield land here first.
                        if (!thisJob.isActive) return
                        val finished = if (results.size == publishedResultsSize) {
                            publishedResults!!
                        } else {
                            results.toList().also {
                                publishedResults = it
                                publishedResultsSize = results.size
                            }
                        }
                        val log = if (logVersion == publishedLogVersion) {
                            publishedLog!!
                        } else {
                            currentLog.toList().also {
                                publishedLog = it
                                publishedLogVersion = logVersion
                            }
                        }
                        _state.value = BatchState.Running(
                            index = index,
                            total = items.size,
                            currentName = item.displayName,
                            finishedSoFar = finished,
                            currentLog = log,
                            batchLog = batchLog.snapshot,
                            currentPercent = currentPercent,
                            currentMetadata = currentMetadata,
                            statusMessage = currentStatus,
                            requestedFormat = format,
                            requestedNdsFormat = ndsFormat,
                        )
                    }
                    publish()
                    updateNotification(items.size, index, failed)

                    // The one low-space failure construction, used by
                    // the pre-extract, pre-sniff and post-sniff checks
                    // alike: log lines recorded, Failure built.
                    fun lowSpaceFailure(needed: Long, available: Long): DecryptResult {
                        val err = spaceLogLine(item.inputSizeBytes, needed, available, failed = true)
                        android.util.Log.e(TAG, err)
                        addLog("ERR: $err")
                        LogStream.append("ERR: $err")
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

                    // The one charge for this item, at every phase
                    // (pre-extract, pre-sniff, post-sniff): the
                    // verdict that phase is judging -- the
                    // prep-settled one before the sniff, the sniffed
                    // one after it -- through spaceFlagsForVerdict.
                    // fromZip only at the pre-extract charge: once
                    // the temp exists its bytes are already out of
                    // the free total.
                    fun spaceCharge(verdict: NdsVerdict, fromZip: Boolean): Pair<Long, Long> {
                        val (isNds, isTwlCia) = spaceFlagsForVerdict(verdict, item.isCia)
                        return spaceChargeBytes(
                            item.inputSizeBytes,
                            isNds = isNds,
                            isTwlCia = isTwlCia,
                            fromZip = fromZip,
                            threeDsRomName = item.isThreeDsRom,
                            useNcsdRebuild = format.useNcsdRebuild,
                        )
                    }

                    // The one volume resolution for this item,
                    // taken lazily at its first space check and
                    // reused by the pre-extract, pre-sniff and
                    // post-sniff checks alike: resolving the cache
                    // and the output's volumes (StatFs, provider
                    // queries, an fd open) is the expensive part
                    // and cannot change between phases -- only the
                    // charge drawn on them does. The one change: a
                    // zip extraction writes its temp into the cache
                    // volume, so the snapshot is dropped after a
                    // successful extract (see runItem) and the next
                    // check re-resolves against fresh free space.
                    var spaceVolumes: SpaceVolumes? = null
                    fun checkSpace(cacheNeededBytes: Long, destNeededBytes: Long): SpaceCheckResult {
                        val volumes = spaceVolumes
                            ?: resolveSpaceVolumes(this@DecryptionService, item.output)
                                .also { spaceVolumes = it }
                        return volumes.checkFreeSpace(cacheNeededBytes, destNeededBytes)
                    }

                    // The one outcome logging for a passed or
                    // unknown preflight, shared by the Wii U branch
                    // and the generic post-sniff check: Ok logs its
                    // line at info, Unknown at warn. Low is the
                    // caller's lowSpaceFailure, which logs its own
                    // line -- never reworded from this one's text.
                    fun logSpaceOutcome(space: SpaceCheckResult) {
                        when (space) {
                            is SpaceCheckResult.Ok -> {
                                val msg = spaceLogLine(
                                    item.inputSizeBytes, space.needed, space.available,
                                    failed = false,
                                )
                                android.util.Log.i(TAG, msg)
                                addLog(msg)
                                LogStream.append(msg)
                            }
                            SpaceCheckResult.Unknown -> {
                                val msg =
                                    "space preflight unknown: inputBytes=${item.inputSizeBytes}"
                                android.util.Log.w(TAG, msg)
                                addLog(msg)
                                LogStream.append(msg)
                            }
                            is SpaceCheckResult.Low -> Unit
                        }
                    }

                    var tempFile: java.io.File? = null

                    // Collects one engine flow (the 3DS/NDS engines
                    // and the Wii U engine alike) into this item's
                    // result: progress and log lines publish as they
                    // arrive, metadata lands on the item, and the
                    // Finished update is the result. sniffedInfo is
                    // the NDS dispatch's sniffed info (null for the
                    // 3DS and Wii U engines): it only feeds the
                    // already-decrypted conversion line below.
                    suspend fun collectEngineUpdates(
                        updates: Flow<DecryptUpdate>,
                        sniffedInfo: NdsInfo?,
                    ): DecryptResult {
                        var result: DecryptResult? = null
                        updates.collect { upd ->
                            when (upd) {
                                is DecryptUpdate.Progress -> {
                                    // The native side posts per
                                    // chunk (~256 KiB); only a
                                    // percent or message change
                                    // is worth a state publish.
                                    // The notification below
                                    // already gated on percent.
                                    val changed = upd.percent != currentPercent ||
                                        (upd.message.isNotEmpty() && upd.message != currentStatus)
                                    currentPercent = upd.percent
                                    if (upd.message.isNotEmpty()) currentStatus = upd.message
                                    if (changed) publish()
                                    if (upd.percent != lastNotifiedPercent) {
                                        lastNotifiedPercent = upd.percent
                                        updateNotification(items.size, index, failed, upd.percent)
                                    }
                                }
                                is DecryptUpdate.Log -> {
                                    addLog(upd.line)
                                    if (currentLog.size > MAX_PER_FILE_LOG) currentLog.removeFirst()
                                    publish()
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
                                currentMetadata.alreadyDecrypted)
                        ) {
                            // Only converted an already-decrypted
                            // input: say so per item, with the
                            // format actually written.
                            if (sniffedInfo != null) {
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
                            val line = "Already decrypted; converted to .$ext."
                            addLog(line)
                            LogStream.append(line)
                            publish()
                        }
                        return result ?: DecryptResult.Failure("engine finished without a result")
                    }

                    // One item, producing its result: every early exit
                    // (pre-extract space, extract failure) returns a
                    // result here and falls through to the shared
                    // completion tail below, so the take-back, the
                    // result recording, the log-file line and the
                    // trailing ensureActive exist exactly once.
                    suspend fun runItem(): DecryptResult {
                        val inputUri: Uri = when (val src = item.source) {
                            is BatchSource.Direct -> src.uri
                            // A folder item returns in its branch
                            // below before any file input is read;
                            // the tree Uri only stands in here so
                            // the when stays exhaustive.
                            is BatchSource.Folder -> src.treeUri
                            is BatchSource.ZipEntry -> {
                                // Charge the full zip peak (the
                                // extracted temp in cache included,
                                // as the UI's peak preflight does)
                                // before writing any of it. The temp
                                // lands in cache, so without this a
                                // job started past a low-space
                                // warning -- or started just before
                                // the disk filled -- would write
                                // gigabytes into cache until ENOSPC
                                // and report only a generic extract
                                // failure.
                                val (preExtractCacheBytes, preExtractDestBytes) =
                                    spaceCharge(item.verdict, fromZip = true)
                                val preExtractLow = checkSpace(
                                    preExtractCacheBytes,
                                    preExtractDestBytes,
                                ) as? SpaceCheckResult.Low
                                if (preExtractLow != null) {
                                    return lowSpaceFailure(
                                        preExtractLow.needed,
                                        preExtractLow.available,
                                    )
                                }
                                addLog("extracting ${src.entryName} from zip…")
                                LogStream.append("extracting ${src.entryName} from zip…")
                                publish()
                                val tmp = extractZipEntryToTemp(this@DecryptionService, src.zipUri, src.entryIndex, src.entryName, tmpRoot)
                                // Take ownership of the temp before
                                // the next cancellation point: a
                                // cancel during extraction deletes
                                // the temp inside extractZipEntryToTemp
                                // and throws, while one landing after
                                // it returns is seen at the
                                // ensureActive below, where the
                                // per-item finally must already see
                                // the file to delete it.
                                if (tmp != null) tempFile = tmp
                                ensureActive()
                                if (tmp == null) {
                                    return DecryptResult.Failure(
                                        getString(R.string.error_zip_extract_failed)
                                    )
                                }
                                // The extraction just wrote the temp
                                // into the cache volume: the volumes
                                // snapshot taken for the pre-extract
                                // check overstates free space by the
                                // temp's size from here on. Drop it so
                                // the pre-sniff check re-resolves fresh
                                // free space (the destination side is
                                // re-resolved with it, one StatFs).
                                spaceVolumes = null
                                Uri.fromFile(tmp)
                            }
                        }
                        // A Wii U item: no NDS sniff, no 3DS engine.
                        // The space charge is the estimated output
                        // alone (a Wii U job stages nothing in
                        // cache; see wiiuSpaceDestBytes -- the
                        // estimate rode in on the item from the
                        // UI's probe), then the key candidates are
                        // read from the key store at run time --
                        // never stored on the item, never logged --
                        // and the native engine matches the disc
                        // and title keys itself. Return codes 30-35
                        // come back as engine Failures like every
                        // other engine's.
                        // A picked Wii U title folder: like the
                        // disc branch below, but there is no input
                        // file to open -- the title is rebuilt
                        // from its tree Uri at run time (the kind
                        // is the UI's pick-time detection) and its
                        // files stream through the native folder
                        // access. The output is always WUA. The
                        // space charge is the estimated output
                        // alone, as for a disc (the estimate rode
                        // in on the item from the UI's probe).
                        val folderSource = item.source as? BatchSource.Folder
                        if (folderSource != null) {
                            val destBytes = wiiuChargedDestBytes(
                                item.wiiuOutputBytes, item.inputSizeBytes,
                            )
                            val space = checkSpace(0L, destBytes)
                            if (space is SpaceCheckResult.Low) {
                                return lowSpaceFailure(space.needed, space.available)
                            }
                            logSpaceOutcome(space)
                            return try {
                                val kind = folderSource.kind
                                    ?: return DecryptResult.Failure(
                                        getString(R.string.wiiu_folder_not_title),
                                    )
                                val title = withContext(Dispatchers.IO) {
                                    buildWiiuFolderTitle(
                                        this@DecryptionService, folderSource.treeUri, kind,
                                    )
                                } ?: return DecryptResult.Failure(
                                    getString(R.string.wiiu_folder_not_title),
                                )
                                val candidates = WiiuKeyStore
                                    .get(this@DecryptionService).candidates()
                                collectEngineUpdates(
                                    engine.wiiuFoldersToWuaAsFlow(
                                        output = item.output,
                                        titles = listOf(title),
                                        candidates = candidates.keys,
                                        titleIds = candidates.titleIds,
                                    ),
                                    sniffedInfo = null,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                DecryptResult.Failure(t.message ?: "crash")
                            }
                        }
                        val wiiuOp = item.wiiuOp
                        if (wiiuOp != null) {
                            // A zero estimate charges the input-size
                            // fallback, the same charge the UI's
                            // preflight applied (wiiuChargedDestBytes).
                            val destBytes = wiiuChargedDestBytes(
                                item.wiiuOutputBytes, item.inputSizeBytes,
                            )
                            val space = checkSpace(0L, destBytes)
                            if (space is SpaceCheckResult.Low) {
                                return lowSpaceFailure(space.needed, space.available)
                            }
                            logSpaceOutcome(space)
                            return try {
                                val candidates = WiiuKeyStore
                                    .get(this@DecryptionService).candidates()
                                collectEngineUpdates(
                                    engine.wiiuProcessAsFlow(
                                        input = inputUri,
                                        output = item.output,
                                        op = wiiuOp,
                                        candidates = candidates.keys,
                                        titleIds = candidates.titleIds,
                                    ),
                                    sniffedInfo = null,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                DecryptResult.Failure(t.message ?: "crash")
                            }
                        }
                        // An item whose verdict already carries the
                        // pick-time (or prep-time) NdsInfo reuses it
                        // here: re-sniffing would extract and verify
                        // a DSiWare CIA a second time just to re-derive
                        // the same ops, and nativeProcessNds gates the
                        // input itself (its 20/22/23/24 rejects) before
                        // transforming it. Only an item settled by
                        // prefix alone (Nds with no info) or still
                        // Unknown is sniffed here, authoritatively,
                        // whatever the prep-settled verdict said: the
                        // sniff reads a file already on disk and
                        // supplies the info the NDS dispatch needs. A
                        // failed sniff fails this item below instead
                        // of silently routing an NDS item to the 3DS
                        // engine.
                        // Space before the sniff: when the sniff does
                        // run on a DSiWare CIA it stages the CIA and
                        // extracts its SRL (native/jni/nds_jni.cpp
                        // extract_twl_srl), so charge the full job
                        // peak first -- on the hint (an unsettled .cia
                        // as DSiWare, its worst case). The exact check
                        // on the sniffed info below still gates the
                        // engine itself.
                        var preSniffCharge: Pair<Long, Long>? = null
                        var preSniffResult: SpaceCheckResult? = null
                        if (item.verdict != NdsVerdict.NotNds) {
                            val charge = spaceCharge(item.verdict, fromZip = false)
                            preSniffCharge = charge
                            preSniffResult = checkSpace(charge.first, charge.second)
                        }
                        val preSniffLow = preSniffResult as? SpaceCheckResult.Low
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
                        // The one engine API the single-file UI uses:
                        // collect its Flow here too, so the typed
                        // DecryptMetadata the engine already produces
                        // lands on the BatchResult instead of being
                        // re-scraped out of the "META:" log lines the
                        // batch UI used to parse.
                        suspend fun runEngine(): DecryptResult {
                            val updates = if (sniffedInfo != null) {
                                engine.processNdsAsFlow(
                                    input = inputUri,
                                    output = item.output,
                                    ops = ndsFormat.opsFor(sniffedInfo),
                                    originalName = item.displayName,
                                )
                            } else {
                                engine.decryptAsFlow(
                                    input = inputUri,
                                    output = item.output,
                                    format = format,
                                    originalName = item.displayName,
                                )
                            }
                            return collectEngineUpdates(updates, sniffedInfo)
                        }
                        // runCatching for the engine call: a
                        // CancellationException propagates so a cancelled
                        // batch stops, instead of becoming a per-item
                        // Failure the loop would carry on past.
                        suspend fun runEngineCancellable(): DecryptResult = try {
                            runEngine()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            DecryptResult.Failure(t.message ?: "crash")
                        }
                        val (cacheBytes, destBytes) = spaceCharge(
                            if (sniffedInfo != null) NdsVerdict.Nds(sniffedInfo) else NdsVerdict.NotNds,
                            fromZip = false,
                        )
                        return if (preSniffLow != null) {
                            lowSpaceFailure(preSniffLow.needed, preSniffLow.available)
                        } else if (sniffResult is NdsSniffResult.Failed) {
                            val err = "NDS sniff failed: ${sniffResult.reason}"
                            addLog("ERR: $err")
                            LogStream.append("ERR: $err")
                            publish()
                            DecryptResult.Failure(err)
                        } else if (sniffedInfo != null &&
                            ndsFormat.isNoOp(
                                sniffedInfo,
                                inputExtensionOf(item.displayName),
                            )
                        ) {
                            // Already decrypted and the requested
                            // output is the input's own format
                            // untrimmed: write nothing. The empty
                            // prep-created output is taken back by
                            // the non-Success cleanup below, like
                            // every other result that wrote nothing.
                            val line = "Already decrypted, nothing to do."
                            addLog(line)
                            LogStream.append(line)
                            publish()
                            DecryptResult.AlreadyDecrypted
                        } else when (val space =
                            // Reuse the pre-sniff verdict when the
                            // sniffed charge is the pair already
                            // checked (the common case: the sniff
                            // confirmed the prep verdict): the same
                            // volumes against the same charge can
                            // only repeat it. A changed charge --
                            // the sniff reclassified the item --
                            // still gets its own check.
                            preSniffResult?.takeIf {
                                preSniffCharge == (cacheBytes to destBytes)
                            } ?: checkSpace(cacheBytes, destBytes)) {
                            is SpaceCheckResult.Low -> lowSpaceFailure(space.needed, space.available)
                            else -> {
                                logSpaceOutcome(space)
                                runEngineCancellable()
                            }
                        }
                    }
                    val r = try {
                        runItem()
                    } finally {
                        // Each item deletes its own temp here, on
                        // every exit including cancellation.
                        tempFile?.let { runCatching { it.delete() } }
                    }
                    if (shouldDeleteBatchOutput(r)) {
                        // Every non-Success result: the empty
                        // prep-created output, or the partial data
                        // an engine Failure wrote into it. A
                        // correctly named 0-byte (or truncated)
                        // file must not survive looking like a
                        // real decrypt.
                        deleteOutput(item)
                    }
                    if (r is DecryptResult.Failure) failed += 1
                    results += BatchResult(item.displayName, r, currentLog.toList(), currentMetadata)
                    completedCount.incrementAndGet()
                    LogStream.append("== batch item ${index + 1} result: $r ==")
                    ensureActive()
                }
                val summary = batchLog.finish(results.toList(), { ok, skipped, failed ->
                    getString(R.string.batch_done_summary, ok, skipped, failed)
                }, fallbackLine)
                summary.forEach { LogStream.append(it) }
                LogStream.stop()
                _state.value = BatchState.Done(results.toList(), format, ndsFormat, batchLog = batchLog.snapshot)
                stopForegroundCompat()
                postDoneNotification(results)
            } catch (e: CancellationException) {
                // Take back the current item's and every unreached
                // item's prep-created output: the current item may
                // hold only the empty prep file (or partial engine
                // data), the rest hold nothing but the empty file.
                // Items whose result already landed are past the
                // cut and keep their (successful) outputs.
                unfinishedItems(items, results.size).forEach { deleteOutput(it) }
                batchLog.append("== batch cancelled ==")
                LogStream.append("== batch cancelled ==")
                LogStream.stop()
                _state.value = BatchState.Cancelled(batchLog.snapshot, items.size)
                stopForegroundCompat()
                throw e
            } catch (t: Throwable) {
                // An unexpected failure mid-batch settles here, in
                // place: every item it cut off is a Failure, the
                // finished items keep their results, and the state,
                // foreground and done notification settle exactly as
                // on the finished path. Rethrowing instead would
                // settle nothing -- the finally below clears batchJob
                // before the completion backstop can recognise this
                // job, leaving Running forever, and an uncaught throw
                // from this SupervisorJob launch (no exception
                // handler) kills the process.
                android.util.Log.e(TAG, "batch stopped unexpectedly", t)
                val failure = DecryptResult.Failure(t.message ?: "unexpected error")
                val cutOff = unfinishedItems(items, results.size)
                cutOff.forEach { deleteOutput(it) }
                val finalResults = results.toList() +
                    cutOff.map { BatchResult(it.displayName, failure) }
                val errLine =
                    "ERR: batch stopped unexpectedly: ${t.message ?: "unexpected error"}"
                batchLog.append(errLine)
                LogStream.append(errLine)
                val summary = batchLog.finish(finalResults, { ok, skipped, failed ->
                    getString(R.string.batch_done_summary, ok, skipped, failed)
                }, fallbackLine)
                summary.forEach { LogStream.append(it) }
                LogStream.stop()
                _state.value = BatchState.Done(
                    finalResults, format, ndsFormat, batchLog = batchLog.snapshot,
                )
                stopForegroundCompat()
                postDoneNotification(finalResults)
            } finally {
                // batchJob is cleared only when this collector
                // finishes, and startBatch also refuses while the
                // engine is busy: cancelling completes this
                // collector while the native call may still be
                // finishing on the producer thread, and a new loop
                // must not start beside it over the same work
                // directory, log and global native cancel flag.
                // Cleared last, after stopSelf: clearing first
                // would let a new batch take the field in the
                // window before this stopSelf lands, and be
                // killed by it.
                if (batchJob === thisJob) {
                    stopSelf()
                    batchJob = null
                }
            }
        }
        batchJob = job
        job.invokeOnCompletion {
            // Release this job's own lock only: a new job may
            // already have taken the field.
            runCatching { if (lock.isHeld) lock.release() }
            if (wakeLock === lock) wakeLock = null
            // Backstop terminal cleanup for the paths that never
            // reach the job body's finally: a LAZY job cancelled
            // before the dispatcher ran its body (the body, and
            // its finally with it, never executes), and the engine
            // load failure that returns before the try. The body
            // settles Done/Cancelled and the foreground itself on
            // every path it runs, so a state still Running is this
            // job's alone to settle; Done needs only the field
            // cleared. batchJob is cleared last, after the cleanup
            // above: until then startBatch still refuses (the
            // field is non-null), so no new batch can take the
            // field, the state or the foreground that this handler
            // is still settling.
            if (batchJob === job) {
                // A Running state still holds this job's batch
                // log (when the body ran far enough to publish
                // any): carry it into Cancelled so the panel
                // keeps it, as the body's own cancel path does.
                val running = _state.value as? BatchState.Running
                if (running != null) {
                    // A job cancelled before its body ran never
                    // reached the body's own cancel cleanup: take
                    // back every output no result has settled.
                    // (When the body did run and cancelled itself,
                    // it already settled Cancelled above, so this
                    // branch is not taken a second time.) The
                    // deletes are DocumentsProvider binder calls and
                    // this handler runs synchronously in the
                    // cancelling thread for such a job -- the main
                    // thread when the UI/notification cancel lands --
                    // so dispatch them on IO under NonCancellable
                    // (as the UI-side take-backs do) and settle the
                    // state only after they finish: batchJob stays
                    // set until then, so startBatch still refuses
                    // meanwhile, exactly as the cleanup above says.
                    scope.launch {
                        try {
                            withContext(NonCancellable + Dispatchers.IO) {
                                unfinishedItems(items, completedCount.get())
                                    .forEach { deleteOutput(it) }
                            }
                        } finally {
                            _state.value =
                                BatchState.Cancelled(running.batchLog, running.total)
                            stopForegroundCompat()
                            stopSelf()
                            if (batchJob === job) batchJob = null
                        }
                    }
                } else {
                    batchJob = null
                }
            }
        }
        // LAZY above: the field and handler are in place before the
        // body can run or complete.
        job.start()
        return BatchStart.Started
    }

    // Take back one item's prep-created output (see
    // shouldDeleteBatchOutput). A delete that fails is only a
    // leftover empty/partial file; never let it fail the job.
    private fun deleteOutput(item: BatchItem) {
        runCatching {
            DocumentFile.fromSingleUri(this, item.output)?.delete()
        }.onFailure { android.util.Log.e(TAG, "failed to delete output for ${item.displayName}", it) }
    }

    fun cancel() {
        // Signal only. The batch job observes the cancellation at
        // its next step (or finishes its native call, which polls
        // the flag above) and its completion path sets Cancelled,
        // clears batchJob and deletes the current item's temp file.
        // Clearing state or the job here would let the still-running
        // loop resurrect Running for the remaining items and a
        // quick restart would launch a second loop beside it.
        runCatching { Cia3ds.get(this).cancel() }
        batchJob?.cancel()
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
    }

    private fun startForegroundCompat(total: Int, done: Int, failed: Int, percent: Int = 0) {
        // The type argument needs API 29; minSdk is 24, so the
        // two-arg call serves the older versions.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification(total, done, failed, percent), serviceTypeData())
        } else {
            startForeground(NOTIF_ID, buildNotification(total, done, failed, percent))
        }
    }

    private fun updateNotification(total: Int, done: Int, failed: Int, percent: Int = 0) {
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (nm.areNotificationsEnabled()) {
            try {
                nm.notify(NOTIF_ID, buildNotification(total, done, failed, percent))
            } catch (_: SecurityException) {
            }
        }
    }

    private fun buildNotification(total: Int, done: Int, failed: Int, percent: Int = 0): Notification {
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
        // A one-item job reports the item's own percent; a batch
        // reports items done out of the total.
        val single = total == 1
        val text = when {
            single -> getString(R.string.notif_text_percent, percent.coerceIn(0, 100))
            failed > 0 -> getString(R.string.notif_text_with_failures, done, total, failed)
            else -> getString(R.string.notif_text, done, total)
        }
        return NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setProgress(if (single) 100 else total, if (single) percent.coerceIn(0, 100) else done, false)
            .setOngoing(true)
            .setContentIntent(pi)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.batch_cancel),
                cancelPi,
            )
            .build()
    }

    private fun postDoneNotification(results: List<BatchResult>) {
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.count { it.result is DecryptResult.Failure }
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_done_title))
            .setContentText(getString(R.string.notif_done_text, ok, skipped, failed))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try {
            nm.notify(NOTIF_DONE_ID, notif)
        } catch (_: SecurityException) {
        }
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            stopForeground(true)
        }
    }

    private fun serviceTypeData(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 0xC1A
        private const val NOTIF_DONE_ID = 0xC1B
        const val ACTION_CANCEL = "io.github.cia3ds.action.CANCEL_JOB"
        fun bindIntent(ctx: Context) = Intent(ctx, DecryptionService::class.java)

        // Start the foreground service (which the bound startBatch
        // call then puts in the foreground). False when the system
        // refuses -- e.g. the Android 15 dataSync daily budget is
        // already spent -- so the caller can show that instead of
        // crashing; ContextCompat picks startService pre-API 26.
        fun launch(ctx: Context): Boolean = try {
            ContextCompat.startForegroundService(ctx, bindIntent(ctx))
            true
        } catch (e: Exception) {
            android.util.Log.e(TAG, "failed to start foreground service", e)
            false
        }
    }
}

// The outcome of DecryptionService.startBatch, handed back to the
// binder caller. Started: the job owns these items from here.
// Busy: a previous job (or its finishing native call) still owns
// the service, so nothing was started. StartFailed: the service
// could not enter the foreground; it publishes the failed Done
// itself. On either refusal the caller still owns the
// prep-created outputs and must take them back and say so.
enum class BatchStart {
    Started,
    Busy,
    StartFailed,
}

data class BatchItem(
    val source: BatchSource,
    val output: Uri,
    val displayName: String,
    val inputSizeBytes: Long = 0L,
    // The settled verdict for this item when one has run (batch
    // prep settles unsettled entries by sniffing them before naming
    // the output; a single direct file may still be Unknown here).
    // An NdsInfo riding on the verdict is reused by the service
    // for dispatch (opsFor) instead of re-sniffing -- nativeProcessNds
    // gates the input itself -- while an item settled by prefix
    // alone (Nds with no info) or still Unknown is sniffed by the
    // service, and a failed sniff fails the item instead of being
    // carried here as a null that reads as "3DS engine".
    val verdict: NdsVerdict = NdsVerdict.Unknown,
    // The entry-name facts the space charges need, set once at prep
    // where the entry name is known: whether the entry is a .cia
    // (an unsettled one is charged as DSiWare) and whether it is a
    // 3DS ROM name. Never re-derived by the service from
    // displayName, which is only a human-readable label.
    val isCia: Boolean = false,
    val isThreeDsRom: Boolean = false,
    // The Wii U job for a single disc-image item, null for every
    // 3DS/NDS item and for a title-folder item (its source says
    // folder, which needs no op): the service dispatches on it
    // instead of the sniff verdict, reads the key candidates from
    // the Wii U key store at run time and hands them to the native
    // engine, which matches the disc and title keys itself. Key
    // values are never stored here (or logged): only the op and
    // the estimated output size the space preflight charges
    // (wiiuSpaceDestBytes at the UI's probe), 0 when no probe
    // estimated one.
    val wiiuOp: WiiuOp? = null,
    val wiiuOutputBytes: Long = 0L,
)

sealed interface BatchSource {
    data class Direct(val uri: Uri) : BatchSource
    data class ZipEntry(val zipUri: Uri, val entryName: String, val entryIndex: Int) : BatchSource

    // A picked Wii U title folder: its tree Uri and the kind
    // detected at pick time (null when no detection settled).
    // The service rebuilds the title from the tree at run time
    // and writes WUA only -- the folder source carries the whole
    // job, no op field rides beside it.
    data class Folder(val treeUri: Uri, val kind: WiiuFolderKind?) : BatchSource
}

data class BatchResult(
    val name: String,
    val result: DecryptResult,
    val log: List<String> = emptyList(),
    val metadata: DecryptMetadata = DecryptMetadata(),
)

sealed interface BatchState {
    data object Idle : BatchState
    // Carries the batch log up to the cancel, so a cancelled
    // batch keeps its log on screen like a finished one does, and
    // the total, so the UI can tell a single cancel from a batch
    // cancel after relaunch (when no input is loaded to say which
    // it was).
    data class Cancelled(
        val batchLog: List<String> = emptyList(),
        val total: Int = 0,
    ) : BatchState
    data class Running(
        val index: Int,
        val total: Int,
        val currentName: String,
        val finishedSoFar: List<BatchResult>,
        val currentLog: List<String>,
        val currentPercent: Int = 0,
        val currentMetadata: DecryptMetadata = DecryptMetadata(),
        val statusMessage: String = "",
        val requestedFormat: OutputFormat,
        val requestedNdsFormat: NdsOutputFormat,
        // The whole batch log so far (header, one section per
        // item, the running item's lines included): what the
        // batch log panel shows.
        val batchLog: List<String> = emptyList(),
    ) : BatchState
    data class Done(
        val results: List<BatchResult>,
        val requestedFormat: OutputFormat,
        val requestedNdsFormat: NdsOutputFormat,
        val batchLog: List<String> = emptyList(),
    ) : BatchState
}

private fun spaceLogLine(
    inputBytes: Long,
    neededBytes: Long,
    availableBytes: Long,
    failed: Boolean,
): String =
    "space preflight ${if (failed) "failed" else "ok"}: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

private const val MAX_PER_FILE_LOG = 50000
// Bounds a leaked wake lock; job completion releases it long
// before this in every realistic batch.
private const val WAKE_LOCK_TIMEOUT_MS = 86_400_000L
private const val TAG = "cia3ds-service"
