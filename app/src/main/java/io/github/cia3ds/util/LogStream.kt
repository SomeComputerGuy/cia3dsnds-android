package io.github.cia3ds.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val TAG = "cia3ds-log"

object LogStream {
    @Volatile private var writer: PrintWriter? = null

    // Whether the once-per-process rotation (rotateOnceLocked)
    // has succeeded (or found provably nothing to rotate).
    // Latched only then: a failed rotation is retried on the
    // next call instead of disabling rotation for the process.
    // Guarded by this object's lock like everything
    // else that touches the log files: every caller of the paths
    // that rotate (readableFile, start, and writeUiLine through
    // readableFile) already runs synchronized on LogStream.
    private var rotated = false

    // The serial dispatcher UI log lines are written on:
    // parallelism 1, so queued lines land in call order, one at a
    // time. The scope is this object's own and never cancelled: a
    // process-lifetime singleton's queued lines outlive any
    // ViewModel or prep coroutine that queued them.
    private val uiLineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    // UI writes launched on uiLineScope (appendUiLine) and writes
    // that have run to completion. appendUiLine increments the
    // launched count synchronously, before launching, so a line
    // queued while a drain (drainUiLines) is running is counted
    // before the drain can judge itself done: the drain loops
    // its barrier until launched == completed, and a line queued
    // mid-drain (launched incremented, not yet completed) keeps
    // the drain waiting until that line has run against the job
    // it was queued for. Lines queued outside a drain change
    // nothing: their counts simply advance together.
    private val uiLinesLaunched = AtomicInteger(0)
    private val uiLinesCompleted = AtomicInteger(0)

    fun file(ctx: Context): File {
        val dir = ctx.cacheDir.resolve("decrypt-logs").apply { mkdirs() }
        return dir.resolve("current.log")
    }

    fun previousFile(ctx: Context): File {
        val dir = ctx.cacheDir.resolve("decrypt-logs").apply { mkdirs() }
        return dir.resolve("previous.log")
    }

    // The once-per-process rotation, run lazily by the first
    // readableFile or start call instead of from
    // Application.onCreate: that callback runs on the main thread
    // before the first frame, and the rotation is filesystem work
    // (mkdirs, stats, a rename -- with a whole-log copyTo when the
    // rename refuses) that has no business there. Both lazy
    // callers already run on IO (the service's job threads, the
    // log menu's IO reads, the serial UI-line dispatcher), so the
    // rotation happens on a thread allowed to do it. It is
    // attempted until it succeeds (or finds nothing to rotate),
    // still exactly once successfully per process and still
    // before anything can read or overwrite the files (see the
    // call sites). Call only with this object's lock held.
    //
    // The previous process's current.log (a finished job's log,
    // or a crashed job's partial one) becomes previous.log, so
    // reopening the app never wipes the log the user may still
    // want to save. No new current.log is started here: a job
    // start (start) creates it, and until then Save/Copy fall
    // back to previous.log (readableFile).
    private fun rotateOnceLocked(ctx: Context) {
        if (rotated) return
        // A live writer owns current.log: rotating it away now
        // would move the running job's log, so this call rotates
        // nothing -- and does not latch, so a later call (once the
        // writer is gone) can still rotate.
        if (writer != null) return
        val cur = file(ctx)
        if (!cur.exists() || cur.length() == 0L) {
            // Provably nothing to rotate: latch.
            rotated = true
            return
        }
        val prev = previousFile(ctx)
        val result = runCatching {
            if (!cur.renameTo(prev)) {
                cur.copyTo(prev, overwrite = true)
                cur.delete()
            }
            !cur.exists()
        }
        if (result.getOrDefault(false)) {
            rotated = true
        } else {
            // Not latched: the next readableFile/start call
            // retries the rotation instead of this process never
            // rotating again (and a later start then truncating
            // the still-unrotated previous log).
            val failure = result.exceptionOrNull()
            if (failure != null) {
                Log.e(
                    TAG,
                    "ERR: could not rotate previous log ${cur.path}; " +
                        "will retry on the next log read or job start",
                    failure,
                )
            } else {
                Log.e(
                    TAG,
                    "ERR: could not rotate previous log ${cur.path}; " +
                        "will retry on the next log read or job start",
                )
            }
        }
    }

