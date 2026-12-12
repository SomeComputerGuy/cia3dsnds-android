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
import android.provider.DocumentsContract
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
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.alreadyDecryptedNoOp
import io.github.cia3ds.ui.MainActivity
import io.github.cia3ds.util.ARCHIVE_TMP_DIR_NAME
import io.github.cia3ds.util.ArchiveExtract
import io.github.cia3ds.util.ArchiveKind
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.SpaceVolumes
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.sweepArchiveTmpDir
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.extractArchiveEntryToTemp
import io.github.cia3ds.util.inputNeedsStaging
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.spaceChargeBytes
import io.github.cia3ds.util.spaceFlagsForVerdict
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
    // Why the current job is being cancelled, set by cancel()
    // before the job is signalled: the completion paths publish
    // it on BatchState.Cancelled so the UI can tell a user stop
    // from the Android 15 foreground-time-limit stop instead of
    // reporting both as "cancelled by user". Reset in startBatch
    // only once a start is accepted (after the Busy guards), so a
    // refused start cannot overwrite the reason of a job that is
    // still stopping.
    @Volatile private var cancelReason: CancelReason = CancelReason.User
    // True from cancel() until this job settles: published on
    // BatchState.Running so the bottom bar shows "Stopping…" (and
    // stops offering Stop) while the job waits for the native
    // call it cancelled to actually return. Reset in startBatch
    // on the same terms as cancelReason.
    @Volatile private var stopping = false

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancel()
            return START_NOT_STICKY
        }
        // startForegroundService imposes a ~5 s deadline: enter the
        // foreground here, not in the binder call behind it, whose
        // active-job guard could return without ever calling
        // startForeground. The callers launch() and then call
        // startBatch() in one main-thread block, so this callback
        // always runs after that block -- by then either a job is
        // running (batchJob set, already in the foreground itself:
        // nothing to do here) or the start was refused or already
        // settled (busy, StartFailed, or a job that finished before
        // the looper got here: batchJob null, and nobody else will
        // ever take the foreground this start owes). Starting a
        // placeholder then would leave an orphan "running"
        // notification whose Cancel does nothing, so with no job:
        // enter the foreground to meet the deadline, then leave it
        // and stop -- for this startId only, so a newer start's
        // foreground is never stopped out from under it.
        if (batchJob == null) {
            try {
                startForegroundCompat(1, 0, 0)
                stopForegroundCompat()
                stopSelf(startId)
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
    // foreground, then stop being a started service. The
    // foreground itself stops here, at once, within the system's
    // deadline: only the published Cancelled state waits -- the
    // job's collect does not return until the native call it
    // cancelled has returned, which may reasonably take longer
    // than the deadline the foreground stop has to meet. The
    // time-limit line itself is written by that cancel path (to
    // both logs); this timeout writes none.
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

    // The current/last job's append-only log, outside the per-tick
    // BatchState above: set once when a job creates its BatchLog
    // and read incrementally (by cursor, on its conflated version
    // flow) by the UI mirror. A progress publish therefore never
    // copies the log, and a finished job's log stays readable
    // until the next job replaces it.
    private val _batchLog = MutableStateFlow<BatchLog?>(null)
    val batchLog: StateFlow<BatchLog?> = _batchLog.asStateFlow()

    // One job model: every decrypt is a list of items here -- a
    // batch is many archive entries, a single decrypt (file or
    // single archive entry) is a one-item list -- so every job runs in this
    // foreground service and keeps running in the background.
    // The outcome of a startBatch call, handed back to the binder
    // caller: Started means the service owns these items from
    // here; Busy
    // and StartFailed are refusals -- no job was started for these
    // items, so the caller still owns any pre-created outputs
    // (a single-file picker's file; a deferred batch item
    // created nothing yet) and must take them back and tell the
    // user. The service
    // publishes the failed Done itself on StartFailed, but does not
    // delete the outputs there: startBatch runs on the caller's
    // (main) thread, each delete is a DocumentsProvider binder
    // call, and the caller already takes them back on either
    // refusal (on IO). Returning Unit here would drop the request
    // silently: the caller could neither clean up nor say
    // anything.
    // isBatch is the dispatcher's own classification (a batch whose
    // prep yielded one item is still a batch): it rides on every
    // BatchState this job publishes, so the UI never has to guess
    // single-vs-batch from item counts. ignoreLowSpace is the
    // single job's low-space Continue: the user was already warned
    // by the preflight and chose to start anyway, so the per-item
    // space checks below must not refuse the same job again.
    fun startBatch(
        items: List<BatchItem>,
        format: OutputFormat,
        ndsFormat: NdsOutputFormat = NdsOutputFormat.Nds,
        isBatch: Boolean,
        ignoreLowSpace: Boolean = false,
    ): BatchStart {
        // The single view's format/trim fallback notices, per
        // item, shared by every settle summary below: a batch
        // success saved as .cia instead of the requested rebuild
        // format, or saved untrimmed, must not read as plain ok in
        // the summary. Same conditions as FormatFallbackWarning
        // in the UI.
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
        // The one job-settle tail, used by the finished path, the
        // unexpected-failure catch, the engine-load failure and
        // the StartFailed refusal below: finish the BatchLog
        // summary, append it to the log file when this job started
        // one (the caller starts LogStream before settling -- at
        // job start on the running paths, in the engine-load
        // branch on that path), publish Done, leave the foreground
        // and post the done notification. The StartFailed refusal
        // is the one documented exception -- no job ran and the
        // foreground was never entered, so it writes no log file
        // and posts no notification (the caller shows the
        // failure) -- passed explicitly as writeLogFile/notify
        // false. stopSelf here is repeated idempotently by the
        // job body's finally on the running paths, which still
        // clears batchJob last, after it.
        fun settleDone(
            batchLog: BatchLog,
            results: List<BatchResult>,
            writeLogFile: Boolean = true,
            notify: Boolean = true,
        ) {
            val summary = batchLog.finish(results, { ok, skipped, failed ->
                getString(R.string.batch_done_summary, ok, skipped, failed)
            }, fallbackLine)
            if (writeLogFile) {
                summary.forEach { LogStream.append(it) }
                LogStream.stop()
            }
            _batchLog.value = batchLog
            _state.value = BatchState.Done(results, format, ndsFormat, isBatch)
            stopForegroundCompat()
            if (notify) postDoneNotification(results)
            stopSelf()
        }
        // Refuse while a batch job has not finished (batchJob is
        // non-null from launch until its finally clears it: a
        // cancelled job is no longer active but still owns the
        // state, log and foreground cleanup, and its collect only
        // returns once its native call has really returned). A
        // second loop started then would share the log, the state
        // flow and the work directory with the settling job. The
        // refusal must not stop the foreground or the service:
        // the job owns them and will. This is an internal safety
        // net only: a stopping job stays Running(stopping=true)
        // until its collect returns, so the UI offers no start
        // that could trip it, and it carries no user-facing
        // message -- the one log line below is its only trace.
        fun stillStopping() {
            val line = getString(R.string.service_still_stopping)
            // Panel side: once the settling job has finished its
            // log, BatchLog routes this to the tail after the
            // summary (finish ended the sections), matching the
            // file side below.
            _batchLog.value?.append(line)
            // Queued like every other caller-thread line: startBatch
            // runs on the main thread, and the file write must not
            // run there (see LogStream.appendUiLine). The previous
            // job's stop drains the queue before closing its
            // writer, so the line still lands in that job's log.
            LogStream.appendUiLine(this@DecryptionService, line)
        }
        if (batchJob != null) {
            stillStopping()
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
            // No job will run for these items. Any pre-created
            // outputs stay the caller's to take back on this
            // refusal (see the startBatch doc): deleting them here
            // would run provider binder deletes on the caller's
            // main thread, and the caller does it on IO anyway.
            val msg = getString(R.string.error_service_start_failed)
            val failedResults = items.map { BatchResult(it.displayName, DecryptResult.Failure(msg)) }
            val batchLog = BatchLog(SessionInfo.header())
            settleDone(batchLog, failedResults, writeLogFile = false, notify = false)
            return BatchStart.StartFailed
        }
        // This job starts (the Busy guard above refused nothing):
        // clear the previous job's stopping mark and cancel reason
        // here, not at entry, so a refused start cannot clear the
        // mark -- or overwrite a foreground-time-limit reason --
        // under the job that is still stopping.
        stopping = false
        cancelReason = CancelReason.User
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
            0, items.size, "",
            requestedFormat = format,
            requestedNdsFormat = ndsFormat,
            isBatch = isBatch,
        )
        // Items whose result has landed, counted outside the job
        // body so the completion backstop below can tell (for a
        // job cancelled before its body ever ran) how many leading
        // outputs are already settled and take back only the rest.
        val completedCount = AtomicInteger(0)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val thisJob = coroutineContext[Job]!!
            // The job's staged archive session: the pick's own
            // session when its archive items carry one (the stage
            // its scan and prep already made; the pick dropped its
            // reference when it handed the session to this job,
            // so this job owns it and deletes the stage here at
            // job end), null in a direct-files job, which stages
            // nothing.
            val stagedSession = items.firstNotNullOfOrNull { item ->
                (item.source as? BatchSource.ArchiveEntry)?.session
            }
            // The job's pending staged-copy charge, held here: an
            // archive item that passes its pre-extract check with
            // the charge still pending consumes it (its extraction
            // then stages, or finds the pick's stage already made);
            // one that fails that check before extracting -- or an
            // extract that fails before any stage exists -- leaves
            // it pending for the next archive item, instead of a
            // prep-time stamp on the first created item losing it.
            var pendingStagedBytes = 0L
            val engine = try {
                Cia3ds.get(this@DecryptionService)
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "Cia3ds.get failed", t)
                val failure = DecryptResult.Failure(t.message ?: "load failed")
                val failedResults = items.map { BatchResult(it.displayName, failure) }
                val header = SessionInfo.header()
                val batchLog = BatchLog(header)
                val errLine = "ERR: failed to load native engine: ${t.message}"
                batchLog.append(errLine)
                // Nothing ran for any item: take back every
                // pre-created output (a deferred batch item
                // created nothing yet, so there is none).
                items.forEach { deleteOutput(it) }
                LogStream.start(this@DecryptionService, header)
                LogStream.append(errLine)
                settleDone(batchLog, failedResults)
                // The job ends here without running: its staged
                // copy ends with it (the pick dropped its
                // reference at hand-off, so nothing else closes
                // it).
                stagedSession?.close()
                return@launch
            }
            val tmpRoot = cacheDir.resolve(ARCHIVE_TMP_DIR_NAME).apply { mkdirs() }
            // Sweep temps orphaned by a process death mid-job,
            // which nothing else deletes. Everything present is
            // stale here: startBatch's guards mean no batch or
            // native job is active, and pick-time entry temps are
            // deleted by their own finally before the batch they
            // feed can start. The one exception spared is this
            // job's own staged copy when the pick handed its
            // session in: the stage is live, not orphaned. (A new
            // archive scan sweeps the same dir at pick time; this
            // is the backstop for a job started from a pick whose
            // process died after the scan.)
            sweepArchiveTmpDir(
                this@DecryptionService,
                stagedSession?.stagedFiles() ?: emptySet(),
            )
            val results = mutableListOf<BatchResult>()
            // The live output uri of each deferred item whose
            // file the service has created at its start (index ->
            // uri: the ".part" name while the item runs, the
            // reserved final name once renamed on success), and
            // the reserved final name of each ".part" still
            // awaiting that rename. A cancel/failure cleanup takes
            // back the file that actually exists for an item
            // before its result lands; an item never reached
            // created nothing, so its entry is absent.
            val createdOutputUris = mutableMapOf<Int, Uri>()
            val partOutputNames = mutableMapOf<Int, String>()
            var failed = 0
            // The session header is computed once for this job and
            // shared by the BatchLog and the log file, so the two
            // start with identical lines (see LogStream.start).
            val header = SessionInfo.header()
            val batchLog = BatchLog(header)
            _batchLog.value = batchLog
            LogStream.start(this@DecryptionService, header)
            LogStream.append("== batch start: ${items.size} item(s) ==")
            // The job's one staged archive copy (stagedSession,
            // above): a pipe-backed archive is staged once for
            // the pick and every extraction reads it, instead of
            // a fresh whole-archive copy per item. Deleted in the
            // finally below, on every exit including cancellation.
            // The one volume resolution for this batch, taken
            // lazily at the first item's first space check and
            // reused by every item and phase: resolving the cache
            // volume is a local StatFs and the destination volume
            // an fd open on the first checked item's just-created
            // output, every output
            // of this batch lands in the same folder on the same
            // volume. refreshed() at an item's first space check
            // (checkSpace below) re-reads both volumes -- the
            // previous item's output and temp deletion -- without
            // re-resolving the destination volume to a path: it
            // re-opens the current item's output uri and StatFs'es
            // it through its fd. The current item's output, not
            // the resolution-time one: a failed, skipped or
            // cancelled item's output is taken back (deleted) and
            // a successful ".part" output is renamed, either of
            // which can invalidate the resolution-time uri, so
            // re-opening it would fail at
            // every later refresh and keep gating later items on
            // the batch-start destination snapshot. An archive extract
            // refreshes the cache side only (refreshedCache()
            // below): extraction wrote only its temp there, so
            // the destination snapshot cannot have moved.
            var spaceVolumes: SpaceVolumes? = null
            // The item index these volumes were last refreshed for
            // (or resolved at): checkSpace refreshes an item's
            // volumes once, at its first check.
            var spaceVolumesRefreshedForItem = -1
            try {
                items.forEachIndexed { index, item ->
                    ensureActive()
                    LogStream.append("")
                    LogStream.append("== ${index + 1}/${items.size} ${item.displayName} ==")
                    batchLog.beginItem(index, items.size, item.displayName)
                    // The item's lines live only in batchLog's
                    // section for this item: addLog appends there
                    // (O(1), no publish, no second copy anywhere --
                    // BatchResult carries no log copy). publish()
                    // carries no log either: progress, metadata and
                    // status only, never a copy of the results
                    // list. The UI
                    // mirror pulls new lines from batchLog by
                    // cursor whenever its (conflated) version flow
                    // moves, so a burst of engine lines is one
                    // catch-up read, not one publish per line.
                    fun addLog(line: String) {
                        batchLog.append(line)
                    }
                    var currentPercent = 0
                    var currentStatus = ""
                    var lastNotifiedPercent = 0
                    var currentMetadata = DecryptMetadata()
                    fun publish() {
                        // A cancelled job must never resurrect Running:
                        // cancel() leaves the state to this job's own
                        // completion below, and late progress/log emits
                        // from a native call that is finishing under the
                        // NonCancellable shield land here first.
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

                    // The one low-space failure construction, used by
                    // the pre-extract, pre-sniff and post-sniff checks
                    // alike: log lines recorded, Failure built.
                    fun lowSpaceFailure(needed: Long, available: Long): DecryptResult {
                        val err = spacePreflightLogLine("failed", item.inputSizeBytes, needed, available)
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
                    // zipTemp only at the pre-extract
                    // charge: once the temp exists its bytes are
                    // already out of the free total. The staged copy
                    // a pipe-backed archive needed also rides that
                    // pre-extract charge, as the job's pending
                    // charge (pendingStagedBytes): charged on the
                    // first archive item that actually reaches
                    // extraction, cleared once the session holds the
                    // stage, and carried over items that fail before
                    // extracting. needsStaging (a pipe-backed direct
                    // input the native side stages whole -- see
                    // inputNeedsStaging) at the pre/post-sniff
                    // charges, where the staged copy is not yet out
                    // of the free total; an archive item's temp is a
                    // regular file the native side reads by fd, so
                    // it never needs staging. It arrives as a
                    // provider invoked only when this charge's
                    // flags would use it (a 3DS charge): the
                    // multiplier ignores staging for NDS/TWL, so
                    // the probe (a provider round-trip) never runs
                    // for those, nor for any pre-extract charge.
                    fun spaceCharge(
                        verdict: NdsVerdict,
                        needsStaging: () -> Boolean = { false },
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

                    // The batch's one volume resolution (see the
                    // batch-level spaceVolumes above), taken lazily
                    // at the first space check from that item's
                    // output: every output of this batch is in the
                    // same folder on the same volume. Later items
                    // refresh both volumes once, at their first
                    // check, against this item's output (created at
                    // its start and not yet deleted or renamed) --
                    // the previous item's output shrank the destination and its temp
                    // deletion freed cache again. Only an item with
                    // an output refreshes: a prep-decided no-op or
                    // prep failure never reaches a space check, so
                    // the refresh never falls back to a previous
                    // item's taken-back output.
                    fun checkSpace(cacheNeededBytes: Long, destNeededBytes: Long): SpaceCheckResult {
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

                    var tempFile: java.io.File? = null
                    // One item, producing its result: every early exit
                    // (pre-extract space, extract failure) returns a
                    // result here and falls through to the shared
                    // completion tail below, so the take-back, the
                    // result recording, the log-file line and the
                    // trailing ensureActive exist exactly once.
                    suspend fun runItem(): DecryptResult {
                        // The already-decrypted skip: decided here
                        // in its prep-carried and direct-profile
                        // forms (before any extraction, staging
                        // probe or space charge), and again below
                        // on the authoritative sniff's info/profile
                        // (before the space gate). A skipped item
                        // writes nothing: its output created at
                        // this item's start, if one exists by the
                        // later decision, is taken back by the
                        // non-Success cleanup like every result
                        // that wrote nothing.
                        fun alreadyDecryptedSkip(): DecryptResult {
                            val line = getString(R.string.error_already_decrypted)
                            addLog(line)
                            LogStream.append(line)
                            publish()
                            return DecryptResult.AlreadyDecrypted
                        }
                        // The prep-decided failure: prep could not
                        // hand this entry a real item (its type
                        // never settled, or its output file could
                        // not be created), so it is recorded failed
                        // here -- named in this section, counted in
                        // the summary -- without extracting,
                        // charging space or running the engine,
                        // like every other already-recorded outcome.
                        item.prepFailure?.let { failure ->
                            val line = "ERR: ${failure.message}"
                            addLog(line)
                            LogStream.append(line)
                            publish()
                            return failure
                        }
                        // A prep-decided no-op is the one item
                        // with neither a pre-created output nor a
                        // reserved (deferred) one: skip it without
                        // creating anything. A deferred item
                        // proceeds -- its file is created below,
                        // after the decisions that can still skip
                        // it here without one.
                        if (item.output == null && item.outputName == null) {
                            return alreadyDecryptedSkip()
                        }
                        // The raw input name for the no-op
                        // decisions below (#6): prep's carried
                        // name, never re-derived from the
                        // displayName label (the single-picker
                        // fallback stays for items built outside
                        // prep, whose displayName is the picked
                        // file's own name).
                        val inputName = item.inputName.ifEmpty { item.displayName }
                        // The item's 3DS profile, carried from prep
                        // or the single-file preview when one was
                        // handed along (Settled, null included): the
                        // service decides from it and never sniffs
                        // this uri again -- a pipe-backed direct
                        // input settles null on every sniff, so a
                        // retry here would only repeat it. An item
                        // nobody profiled (NotTried; every archive entry,
                        // whose profile prep never sniffs) is sniffed
                        // once, below or here: a direct 3DS input up
                        // front (header preads only), so a decided
                        // no-op needs no staging probe and no space
                        // charge either. A carried NDS info decides
                        // here too, before an archive entry is extracted
                        // for a second time.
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
                        // The item's output, now that every
                        // decision that can skip the item without
                        // a file has passed: a pre-created single
                        // output as handed, else the deferred
                        // batch file created at this item's start
                        // -- "<resname>.part" where the provider
                        // supports rename (renamed to the reserved
                        // name on success, by the completion tail
                        // below), the reserved name itself where
                        // it does not. From here at most this one
                        // file exists unfinished if the process
                        // dies mid-item.
                        val outputUri = item.output ?: createDeferredItemOutput(item)
                            ?.let { (uri, isPart) ->
                                createdOutputUris[index] = uri
                                if (isPart) {
                                    partOutputNames[index] = item.outputName!!
                                }
                                uri
                            }
                            ?: run {
                                val err = "could not create output file for ${item.displayName}"
                                android.util.Log.e(TAG, err)
                                addLog("ERR: $err")
                                LogStream.append("ERR: $err")
                                publish()
                                return DecryptResult.Failure(err)
                            }
                        val inputUri: Uri = when (val src = item.source) {
                            is BatchSource.Direct -> src.uri
                            is BatchSource.ArchiveEntry -> {
                                // Charge the full archive peak (the
                                // extracted temp in cache included,
                                // as the UI's peak preflight does,
                                // plus the job's pending staged-copy
                                // charge while its session holds no
                                // stage yet) before writing any of
                                // it. The temp
                                // lands in cache, so without this a
                                // job started past a low-space
                                // warning -- or started just before
                                // the disk filled -- would write
                                // gigabytes into cache until ENOSPC
                                // and report only a generic extract
                                // failure. A session already holding
                                // the stage (the pick staged it)
                                // needs no charge: its bytes are
                                // already out of the free total.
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
                                // A low-space Continue already warned
                                // the user: do not refuse the same
                                // charge again here.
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
                                addLog("extracting ${src.entryName} from archive…")
                                LogStream.append("extracting ${src.entryName} from archive…")
                                publish()
                                val extracted = extractArchiveEntryToTemp(
                                    this@DecryptionService, src.archiveUri, src.archiveName,
                                    src.entryIndex, src.entryName, item.inputSizeBytes, tmpRoot,
                                    kind = src.kind, session = src.session,
                                )
                                // The stage now exists: the pending
                                // charge is spent. An extract that
                                // failed before staging anything
                                // leaves it pending for the next
                                // archive item.
                                if (src.session.stagedBytesFor(src.archiveUri) > 0L) {
                                    pendingStagedBytes = 0L
                                }
                                // Take ownership of the temp before
                                // the next cancellation point: a
                                // cancel during extraction deletes
                                // the temp inside extractArchiveEntryToTemp
                                // and throws, while one landing after
                                // it returns is seen at the
                                // ensureActive below, where the
                                // per-item finally must already see
                                // the file to delete it.
                                if (extracted is ArchiveExtract.Extracted) {
                                    tempFile = extracted.file
                                }
                                ensureActive()
                                if (extracted is ArchiveExtract.Refused) {
                                    // The extract-time twin of the
                                    // scan refusals: the same plain
                                    // message (with its figures, for
                                    // a too-large dictionary) instead
                                    // of one generic extract failure.
                                    val msg = archiveRefusalText(
                                        this@DecryptionService, extracted.reason,
                                        extracted.neededBytes, extracted.limitBytes,
                                    )
                                    val err = "archive extract refused for ${src.entryName}: $msg"
                                    android.util.Log.e(TAG, err)
                                    addLog("ERR: $err")
                                    LogStream.append("ERR: $err")
                                    publish()
                                    return DecryptResult.Failure(msg)
                                }
                                val tmp = (extracted as ArchiveExtract.Extracted).file
                                // The extraction just wrote the temp
                                // into the cache volume: the volumes
                                // snapshot taken for the pre-extract
                                // check overstates free space by the
                                // temp's size from here on. Refresh
                                // the cache side only: extraction
                                // wrote nothing to the destination,
                                // so its snapshot cannot have moved
                                // (re-opening this item's output uri
                                // could never change it). The
                                // pre-sniff check then gates on
                                // fresh cache free space.
                                spaceVolumes = spaceVolumes?.refreshedCache()
                                Uri.fromFile(tmp)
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
                        // Whether the native side will stage this
                        // input whole into cache (a direct file on
                        // a pipe/streaming provider; an archive item's
                        // temp is a regular file it reads by fd).
                        // Lazy: probing opens the provider, and the
                        // charge reads it only for a 3DS charge (see
                        // spaceCharge) -- an NDS/TWL item, a decided
                        // no-op above, or a job the user continued
                        // past low space never pays for the probe.
                        // When it does run it runs once, here on the
                        // job's IO thread, and the charge is drawn
                        // on it at the pre- and post-sniff checks
                        // alike.
                        val itemNeedsStaging by lazy {
                            if (item.source is BatchSource.Direct) {
                                inputNeedsStaging(this@DecryptionService, inputUri)
                            } else {
                                false
                            }
                        }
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
                        if (!ignoreLowSpace && item.verdict != NdsVerdict.NotNds) {
                            val charge = spaceCharge(
                                item.verdict,
                                needsStaging = { itemNeedsStaging },
                            )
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
                        // The deciding sniff for an item the carried
                        // verdict could not decide: a 3DS item's
                        // header profile, sniffed on the input (for
                        // an archive entry, on its extracted temp -- the
                        // extraction was the sniff, and no second
                        // one follows) -- unless the item already
                        // carries a settled profile (prep, a preview,
                        // or the up-front sniff above), in which case
                        // that profile decides here and this uri is
                        // never sniffed twice. A decided no-op skips
                        // here, before the space gate, so no charge
                        // can fail it and no engine runs for it.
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
                                    output = outputUri,
                                    ops = ndsFormat.opsFor(sniffedInfo),
                                    originalName = item.displayName,
                                    // The size this item already
                                    // carries (pick query or archive
                                    // scan stamp): native's staging
                                    // hint, not a provider query per
                                    // item -- an archive item's
                                    // file:// temp has no provider
                                    // to ask, and needs none.
                                    inputSizeBytes = item.inputSizeBytes
                                        .takeIf { it > 0 } ?: -1L,
                                )
                            } else {
                                engine.decryptAsFlow(
                                    input = inputUri,
                                    output = outputUri,
                                    format = format,
                                    originalName = item.displayName,
                                )
                            }
                            var result: DecryptResult? = null
                            updates.collect { upd ->
                                when (upd) {
                                    is DecryptUpdate.Progress -> {
                                        // The native side posts per
                                        // chunk (~256 KiB); only a
                                        // percent or message change
                                        // is worth a state publish.
                                        // The notification post
                                        // below is gated the same
                                        // way, and only for a
                                        // one-item job.
                                        val changed = upd.percent != currentPercent ||
                                            (upd.message.isNotEmpty() && upd.message != currentStatus)
                                        currentPercent = upd.percent
                                        if (upd.message.isNotEmpty()) currentStatus = upd.message
                                        if (changed) publish()
                                        // Only a one-item job's
                                        // notification shows the
                                        // percent (buildNotification):
                                        // a batch's shows items
                                        // done/total, posted at item
                                        // boundaries (the
                                        // updateNotification at this
                                        // item's start), so re-posting
                                        // per percent would send
                                        // thousands of identical
                                        // notifications -- and shed
                                        // the boundary update behind
                                        // them -- for no visible
                                        // change.
                                        if (items.size == 1 && upd.percent != lastNotifiedPercent) {
                                            lastNotifiedPercent = upd.percent
                                            updateNotification(items.size, index, failed, upd.percent)
                                        }
                                    }
                                    is DecryptUpdate.Log -> {
                                        // Append only, no publish: the
                                        // batchLog version flow wakes the
                                        // UI mirror, which pulls this line
                                        // (and any burst around it) by cursor.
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
                                // Only converted an already-decrypted
                                // input: say so per item, with the
                                // format actually written.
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
                                LogStream.append(line)
                                publish()
                            }
                            return result ?: DecryptResult.Failure("engine finished without a result")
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
                        // Lazy, like the staging probe inside it:
                        // the branches above (a pre-sniff low, a
                        // failed sniff, a low-space Continue) never
                        // draw this charge, so neither the charge
                        // nor its probe runs for them.
                        val sniffedCharge by lazy {
                            spaceCharge(
                                if (sniffedInfo != null) NdsVerdict.Nds(sniffedInfo) else NdsVerdict.NotNds,
                                needsStaging = { itemNeedsStaging },
                            )
                        }
                        return if (preSniffLow != null) {
                            lowSpaceFailure(preSniffLow.needed, preSniffLow.available)
                        } else if (sniffResult is NdsSniffResult.Failed) {
                            val err = "NDS sniff failed: ${sniffResult.reason}"
                            addLog("ERR: $err")
                            LogStream.append("ERR: $err")
                            publish()
                            DecryptResult.Failure(err)
                        } else if (ignoreLowSpace) {
                            val msg = "space preflight skipped: user continued past the low-space warning"
                            android.util.Log.w(TAG, msg)
                            addLog(msg)
                            LogStream.append(msg)
                            runEngineCancellable()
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
                                preSniffCharge == sniffedCharge
                            } ?: checkSpace(sniffedCharge.first, sniffedCharge.second)) {
                            is SpaceCheckResult.Low -> lowSpaceFailure(space.needed, space.available)
                            is SpaceCheckResult.Ok -> {
                                val msg = spacePreflightLogLine("ok", item.inputSizeBytes, space.needed, space.available)
                                android.util.Log.i(TAG, msg)
                                addLog(msg)
                                LogStream.append(msg)
                                runEngineCancellable()
                            }
                            SpaceCheckResult.Unknown -> {
                                val msg = "space preflight unknown: inputBytes=${item.inputSizeBytes}"
                                android.util.Log.w(TAG, msg)
                                addLog(msg)
                                LogStream.append(msg)
                                runEngineCancellable()
                            }
                        }
                    }
                    var r = try {
                        runItem()
                    } finally {
                        // Each item deletes its own temp here, on
                        // every exit including cancellation.
                        tempFile?.let { runCatching { it.delete() } }
                    }
                    // A success written under a ".part" name takes
                    // its reserved final name now: only a renamed
                    // file is reported (and left in the folder) as
                    // this item's output. A rename that fails
                    // fails the item -- recording Success over a
                    // ".part" the user did not ask for would lose
                    // the output as surely as deleting it, and
                    // the non-Success cleanup below takes the
                    // ".part" back with it.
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
                            val err = "could not rename completed output to $partName"
                            android.util.Log.e(TAG, err)
                            addLog("ERR: $err")
                            LogStream.append("ERR: $err")
                            publish()
                            r = DecryptResult.Failure(err)
                        }
                    }
                    if (shouldDeleteBatchOutput(r)) {
                        // Every non-Success result: the item's
                        // unfinished output -- a ".part" (or, on a
                        // provider without rename, the truncated
                        // final-name file) holding nothing usable,
                        // whether still empty or the partial data
                        // an engine Failure wrote. It must not
                        // survive looking like a real decrypt: a
                        // ".part" never does, and the final-name
                        // file is taken back with it.
                        deleteOutput(item, createdOutputUris.remove(index))
                        partOutputNames.remove(index)
                    }
                    if (r is DecryptResult.Failure) failed += 1
                    results += BatchResult(item.displayName, r, currentMetadata)
                    completedCount.incrementAndGet()
                    LogStream.append("== batch item ${index + 1} result: $r ==")
                    // A Cancelled result settles on the cancel path
                    // below, never on the finished path: cancel()
                    // sets the native cancel flag before it cancels
                    // this job, so the engine can report Cancelled
                    // (rc 13) while ensureActive() still passes --
                    // and on the last item the loop would then reach
                    // settleDone, publishing Done with summary counts
                    // (finish and the done notification count only
                    // ok/skipped/failed) summing below the item
                    // total. Throwing here lands in the
                    // CancellationException catch with this item's
                    // result recorded (its output already taken back
                    // above) and every unreached item unfinished.
                    if (r is DecryptResult.Cancelled) throw CancellationException()
                    ensureActive()
                }
                settleDone(batchLog, results.toList())
            } catch (e: CancellationException) {
                // collect only returns (by throwing) once the
                // engine flow's producer has finished, and the
                // producer waits inside its NonCancellable native
                // call until that call has returned: by here the
                // native call is done. Until this catch ran, the
                // state stayed the Running this cancel published
                // with stopping=true, so the bar showed
                // "Stopping…" and offered no start.
                // Take back the current item's and every unreached
                // item's output: the current item may hold only
                // its just-created ".part" (or partial engine
                // data in it), the rest hold nothing but a
                // pre-created single output, if any -- a deferred
                // item never reached created no file at all.
                // Items whose result already landed are past the
                // cut and keep their (successful) outputs.
                unfinishedItems(items, results.size).forEachIndexed { off, it ->
                    deleteOutput(it, createdOutputUris[results.size + off])
                }
                // End the item sections first: the cancel lines
                // below are job-level lines, so they land in the
                // log's uncapped tail after the last section's
                // dropped-counter line (panel order = log-file
                // order), never counted dropped inside a section
                // that is at its cap.
                batchLog.closeSections()
                if (cancelReason == CancelReason.ForegroundTimeLimit) {
                    val limitLine = getString(R.string.error_fg_limit)
                    batchLog.append(limitLine)
                    LogStream.append(limitLine)
                }
                batchLog.append("== batch cancelled ==")
                LogStream.append("== batch cancelled ==")
                LogStream.stop()
                _state.value = BatchState.Cancelled(
                    items.size, isBatch, cancelReason, results.toList(),
                )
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
                cutOff.forEachIndexed { off, it ->
                    deleteOutput(it, createdOutputUris[results.size + off])
                }
                val finalResults = results.toList() +
                    cutOff.map { BatchResult(it.displayName, failure) }
                // End the item sections first, as on the cancel
                // path: the error line is a job-level line, so it
                // lands in the tail after the last section's
                // dropped-counter line and before the summary
                // settleDone appends after it -- the same order
                // the log file gets them in.
                batchLog.closeSections()
                val errLine =
                    "ERR: batch stopped unexpectedly: ${t.message ?: "unexpected error"}"
                batchLog.append(errLine)
                LogStream.append(errLine)
                settleDone(batchLog, finalResults)
            } finally {
                // The job's staged archive copy ends with the job,
                // on every exit (done, cancelled, unexpected).
                stagedSession?.close()
                // batchJob is cleared only when this job finishes:
                // a new loop must not start beside it over the same
                // work directory, log and global native cancel flag
                // while this job is still settling. Cleared last,
                // after stopSelf: clearing first would let a new
                // batch take the field in the window before this
                // stopSelf lands, and be killed by it.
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
                // The pick's staged session this job took over when
                // it started (Started: the caller dropped its own
                // reference), derived from the items here because a
                // job cancelled before its body ran never adopted it
                // into the body's stagedSession -- so the body's
                // finally-close cannot be relied on. close() is
                // idempotent (a closed session's second close is a
                // no-op), so closing it here on paths where the body
                // already closed it is harmless.
                val backstopStagedSession = items.firstNotNullOfOrNull { item ->
                    (item.source as? BatchSource.ArchiveEntry)?.session
                }
                // The log itself already sits in this job's
                // BatchLog (read by cursor into the UI mirror);
                // Cancelled carries the total, isBatch, the cancel
                // reason and no results here (a job cancelled
                // before its body ran finished none; a body that
                // ran and cancelled itself settled Cancelled with
                // its real results above), as the body's own
                // cancel path does.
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
                            // The staged archive copy ends here too:
                            // the body never ran (or never reached its
                            // finally), so this backstop is the only
                            // close it gets -- otherwise gigabytes
                            // sit in cache until a later sweep.
                            backstopStagedSession?.close()
                            _state.value = BatchState.Cancelled(
                                running.total, running.isBatch, cancelReason,
                                emptyList(),
                            )
                            stopForegroundCompat()
                            stopSelf()
                            if (batchJob === job) batchJob = null
                        }
                    }
                } else {
                    backstopStagedSession?.close()
                    batchJob = null
                }
            }
        }
        // LAZY above: the field and handler are in place before the
        // body can run or complete.
        job.start()
        return BatchStart.Started
    }

    // Take back one item's output (see shouldDeleteBatchOutput):
    // the file the service created at the item's start when one
    // is handed, else a pre-created output. A delete that fails
    // is only a leftover unfinished file; never let it fail the
    // job.
    private fun deleteOutput(item: BatchItem, createdUri: Uri? = null) {
        val out = createdUri ?: item.output ?: return
        runCatching {
            DocumentFile.fromSingleUri(this, out)?.delete()
        }.onFailure { android.util.Log.e(TAG, "failed to delete output for ${item.displayName}", it) }
    }

    // Creates a deferred batch item's output at its start, in the
    // folder prep reserved its name for: the ".part" name where
    // the created document supports rename (its caller records
    // the reserved final name and renames to it on success), else
    // the reserved final name directly. The rename-support probe
    // reads the just-created ".part" document's own flags -- the
    // authoritative word for that document -- and a provider
    // without rename support takes the probe back unused and gets
    // the final name instead: its one in-progress file then
    // carries the finished name, truncated if the process dies
    // mid-item, where a rename-supporting provider's never does.
    // Returns the created uri and whether it is the ".part" one,
    // or null when no file could be created.
    private fun createDeferredItemOutput(item: BatchItem): Pair<Uri, Boolean>? {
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
        runCatching { part.delete() }
        val direct = dir.createFile("application/octet-stream", finalName) ?: return null
        return direct.uri to false
    }

    // Whether a document's flags carry FLAG_SUPPORTS_RENAME: the
    // probe behind createDeferredItemOutput. A document that
    // cannot be queried reads as no rename support -- the caller
    // then creates the final name directly, which needs no
    // rename and no probe verdict to be right.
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
        // Record why before signalling: the job's completion path
        // reads it when it publishes BatchState.Cancelled.
        cancelReason = reason
        // The job stays published as Running from here until its
        // native call has really returned (its collect does not
        // return until then), so mark it stopping now: the bar
        // flips to "Stopping…" at once and Stop is no longer
        // offered, instead of the job reading as over while the
        // engine still works.
        stopping = true
        (_state.value as? BatchState.Running)?.let {
            _state.value = it.copy(stopping = true)
        }
        // Signal only, through the peek-only companion: a cancel
        // that lands before the engine was ever loaded (the
        // notification is visible before the LAZY job body runs
        // its own Cia3ds.get) must not dlopen the library on this
        // (main) thread just to set the flag -- a never-loaded
        // engine has nothing to stop. The batch job observes the
        // cancellation at
        // its next step (or finishes its native call, which polls
        // the flag above) and its completion path sets Cancelled,
        // clears batchJob and deletes the current item's temp file.
        // Clearing state or the job here would let the still-running
        // loop resurrect Running for the remaining items and a
        // quick restart would launch a second loop beside it.
        Cia3ds.cancelIfLoaded()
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

    // The notification intents never change, but creating a
    // PendingIntent is a binder round-trip to system_server and
    // the running notification is rebuilt per percent change of a
    // one-item job (see updateNotification's callers): create each
    // once and reuse it for the running and done notifications.
    private val contentPendingIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private val cancelPendingIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this, NOTIF_ID,
            Intent(this, DecryptionService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNotification(total: Int, done: Int, failed: Int, percent: Int = 0): Notification {
        val pi = contentPendingIntent
        val cancelPi = cancelPendingIntent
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
        val pi = contentPendingIntent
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
// Busy: a previous job still owns the service, so nothing was
// started. StartFailed: the service could not enter the
// foreground; it publishes the failed Done itself. On either
// refusal the caller still owns any pre-created outputs and
// must take them back and say so.
enum class BatchStart {
    Started,
    Busy,
    StartFailed,
}

data class BatchItem(
    val source: BatchSource,
    // A pre-created output (the single-file picker's file): the
    // engine writes it directly. Null on a deferred batch item
    // (outputName/outputDirUri below: the service creates the
    // file at the item's start), on a prep-decided
    // already-decrypted no-op (the service records it skipped
    // without extracting, charging space or running the engine),
    // and on a prep failure (prepFailure set: the service records
    // it failed the same way, without running).
    val output: Uri?,
    // The output name batch prep reserved for this item and the
    // folder document uri it lands in, set only on a deferred
    // batch item (output null with both non-null): the service
    // creates the file at the item's start -- "<name>.part" on a
    // provider whose documents support rename, renamed to this
    // name on success, the name itself otherwise -- so batch prep
    // creates no file a process death could strand looking
    // finished. Null on a pre-created single output and on a
    // no-op/prep-failure item.
    val outputName: String? = null,
    val outputDirUri: Uri? = null,
    val displayName: String,
    // -1 when the provider reported no input size (unknown): the
    // space charges then read Unknown and proceed, instead of
    // treating a fabricated 0 as a measured empty input.
    val inputSizeBytes: Long = -1L,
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
    // (an unsettled one is charged as DSiWare). Never re-derived by
    // the service from displayName, which is only a human-readable
    // label.
    val isCia: Boolean = false,
    // The raw input name (an archive entry's name, a picked
    // file's name) whose extension decides the already-decrypted
    // no-op, carried at prep next to isCia: the service never
    // re-derives an extension from displayName, which for an
    // archive item is an "archive / entry" label whose derivation
    // worked only by accident of that label's shape. Empty only
    // on an item built outside prep (the single-file picker
    // path), where displayName is that picked file's own name (or
    // its archive-entry label) and the service falls back to it.
    val inputName: String = "",
    // The header-only 3DS profile for this item when one has been
    // sniffed (batch prep for a direct file, or the single-file
    // preview), next to the verdict the way NdsInfo rides on it.
    // Settled -- even settled to null, a pipe fd the sniff cannot
    // pread -- means the service decides the already-decrypted
    // no-op from it and never sniffs this uri a second time; an
    // item nobody profiled stays NotTried and the service sniffs
    // it once (an archive entry on its extracted temp).
    val ciaProfile: CiaProfileAttempt = CiaProfileAttempt.NotTried,
    // A prep-decided failure (its text is the localized prep
    // string for the cause: R.string.archive_prep_file_type_unknown
    // when the entry's type stayed unknown, or the settling
    // extraction's plain refusal text): prep could not hand
    // this entry a real item -- no output name was reserved --
    // so the item rides along with a null output and this
    // Failure, and the service records it failed without
    // extracting, charging space or running the engine. (An
    // output the service itself cannot create at the item's
    // start is this job's own Failure then, not a prepFailure.)
    // This is what keeps a dropped entry visible: named
    // in its log section, counted in the summary, like any other
    // failed item.
    val prepFailure: DecryptResult.Failure? = null,
    // The staged archive copy's bytes when reading this job's
    // archive needed one at scan/prep time (a pipe-backed 7z),
    // else 0: every archive item carries it as the job's pending
    // charge source, and the service charges it on the first
    // archive item that actually reaches extraction (see
    // runItem), clearing it once the job's session holds the
    // stage. Charged once per job, not per item.
    val stagedArchiveBytes: Long = 0L,
)

sealed interface BatchSource {
    data class Direct(val uri: Uri) : BatchSource
    // One entry of a picked archive: the archive uri and name (the
    // name derives a raw single-file entry's name), with the entry's
    // scan name and its index among the archive's non-directory
    // entries, and the reader kind the scan stamped on the entry.
    // session is the pick's one staged-copy session, handed to the
    // job so its extractions reuse the stage the scan/prep made;
    // the job closes it at job end.
    data class ArchiveEntry(
        val archiveUri: Uri,
        val archiveName: String,
        val entryName: String,
        val entryIndex: Int,
        val kind: ArchiveKind,
        val session: StagedArchiveSession,
    ) : BatchSource
}

// One item's outcome. Its log lines are not carried here: they
// live exactly once, in the job's BatchLog section for the item
// (one copy per item), read on demand by the UI mirror.
data class BatchResult(
    val name: String,
    val result: DecryptResult,
    val metadata: DecryptMetadata = DecryptMetadata(),
)

// Why a job was cancelled: the user stopped it, or Android 15
// spent the dataSync foreground-service budget (onTimeout). The
// UI shows the foreground-limit wording for the latter instead
// of claiming the user cancelled.
enum class CancelReason {
    User,
    ForegroundTimeLimit,
}

sealed interface BatchState {
    data object Idle : BatchState
    // Carries the total, the dispatcher's batch classification, the
    // cancel reason and the results finished before the cut, so the
    // UI can tell a single cancel from a batch cancel (and a user
    // stop from the time limit) after relaunch, when no input is
    // loaded to say which it was -- and can still see a success the
    // run produced before it was stopped. The log up to the cancel
    // lives in the job's BatchLog (DecryptionService.batchLog),
    // pulled into the UI mirror by cursor like every other line.
    data class Cancelled(
        val total: Int = 0,
        val isBatch: Boolean = false,
        val reason: CancelReason = CancelReason.User,
        val results: List<BatchResult> = emptyList(),
    ) : BatchState
    // Per-tick progress only: no log lines ride along (neither the
    // running item's nor the whole-batch log -- both live in the
    // job's BatchLog, outside this state, append-only).
    data class Running(
        val index: Int,
        val total: Int,
        val currentName: String,
        val currentPercent: Int = 0,
        val currentMetadata: DecryptMetadata = DecryptMetadata(),
        val statusMessage: String = "",
        val requestedFormat: OutputFormat,
        val requestedNdsFormat: NdsOutputFormat,
        // The dispatcher's classification, not a count guess: a
        // one-item batch publishes true here.
        val isBatch: Boolean,
        // True between cancel() and this job's terminal publish:
        // the native call it stopped is still returning, so the
        // job is still Running -- its bar shows "Stopping…" and
        // offers neither Stop nor a new start -- until its
        // collect returns and the terminal state is published.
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

// The in-progress name a deferred batch output is written under
// until its success rename to the reserved final name: the suffix
// is what keeps a file stranded by a process death from looking
// like a finished decrypt. Internal (not private) beside
// shouldDeleteBatchOutput in BatchPrep, so the naming rule is
// unit-testable with the other batch policies.
internal fun batchOutputPartName(finalName: String): String = "$finalName.part"

// Bounds a leaked wake lock; job completion releases it long
// before this in every realistic batch.
private const val WAKE_LOCK_TIMEOUT_MS = 86_400_000L
private const val TAG = "cia3ds-service"
