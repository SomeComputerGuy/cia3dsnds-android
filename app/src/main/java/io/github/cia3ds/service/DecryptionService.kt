package io.github.cia3ds.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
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
import io.github.cia3ds.jni.WiiuFolderTitle
import io.github.cia3ds.jni.WiiuOp
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.alreadyDecryptedNoOp
import io.github.cia3ds.ui.MainActivity
import io.github.cia3ds.wiiu.WiiuKeyStore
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
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.inputNeedsStaging
import io.github.cia3ds.util.isNoSpaceError
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.sanitiseUnpackFileName
import io.github.cia3ds.util.spaceChargeBytes
import io.github.cia3ds.util.spaceFlagsForVerdict
import io.github.cia3ds.util.wiiuChargedDestBytes
import io.github.cia3ds.util.WiiuFolderKind
import io.github.cia3ds.util.ArchiveScan
import io.github.cia3ds.util.buildWiiuFolderTitle
import io.github.cia3ds.util.buildWiiuFolderTitlePrep
import io.github.cia3ds.util.WiiuFolderPrep
import io.github.cia3ds.util.wiiuSpaceDestBytes
import io.github.cia3ds.util.wiiuSpaceRefusal
import io.github.cia3ds.util.scanArchive
import io.github.cia3ds.util.stageWiiuArchiveTitle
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

    // Scope for the completion backstops' cleanups, launched from
    // invokeOnCompletion handlers: onDestroy cancels the job scope
    // above, and a backstop launched there after destruction
    // would never run at all (its body, finally included, is
    // skipped), stranding the partial output and staged archive
    // copies it exists to take back. This scope is never cancelled
    // with the service: its coroutines are the short
    // NonCancellable cleanups below, on the shared IO dispatcher.
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var batchJob: Job? = null
    // The Pack job's twin field: one engine job at a time across
    // both tabs, so startBatch and startPackJob each refuse while
    // the other's field is set (and while the native call behind a
    // finished collector is still finishing).
    @Volatile private var packJob: Job? = null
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

    // Serializes cancel()'s stopping flip (and its copy of the
    // published Running state) against the job bodies' progress
    // publishes (publish in startBatch, publishPack in
    // runPackJob), which read the volatile stopping above and
    // then assign a fresh Running carrying it. Unserialized, a
    // publish that read stopping=false just before cancel()
    // flipped it could assign Running(stopping=false) after
    // cancel()'s copy, resurrecting the stopped bar until the
    // next emit: under this lock the flip and the publish order
    // themselves, so whichever runs second sees the other's
    // write.
    private val stoppingLock = Any()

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
        if (batchJob == null && packJob == null) {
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

    // The Pack job's per-tick state, beside _state: a pack job is
    // one job (never a batch), so its progress/result cross to the
    // UI out of band exactly as a batch's do -- percent/status
    // here, log lines in the shared _batchLog above.
    private val _packState = MutableStateFlow<PackState>(PackState.Idle)
    val packState: StateFlow<PackState> = _packState.asStateFlow()

    // The one trace a Busy refusal leaves (startBatch and
    // startPackJob alike): the still-stopping line to the settling
    // job's panel log and, queued, to its log file -- a start
    // refused under a settling job must not vanish silently, or
    // nothing anywhere says why the tap did nothing.
    private fun stillStopping() {
        val line = getString(R.string.service_still_stopping)
        // Panel side: once the settling job has finished its
        // log, BatchLog routes this to the tail after the
        // summary (finish ended the sections), matching the
        // file side below.
        _batchLog.value?.append(line)
        // Queued like every other caller-thread line: the start
        // calls run on the main thread, and the file write must
        // not run there (see LogStream.appendUiLine). The previous
        // job's stop drains the queue before closing its writer,
        // so the line still lands in that job's log.
        LogStream.appendUiLine(this, line)
    }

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
            val summary = batchLog.finish(
                results,
                { ok, skipped, failed ->
                    getString(R.string.batch_done_summary, ok, skipped, failed)
                },
                fallbackLine,
                ::alreadyDecryptedWord,
                ::cancelledWord,
            )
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
        // Refuse while a batch or pack job has not finished (the job's
        // field is non-null from launch until its finally clears it: a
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
        // message -- the one log line stillStopping() writes is
        // its only trace.
        if (batchJob != null || packJob != null) {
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
                if (!thisJob.isActive) {
                    // A Stop that landed during the load settles
                    // as cancelled, not as this load failure:
                    // throwing here leaves the still-Running
                    // state to the completion backstop below
                    // (this path runs before the try/finally, so
                    // batchJob still holds this job and the
                    // backstop recognises it), which publishes
                    // Cancelled, takes back every pre-created
                    // output and closes the staged session. The
                    // pack engine-load catch settles the same
                    // way (runPackJob).
                    throw CancellationException()
                }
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
                        // The stopping read and the assignment run
                        // under stoppingLock, against cancel()'s
                        // flip: a publish that read stopping=false
                        // before the flip must not assign it back
                        // over cancel()'s stopping=true copy (see
                        // stoppingLock).
                        synchronized(stoppingLock) {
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

                    // The one outcome logging for a passed or
                    // unknown preflight, shared by the Wii U branch
                    // and the generic post-sniff check: Ok logs its
                    // line at info, Unknown at warn. Low is the
                    // caller's lowSpaceFailure, which logs its own
                    // line -- never reworded from this one's text.
                    fun logSpaceOutcome(space: SpaceCheckResult) {
                        when (space) {
                            is SpaceCheckResult.Ok -> {
                                val msg = spacePreflightLogLine(
                                    "ok", item.inputSizeBytes, space.needed, space.available,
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

                    // The one Wii U space gate, for the folder and
                    // disc branches alike: a low-space Continue
                    // (ignoreLowSpace) skips the check with the
                    // same skipped line the generic path writes --
                    // the user was already warned about this charge
                    // at the UI preflight, so refusing it again
                    // here would make that Continue dead. Without
                    // it, a Low refuses through lowSpaceFailure and
                    // Ok/Unknown log through logSpaceOutcome.
                    // Returns the refusal, or null to run.
                    fun wiiuSpaceGate(destBytes: Long): DecryptResult? {
                        if (ignoreLowSpace) {
                            val msg = "space preflight skipped: user continued past the low-space warning"
                            android.util.Log.w(TAG, msg)
                            addLog(msg)
                            LogStream.append(msg)
                            return null
                        }
                        val space = checkSpace(0L, destBytes)
                        wiiuSpaceRefusal(ignoreLowSpace, space)?.let { low ->
                            return lowSpaceFailure(low.needed, low.available)
                        }
                        logSpaceOutcome(space)
                        return null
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
                            // A folder item returns in its branch
                            // below before any file input is read;
                            // the tree Uri only stands in here so
                            // the when stays exhaustive.
                            is BatchSource.Folder -> src.treeUri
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
                        // and 37 come back as engine Failures like
                        // every other engine's.
                        // A picked Wii U title folder: like the
                        // disc branch below, but there is no input
                        // file to open -- the title is rebuilt
                        // from its tree Uri at run time (the kind
                        // is the UI's pick-time detection) and its
                        // files stream through the native folder
                        // access. The output is always WUA. The
                        // space charge is the estimated output
                        // alone, as for a disc -- the estimate rode
                        // in on the item from the UI's probe, and
                        // the run-time build's own enumerated size
                        // backs it when the probe measured none
                        // (an installed folder's probe reads only
                        // its identity files, so its size is the
                        // run's enumeration). The build verdict
                        // keeps its cause: a folder that no longer
                        // builds as a title fails as no title, one
                        // the provider would not read as a read
                        // failure -- the same distinction the probe
                        // showed at pick time.
                        val folderSource = item.source as? BatchSource.Folder
                        if (folderSource != null) {
                            return try {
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
                                val destBytes = wiiuChargedDestBytes(
                                    maxOf(
                                        item.wiiuOutputBytes,
                                        wiiuSpaceDestBytes(
                                            WiiuOp.Wua, titlePrep.sizeBytes, 0L,
                                            fileCount = titlePrep.fileCount,
                                        ),
                                    ),
                                    item.inputSizeBytes,
                                )
                                wiiuSpaceGate(destBytes)?.let { return it }
                                val candidates = WiiuKeyStore
                                    .get(this@DecryptionService).candidates()
                                collectEngineUpdates(
                                    engine.wiiuFoldersToWuaAsFlow(
                                        output = outputUri,
                                        titles = listOf(titlePrep.title),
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
                            wiiuSpaceGate(destBytes)?.let { return it }
                            return try {
                                val candidates = WiiuKeyStore
                                    .get(this@DecryptionService).candidates()
                                collectEngineUpdates(
                                    engine.wiiuProcessAsFlow(
                                        input = inputUri,
                                        output = outputUri,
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
                        // every exit including cancellation. Checked
                        // like the pack temps (deleteTempChecked):
                        // a refused delete would strand the extract
                        // temp silently until a later sweep.
                        tempFile?.let { f ->
                            if (runCatching { f.delete() }.getOrNull() != true &&
                                f.exists()
                            ) {
                                val err = "could not delete temp file ${f.name}"
                                android.util.Log.e(TAG, err)
                                addLog("ERR: $err")
                                LogStream.append("ERR: $err")
                            }
                        }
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
                            // The renamed document is this item's
                            // output from here either way (the
                            // non-Success cleanup below takes back
                            // whatever it actually is named), so
                            // record it before the name check: a
                            // provider that uniquified or replaced
                            // the reserved name in the gap since
                            // prep must fail the item over the
                            // wrongly-named file, never record
                            // Success over it. The unpack twin
                            // records the actual name the same
                            // way (outFile.name in runPackJob).
                            createdOutputUris[index] = renamed
                            val actualName = runCatching {
                                DocumentFile.fromSingleUri(
                                    this@DecryptionService, renamed,
                                )?.name
                            }.getOrNull()
                            if (actualName == partName) {
                                partOutputNames.remove(index)
                            } else {
                                val err =
                                    "renamed output is $actualName, not $partName"
                                android.util.Log.e(TAG, err)
                                addLog("ERR: $err")
                                LogStream.append("ERR: $err")
                                publish()
                                r = DecryptResult.Failure(err)
                            }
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
                // A Stop in the gap after the loop's last
                // ensureActive settles as cancelled (the catch
                // below), not as Done.
                ensureActive()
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
                if (!thisJob.isActive) {
                    // A Stop that landed during the work above:
                    // settle as cancelled here, in place, not as
                    // this failure -- publishing Done would
                    // overwrite the cancelled outcome the user
                    // asked for, with a failed notification over
                    // the finished items' results. The cut-off
                    // outputs are already taken back above; the
                    // sections end and the cancelled lines land
                    // in the tail exactly as on the
                    // CancellationException path, carrying the
                    // finished items' results. Publishing inline
                    // (not throwing) because the finally below
                    // clears batchJob before the completion
                    // backstop can recognise this job. The pack
                    // twin's settleFailure guard settles the same
                    // way (publishCancelled).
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
                } else {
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
                }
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
                    // On cleanupScope, not the job scope: onDestroy
                    // cancels that scope, and this handler is
                    // exactly what still runs then (see
                    // cleanupScope).
                    cleanupScope.launch {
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

    // Starts the one Pack job (pack or unpack), the startBatch
    // twin: Started means the service owns the request from here;
    // Busy/StartFailed are refusals -- no job started, so the
    // caller still owns the pack output document it created and
    // deletes it (unpack created nothing yet). One job at a time
    // across both tabs: refuses while a batch or a pack job field
    // is set (its native call still finishing behind a
    // completed collector included).
    fun startPackJob(request: PackJobRequest): BatchStart {
        if (batchJob != null || packJob != null) {
            stillStopping()
            return BatchStart.Busy
        }
        try {
            startForegroundCompat(1, 0, 0, 0, packRunningTitle(request.mode))
        } catch (e: Exception) {
            android.util.Log.e(TAG, "startForeground failed", e)
            val msg = getString(R.string.error_service_start_failed)
            val failure = DecryptResult.Failure(msg)
            val header = SessionInfo.header()
            val batchLog = BatchLog(header, isPackJob = true)
            batchLog.finish(
                listOf(BatchResult(request.displayName, failure)),
                packSummaryLine(request, request.displayName),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            _batchLog.value = batchLog
            _packState.value = PackState.Done(failure, request.mode, request.displayName)
            stopSelf()
            return BatchStart.StartFailed
        }
        // This job starts (the Busy guard above refused nothing):
        // clear the previous job's stopping mark and cancel reason
        // here, on the same terms as startBatch, so a refused
        // start cannot clear either under the job still stopping.
        stopping = false
        cancelReason = CancelReason.User
        val lock = acquireWakeLock("pack")
        _packState.value = PackState.Running(0, "", request.mode)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runPackJob(request, coroutineContext[Job]!!)
        }
        packJob = job
        job.invokeOnCompletion {
            runCatching { if (lock.isHeld) lock.release() }
            if (wakeLock === lock) wakeLock = null
            // Backstop for a LAZY job cancelled before its body
            // ran (the body's own settle never runs): a state
            // still Running is this job's alone to settle. The
            // deletes dispatch on IO under NonCancellable, as the
            // batch backstop does, and packJob clears last.
            if (packJob === job) {
                // The parts' staged archive sessions, derived
                // from the request here as the batch backstop
                // derives its job's: a job cancelled before its
                // body ran never adopted them into runPackJob's
                // jobSessions, so this backstop is their only
                // close -- otherwise their staged copies (possibly
                // gigabytes) sit in cache until a later sweep.
                // close() is idempotent, so closing them again on
                // paths where the body already closed them is
                // harmless.
                val backstopSessions = request.parts
                    .mapNotNull { (it.source as? BatchSource.ArchiveEntry)?.session }
                    .distinct()
                if (_packState.value is PackState.Running) {
                    // On cleanupScope, not the job scope: onDestroy
                    // cancels that scope, and this handler is
                    // exactly what still runs then (see
                    // cleanupScope).
                    cleanupScope.launch {
                        try {
                            withContext(NonCancellable + Dispatchers.IO) {
                                if (request.mode == PackJobMode.Pack) {
                                    request.output?.let { deleteDocument(it) }
                                }
                            }
                        } finally {
                            backstopSessions.forEach { it.close() }
                            _packState.value = PackState.Cancelled(request.mode)
                            stopForegroundCompat()
                            stopSelf()
                            if (packJob === job) packJob = null
                        }
                    }
                } else {
                    backstopSessions.forEach { it.close() }
                    packJob = null
                }
            }
        }
        job.start()
        return BatchStart.Started
    }

    // The two per-result reason words BatchLog.finish appends for
    // skipped and cancelled items: localized here (the service
    // owns the strings) so the finish summary never carries
    // hardcoded English beside its localized count and failure
    // lines. Passed by method reference at every finish() call.
    private fun alreadyDecryptedWord(): String =
        getString(R.string.already_decrypted)

    private fun cancelledWord(): String =
        getString(R.string.progress_cancelled)

    // The summary line a pack job's BatchLog finish carries: the
    // packed name on a pack success, the unpacked count on an
    // unpack success, the plain failed/cancelled wording otherwise
    // (BatchLog.finish appends each item's own reason line below).
    private fun packSummaryLine(
        request: PackJobRequest,
        outputLabel: String,
    ): (Int, Int, Int) -> String = { ok, _, _ ->
        when {
            ok <= 0 -> getString(R.string.progress_failed)
            request.mode == PackJobMode.Pack ->
                getString(R.string.pack_done_name, outputLabel)
            else -> {
                val count = if (request.platform == PackPlatform.WiiU) {
                    request.wiiuUnpackTitles.size
                } else {
                    request.unpackEntries.size
                }
                resources.getQuantityString(
                    R.plurals.pack_unpack_done,
                    count,
                    count,
                )
            }
        }
    }

    // The one pack job body: pack (resolve/decrypt parts, then one
    // streaming bundle write) or unpack (one range copy per
    // selected entry, finished files kept on any failure -- only
    // the partial entry goes). Temps are job-owned from the moment
    // their File exists, before the step that fills them returns,
    // and every exit deletes them in the finally below.
    private suspend fun runPackJob(request: PackJobRequest, thisJob: Job) {
        // The parts' staged archive sessions (each archive-entry
        // part's pick session, handed to this job with the request
        // like a decrypt job's): this job owns them from here and
        // closes each distinct one on every exit below, the
        // engine-load failure included.
        val jobSessions = request.parts
            .mapNotNull { (it.source as? BatchSource.ArchiveEntry)?.session }
            .distinct()
        val engine = try {
            Cia3ds.get(this@DecryptionService)
        } catch (t: Throwable) {
            if (!thisJob.isActive) {
                // A Stop that landed during the load settles as
                // cancelled, not as this load failure: throwing
                // here leaves the still-Running state and this
                // job (packJob still holds it -- this path runs
                // before the try/finally below) to the completion
                // backstop in startPackJob, which publishes
                // Cancelled, takes back the pack output document
                // and closes the staged sessions.
                throw CancellationException()
            }
            android.util.Log.e(TAG, "Cia3ds.get failed", t)
            val failure = DecryptResult.Failure(t.message ?: "load failed")
            val header = SessionInfo.header()
            val batchLog = BatchLog(header, isPackJob = true)
            batchLog.append("ERR: failed to load native engine: ${t.message}")
            val summary = batchLog.finish(
                listOf(BatchResult(request.displayName, failure)),
                packSummaryLine(request, request.displayName),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            LogStream.start(this@DecryptionService, header)
            LogStream.append("ERR: failed to load native engine: ${t.message}")
            summary.forEach { LogStream.append(it) }
            LogStream.stop()
            if (request.mode == PackJobMode.Pack) {
                request.output?.let { deleteDocument(it) }
            }
            _batchLog.value = batchLog
            _packState.value = PackState.Done(
                failure, request.mode, request.displayName,
            )
            stopForegroundCompat()
            postPackFailedNotification(request, failure)
            stopSelf()
            jobSessions.forEach { it.close() }
            if (packJob === thisJob) packJob = null
            return
        }

        val tmpRoot = cacheDir.resolve(ARCHIVE_TMP_DIR_NAME).apply { mkdirs() }
        val packTmpRoot = cacheDir.resolve("cia3ds-pack-tmp").apply { mkdirs() }
        // Sweep both temp dirs: everything present is stale here
        // (startPackJob's guards mean no job is active, and
        // pick-time temps delete themselves in their own finally),
        // except this job's own staged archive copies (the parts'
        // sessions above, closed in the finally below): the sweep
        // spares a job's live stage exactly as the batch job's does.
        sweepArchiveTmpDir(
            this@DecryptionService,
            jobSessions.flatMap { it.stagedFiles() }.toSet(),
        )
        packTmpRoot.listFiles()?.forEach { runCatching { it.delete() } }

        val header = SessionInfo.header()
        val batchLog = BatchLog(header, isPackJob = true)
        _batchLog.value = batchLog
        LogStream.start(this@DecryptionService, header)
        val startLine = if (request.mode == PackJobMode.Pack) {
            "== bundle start: ${request.displayName} =="
        } else {
            "== unpack start: ${request.displayName} =="
        }
        LogStream.append(startLine)
        batchLog.beginItem(0, 1, request.displayName)

        fun addLog(line: String) {
            batchLog.append(line)
        }

        // The one engine-flow collector for both pack modes (pack's
        // decrypt/write flows and unpack's per-entry flows alike):
        // progress percent+message to the caller, log lines to the
        // batch log, and the last merged metadata returned beside
        // the Finished result -- the pack base check reads the
        // decrypt's own format_actual from it instead of
        // re-probing the produced temp.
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
                ?: DecryptResult.Failure("engine finished without a result")) to metadata
        }

        val temps = mutableListOf<File>()

        // Deletes one job temp through a checked delete: a
        // delete() that refuses (returns false without throwing)
        // leaks a GB-scale staged temp just as a throwing one
        // does, so check the result and log the failure instead
        // of discarding it. True when the file is gone (a temp
        // that no longer exists is already clean); on false the
        // caller keeps the temp tracked in temps, so the job
        // finally's sweep retries it instead of losing it.
        fun deleteTempChecked(file: File): Boolean {
            val deleted = runCatching { file.delete() }.getOrNull() == true ||
                !file.exists()
            if (!deleted) {
                val err = "could not delete temp file ${file.name}"
                android.util.Log.e(TAG, err)
                addLog("ERR: $err")
                LogStream.append("ERR: $err")
            }
            return deleted
        }
        // The pack job's held bundle output fd, opened inside
        // the pack branch and closed in the finally below on
        // every exit (null until then, and always null in unpack).
        var bundleOutPfd: ParcelFileDescriptor? = null
        // Closes the held bundle output fd and forgets it, so the
        // job finally's close is a no-op after this: the settle
        // and cancel paths close it before deleting the bundle
        // document, because a provider may refuse deleting a
        // document that is still open (leaving a partial bundle
        // under its finished name after a failed/cancelled job).
        fun closeBundleOut() {
            runCatching { bundleOutPfd?.close() }
            bundleOutPfd = null
        }
        // Unpack bookkeeping: every entry file created, the ones
        // finished (kept on failure/cancel), and the one currently
        // being written (the only unpack output ever deleted).
        val completedUnpackNames = mutableListOf<String>()
        var currentUnpackUri: Uri? = null

        fun logKeptFiles() {
            for (name in completedUnpackNames) {
                addLog("kept: $name")
                LogStream.append("kept: $name")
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
            // The stopping read and the assignment under
            // stoppingLock, as in the batch publish(): cancel()'s
            // flip must not be overwritten by a stale false read
            // (see stoppingLock).
            synchronized(stoppingLock) {
                _packState.value = PackState.Running(pct, status, request.mode, stopping)
            }
            if (pct != lastNotifiedPercent) {
                lastNotifiedPercent = pct
                updateNotification(1, 0, 0, pct, packRunningTitle(request.mode))
            }
        }

        // The cancelled publish, shared by the job's
        // CancellationException catch below and the settle
        // guards: pack deletes the partial bundle document,
        // unpack only the entry being written (finished files
        // stay and the log lists them), and the item section
        // ends first so the kept-files and cancelled lines land
        // in the log's uncapped tail, never counted dropped
        // inside a section at its cap (the panel then matches
        // the saved log).
        fun publishCancelled() {
            if (request.mode == PackJobMode.Pack) {
                // Close the held output fd before deleting its
                // document, as settleFailure does: a provider may
                // refuse deleting a document still open.
                closeBundleOut()
                request.output?.let { deleteDocument(it) }
            } else {
                currentUnpackUri?.let { deleteDocument(it) }
            }
            batchLog.closeSections()
            if (request.mode == PackJobMode.Unpack) {
                logKeptFiles()
            }
            val line = if (request.mode == PackJobMode.Pack) {
                "== bundle cancelled =="
            } else {
                "== unpack cancelled =="
            }
            batchLog.append(line)
            LogStream.append(line)
            LogStream.stop()
            _packState.value = PackState.Cancelled(request.mode)
            stopForegroundCompat()
        }

        var settled = false
        fun settleFailure(result: DecryptResult) {
            if (settled) return
            settled = true
            if (!thisJob.isActive) {
                // A Stop that landed during the work above must
                // settle as cancelled, not as this failure:
                // publishing Done here would overwrite the
                // cancelled outcome, and settled=true would then
                // block the cancel catch from correcting it.
                // Publishing the cancelled outcome here -- where
                // every caller returns right after settling --
                // settles it on every path; throwing
                // CancellationException instead would escape the
                // catch(Throwable) call below past the job's
                // CancellationException catch (sibling catches do
                // not catch each other's throws), and the finally
                // would clear packJob before the completion
                // backstop could settle the still-Running state.
                publishCancelled()
                return
            }
            if (request.mode == PackJobMode.Pack) {
                // Close the held output fd before deleting its
                // document: the job finally closes it only later,
                // and a provider may refuse deleting a document
                // still open, leaving the partial bundle under its
                // finished name (see closeBundleOut).
                closeBundleOut()
                request.output?.let { deleteDocument(it) }
            } else {
                currentUnpackUri?.let { deleteDocument(it) }
                currentUnpackUri = null
                // End the item section first, as on the cancel
                // path: the kept-files lines are job-level lines
                // and must land in the uncapped tail, never be
                // counted dropped inside a section at its cap
                // (finish below closes again, idempotently).
                batchLog.closeSections()
                logKeptFiles()
            }
            val summary = batchLog.finish(
                listOf(BatchResult(request.displayName, result)),
                packSummaryLine(request, request.displayName),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            summary.forEach { LogStream.append(it) }
            LogStream.stop()
            _packState.value = PackState.Done(
                result, request.mode, request.displayName,
                completedUnpackNames.size,
            )
            stopForegroundCompat()
            postPackFailedNotification(request, result)
        }

        fun settleSuccess(outputLabel: String) {
            if (settled) return
            settled = true
            if (!thisJob.isActive) {
                // The settleFailure twin above: a Stop in the
                // gap before this publish settles the job as
                // cancelled (partial output taken back by
                // publishCancelled), not as a success the user
                // just asked to stop.
                publishCancelled()
                return
            }
            val summary = batchLog.finish(
                listOf(BatchResult(request.displayName, DecryptResult.Success)),
                packSummaryLine(request, outputLabel),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            summary.forEach { LogStream.append(it) }
            LogStream.stop()
            _packState.value = PackState.Done(
                DecryptResult.Success, request.mode, outputLabel,
                if (request.mode == PackJobMode.Unpack) {
                    completedUnpackNames.size
                } else {
                    0
                },
            )
            stopForegroundCompat()
            postPackDoneNotification(request, outputLabel)
        }

        try {
            if (request.platform == PackPlatform.WiiU &&
                request.mode == PackJobMode.Pack) {
                // The Wii U bundle: one engine call over every
                // part's title source (disc, folder, archived NUS
                // folder staged into cache, or single-title .wua),
                // in slot order. NUS contents verify against their
                // TMD natively before a byte is written; a refusal
                // settles as the engine's failure (its log line
                // names the content). Nothing is downloaded and
                // keys come from the store at run time.
                val output = request.output
                    ?: throw IllegalStateException("bundle job without output")
                val (cacheBytes, destBytes) =
                    wiiuPackSpaceCharges(request.wiiuParts)
                val volumes = resolveSpaceVolumes(this@DecryptionService, output)
                val spaceCheck = volumes.checkFreeSpace(cacheBytes, destBytes)
                if (!request.ignoreLowSpace && spaceCheck is SpaceCheckResult.Low) {
                    val err = "space preflight failed: " +
                        "neededBytes=${spaceCheck.needed} availableBytes=${spaceCheck.available}"
                    android.util.Log.e(TAG, err)
                    addLog("ERR: $err")
                    LogStream.append("ERR: $err")
                    settleFailure(
                        DecryptResult.Failure(
                            getString(
                                R.string.pack_space_low_error,
                                formatBytes(spaceCheck.needed),
                                formatBytes(spaceCheck.available),
                            ),
                        ),
                    )
                    return
                }
                val heldPfds = mutableListOf<android.os.ParcelFileDescriptor>()
                val stagedDirs = mutableListOf<File>()
                val stageSessions = mutableListOf<StagedArchiveSession>()
                // The staged root file `lowerName` (lowercase),
                // matched case-insensitively: staging preserves
                // the archive's own spelling ("Title.TMD").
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
                // Stage one archived title folder whole into cache
                // (job-owned, deleted in the finally below) through
                // stageWiiuArchiveTitle -- the one staging the pick's
                // probe shares -- over the pick's handed-off session
                // when the part carries one (its staged archive copy
                // serves this staging; closed at job end below, the
                // landed part having been refreshed with a fresh
                // session at start). Null when the archive no longer
                // scans/extracts as that title.
                suspend fun stageArchivedTitle(part: WiiuPackPart): File? {
                    val archiveUri = part.uri ?: return null
                    val archiveName = withContext(Dispatchers.IO) {
                        DocumentFile.fromSingleUri(this@DecryptionService, archiveUri)?.name
                    } ?: part.displayName
                    val session = part.archiveSession ?: StagedArchiveSession()
                    stageSessions += session
                    val entries = when (
                        val scan = scanArchive(
                            this@DecryptionService, archiveUri, archiveName, session,
                        )
                    ) {
                        is ArchiveScan.Refused -> return null
                        is ArchiveScan.Entries -> scan.entries
                    }
                    val dir = File(packTmpRoot, "wiiu-${UUID.randomUUID()}")
                        .apply { mkdirs() }
                    stagedDirs += dir
                    return when (
                        val staged = stageWiiuArchiveTitle(
                            this@DecryptionService, archiveUri, archiveName,
                            session, entries, part.archivePrefix, dir,
                        ) { true }
                    ) {
                        is ArchiveExtract.Extracted -> dir
                        is ArchiveExtract.Refused -> null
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
                        LogStream.append("packing ${part.displayName}")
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
                                        "Cannot open input",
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
                                val title = if (treeUri == null || folderKind == null) {
                                    null
                                } else {
                                    withContext(Dispatchers.IO) {
                                        buildWiiuFolderTitle(
                                            this@DecryptionService, treeUri, folderKind,
                                        )
                                    }
                                }
                                if (title == null) {
                                    buildFailure = DecryptResult.Failure(
                                        getString(R.string.wiiu_folder_not_title),
                                    )
                                    null
                                } else {
                                    WiiuBundleSource.folder(title)
                                }
                            }
                            WiiuPackSourceKind.ArchivedFolder -> {
                                val stagedDir = stageArchivedTitle(part)
                                if (stagedDir == null) {
                                    buildFailure = DecryptResult.Failure(
                                        getString(R.string.pack_wiiu_refuse_corrupt),
                                    )
                                    null
                                } else {
                                    val access = WiiuFileFolderAccess(stagedDir)
                                    val hasTmd = stagedDir.listFiles()?.any {
                                        it.isFile && it.name.lowercase(
                                            java.util.Locale.ROOT,
                                        ) == "title.tmd"
                                    } == true
                                    val title = if (hasTmd) {
                                        val tmd = readStagedSmall(stagedDir, "title.tmd")
                                        val ticket = readStagedSmall(stagedDir, "title.tik")
                                            ?: readStagedSmall(stagedDir, "cetk")
                                        if (tmd == null) {
                                            null
                                        } else {
                                            WiiuFolderTitle.nus(access, tmd, ticket)
                                        }
                                    } else {
                                        WiiuFolderTitle.plain(access, dirs = access.dirs())
                                    }
                                    if (title == null) {
                                        buildFailure = DecryptResult.Failure(
                                            getString(R.string.pack_wiiu_refuse_corrupt),
                                        )
                                        null
                                    } else {
                                        WiiuBundleSource.folder(title)
                                    }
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
                    val totalWeight = request.wiiuParts.sumOf {
                        it.sizeBytes.coerceAtLeast(0L)
                    }.coerceAtLeast(1L)
                    val (result, _) = collectFlow(
                        engine.wiiuBundleToWuaAsFlow(
                            output = output,
                            sources = sources,
                            candidates = candidates.keys,
                            titleIds = candidates.titleIds,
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
                // The Wii U unpack: each checked title written as
                // its own single-title .wua into the picked tree,
                // one engine call per title (finished files kept
                // on any failure; only the title being written is
                // taken back -- the 3DS unpack's rule).
                val bundleUri = request.bundleUri
                val treeUri = request.tree
                if (bundleUri == null || treeUri == null) {
                    settleFailure(
                        DecryptResult.Failure(
                            getString(R.string.pack_error_create_file),
                        ),
                    )
                    return
                }
                run {
                    val selectedBytes = request.wiiuUnpackTitles.fold(0L) { acc, t ->
                        saturatingAdd(acc, t.dataBytes.coerceAtLeast(0L))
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
                    settleFailure(
                        DecryptResult.Failure(
                            getString(R.string.pack_error_create_file),
                        ),
                    )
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
                        settleFailure(
                            DecryptResult.Failure(
                                getString(R.string.pack_error_create_file),
                            ),
                        )
                        return
                    }
                    val actualName = outFile.name ?: fileName
                    actualName.lowercase(Locale.ROOT).let { usedNames.add(it) }
                    currentUnpackUri = outFile.uri
                    addLog("unpacking $actualName")
                    LogStream.append("unpacking $actualName")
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
                // Space preflight before any temp is written (the
                // UI preflight charged the same estimates). This
                // is only the estimate gate: unknown-size parts
                // charge 0 here, so the authoritative rechecks
                // below re-resolve the volumes and re-charge with
                // actual sizes once each part has resolved.
                // Known-size pipe-backed direct decrypt parts are
                // probed once here (inputNeedsStaging): the native
                // engine stages such an input whole beside its
                // decrypt work, so its copy charges like a source
                // temp below and at every recheck (the set rides
                // both charge calls). An unknown-size part is
                // staged by stageIfUnknownSize instead, so it is
                // not probed here.
                val engineStagedParts = request.parts.filter { part ->
                    part.needsDecrypt && part.sizeBytes >= 0L &&
                        (part.source as? BatchSource.Direct)?.let { direct ->
                            inputNeedsStaging(this@DecryptionService, direct.uri)
                        } == true
                }.toSet()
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
                        LogStream.append("ERR: $err")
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
                // Saturating sums (PackJob's helpers): a forged
                // part size near Long.MAX_VALUE must read as an
                // enormous weight, never wrap the total small or
                // negative and latch a wrong percent.
                val decryptInputsEst = request.parts
                    .filter { it.needsDecrypt }
                    .fold(0L) { acc, part ->
                        saturatingAdd(acc, part.sizeBytes.coerceAtLeast(0L))
                    }
                var totalWeight = saturatingAdd(
                    decryptInputsEst,
                    bundleArchiveSize(producedEst, request.metadata.size),
                )
                var weightsDone = 0L
                fun slicePercent(sliceDone: Long): Int {
                    val total = totalWeight.coerceAtLeast(1L)
                    val pct = (saturatingMul(
                        saturatingAdd(weightsDone, sliceDone), 100L,
                    ) / total).coerceIn(0L, 100L).toInt()
                    return pct.coerceAtLeast(lastPercent.coerceAtLeast(0))
                }

                // A part whose size only lands mid-job (a staged
                // pipe-backed copy, an archive extract) was weighed at
                // its estimate: move totalWeight to the actual
                // size -- in the decrypt slice for a decrypt part
                // and in the archive estimate (recomputed exactly)
                // for every part -- and let the percent correct
                // downward once for the new denominator instead of
                // latching at a stale 100%.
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
                        delta = saturatingAdd(delta, actual - estimate)
                    }
                    if (delta != 0L) {
                        totalWeight = saturatingAdd(totalWeight, delta)
                        lastPercent = -1
                    }
                }

                // Archive bytes written so far (the metadata entry
                // first, then one block per appended part); the
                // finish step's log line and the exact total.
                var archiveBytesWritten = 0L
                // Actual produced sizes, in part order, as each part
                // resolves below: the space recheck's known prefix.
                val resolvedSizes = mutableListOf<Long>()
                // The destination volume resolved once from the
                // held output fd (below), its free-space numbers
                // refreshed per recheck by refreshedFromFd: the
                // volume's identity cannot change while outPfd is
                // held, so re-opening the output document per part
                // would only re-read the same volume at a binder
                // round-trip per part.
                var packVolumes: SpaceVolumes? = null
                // The authoritative space recheck, run after each
                // part is appended and before each decrypt (pricing
                // the in-flight part at its just-staged actual
                // size, so a part that resolved unknown at
                // preflight is charged before its decrypt peak is
                // written; after the last part, before the finish
                // blocks, the destination charge is the two end
                // blocks alone): only the work still ahead charged
                // -- unresolved parts' temps/peaks plus the
                // not-yet-written remainder of the bundle (the
                // full archive at its now partly actual size minus
                // archiveBytesWritten, already out of the free
                // total). A Low here fails the job cleanly instead
                // of ENOSPCing mid-write, which is what an
                // unknown-size part charged 0 at preflight would
                // otherwise do. Returns false when the job must
                // stop (already settled).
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
                        LogStream.append("ERR: $err")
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

                // One archive block (512 header + data padded to a
                // 512 multiple), the slice a finished entry credits.
                // Saturating like bundleArchiveSize's block: a
                // forged size near Long.MAX_VALUE must not wrap
                // the credit (or the percent over it) negative.
                fun blockOf(size: Long): Long {
                    val padded = if (size <= 0L) {
                        0L
                    } else {
                        val rem = size % 512
                        if (rem == 0L) size else saturatingAdd(size, 512 - rem)
                    }
                    return saturatingAdd(512L, padded)
                }

                // A produced size just landed (a decrypt result, a
                // streamed append): re-weigh the archive estimate
                // onto it exactly as onPartSizeResolved re-weighs an
                // input resolution, and let the percent correct
                // downward once for the new denominator.
                fun onProducedSizeResolved(index: Int, produced: Long) {
                    val oldArchive = bundleArchiveSize(
                        producedEst, request.metadata.size,
                    )
                    producedEst[index] = produced
                    val delta = bundleArchiveSize(
                        producedEst, request.metadata.size,
                    ) - oldArchive
                    if (delta != 0L) {
                        totalWeight = saturatingAdd(totalWeight, delta)
                        lastPercent = -1
                    }
                }

                // Settles one session step's result shape: true on
                // Success, false once the failure is settled (the
                // caller just returns), CancellationException on
                // Cancelled (the job catch deletes the partial
                // bundle document and every temp).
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
                                    getString(
                                        R.string.error_generic,
                                        "bundle creation produced no output",
                                    )
                                )
                            )
                            false
                        }
                    }

                // Open the bundle output ONCE ("rwt" truncates the
                // fresh document) and hold it borrowed across the
                // job: every session step and every direct decrypt
                // writes through this one fd, positioned by this
                // loop. Seekable (a regular-file provider fd), a
                // part's decrypt streams straight into the bundle
                // at its entry's data offset behind a placeholder
                // header patched afterwards; not seekable (a pipe),
                // parts decrypt to temps appended one at a time.
                // Closed in the job finally on every exit, returns
                // included; by then each step's collection has
                // ended, so its native call has returned and
                // closing cannot race it (the unpack bundlePfd
                // pattern).
                // Opened inline, on this job's IO thread (the
                // service scope is IO, so a withContext hop buys
                // nothing) and recorded in bundleOutPfd before the
                // next suspension point: a cancel during the
                // blocking open used to strand the fd it returned,
                // because the assignment sat behind a withContext
                // that threw CancellationException first.
                val outPfd = runCatching {
                    contentResolver.openFileDescriptor(output, "rwt")
                }.getOrNull()
                if (outPfd == null) {
                    settleFailure(
                        DecryptResult.Failure("Cannot open output")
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
                LogStream.append(modeLine)

                // Append one produced entry to the open bundle:
                // true on success, false once settled, cancel
                // thrown. Percent is over this entry's archive
                // block on top of the completed slices.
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
                                saturatingMul(
                                    blockOf(entrySize),
                                    pct.coerceIn(0, 100).toLong(),
                                ) / 100,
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

                // The metadata entry opens the archive (the
                // native step logs the bundle entry count, as the
                // one-shot write did); its block credits once it
                // is in.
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
                weightsDone = saturatingAdd(
                    weightsDone, blockOf(request.metadata.size.toLong()),
                )
                archiveBytesWritten = saturatingAdd(
                    archiveBytesWritten,
                    blockOf(request.metadata.size.toLong()),
                )

                for ((partIndex, part) in request.parts.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    publishPack(
                        slicePercent(0),
                        getString(R.string.pack_preparing_part, part.displayName),
                    )
                    // Resolve the part's input uri (extracting an
                    // archive entry to its temp first), owning the temp
                    // before the next cancellation point.
                    var resolvedUri: Uri
                    var resolvedIsTempFile = false
                    when (val src = part.source) {
                        is BatchSource.Direct -> resolvedUri = src.uri
                        is BatchSource.Folder -> {
                            // Pack parts are built from picked files
                            // and archive entries only: a folder
                            // source never reaches pack prep.
                            settleFailure(
                                DecryptResult.Failure(
                                    getString(R.string.wiiu_folder_not_title),
                                ),
                            )
                            return
                        }
                        is BatchSource.ArchiveEntry -> {
                            addLog("extracting ${src.entryName} from archive\u2026")
                            LogStream.append("extracting ${src.entryName} from archive\u2026")
                            val extracted = extractArchiveEntryToTemp(
                                this@DecryptionService, src.archiveUri,
                                src.archiveName, src.entryIndex,
                                src.entryName, part.sizeBytes, tmpRoot,
                                kind = src.kind, session = src.session,
                            )
                            // Own the temp before the next
                            // cancellation point, as the decrypt job
                            // does: a cancel during extraction deletes
                            // it inside the extract call and throws.
                            if (extracted is ArchiveExtract.Extracted) {
                                temps += extracted.file
                            }
                            currentCoroutineContext().ensureActive()
                            if (extracted is ArchiveExtract.Refused) {
                                // The extract-time twin of the scan
                                // refusals, as on the decrypt job: the
                                // same plain message (with its
                                // figures, for a too-large
                                // dictionary) instead of one generic
                                // extract failure.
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
                        // The extract landed the archive part's actual
                        // size: re-weigh it (see onPartSizeResolved).
                        onPartSizeResolved(partIndex, part, resolvedSize)
                    }
                    // A direct part streamed as-is needs a known
                    // size for its tar header: a pipe-backed fd
                    // with none is staged to a sized temp first.
                    suspend fun stageIfUnknownSize(): Boolean {
                        if (resolvedSize >= 0L) return true
                        val staged = File(
                            packTmpRoot, "pack-${UUID.randomUUID()}.bin",
                        )
                        temps += staged
                        publishPack(
                            slicePercent(0),
                            getString(R.string.pack_preparing_part, part.displayName),
                        )
                        var lastStagedReported = 0L
                        val stagedSize = try {
                            stageUriToTemp(
                                this@DecryptionService, resolvedUri, staged,
                            ) { copied ->
                                // The total is unknown -- that is why
                                // the part is staged -- so percent
                                // cannot advance; report the copied
                                // bytes instead, throttled: onCopied
                                // fires per read chunk, and a publish
                                // per chunk would flood the state flow
                                // with the same preparing status.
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
                            // A copy failure settles like the
                            // cannot-open -1 below it: cleanly,
                            // with the reason -- never the raw
                            // exception (a cache-internal path)
                            // as the user-visible failure.
                            settleFailure(
                                DecryptResult.Failure(
                                    if (isNoSpaceError(e)) {
                                        getString(
                                            R.string.pack_error_stage_no_space,
                                            part.displayName,
                                        )
                                    } else {
                                        getString(R.string.error_generic, "could not stage ${part.displayName}")
                                    }
                                )
                            )
                            return false
                        }
                        currentCoroutineContext().ensureActive()
                        if (stagedSize < 0L) {
                            settleFailure(
                                DecryptResult.Failure(
                                    getString(R.string.error_generic, "could not stage ${part.displayName}")
                                )
                            )
                            return false
                        }
                        resolvedUri = Uri.fromFile(staged)
                        resolvedIsTempFile = true
                        resolvedSize = stagedSize
                        // The staged size is the part's first known
                        // size: re-weigh the job on it before the
                        // decrypt slice starts (see
                        // onPartSizeResolved).
                        onPartSizeResolved(partIndex, part, stagedSize)
                        return true
                    }

                    var producedSize = -1L
                    // This part's source temp (archive extract or staged
                    // copy), freed the moment its bytes are in the
                    // bundle -- after its decrypt in the temp mode
                    // (the append reads the decrypt output), after
                    // its append everywhere else. Never held into
                    // the next part.
                    fun freeResolvedTemp() {
                        if (resolvedIsTempFile) {
                            val sourceFile = File(resolvedUri.path!!)
                            // Checked: a refused delete keeps the
                            // temp tracked for the job finally's
                            // sweep instead of untracking it here
                            // and losing the retry (and the log).
                            if (deleteTempChecked(sourceFile)) {
                                temps -= sourceFile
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
                    // Credits a finished entry's archive block and
                    // re-weighs the estimate onto its produced size.
                    fun creditEntry(index: Int, produced: Long) {
                        weightsDone = saturatingAdd(weightsDone, blockOf(produced))
                        archiveBytesWritten =
                            saturatingAdd(archiveBytesWritten, blockOf(produced))
                        onProducedSizeResolved(index, produced)
                    }
                    if (part.needsDecrypt) {
                        if (!stageIfUnknownSize()) return
                        // The size is known now (staged above when
                        // it was unknown): recheck at the actual
                        // size before the decrypt peak is written,
                        // instead of ENOSPCing mid-decrypt.
                        if (!recheckRemainingSpace(resolvedSize)) return
                        val decryptSlice = resolvedSize.coerceAtLeast(0L)
                        val format = part.decryptFormat
                        if (format == null) {
                            settleFailure(
                                DecryptResult.Failure(
                                    getString(R.string.error_generic, "no decrypt format for ${part.displayName}")
                                )
                            )
                            return
                        }
                        publishPack(
                            slicePercent(0),
                            getString(R.string.pack_decrypting_part, part.displayName),
                        )
                        if (directToBundle) {
                            // Placeholder header, then the decrypt
                            // streams its result straight into the
                            // bundle at the data offset (the engine
                            // writes sequentially from the fd's
                            // current offset and never seeks it);
                            // the produced size is the fd movement,
                            // patched over the placeholder after.
                            val headerOffset = runCatching {
                                bundleFdTell(outPfd)
                            }.getOrNull()
                            if (headerOffset == null) {
                                settleFailure(
                                    DecryptResult.Failure(
                                        getString(R.string.error_generic, "could not position bundle output")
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
                                        getString(R.string.error_generic, "could not position bundle output")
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
                                ),
                            ) { pct, _ ->
                                publishPack(
                                    slicePercent(
                                        saturatingMul(decryptSlice, pct.coerceIn(0, 100).toLong()) / 100,
                                    ),
                                    getString(
                                        R.string.pack_decrypting_part,
                                        part.displayName,
                                    ),
                                )
                            }
                            when (result) {
                                is DecryptResult.Success -> {
                                    weightsDone = saturatingAdd(weightsDone, decryptSlice)
                                    currentCoroutineContext().ensureActive()
                                    // The base must really have become a
                                    // CCI (see the temp mode below).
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
                                                getString(R.string.error_generic, "could not read bundle position")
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
                                    // No decrypt work ran and the
                                    // engine wrote nothing (rc 10
                                    // returns before any output
                                    // write): credit nothing, take
                                    // the phantom slice back out of
                                    // the total, rewind over the
                                    // placeholder, and let the
                                    // append write the real header
                                    // there instead.
                                    totalWeight -= decryptSlice
                                    lastPercent = -1
                                    val rewound = runCatching {
                                        bundleFdSeekTo(outPfd, headerOffset)
                                    }.isSuccess
                                    if (!rewound) {
                                        settleFailure(
                                            DecryptResult.Failure(
                                                getString(R.string.error_generic, "could not position bundle output")
                                            )
                                        )
                                        return
                                    }
                                    if (!stageIfUnknownSize()) return
                                    if (!appendEntry(
                                            resolvedPartSource(),
                                            part.entryName,
                                            resolvedSize,
                                            part.displayName,
                                        )
                                    ) return
                                    // Nothing stands past this entry
                                    // by construction (the append
                                    // overwrote the placeholder
                                    // exactly); truncate the fd at
                                    // the entry end so no stale byte
                                    // could survive into the finish
                                    // blocks whatever a future
                                    // engine change writes early.
                                    val entryEnd = runCatching {
                                        bundleFdTell(outPfd)
                                    }.getOrNull()
                                    if (entryEnd == null) {
                                        // As on every neighbouring
                                        // tell in this branch: an fd
                                        // whose position cannot be
                                        // read is not trusted with a
                                        // success verdict, and the
                                        // truncate below (which needs
                                        // that position) is the only
                                        // thing keeping a stale byte
                                        // out of the finish blocks.
                                        settleFailure(
                                            DecryptResult.Failure(
                                                getString(R.string.error_generic, "could not read bundle position")
                                            )
                                        )
                                        return
                                    }
                                    val entryTruncated = runCatching {
                                        Os.ftruncate(outPfd.fileDescriptor, entryEnd)
                                    }.isSuccess
                                    if (!entryTruncated) {
                                        settleFailure(
                                            DecryptResult.Failure(
                                                getString(R.string.error_generic, "could not truncate bundle output")
                                            )
                                        )
                                        return
                                    }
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
                            temps += tmp
                            val (result, decryptMetadata) = collectFlow(
                                engine.decryptAsFlow(
                                    input = resolvedUri,
                                    output = Uri.fromFile(tmp),
                                    format = format,
                                    originalName = part.displayName,
                                ),
                            ) { pct, _ ->
                                publishPack(
                                    slicePercent(
                                        saturatingMul(decryptSlice, pct.coerceIn(0, 100).toLong()) / 100,
                                    ),
                                    getString(
                                        R.string.pack_decrypting_part,
                                        part.displayName,
                                    ),
                                )
                            }
                            when (result) {
                                is DecryptResult.Success -> {
                                    weightsDone = saturatingAdd(weightsDone, decryptSlice)
                                    currentCoroutineContext().ensureActive()
                                    // The base must really have become a
                                    // CCI: a Game CIA asked as CCI always
                                    // rebuilds NCSD, but never write a
                                    // .cci entry that is not one. The
                                    // decrypt's own format_actual says
                                    // which container it produced (the
                                    // keeping-CIA fallback for a non-Game
                                    // title reports "cia" there), so no
                                    // second probe of the temp is needed.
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
                                    // The decrypt output replaces the
                                    // source from here on: free the
                                    // source temp (archive extract or staged
                                    // copy) right away, instead of holding
                                    // every part's source beside its
                                    // output until the bundle write. The
                                    // mirror image of the AlreadyDecrypted
                                    // branch below, which frees the
                                    // unused decrypt output instead.
                                    producedSize = tmp.length()
                                    freeResolvedTemp()
                                    if (!appendEntry(
                                            PackPartSource.FileSource(tmp),
                                            part.entryName,
                                            producedSize,
                                            part.displayName,
                                        )
                                    ) return
                                    // Appended: this part's temp goes
                                    // now, before the next part's
                                    // decrypt peak is written -- the
                                    // one-at-a-time rule that replaces
                                    // the standing temps. Checked
                                    // (deleteTempChecked): a refused
                                    // delete keeps the temp tracked
                                    // for the finally sweep.
                                    if (deleteTempChecked(tmp)) temps -= tmp
                                    creditEntry(partIndex, producedSize)
                                }
                                is DecryptResult.AlreadyDecrypted -> {
                                    // No decrypt work ran (the native
                                    // header sniff only): credit nothing
                                    // and take this part's slice back out
                                    // of the total, the onPartSizeResolved
                                    // delta shape, so neither numerator
                                    // nor denominator carries the phantom
                                    // slice into the write phase.
                                    totalWeight -= decryptSlice
                                    lastPercent = -1
                                    // Already decrypted and the format
                                    // asked for is its own: stream the
                                    // resolved input instead (staging it
                                    // first when its size is unknown).
                                    // Checked: a refused delete keeps
                                    // the temp tracked (see above).
                                    if (deleteTempChecked(tmp)) temps -= tmp
                                    if (!stageIfUnknownSize()) return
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
                    // Authoritative recheck with this part appended
                    // (its temps are already deleted, so only the
                    // parts still ahead charge cache); after the
                    // last part this charges the exact archive size
                    // before the finish blocks are written.
                    if (!recheckRemainingSpace()) return
                }

                // The finish blocks: percent finishes over the
                // exact written bytes plus the two end blocks.
                totalWeight = saturatingAdd(weightsDone, 1024L)
                // The denominator just became exact: let the percent
                // correct to it once instead of latching at the
                // estimate-based one.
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
                        outPfd, saturatingAdd(archiveBytesWritten, 1024L),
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
                            getString(R.string.error_generic, "bundle creation produced no output")
                        )
                    )
                }
                return
            }

            // Unpack. A pipe-backed (non-regular) bundle fd cannot
            // be range-copied, and staging a multi-gigabyte bundle
            // just to unpack it is never what the user asked for:
            // refuse it with the reason instead.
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
            // Open the bundle once for the whole job: this one fd
            // is both the regular-file probe and every entry's
            // native input (borrowed by unpackEntryAsFlow, never
            // closed by the runner core), instead of a provider
            // open per entry on top of the probe open, with its
            // per-entry mutex/flow setup. Closed in the finally
            // below on every exit, returns included; by then each
            // entry's collection has ended, so its native call has
            // returned and closing cannot race it.
            // Opened inline, on this job's IO thread (see the pack
            // output open above): no suspension point stands
            // between this open and the try/finally that closes
            // the fd, so a cancel during the blocking open cannot
            // strand it behind a withContext that throws first.
            val bundlePfd = runCatching {
                contentResolver.openFileDescriptor(bundleUri, "r")
            }.getOrNull()
            if (bundlePfd == null) {
                settleFailure(DecryptResult.Failure("Cannot open input"))
                return
            }
            try {
                // Regular-file probe on the held fd itself
                // (Os.fstat + S_ISREG, the inputNeedsStaging
                // pattern), not on a /proc/self/fd path string: a
                // provider serving the bundle over an unlinked
                // temp reads "(deleted)" through the path and
                // would refuse a file this fd preads perfectly
                // well. An fd that will not stat reads refused.
                val regular = runCatching {
                    Os.fstat(bundlePfd.fileDescriptor)
                }.getOrNull()?.let { OsConstants.S_ISREG(it.st_mode) } ?: false
                currentCoroutineContext().ensureActive()
                if (!regular) {
                    val msg = getString(R.string.pack_error_bundle_not_regular)
                    addLog("ERR: $msg")
                    LogStream.append("ERR: $msg")
                    settleFailure(DecryptResult.Failure(msg))
                    return
                }
                run {
                    // Saturating sum of the coerced entry sizes:
                    // a crafted bundle's u64 sizes past
                    // Long.MAX_VALUE (negative as signed) wrap a
                    // plain sumOf small or negative and sail
                    // through the space check; saturated, they
                    // read as an enormous charge and refuse.
                    val selectedBytes = request.unpackEntries.fold(0L) { acc, entry ->
                        saturatingAdd(acc, entry.size.coerceAtLeast(0L))
                    }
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
                        LogStream.append("ERR: $err")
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
                val totalWeight = request.unpackEntries
                    .fold(0L) { acc, entry ->
                        saturatingAdd(acc, entry.size.coerceAtLeast(0L))
                    }.coerceAtLeast(1L)
                var weightsDone = 0L
                fun unpackPercent(sliceDone: Long): Int {
                    val pct = (saturatingMul(
                        saturatingAdd(weightsDone, sliceDone), 100L,
                    ) / totalWeight).coerceIn(0L, 100L).toInt()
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
                    // The provider may have uniquified the name
                    // past our candidate; record and report the
                    // name it actually took, as the batch path
                    // does, so the kept-files log names the file
                    // on disk and a later entry cannot reuse it.
                    val actualName = outFile.name ?: fileName
                    actualName.lowercase(Locale.ROOT).let { usedNames.add(it) }
                    currentUnpackUri = outFile.uri
                    addLog("unpacking $actualName")
                    LogStream.append("unpacking $actualName")
                    publishPack(
                        unpackPercent(0),
                        getString(R.string.pack_unpacking_entry, actualName),
                    )
                    val entrySize = entry.size.coerceAtLeast(0L)
                    val (result, _) = collectFlow(
                        // The coerced offset/size the charges
                        // priced (entrySize above), never the
                        // bundle's raw u64 fields: a forged size
                        // past Long.MAX_VALUE reaches native as
                        // the huge charge it was refused or
                        // priced at, not as a negative length.
                        engine.unpackEntryAsFlow(
                            bundlePfd,
                            entry.offset.coerceAtLeast(0L),
                            entrySize,
                            outFile.uri,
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
                        is DecryptResult.Cancelled -> throw CancellationException()
                        is DecryptResult.Failure -> {
                            settleFailure(result)
                            return
                        }
                        is DecryptResult.AlreadyDecrypted -> {
                            settleFailure(
                                DecryptResult.Failure(
                                    getString(R.string.error_generic, "unpack produced no file")
                                )
                            )
                            return
                        }
                    }
                }
                settleSuccess(request.displayName)
            } finally {
                runCatching { bundlePfd.close() }
            }
        } catch (e: CancellationException) {
            // Pack: the partial bundle document goes. Unpack: only
            // the entry being written goes; finished files stay and
            // the log lists them (publishCancelled, shared with
            // the settle guards above).
            publishCancelled()
            throw e
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "bundle job stopped unexpectedly", t)
            val failure = DecryptResult.Failure(t.message ?: "unexpected error")
            if (!settled) {
                val errLine = "ERR: bundle job stopped unexpectedly: ${t.message ?: "unexpected error"}"
                // End the item section first, as on the decrypt
                // job's error path: the error line is a job-level
                // line and must land in the uncapped tail (before
                // the summary settleFailure appends), not be
                // counted dropped inside a section at its cap.
                batchLog.closeSections()
                batchLog.append(errLine)
                LogStream.append(errLine)
                settleFailure(failure)
            }
        } finally {
            closeBundleOut()
            jobSessions.forEach { it.close() }
            temps.forEach { deleteTempChecked(it) }
            if (packJob === thisJob) {
                stopSelf()
                packJob = null
            }
        }
    }


    // Deletes one created document (a pack bundle, one unpacked
    // entry). A delete that fails is only a leftover partial file;
    // never let it fail the job -- but a delete() that refuses
    // (returns false without throwing, or yields no document at
    // all) leaks the partial file under its finished name just as
    // a throwing one does, so check the result and log the
    // failure instead of swallowing it silently, as deleteOutput
    // below does for batch outputs. Returns whether the document
    // is gone: the one caller that must not proceed over a
    // stranded file (createDeferredItemOutput's probe) checks it.
    private fun deleteDocument(uri: Uri): Boolean {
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
            LogStream.appendUiLine(
                this,
                "ERR: could not delete document $uri",
            )
        }
        return result.getOrNull() == true
    }

    // Take back one item's output (see shouldDeleteBatchOutput):
    // the file the service created at the item's start when one
    // is handed, else a pre-created output. A delete that fails
    // is only a leftover unfinished file; never let it fail the
    // job.
    private fun deleteOutput(item: BatchItem, createdUri: Uri? = null) {
        val out = createdUri ?: item.output ?: return
        // A delete() that refuses (returns false without throwing,
        // or yields no document at all) leaks the unfinished file
        // just as a throwing one does: check the result and log
        // the failure instead of swallowing it silently.
        val result = runCatching {
            DocumentFile.fromSingleUri(this, out)?.delete()
        }
        if (result.getOrNull() != true) {
            val failure = result.exceptionOrNull()
            android.util.Log.e(
                TAG,
                "failed to delete output for ${item.displayName}: " +
                    (failure?.message ?: "delete refused"),
                failure,
            )
            LogStream.appendUiLine(
                this,
                "ERR: could not delete output for ${item.displayName}",
            )
        }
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
        // Taken back through the checked deleteDocument: when
        // the delete is refused the probe must fail the item
        // (null, like an uncreatable output) instead of creating
        // the final name beside it -- an empty "<name>.part"
        // stranded next to the real output is the leak this
        // check exists to close.
        if (!deleteDocument(part.uri)) return null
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
        // The reason record, the stopping flip and the copies of
        // the published Running states run under stoppingLock, so
        // a job body's publish (which reads stopping and assigns
        // a fresh Running under the same lock) can neither slip a
        // stale stopping=false assignment in after the flip nor
        // miss the flip it already passed (see stoppingLock).
        synchronized(stoppingLock) {
            // Record why before signalling: the job's completion path
            // reads it when it publishes BatchState.Cancelled. The
            // first reason wins while a job is stopping: a second
            // cancel (a notification Cancel tap after a
            // foreground-time-limit stop, say) must not overwrite
            // the reason the settling job will publish.
            if (!stopping) {
                cancelReason = reason
            }
            // The job stays published as Running from here until its
            // native call has really returned (its collect does not
            // return until then), so mark it stopping now: the bar
            // flips to "Stopping…" at once and Stop is no longer
            // offered, instead of the job reading as over while the
            // engine still works. Both mirrors flip, batch and pack.
            stopping = true
            (_state.value as? BatchState.Running)?.let {
                _state.value = it.copy(stopping = true)
            }
            (_packState.value as? PackState.Running)?.let {
                _packState.value = it.copy(stopping = true)
            }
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
        // A pack job observes the same signal the same way.
        // Clearing state or the job here would let the still-running
        // loop resurrect Running for the remaining items and a
        // quick restart would launch a second loop beside it.
        Cia3ds.cancelIfLoaded()
        batchJob?.cancel()
        packJob?.cancel()
    }

    // Holds the CPU for one job under a "<TAG>:<name>" lock,
    // released by the job's completion handler (or in onDestroy).
    // The timeout bounds a leaked lock; jobs release long before.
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
        // The type argument needs API 29; minSdk is 24, so the
        // two-arg call serves the older versions.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification(total, done, failed, percent, title), serviceTypeData())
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

    private fun buildNotification(
        total: Int, done: Int, failed: Int, percent: Int = 0,
        title: String = getString(R.string.notif_title),
    ): Notification {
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
            .setContentTitle(title)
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

    // The pack job's running title by mode. The pack foreground
    // notification is buildNotification's single-job (total == 1)
    // percent shape under this title -- one job at a time across
    // both tabs, reusing NOTIF_ID.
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
            getString(R.string.notif_unpack_done_title) to
                resources.getQuantityString(
                    R.plurals.notif_unpack_done_text,
                    request.unpackEntries.size,
                    request.unpackEntries.size,
                )
        }
        postDoneNotification(title, text)
    }

    // The pack twin of the success post above, for every failure
    // settle (settleFailure and the engine-load failure): without
    // it a backgrounded pack that fails (ENOSPC mid-staging, say)
    // loses its foreground notification and nothing tells the user
    // the job finished at all -- unlike every decrypt failure,
    // whose paths all post. The text is the failure's own message.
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

    // The one done-notification post (NOTIF_DONE_ID, auto-cancel,
    // tap-to-open): batch counts, pack success and pack failure
    // differ only in title/text.
    private fun postDoneNotification(title: String, text: String) {
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        val pi = contentPendingIntent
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
    // The grouped folder batch prep created for this item's
    // archive (its outputDirUri) when prep created it -- not a
    // folder it reused -- so the caller's abandonment cleanup
    // (deleteBatchOutputs) can take the still-empty folder back
    // when no job ever dispatches these items. Null on every
    // other item: a reused folder is the user's own, and a
    // dispatched job's folder holds its outputs.
    val createdDirUri: Uri? = null,
)

sealed interface BatchSource {
    data class Direct(val uri: Uri) : BatchSource
    // A picked Wii U title folder: its tree Uri and the kind
    // detected at pick time (null when no detection settled).
    // The service rebuilds the title from the tree at run time
    // and writes WUA only -- the folder source carries the whole
    // job, no op field rides beside it.
    data class Folder(val treeUri: Uri, val kind: WiiuFolderKind?) : BatchSource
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