    // The log Save/Copy should offer: the current job's log when it
    // exists and is non-empty, else the previous log, else null
    // (no log yet: neither file holds anything to offer).
    @Synchronized
    fun readableFile(ctx: Context): File? {
        // The first Save/Copy read of the process rotates the
        // previous process's log aside before judging which file
        // to offer, so the offer never serves the unrotated
        // current.log the next job would truncate.
        rotateOnceLocked(ctx)
        val cur = file(ctx)
        if (cur.exists() && cur.length() > 0) return cur
        val prev = previousFile(ctx)
        if (prev.exists() && prev.length() > 0) return prev
        return null
    }

    // header is the caller's already-built session header (the
    // same list its BatchLog opened with): the header's volatile
    // lines (start time, free RAM/storage) are computed once per
    // job, so the in-app log and the saved log file start with
    // identical lines instead of two readings taken moments apart.
    // Queued UI lines are drained before the truncate below, so a
    // line queued for the previous job lands in that job's log,
    // never under this job's header (see appendUiLine).
    fun start(ctx: Context, header: List<String>) {
        drainUiLines()
        synchronized(this) {
            // Rotate the previous process's log aside before the
            // truncate below (a no-op once any readableFile or
            // earlier start already rotated this process): the
            // drained UI lines above either landed in the writer
            // being replaced or, with no writer open, appended
            // through readableFile -- which rotates itself.
            rotateOnceLocked(ctx)
            runCatching { writer?.flush(); writer?.close() }
            val f = file(ctx)
            // Rotation still outstanding (it failed, or was
            // skipped under a live writer) and current.log still
            // holds the unrotated previous log: truncating it
            // here would destroy the very log the retry means to
            // save aside. Append this job under it instead; the
            // retry on a later start rotates the whole file
            // aside intact.
            val keepUnrotated = !rotated && f.exists() && f.length() > 0L
            runCatching { f.parentFile?.mkdirs() }
            val opened = runCatching { PrintWriter(FileWriter(f, keepUnrotated), false) }
            writer = opened.getOrNull()
            val openFailure = opened.exceptionOrNull()
            if (openFailure != null) {
                Log.e(
                    TAG,
                    "ERR: could not open log file ${f.path}; " +
                        "this job's log lines will not be saved to a file",
                    openFailure,
                )
            }
            if (writer != null) {
                header.forEach { line -> this.append(line) }
            } else {
                // No writer: append() would no-op and pretend the
                // header landed in the log file. Put the header in
                // logcat instead, so it is kept somewhere and the
                // loss to the file is explicit (see the Log.e above).
                header.forEach { line -> Log.e(TAG, oneLine(line)) }
            }
        }
    }

    // One line's text made safe to print as a line: a display
    // name (a provider's or an archive entry's) carrying CR/LF
    // would otherwise forge extra lines in the saved log --
    // a fake "== ... result ==" line included -- and other
    // control characters (ESC among them) would ride along
    // verbatim into the file. CR and LF are escaped (backslash-r
    // / backslash-n, two characters) so the name still reads as
    // written, on this one line; every other control character
    // and DEL becomes '?'. Tab stays: it cannot forge a line,
    // and columnar engine output uses it. Applied at every
    // print in this object (the file writer, the append-to-file
    // path and the no-writer logcat fallback in start), so no
    // caller -- service, UI or native sink -- can smuggle a line
    // break past this choke point.
    private fun oneLine(line: String): String {
        if (line.none { it.code < 0x20 || it.code == 0x7F }) return line
        return buildString(line.length) {
            for (c in line) {
                when {
                    c == '\r' -> append("\\r")
                    c == '\n' -> append("\\n")
                    c == '\t' -> append(c)
                    c.code < 0x20 || c.code == 0x7F -> append('?')
                    else -> append(c)
                }
            }
        }
    }

    @Synchronized
    fun append(line: String) {
        val w = writer ?: return
        // PrintWriter swallows IO errors: checkError() is the
        // only signal that a line (ENOSPC, a dead writer) never
        // reached the file, so a failed write is logged instead
        // of vanishing silently while the UI log looks complete.
        val failure = runCatching {
            w.println(oneLine(line))
            w.flush()
            if (w.checkError()) {
                error("log writer in error state")
            }
        }.exceptionOrNull()
        if (failure != null) {
            Log.e(TAG, "ERR: could not append log line to the log file", failure)
        }
    }

