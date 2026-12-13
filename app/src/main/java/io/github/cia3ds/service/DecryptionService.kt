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
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.PackPart
import io.github.cia3ds.jni.PackPartSource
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
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.inputNeedsStaging
import io.github.cia3ds.util.isNoSpaceError
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.sanitiseUnpackFileName
import io.github.cia3ds.util.spaceChargeBytes
import io.github.cia3ds.util.spaceFlagsForVerdict
import io.github.cia3ds.util.takeUtf8Bytes
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    override fun onCreate() {
        super.onCreate()
        // Claim service ownership (see isServiceOwner): a
        // recreated instance claims it here, before any job of
        // its own, so a dying instance's late stops skip instead
        // of stopping this instance's job.
        serviceOwner = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancel()
            // A cancel tap this start carries with no job running
            // (enqueued while the last job settled, processed here
            // after its finally cleared the field) must not leave
            // this start's service started forever: stop it for
            // this startId, as the placeholder below does. With a
            // job running, cancel() above stops that job and its
            // own completion path stops the service.
            if (batchJob == null && packJob == null && !hasActiveJob()) {
                stopSelf(startId)
            }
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
        // foreground is never stopped out from under it. A job
        // on a previous instance still holds the process-wide
        // token (hasActiveJob) while it unwinds: that start owes
        // no placeholder either.
        if (batchJob == null && packJob == null && !hasActiveJob()) {
            try {
                startForegroundCompat(1, 0, 0)
                stopForegroundCompat()
                stopSelf(startId)
            } catch (e: Exception) {
                // Entering the foreground failed here; the binder
                // call behind it surfaces that as a failed job.
                // This start still owes the foreground it could
                // not enter, and nobody else will enter it: stop
                // for this startId only, mirroring the cleanup
                // above, instead of leaving the service started
                // with no job and no foreground.
                android.util.Log.e(TAG, "startForeground on start failed", e)
                stopSelf(startId)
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

    // Log ownership by job identity, process-wide (the companion
    // fields below): onDestroy cancels this scope but cannot join
    // a job unwinding its native call, and a recreated service
    // instance starts fresh with null job fields, so a new job
    // can claim the log while the old job is still unwinding.
    // The old job's late LogStream.stop() would then close the
    // new job's writer (its appends dropping silently), and a
    // late start would truncate the new job's log. Each accepted
    // job claims a token at start (claimJobLog, replacing any
    // previous owner), and its start/stop calls go through the
    // guarded helpers: a call whose token is no longer the owner
    // is skipped. The check and the LogStream call run under
    // jobLogLock together, so a claim cannot land between them.
    // Appends go through appendJobLog, guarded the same way: a
    // job unwinding after a recreated service claimed the log
    // splices neither its settle summaries (appended just before
    // its stopJobLog check) nor any other late line into the new
    // job's saved log.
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

    // The token-checked append every job-body LogStream.append
    // goes through (the local appendJobLog aliases in startBatch
    // and runPackJob bind their job's token): under jobLogLock
    // with the ownership check, so an append from a job whose
    // token a newer job replaced is dropped instead of splicing
    // into the new job's log file. A null token (no job claimed
    // a log) appends unchecked, as start/stop do.
    private fun appendJobLogToken(token: Any?, line: String) {
        synchronized(jobLogLock) {
            if (token == null || jobLogOwner === token) {
                LogStream.append(line)
            }
        }
    }

    // Claim the process-wide job exclusion (the companion's
    // activeJobToken): batchJob/packJob above refuse a second
    // job on this instance, but onDestroy cannot join a job
    // unwinding its NonCancellable native call (see claimJobLog),
    // and a recreated instance starts with null fields -- the
    // token is what refuses its first start while the old job
    // still settles (the native calls serialize on the engine
    // mutex regardless; beside it they would share the global
    // cancel flag, the temp sweeps and the log/state). Claimed
    // at start once the instance guards pass, released by the
    // owning job's completion handler where the instance field
    // clears (a foreground failure releases it at once: no job
    // ever ran). Null when another instance's job holds it.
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
            // The grant share counts are main-thread state
            // (MainActivity): run the deferred releases there,
            // not in this completion thread.
            Handler(Looper.getMainLooper()).post {
                drained.forEach { runCatching { it() } }
            }
        }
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
        // This job's log token (claimJobLog): claimed below once
        // the start is accepted, read by settleDone (defined next)
        // and by the job body's own start/stop calls.
        var batchLogToken: Any? = null
        // This job's token-checked log append (appendJobLogToken):
        // every append in this function's settle tails and job
        // body goes through it, so a recreated service's newer
        // job owning the log drops this job's late lines.
        fun appendJobLog(line: String) = appendJobLogToken(batchLogToken, line)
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
                summary.forEach { appendJobLog(it) }
                stopJobLog(batchLogToken)
            }
            _batchLog.value = batchLog
            _state.value = BatchState.Done(results, format, ndsFormat, isBatch)
            stopForegroundIfOwner()
            if (notify) postDoneNotification(results)
            stopSelfIfOwner()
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
        // The same refusal across a recreation (claimActiveJob):
        // this instance's fields are null, but the dying
        // instance's job may still hold the process-wide token
        // while it unwinds.
        val activeJob = claimActiveJob() ?: run {
            stillStopping()
            return BatchStart.Busy
        }
        // The wake lock taken so far in this start's prologue
        // (assigned once acquired, below), released by failStart
        // when the prologue fails before the completion handler
        // owns it.
        var lock: PowerManager.WakeLock? = null
        // Settles a start that failed before its job's completion
        // handler was installed (past that point the handler owns
        // the token and the settle): publishes the failed Done
        // like the startForeground refusal below, and releases
        // the wake lock taken so far and the process-wide token
        // in a finally, so no prologue failure between the claim
        // and the handler (a null PowerManager, a throwing
        // settle, a refused launch) can leak the token and refuse
        // every later start Busy until process death. A settle
        // that itself throws is logged and still releases; a
        // CancellationException rethrows after the release.
        fun failStart(t: Throwable): BatchStart {
            try {
                if (t is CancellationException) throw t
                val msg = getString(R.string.error_service_start_failed)
                val failedResults = items.map {
                    BatchResult(it.displayName, DecryptResult.Failure(msg))
                }
                val batchLog = BatchLog(SessionInfo.header())
                try {
                    settleDone(
                        batchLog, failedResults,
                        writeLogFile = false, notify = false,
                    )
                } catch (s: Throwable) {
                    if (s is CancellationException) throw s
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
            try {
                settleDone(batchLog, failedResults, writeLogFile = false, notify = false)
            } catch (t: Throwable) {
                // failStart releases the token (settling again)
                // where a throwing settleDone would leak it: the
                // release line below never runs.
                return failStart(t)
            }
            releaseActiveJob(activeJob)
            return BatchStart.StartFailed
        }
        // This job starts (the Busy guard above refused nothing):
        // clear the previous job's stopping mark and cancel reason
        // here, not at entry, so a refused start cannot clear the
        // mark -- or overwrite a foreground-time-limit reason --
        // under the job that is still stopping.
        // Items whose result has landed, counted outside the job
        // body so the completion backstop below can tell (for a
        // job cancelled before its body ever ran) how many leading
        // outputs are already settled and take back only the rest.
        val completedCount = AtomicInteger(0)
        try {
            stopping = false
            cancelReason = CancelReason.User
            // Claim the log for this job (see claimJobLog): from here
            // a previous job's late stop can no longer close this
            // job's writer, nor its late start truncate this log.
            batchLogToken = claimJobLog()
            // Hold the CPU for the job: a foreground service alone does
            // not stop the device suspending with the screen off, which
            // would freeze a long batch mid-item. Released when the job
            // completes (or in onDestroy).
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
        // Taken (the catch above returned otherwise): the
        // completion handler below releases this job's own lock.
        val heldLock = lock!!
        val job = try {
            scope.launch(start = CoroutineStart.LAZY) {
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
                val failure = DecryptResult.Failure(t.message ?: getString(R.string.error_engine_load_failed))
                val failedResults = items.map { BatchResult(it.displayName, failure) }
                val header = SessionInfo.header()
                val batchLog = BatchLog(header)
                val errLine = "ERR: failed to load native engine: ${t.message}"
                batchLog.append(errLine)
                // Nothing ran for any item: take back every
                // pre-created output (a deferred batch item
                // created nothing yet, so there is none). The log
                // writer opens first (the pack twin's order), so
                // a take-back delete failure reaches the saved
                // log instead of append silently no-opping on a
                // writer that never started.
                startJobLog(header, batchLogToken)
                items.forEach { deleteOutput(it, logToken = batchLogToken) }
                appendJobLog(errLine)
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
            startJobLog(header, batchLogToken)
            appendJobLog("== batch start: ${items.size} item(s) ==")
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
                    appendJobLog("")
                    appendJobLog("== ${index + 1}/${items.size} ${item.displayName} ==")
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

                    var tempFile: java.io.File? = null
                    // The session that tracked tempFile (its
                    // extract registered it there): the per-item
                    // finally deletes through it, dropping the
                    // tracking with the file instead of leaving a
                    // dead path for the session's whole lifetime.
                    var tempSession: StagedArchiveSession? = null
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
                            appendJobLog(line)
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
                            appendJobLog(line)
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
                                    entryRawName = src.entryRawName,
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
                                    tempSession = src.session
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
                                    appendJobLog("ERR: $err")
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
                        // alike. The probe is a lazy deferred (the
                        // cancellable fd open is suspend now): it
                        // starts at the first charge that draws it.
                        val itemScope = CoroutineScope(currentCoroutineContext())
                        val itemNeedsStaging = lazy {
                            itemScope.async {
                                if (item.source is BatchSource.Direct) {
                                    inputNeedsStaging(this@DecryptionService, inputUri)
                                } else {
                                    false
                                }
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
                                needsStaging = { itemNeedsStaging.value.await() },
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
                                    inputSizeBytes = item.inputSizeBytes
                                        .takeIf { it > 0 } ?: -1L,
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
                                appendJobLog(line)
                                publish()
                            }
                            return result ?: DecryptResult.Failure(
                                getString(R.string.error_engine_no_result)
                            )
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
                            DecryptResult.Failure(t.message ?: getString(R.string.error_unexpected))
                        }
                        // Lazy, like the staging probe inside it:
                        // the branches above (a pre-sniff low, a
                        // failed sniff, a low-space Continue) never
                        // draw this charge, so neither the charge
                        // nor its probe runs for them.
                        val sniffedCharge = lazy {
                            itemScope.async {
                                spaceCharge(
                                    if (sniffedInfo != null) NdsVerdict.Nds(sniffedInfo) else NdsVerdict.NotNds,
                                    needsStaging = { itemNeedsStaging.value.await() },
                                )
                            }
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
                            // Reuse the pre-sniff verdict when the
                            // sniffed charge is the pair already
                            // checked (the common case: the sniff
                            // confirmed the prep verdict): the same
                            // volumes against the same charge can
                            // only repeat it. A changed charge --
                            // the sniff reclassified the item --
                            // still gets its own check. The sniffed
                            // charge is drawn here, in the branch
                            // that checks it, so the lazy above keeps
                            // its promise.
                            val sniffed = sniffedCharge.value.await()
                            when (val space =
                                preSniffResult?.takeIf {
                                    preSniffCharge == sniffed
                                } ?: checkSpace(sniffed.first, sniffed.second)) {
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
                        // Each item deletes its own temp here, on
                        // every exit including cancellation, through
                        // its session (dropTempFile deletes and drops
                        // the tracking together; the session-less
                        // fallback never runs today -- tempFile only
                        // ever holds an archive extract). Checked
                        // like the pack temps (deleteTempChecked):
                        // a refused delete would strand the extract
                        // temp silently until a later sweep.
                        tempFile?.let { f ->
                            val deleted = tempSession?.dropTempFile(f)
                                ?: (runCatching { f.delete() }.getOrNull() == true ||
                                    !f.exists())
                            if (!deleted) {
                                val err = "could not delete temp file ${f.name}"
                                android.util.Log.e(TAG, err)
                                addLog("ERR: $err")
                                appendJobLog("ERR: $err")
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
                        // Recheck the reserved name's absence now,
                        // at rename time: prep's folder listing is
                        // minutes stale by item time on a long
                        // batch. A conforming provider refuses a
                        // rename onto an existing name (the item
                        // then fails safe in the branch below), but
                        // a replacing provider would destroy the
                        // pre-existing file and the actual-name
                        // check below would pass over it -- so a
                        // name taken in the gap reads as a rename
                        // failure and takes the ".part" back with
                        // the item. A folder or check that cannot
                        // be had reads as taken here (the rename
                        // is refused and the item fails over its
                        // ".part"): renaming blind on a failed
                        // recheck would let a replacing provider
                        // destroy the pre-existing file this
                        // check exists to protect, and the
                        // actual-name check below cannot catch a
                        // replacement. A CancellationException
                        // rethrows (listedChildNameTaken's own
                        // rule): the catch below takes the
                        // ".part" back as the cancelled item's
                        // output.
                        val nameTaken = items[index].outputDirUri?.let { dirUri ->
                            val dir = runCatching {
                                DocumentFile.fromTreeUri(this@DecryptionService, dirUri)
                            }.getOrNull()
                                ?: runCatching {
                                    DocumentFile.fromSingleUri(
                                        this@DecryptionService, dirUri,
                                    )
                                }.getOrNull()
                            dir == null || try {
                                // One-name check stopping at the
                                // first match, not a whole-folder
                                // re-list per renamed item: prep's
                                // listing above is minutes stale by
                                // now, but this question is only
                                // about the reserved name.
                                listedChildNameTaken(
                                    this@DecryptionService, dir, partName,
                                )
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                android.util.Log.w(
                                    TAG,
                                    "rename recheck failed for $partName; failing the item",
                                    t,
                                )
                                true
                            }
                        } ?: true
                        val renamed = if (nameTaken) null else partUri?.let { uri ->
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
                            // renameDocument returning the renamed
                            // uri above is the authoritative success
                            // signal; a null actualName here only
                            // means the name query returned nothing
                            // (or threw), which must not fail -- and
                            // delete -- a correctly renamed output.
                            // Only a non-null different name (the
                            // uniquify case this check guards) fails
                            // the item.
                            if (actualName == null || actualName == partName) {
                                partOutputNames.remove(index)
                            } else {
                                val err = getString(
                                    R.string.error_renamed_name, actualName, partName,
                                )
                                android.util.Log.e(TAG, err)
                                addLog("ERR: $err")
                                appendJobLog("ERR: $err")
                                publish()
                                r = DecryptResult.Failure(err)
                            }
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
                        // Every non-Success result: the item's
                        // unfinished output -- a ".part" (or, on a
                        // provider without rename, the truncated
                        // final-name file) holding nothing usable,
                        // whether still empty or the partial data
                        // an engine Failure wrote. It must not
                        // survive looking like a real decrypt: a
                        // ".part" never does, and the final-name
                        // file is taken back with it.
                        deleteOutput(item, createdOutputUris.remove(index), batchLogToken)
                        partOutputNames.remove(index)
                    }
                    if (r is DecryptResult.Failure) failed += 1
                    results += BatchResult(item.displayName, r, currentMetadata)
                    completedCount.incrementAndGet()
                    appendJobLog("== batch item ${index + 1} result: $r ==")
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
                    deleteOutput(it, createdOutputUris[results.size + off], batchLogToken)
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
                    appendJobLog(limitLine)
                }
                batchLog.append("== batch cancelled ==")
                appendJobLog("== batch cancelled ==")
                stopJobLog(batchLogToken)
                _state.value = BatchState.Cancelled(
                    items.size, isBatch, cancelReason, results.toList(),
                )
                stopForegroundIfOwner()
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
                val failure = DecryptResult.Failure(t.message ?: getString(R.string.error_unexpected))
                val cutOff = unfinishedItems(items, results.size)
                cutOff.forEachIndexed { off, it ->
                    deleteOutput(it, createdOutputUris[results.size + off], batchLogToken)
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
                        appendJobLog(limitLine)
                    }
                    batchLog.append("== batch cancelled ==")
                    appendJobLog("== batch cancelled ==")
                    stopJobLog(batchLogToken)
                    _state.value = BatchState.Cancelled(
                        items.size, isBatch, cancelReason, results.toList(),
                    )
                    stopForegroundIfOwner()
                } else {
                    // End the item sections first, as on the cancel
                    // path: the error line is a job-level line, so it
                    // lands in the tail after the last section's
                    // dropped-counter line and before the summary
                    // settleDone appends after it -- the same order
                    // the log file gets them in.
                    batchLog.closeSections()
                    val errLine =
                        "ERR: batch stopped unexpectedly: ${t.message ?: getString(R.string.error_unexpected)}"
                    batchLog.append(errLine)
                    appendJobLog(errLine)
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
                    stopSelfIfOwner()
                    batchJob = null
                }
            }
        }
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "job start failed", t)
            return failStart(t)
        }
        batchJob = job
        job.invokeOnCompletion {
            // Release this job's own lock only: a new job may
            // already have taken the field.
            runCatching { if (heldLock.isHeld) heldLock.release() }
            if (wakeLock === heldLock) wakeLock = null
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
                                // This backstop is reached only by
                                // a job cancelled before its body
                                // ran, so its writer never started:
                                // open none here. Starting one just
                                // to delete would truncate
                                // current.log (the once-per-process
                                // rotation is long spent), destroying
                                // the previous job's saved log for a
                                // job that provably did nothing. A
                                // null token routes a refused
                                // take-back delete through
                                // appendUiLine into that still-current
                                // previous log instead (deleteOutput's
                                // no-writer spelling).
                                unfinishedItems(items, completedCount.get())
                                    .forEach { deleteOutput(it, logToken = null) }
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
                            stopForegroundIfOwner()
                            stopSelfIfOwner()
                            if (batchJob === job) batchJob = null
                            // The exclusion token releases with
                            // the field, here at the backstop's
                            // end: this handler fired before the
                            // backstop cleanup ran, and a new job
                            // on a recreated instance must not
                            // claim beside it (claimActiveJob).
                            releaseActiveJob(activeJob)
                        }
                    }
                } else {
                    backstopStagedSession?.close()
                    batchJob = null
                    releaseActiveJob(activeJob)
                }
            } else {
                // This job already settled and cleared the field
                // (its body's finally); the token is this job's
                // to release all the same.
                releaseActiveJob(activeJob)
            }
        }
        // LAZY above: the field and handler are in place before the
        // body can run or complete.
        try {
            job.start()
        } catch (t: Throwable) {
            // The handler above owns the token and the settle from
            // here: cancelling the never-started job completes it,
            // so the handler runs its backstop (which publishes
            // Cancelled and takes back the outputs) instead of the
            // token leaking on a job nobody will ever start.
            job.cancel()
            android.util.Log.e(TAG, "job start failed", t)
        }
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
        // The same refusal across a recreation (claimActiveJob),
        // as in startBatch.
        val activeJob = claimActiveJob() ?: run {
            stillStopping()
            return BatchStart.Busy
        }
        // The wake lock taken so far in this start's prologue
        // (assigned once acquired, below), released by failStart
        // when the prologue fails before the completion handler
        // owns it. The startBatch twin's terms.
        var lock: PowerManager.WakeLock? = null
        // The StartFailed settle (the failed Done publish), shared
        // by the startForeground refusal below and failStart.
        fun settleStartFailed() {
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
            stopSelfIfOwner()
        }
        // Settles a start that failed before its job's completion
        // handler was installed (past that point the handler owns
        // the token and the settle), on startBatch's terms: the
        // failed Done above, and the wake lock taken so far and
        // the process-wide token released in a finally, so no
        // prologue failure between the claim and the handler can
        // leak the token. A settle that itself throws is logged
        // and still releases; a CancellationException rethrows
        // after the release.
        fun failStart(t: Throwable): BatchStart {
            try {
                if (t is CancellationException) throw t
                try {
                    settleStartFailed()
                } catch (s: Throwable) {
                    if (s is CancellationException) throw s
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
            try {
                settleStartFailed()
            } catch (t: Throwable) {
                // failStart releases the token (settling again)
                // where a throwing settle would leak it: the
                // release line below never runs.
                return failStart(t)
            }
            releaseActiveJob(activeJob)
            return BatchStart.StartFailed
        }
        // This job starts (the Busy guard above refused nothing):
        // clear the previous job's stopping mark and cancel reason
        // here, on the same terms as startBatch, so a refused
        // start cannot clear either under the job still stopping.
        val packLogToken: Any
        try {
            stopping = false
            cancelReason = CancelReason.User
            lock = acquireWakeLock("pack")
            // Claim the log for this job (see claimJobLog), on the same
            // terms as startBatch.
            packLogToken = claimJobLog()
            _packState.value = PackState.Running(0, "", request.mode)
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "job start failed", t)
            return failStart(t)
        }
        // Taken (the catch above returned otherwise): the
        // completion handler below releases this job's own lock.
        val heldLock = lock!!
        val job = try {
            scope.launch(start = CoroutineStart.LAZY) {
                runPackJob(request, coroutineContext[Job]!!, packLogToken)
            }
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "job start failed", t)
            return failStart(t)
        }
        packJob = job
        job.invokeOnCompletion {
            runCatching { if (heldLock.isHeld) heldLock.release() }
            if (wakeLock === heldLock) wakeLock = null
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
                                    // No writer opened here, for the
                                    // batch backstop's reason: this
                                    // job was cancelled before its
                                    // body ran, so starting its log
                                    // just to delete would truncate
                                    // the previous job's saved log. A
                                    // null token routes a refused
                                    // delete through appendUiLine
                                    // into that log instead
                                    // (deleteDocument's no-writer
                                    // spelling).
                                    request.output?.let { deleteDocument(it, null) }
                                }
                            }
                        } finally {
                            backstopSessions.forEach { it.close() }
                            _packState.value =
                                PackState.Cancelled(request.mode, cancelReason)
                            stopForegroundIfOwner()
                            stopSelfIfOwner()
                            if (packJob === job) packJob = null
                            // The exclusion token releases with
                            // the field, at the backstop's end
                            // (as in startBatch).
                            releaseActiveJob(activeJob)
                        }
                    }
                } else {
                    backstopSessions.forEach { it.close() }
                    packJob = null
                    releaseActiveJob(activeJob)
                }
            } else {
                releaseActiveJob(activeJob)
            }
        }
        try {
            job.start()
        } catch (t: Throwable) {
            // The handler above owns the token and the settle from
            // here: cancelling the never-started job completes it,
            // so the handler runs its backstop instead of the
            // token leaking (startBatch's terms).
            job.cancel()
            android.util.Log.e(TAG, "job start failed", t)
        }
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
            else -> resources.getQuantityString(
                R.plurals.pack_unpack_done,
                request.unpackEntries.size,
                request.unpackEntries.size,
            )
        }
    }

    // The one pack job body: pack (resolve/decrypt parts, then one
    // streaming bundle write) or unpack (one range copy per
    // selected entry, finished files kept on any failure -- only
    // the partial entry goes). Temps are job-owned from the moment
    // their File exists, before the step that fills them returns,
    // and every exit deletes them in the finally below.
    private suspend fun runPackJob(
        request: PackJobRequest,
        thisJob: Job,
        logToken: Any,
    ) {
        // This job's token-checked log append (appendJobLogToken):
        // every append in this job body goes through it, so a
        // recreated service's newer job owning the log drops this
        // job's late lines.
        fun appendJobLog(line: String) = appendJobLogToken(logToken, line)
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
            val failure = DecryptResult.Failure(t.message ?: getString(R.string.error_engine_load_failed))
            val header = SessionInfo.header()
            val batchLog = BatchLog(header, isPackJob = true)
            batchLog.append("ERR: failed to load native engine: ${t.message}")
            val summary = batchLog.finish(
                listOf(BatchResult(request.displayName, failure)),
                packSummaryLine(request, request.displayName),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            startJobLog(header, logToken)
            appendJobLog("ERR: failed to load native engine: ${t.message}")
            summary.forEach { appendJobLog(it) }
            // The bundle document take-back runs before the
            // writer stops, so a refused delete reaches the
            // saved log instead of append silently no-opping on
            // a stopped writer.
            if (request.mode == PackJobMode.Pack) {
                request.output?.let { deleteDocument(it, logToken) }
            }
            stopJobLog(logToken)
            _batchLog.value = batchLog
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
        // Sweep both temp dirs: everything present is stale here
        // (startPackJob's guards mean no job is active, and
        // pick-time temps delete themselves in their own finally
        // -- a live one is registered and spared below),
        // except this job's own staged archive copies (the parts'
        // sessions above, closed in the finally below): the sweep
        // spares a job's live stage exactly as the batch job's does.
        sweepArchiveTmpDir(
            this@DecryptionService,
            jobSessions.flatMap { it.stagedFiles() }.toSet(),
        )
        packTmpRoot.listFiles()?.forEach { file ->
            // A live pick's staged head temp, or a still-
            // unwinding job's own temp (both registered in
            // LivePackPickTemps), is spared: this job starting on
            // one tab must not sweep the head a pick resolving on
            // the other tab is still previewing from it, nor a
            // temp a recreated service's predecessor still writes.
            if (file.absoluteFile in LivePackPickTemps.liveFiles()) return@forEach
            // Checked, like the archive sweep beside it: a refused
            // delete strands the stale pack temp silently otherwise.
            if (runCatching { file.delete() }.getOrDefault(false) != true) {
                android.util.Log.e(
                    TAG, "could not delete stale pack temp ${file.name}",
                )
            }
        }

        val header = SessionInfo.header()
        val batchLog = BatchLog(header, isPackJob = true)
        _batchLog.value = batchLog
        startJobLog(header, logToken)
        val startLine = if (request.mode == PackJobMode.Pack) {
            "== bundle start: ${request.displayName} =="
        } else {
            "== unpack start: ${request.displayName} =="
        }
        appendJobLog(startLine)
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
                ?: DecryptResult.Failure(
                    getString(R.string.error_engine_no_result),
                )) to metadata
        }

        val temps = mutableListOf<File>()

        // The session each archive-entry temp in temps is tracked
        // by (its extract registered it there; the pack job's own
        // staged/decrypt temps carry none): deleteTempChecked
        // deletes a tracked temp through its session, dropping the
        // tracking with the file, so a job extracting many entries
        // does not carry every dead path in the session's set for
        // the session's lifetime.
        val tempSessions = mutableMapOf<File, StagedArchiveSession>()

        // A job temp is registered live in LivePackPickTemps from
        // the moment its File exists until the job finally below
        // (or its checked delete here): after onDestroy cancels
        // this scope, a recreated service's job-start sweep of
        // cia3ds-pack-tmp spares every registered file, so it
        // cannot unlink a temp this job's still-unwinding
        // NonCancellable tail is writing. Untracking runs on every
        // exit, deleted or not.
        fun trackTemp(file: File) {
            temps += file
            LivePackPickTemps.register(file)
        }

        fun untrackTemp(file: File) {
            temps -= file
            LivePackPickTemps.unregister(file)
        }

        // Deletes one job temp through a checked delete: a
        // delete() that refuses (returns false without throwing)
        // leaks a GB-scale staged temp just as a throwing one
        // does, so check the result and log the failure instead
        // of discarding it. True when the file is gone (a temp
        // that no longer exists is already clean); on false the
        // caller keeps the temp tracked in temps, so the job
        // finally's sweep retries it instead of losing it. A
        // tracked archive temp goes through its session
        // (dropTempFile: delete and untrack together -- the
        // tracking drops even on a refused delete, whose file the
        // temps retry above, then a later sweep, still owns).
        fun deleteTempChecked(file: File): Boolean {
            val session = tempSessions.remove(file)
            val deleted = if (session != null) {
                session.dropTempFile(file)
            } else {
                runCatching { file.delete() }.getOrNull() == true ||
                    !file.exists()
            }
            if (!deleted) {
                val err = "could not delete temp file ${file.name}"
                android.util.Log.e(TAG, err)
                addLog("ERR: $err")
                appendJobLog("ERR: $err")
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
        // The close is checked, like deleteTempChecked: a
        // refused close swallowed here would strand that partial
        // bundle with no log line naming why its delete failed.
        // Returns whether the close held (no fd held counts as
        // held): settleSuccess reads it, so a provider failing
        // the final close settles as failure over its partial
        // bundle instead of success; the failure and cancel
        // paths delete regardless and ignore it.
        fun closeBundleOut(): Boolean {
            val pfd = bundleOutPfd
            bundleOutPfd = null
            if (pfd == null) return true
            val failure = runCatching { pfd.close() }.exceptionOrNull()
            if (failure != null) {
                val err = "could not close bundle output file"
                android.util.Log.e(TAG, err, failure)
                addLog("ERR: $err")
                appendJobLog("ERR: $err")
                return false
            }
            return true
        }
        // Unpack bookkeeping: every entry file created, the ones
        // finished (kept on failure/cancel), and the one currently
        // being written (the only unpack output ever deleted).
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
                request.output?.let { deleteDocument(it, logToken) }
            } else {
                currentUnpackUri?.let { deleteDocument(it, logToken) }
            }
            batchLog.closeSections()
            if (request.mode == PackJobMode.Unpack) {
                logKeptFiles()
            }
            // Same foreground-limit line the batch cancel path
            // writes (see the batch CancellationException catch):
            // a ward job killed by the time limit must not read
            // as a plain user cancel in either log.
            if (cancelReason == CancelReason.ForegroundTimeLimit) {
                val limitLine = getString(R.string.error_fg_limit)
                batchLog.append(limitLine)
                appendJobLog(limitLine)
            }
            val line = if (request.mode == PackJobMode.Pack) {
                "== bundle cancelled =="
            } else {
                "== unpack cancelled =="
            }
            batchLog.append(line)
            appendJobLog(line)
            // Sweep the job temps while the log writer is still
            // open, so a refused temp delete reaches the saved
            // log file in panel order like every other line; the
            // job finally's sweep then retries only what is left.
            // (deleteTempChecked reports through LogStream.append,
            // a no-op once stop() below has closed the writer.)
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
                request.output?.let { deleteDocument(it, logToken) }
            } else {
                currentUnpackUri?.let { deleteDocument(it, logToken) }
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
            summary.forEach { appendJobLog(it) }
            // Sweep the job temps before stopping the log writer,
            // as publishCancelled does: a refused delete is
            // reported through LogStream.append, which is a no-op
            // after stop(), so the finally's sweep alone sent
            // that failure to the panel but never the saved log.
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
                // The settleFailure twin above: a Stop in the
                // gap before this publish settles the job as
                // cancelled (partial output taken back by
                // publishCancelled), not as a success the user
                // just asked to stop.
                publishCancelled()
                return
            }
            // Pack: close the held output fd (checked) before
            // settling success, not in the job finally after
            // Done is published. A provider failing the final
            // close with delayed ENOSPC would otherwise leave
            // Done Success over a partial bundle; downgrade to
            // the failure settle instead, which deletes the
            // output before publishing (its own close is then
            // a no-op). Unpack holds no bundle fd.
            if (request.mode == PackJobMode.Pack && !closeBundleOut()) {
                settleFailure(
                    DecryptResult.Failure(getString(R.string.pack_error_close_output))
                )
                return
            }
            settled = true
            val summary = batchLog.finish(
                listOf(BatchResult(request.displayName, DecryptResult.Success)),
                packSummaryLine(request, outputLabel),
                alreadyDecryptedWord = ::alreadyDecryptedWord,
                cancelledWord = ::cancelledWord,
            )
            summary.forEach { appendJobLog(it) }
            // The settleFailure twin above: sweep the job temps
            // before stopping the log writer, so a refused temp
            // delete reaches the saved log, not only the panel.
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
                    if (check is SpaceCheckResult.Low) {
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
                    if (check is SpaceCheckResult.Low) {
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
                                    getString(R.string.pack_error_no_output)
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
                                entryRawName = src.entryRawName,
                            )
                            // Own the temp before the next
                            // cancellation point, as the decrypt job
                            // does: a cancel during extraction deletes
                            // it inside the extract call and throws.
                            if (extracted is ArchiveExtract.Extracted) {
                                trackTemp(extracted.file)
                                tempSessions[extracted.file] = src.session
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
                                    // No decrypt work ran and the
                                    // engine wrote nothing (rc 10
                                    // returns before any output
                                    // write): credit nothing, take
                                    // the phantom slice back out of
                                    // the total, rewind over the
                                    // placeholder, and let the
                                    // append write the real header
                                    // there instead.
                                    totalWeight = saturatingAdd(
                                        totalWeight, -decryptSlice,
                                    )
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
                                                getString(R.string.pack_error_read_position)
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
                                                getString(R.string.pack_error_truncate_output)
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
                                    if (deleteTempChecked(tmp)) untrackTemp(tmp)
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
                                    totalWeight = saturatingAdd(
                                        totalWeight, -decryptSlice,
                                    )
                                    lastPercent = -1
                                    // Already decrypted and the format
                                    // asked for is its own: stream the
                                    // resolved input instead (staging it
                                    // first when its size is unknown).
                                    // Checked: a refused delete keeps
                                    // the temp tracked (see above).
                                    if (deleteTempChecked(tmp)) untrackTemp(tmp)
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
                        // Recheck at the resolved size before the
                        // append writes it, like the decrypt
                        // branch's pre-write recheck: an unknown-size
                        // part charged 0 at preflight must refuse
                        // cleanly here instead of filling the
                        // destination mid-entry.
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
                            getString(R.string.pack_error_no_output)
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
                settleFailure(
                    DecryptResult.Failure(
                        getString(R.string.pack_error_open_input)
                    )
                )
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
                    appendJobLog("ERR: $msg")
                    settleFailure(DecryptResult.Failure(msg))
                    return
                }
                run {
                    // A crafted bundle's u64 size past
                    // Long.MAX_VALUE reads negative as a signed
                    // Long (the native list casts its uint64 sizes
                    // to jlong): refuse it outright here, rather
                    // than charging it -- a coercion to 0 would
                    // price the entry free and the unpack below
                    // would settle Success over an empty file.
                    if (request.unpackEntries.any { it.size < 0L }) {
                        val msg = getString(R.string.pack_refuse_bundle_corrupt)
                        addLog("ERR: $msg")
                        appendJobLog("ERR: $msg")
                        settleFailure(DecryptResult.Failure(msg))
                        return
                    }
                    val selectedBytes = request.unpackEntries.fold(0L) { acc, entry ->
                        saturatingAdd(acc, entry.size)
                    }
                    val (cacheBytes, destBytes) = unpackSpaceCharges(
                        selectedBytes = selectedBytes,
                    )
                    val volumes = resolveSpaceVolumes(this@DecryptionService, treeUri)
                    val check = volumes.checkFreeSpace(cacheBytes, destBytes)
                    if (check is SpaceCheckResult.Low) {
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
                val totalWeight = request.unpackEntries
                    .fold(0L) { acc, entry ->
                        saturatingAdd(acc, entry.size)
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
                    // The preflight refused negative sizes; this
                    // is its per-entry backstop, and the offset's
                    // own check: a negative size or offset here is
                    // a forged u64 field past Long.MAX_VALUE, never
                    // a length to coerce to 0 and unpack as empty
                    // (or read from the bundle's start).
                    if (entry.size < 0L || entry.offset < 0L) {
                        val msg = getString(R.string.pack_refuse_bundle_corrupt)
                        addLog("ERR: $msg")
                        appendJobLog("ERR: $msg")
                        settleFailure(DecryptResult.Failure(msg))
                        return
                    }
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
                    val unpackingLine = getString(R.string.pack_unpacking_entry, actualName)
                    addLog(unpackingLine)
                    appendJobLog(unpackingLine)
                    publishPack(
                        unpackPercent(0),
                        getString(R.string.pack_unpacking_entry, actualName),
                    )
                    val entrySize = entry.size
                    val (result, _) = collectFlow(
                        // The validated non-negative offset/size:
                        // a forged u64 field past Long.MAX_VALUE
                        // was refused above, never coerced to 0
                        // and passed to native as a wrong length.
                        engine.unpackEntryAsFlow(
                            bundlePfd,
                            entry.offset,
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
                                    getString(R.string.pack_error_unpack_no_file)
                                )
                            )
                            return
                        }
                    }
                }
                settleSuccess(request.displayName)
            } finally {
                // Checked close, like closeBundleOut above: a
                // refused close discarded here would vanish with
                // no log line naming it.
                val failure = runCatching { bundlePfd.close() }.exceptionOrNull()
                if (failure != null) {
                    val err = "could not close bundle input file"
                    android.util.Log.e(TAG, err, failure)
                    addLog("ERR: $err")
                    appendJobLog("ERR: $err")
                }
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
            val failure = DecryptResult.Failure(t.message ?: getString(R.string.error_unexpected))
            if (!settled) {
                val errLine = "ERR: bundle job stopped unexpectedly: ${t.message ?: getString(R.string.error_unexpected)}"
                // End the item section first, as on the decrypt
                // job's error path: the error line is a job-level
                // line and must land in the uncapped tail (before
                // the summary settleFailure appends), not be
                // counted dropped inside a section at its cap.
                batchLog.closeSections()
                batchLog.append(errLine)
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
    // The failure line goes through the caller's job token
    // (appendJobLogToken, like every job-body line): a job
    // unwinding after a recreated service's job claimed the log
    // drops it instead of splicing it into the successor's saved
    // log under a queue-time stamp. A null token (no job claimed
    // a log) keeps the queued caller-line append.
    private fun deleteDocument(uri: Uri, logToken: Any?): Boolean {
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
        return result.getOrNull() == true
    }

    // Take back one item's output (see shouldDeleteBatchOutput):
    // the file the service created at the item's start when one
    // is handed, else a pre-created output. A delete that fails
    // is only a leftover unfinished file; never let it fail the
    // job. The failure line is token-checked like deleteDocument's.
    private fun deleteOutput(item: BatchItem, createdUri: Uri? = null, logToken: Any?) {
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
            if (logToken != null) {
                appendJobLogToken(
                    logToken,
                    "ERR: could not delete output for ${item.displayName}",
                )
            } else {
                LogStream.appendUiLine(
                    this,
                    "ERR: could not delete output for ${item.displayName}",
                )
            }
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
    // or null when no file could be created (or the provider
    // uniquified the direct name, taken back below).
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
        // Taken back through the checked deleteDocument: when
        // the delete is refused the probe must fail the item
        // (null, like an uncreatable output) instead of creating
        // the final name beside it -- an empty "<name>.part"
        // stranded next to the real output is the leak this
        // check exists to close.
        if (!deleteDocument(part.uri, logToken)) return null
        val direct = dir.createFile("application/octet-stream", finalName) ?: return null
        // The provider may have uniquified the reserved name in
        // the gap since prep (another app or the user took it):
        // writing the item there and reporting Success under the
        // reserved name would hand the user the pre-existing file
        // instead, so fail the item over a non-null different
        // actual name, as the rename path does for a uniquified
        // rename. A null name here only means the name query
        // returned nothing (or threw), which must not fail a file
        // the provider just created under the requested name. The
        // wrongly-named empty file is taken back first, through
        // the checked delete, so it does not strand beside the
        // item's failure.
        val actualName = runCatching { direct.name }.getOrNull()
        if (actualName != null && actualName != finalName) {
            val err = getString(R.string.error_renamed_name, actualName, finalName)
            android.util.Log.e(TAG, err)
            if (logToken != null) {
                appendJobLogToken(logToken, "ERR: $err")
            } else {
                LogStream.appendUiLine(this, "ERR: $err")
            }
            deleteDocument(direct.uri, logToken)
            return null
        }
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

    // Whether this instance is still the live one (the
    // companion's serviceOwner, claimed in onCreate): job
    // guards are per-instance, so they do not span a recreation
    // -- onDestroy cancels this scope but a NonCancellable
    // native tail can unwind after a new instance's job starts
    // its foreground, and this instance's bare stopSelf() /
    // stopForegroundCompat() would then stop the service under
    // the new job. Every job-owned stop goes through the two
    // helpers below; the onStartCommand / onTimeout stops need
    // no guard (they are stopSelf(startId), scoped by the system
    // to that start, delivered only to the live instance).
    private fun isServiceOwner(): Boolean = serviceOwner === this

    private fun stopForegroundIfOwner() {
        if (isServiceOwner()) stopForegroundCompat()
    }

    private fun stopSelfIfOwner() {
        if (isServiceOwner()) stopSelf()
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
        // The current log-owning job's token (see claimJobLog):
        // companion state on purpose, so the claim survives a
        // service recreation -- the old instance's unwinding job
        // and the new instance's job share this one owner slot.
        private val jobLogLock = Any()
        private var jobLogOwner: Any? = null

        // The one running job's exclusion token, process-wide
        // like jobLogOwner (see claimActiveJob): the per-instance
        // batchJob/packJob fields cannot span a recreation, so
        // without this a recreated instance could start a second
        // job beside the first instance's still-unwinding one.
        private val activeJobLock = Any()
        @Volatile private var activeJobToken: Any? = null

        // Whether a job holds the exclusion token on any
        // instance (read by onStartCommand's placeholder logic
        // and by the grant-release deferral below).
        internal fun hasActiveJob(): Boolean = activeJobToken != null

        // Transferred VIEW-grant releases a cleared ViewModel
        // deferred while a job runs (releaseTransferredGrant):
        // the job re-opens its input uri per item and this
        // service survives the activity that owned the input, so
        // the share is job-owned until the job settles. Drained
        // on the main thread by releaseActiveJob; touched only
        // under activeJobLock (the deferring callers are
        // main-thread, the draining completion may not be).
        private val deferredGrantReleases = mutableListOf<() -> Unit>()

        // Runs one transferred grant share's release (a
        // ViewModel's onCleared handing over its installed
        // input's releaseGrant): at once when no job runs, else
        // deferred to the running job's settle (above) -- the
        // grant is the job's only access to its input uri for
        // the items still to come.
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

        // The live service instance (see isServiceOwner): claimed
        // in onCreate, so a recreated instance replaces a dying
        // one here while the dying one's cancelled job may still
        // be unwinding its native call.
        @Volatile private var serviceOwner: DecryptionService? = null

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
    // The grouped folder batch prep created for this item's
    // archive (its outputDirUri) when prep created it -- not a
    // folder it reused -- so the caller's abandonment cleanup
    // (deleteBatchOutputs) can take the still-empty folder back
    // when no job ever dispatches these items. Null on every
    // other item: a reused folder is the user's own, and a
    // dispatched job's folder holds its outputs.
    val createdDirUri: Uri? = null,
    // The grouped-folder adoption sequence of the prep that built
    // this item (see BatchPrep's adoption registry): the caller's
    // abandonment cleanup takes the created folder back only
    // while this prep is still the folder's latest adopter, so a
    // cancelled prep's late delete cannot unlink a folder a newer
    // prep has adopted and reserved live names into. 0 on an item
    // built outside prep (no adoption recorded).
    val groupedFolderSeq: Long = 0L,
)

sealed interface BatchSource {
    data class Direct(val uri: Uri) : BatchSource
    // One entry of a picked archive: the archive uri and name (the
    // name derives a raw single-file entry's name), with the entry's
    // scan name and its index among the archive's non-directory
    // entries, and the reader kind the scan stamped on the entry.
    // entryRawName is the entry's own unsanitised zip name where
    // the scan recorded one: the extract identity guard verifies
    // against it when the job extracts through a session that
    // never scanned this uri (a retry's fresh session), where the
    // session's own record cannot. session is the pick's one
    // staged-copy session, handed to the job so its extractions
    // reuse the stage the scan/prep made; the job closes it at
    // job end.
    data class ArchiveEntry(
        val archiveUri: Uri,
        val archiveName: String,
        val entryName: String,
        val entryIndex: Int,
        val kind: ArchiveKind,
        val session: StagedArchiveSession,
        val entryRawName: String? = null,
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
// unit-testable with the other batch policies. The stem is
// re-capped so stem + extension + ".part" fits the 255-byte name
// cap the final name alone was capped to: a full-length final
// name would otherwise make the ".part" create fail on
// FAT/ext4 before the item ever ran.
internal fun batchOutputPartName(finalName: String): String {
    val stem = finalName.substringBeforeLast('.', finalName)
    val ext = finalName.substringAfterLast('.', "")
    val suffix = if (ext.isEmpty()) ".part" else ".$ext.part"
    val cappedStem = stem.takeUtf8Bytes(
        (255 - suffix.toByteArray(Charsets.UTF_8).size).coerceAtLeast(0),
    )
    return cappedStem + suffix
}

// Bounds a leaked wake lock; job completion releases it long
// before this in every realistic batch.
private const val WAKE_LOCK_TIMEOUT_MS = 86_400_000L
private const val TAG = "cia3ds-service"