    // A UI-originated line the service did not log (a refusal
    // before any job starts, or a single job's outcome wording):
    // while a job's writer is open it takes the line like any
    // other; with no writer (before a job, or after one settled
    // and stopped its writer) the line is appended to the file
    // Save/Copy would offer (readableFile: the current job's log
    // when there is one, else the previous process's), so the
    // saved log contains it without displacing the previous
    // job's text. The next job's start truncates current.log as
    // always, taking the panel reset with it. The write itself
    // never runs on the caller's thread: UI lines arrive on the
    // main thread (appendLogLine), and with no writer open the
    // append path is file I/O (readableFile's stat calls, mkdirs,
    // open/write/close), which the service side only ever does on
    // IO. So the line is queued onto the one serial dispatcher
    // above -- calls keep their order, a second identical refusal
    // written after the first, never raced past it -- and the
    // queued write then takes the same synchronized paths as a
    // direct call did. The queued write decides writer-vs-file
    // when it runs, against the job live at that moment; start
    // and stop drain the queue before they truncate or close, so
    // every line queued before a job boundary has run -- against
    // the job it was queued for -- before the boundary moves the
    // file under it. The launched count is incremented here,
    // synchronously and before the launch, and the drain loops
    // until launched == completed (see drainUiLines), so a line
    // queued while a boundary's drain is already running extends
    // that drain instead of slipping past its barrier and
    // writing against the next job.
    fun appendUiLine(ctx: Context, line: String) {
        uiLinesLaunched.incrementAndGet()
        uiLineScope.launch {
            try {
                writeUiLine(ctx, line)
            } finally {
                uiLinesCompleted.incrementAndGet()
            }
        }
    }

    // Waits until every UI line queued so far has run: a barrier
    // task behind them on the serial dispatcher completes only
    // after each preceding write. The barrier alone is not
    // enough -- a line queued after the barrier was queued (but
    // while this drain is running) would sit behind the barrier
    // and run only after the caller truncates or closes, against
    // the next job. So loop the barrier until the launched and
    // completed counts agree: a line queued mid-drain has
    // launched incremented before its launch (appendUiLine) and
    // completed not yet incremented, so the counts disagree and
    // the next barrier waits behind that line too. Deliberately
    // run outside the LogStream lock the queued writes take --
    // holding it here would deadlock the drain against the
    // writes it waits for. Callers (start/stop) run on the
    // service's IO threads, never on the UI-line dispatcher
    // itself.
    private fun drainUiLines() {
        while (true) {
            val barrier = uiLineScope.async { }
            runBlocking { barrier.await() }
            if (uiLinesLaunched.get() == uiLinesCompleted.get()) return
        }
    }

    @Synchronized
    private fun writeUiLine(ctx: Context, line: String) {
        val w = writer
        if (w != null) {
            // checkError(): PrintWriter swallows IO errors, so
            // without it a failed line (ENOSPC, a dead writer)
            // vanishes from the saved log silently (see append).
            val failure = runCatching {
                w.println(oneLine(line))
                w.flush()
                if (w.checkError()) {
                    error("log writer in error state")
                }
            }.exceptionOrNull()
            if (failure != null) {
                Log.e(TAG, "ERR: could not append log line to the log file", failure)
            }
            return
        }
        val failure = runCatching {
            // No readable log yet: append to the current file,
            // creating it as the log a later line is saved from.
            val f = readableFile(ctx) ?: file(ctx)
            f.parentFile?.mkdirs()
            PrintWriter(FileWriter(f, true)).use {
                it.println(oneLine(line))
                it.flush()
                if (it.checkError()) {
                    error("log writer in error state")
                }
            }
        }.exceptionOrNull()
        if (failure != null) {
            Log.e(TAG, "ERR: could not append log line to the log file", failure)
        }
    }

    // Queued UI lines are drained before the close below, so a
    // line queued for this job lands in its log file rather than
    // taking the append-to-file branch after the writer is gone
    // (see appendUiLine).
    fun stop() {
        drainUiLines()
        synchronized(this) {
            runCatching { writer?.flush(); writer?.close() }
            writer = null
        }
    }
}
