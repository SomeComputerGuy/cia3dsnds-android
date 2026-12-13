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

// The most bytes the saved log file may hold: the panel store is
// capped line-wise (BatchLog), but the file sink flushed every
// line unbounded, so verbose crafted-input native output (and
// its rotated previous.log twin) could grow without limit.
// Past this, lines drop and the drop is counted and noted once
// in the file itself (see noteDropLocked).
private const val MAX_LOG_FILE_BYTES = 16L * 1024 * 1024

// One line's text made safe to print as one line, in the panel
// and in the saved log alike: a display name (a provider's or an
// archive entry's) carrying CR/LF would otherwise forge extra
// lines -- a fake "== ... result ==" line in the saved log --
// and other control characters (ESC among them) would ride along
// verbatim. CR and LF are escaped (backslash-r / backslash-n,
// two characters) so the name still reads as written, on this one
// line; every other control character -- the C0 set, DEL, the C1
// set, the U+2028/U+2029 line and paragraph separators, and the
// bidi embedding/override controls that reorder a displayed
// line -- becomes '?'. Tab stays: it cannot forge a line, and
// columnar engine output uses it. The one shared escape for
// every store (the BatchLog panel store, the UI append choke
// points and this object's file writes), so panel and saved log
// agree line for line.
internal fun panelLine(line: String): String {
    if (line.none { isPanelControl(it) }) return line
    return buildString(line.length) {
        for (c in line) {
            when {
                c == '\r' -> append("\\r")
                c == '\n' -> append("\\n")
                c == '\t' -> append(c)
                isPanelControl(c) -> append('?')
                else -> append(c)
            }
        }
    }
}

private fun isPanelControl(c: Char): Boolean =
    c.code < 0x20 || c.code == 0x7F || c.code in 0x80..0x9F ||
        c.code == 0x061C || c.code == 0x200E || c.code == 0x200F ||
        c.code == 0x2028 || c.code == 0x2029 ||
        c.code in 0x202A..0x202E || c.code in 0x2066..0x206F

object LogStream {
    @Volatile private var writer: PrintWriter? = null

    // Bytes written to the current log file and lines dropped
    // past MAX_LOG_FILE_BYTES, guarded by this object's lock like
    // the writer: reset when a job log starts (counting any
    // unrotated content kept under it), so the cap bounds one
    // saved log however many lines a crafted input makes the
    // native side print.
    private var loggedBytes = 0L
    private var droppedLogLines = 0L
    private var dropNoted = false

    // The file the live writer writes to, so a failed writer can
    // be reopened on it (see writeToWriterLocked); null with no
    // writer. Guarded by this object's lock like the counters.
    private var writerFile: File? = null

    // The live writer failed and reopening it failed too (a full
    // volume, say): lines drop while still counting against the
    // byte cap, instead of throwing per line off the failed
    // writer's sticky error latch. writeErrorNoted keeps the
    // failure to one logcat line per episode; a successful write
    // clears it. Both guarded by this object's lock.
    private var writerFailed = false
    private var writeErrorNoted = false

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

    // The job generation queued UI lines belong to, stamped
    // synchronously in appendUiLine (before the line is launched)
    // and checked when the queued write runs. start/stop bump it
    // -- under the lock, with boundaryPending set -- before they
    // drain, which closes the drain window the counts alone left
    // open: a line queued after a boundary's drain had already
    // judged itself done but before the boundary took the lock
    // used to run against the replaced writer (lost to the
    // truncate) or under the next job's header. Now a line queued
    // during a boundary (current generation, boundary pending)
    // is buffered and flushed after the boundary's header/close,
    // a previous generation's line running during the drain
    // writes to the writer it was queued for as before, and a
    // previous generation's line arriving only after its boundary
    // finished (the stamp/increment race) is dropped and logged
    // instead of landing under the next job's header. Both fields
    // are guarded by this object's lock (the stamp is an atomic
    // read); boundaries are the service job thread's own
    // start/stop calls, never concurrent with each other.
    private val jobGeneration = AtomicInteger(0)
    private var boundaryPending = false
    private val bufferedBoundaryLines = mutableListOf<Pair<Context, String>>()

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
    // never under this job's header (see appendUiLine). The
    // generation is bumped and the boundary marked pending before
    // the drain, so a line queued during the drain (for this new
    // job) is buffered by its queued write and flushed after the
    // header below instead of racing the truncate (see
    // jobGeneration).
    fun start(ctx: Context, header: List<String>) {
        beginBoundary()
        try {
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
                writerFile = if (writer != null) f else null
                writerFailed = false
                writeErrorNoted = false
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
                    // The byte budget counts what the kept-unrotated
                    // file already holds, or starts at the truncation.
                    loggedBytes = if (keepUnrotated) {
                        runCatching { f.length() }.getOrDefault(0L)
                    } else {
                        0L
                    }
                    droppedLogLines = 0L
                    dropNoted = false
                    header.forEach { line -> this.append(line) }
                } else {
                    // No writer: append() would no-op and pretend the
                    // header landed in the log file. Put the header in
                    // logcat instead, so it is kept somewhere and the
                    // loss to the file is explicit (see the Log.e above).
                    header.forEach { line -> Log.e(TAG, panelLine(line)) }
                }
                boundaryPending = false
                flushBufferedBoundaryLinesLocked()
            }
        } finally {
            // A throw inside the boundary (rotateOnceLocked/file(ctx)
            // on a null cacheDir, say) must not leave boundaryPending
            // set: every later UI line would buffer into
            // bufferedBoundaryLines unboundedly and never reach the
            // saved log. Clear it and flush what buffered here, so
            // the lines land in whichever log the boundary left live.
            synchronized(this) {
                if (boundaryPending) {
                    boundaryPending = false
                    flushBufferedBoundaryLinesLocked()
                }
            }
        }
    }

    // One escaped line's saved size (its UTF-8 bytes plus the
    // newline println adds), charged against MAX_LOG_FILE_BYTES.
    private fun logLineBytes(escaped: String): Long =
        escaped.toByteArray(Charsets.UTF_8).size.toLong() + 1L

    // A line dropped past the file cap: counted, and noted once
    // in the file itself (the marker line, while it fits) and in
    // logcat, so the saved log says it is truncated instead of
    // reading as complete. Call only with this object's lock held.
    private fun noteDropLocked(currentBytes: Long, writeMarker: (String) -> Unit) {
        droppedLogLines += 1
        if (dropNoted) return
        dropNoted = true
        val marker =
            "... log truncated: further lines dropped past the log size cap ..."
        if (currentBytes + logLineBytes(marker) <= MAX_LOG_FILE_BYTES) {
            writeMarker(marker)
        }
        Log.e(
            TAG,
            "ERR: saved log reached $MAX_LOG_FILE_BYTES bytes; " +
                "further lines are dropped instead of saved",
        )
    }

    // One line to the live writer under the byte cap. Returns
    // false when the line dropped past it, or when the writer
    // failed and the line could not also land on the reopened
    // writer (see below). Never throws for a failed write.
    // Call only with this object's lock held.
    private fun writeToWriterLocked(w: PrintWriter, line: String): Boolean {
        val escaped = panelLine(line)
        val bytes = logLineBytes(escaped)
        if (loggedBytes + bytes > MAX_LOG_FILE_BYTES) {
            noteDropLocked(loggedBytes) { marker ->
                w.println(marker)
                w.flush()
                loggedBytes += logLineBytes(marker)
            }
            return false
        }
        if (writerFailed) {
            // The writer failed and its reopen did too: drop the
            // line but keep counting it, so the byte-cap
            // accounting keeps moving instead of freezing at the
            // failure while lines keep arriving.
            loggedBytes += bytes
            return false
        }
        w.println(escaped)
        w.flush()
        if (!w.checkError()) {
            loggedBytes += bytes
            writeErrorNoted = false
            return true
        }
        // PrintWriter's trouble flag is sticky: once a write
        // fails (ENOSPC, say) checkError() stays true for every
        // later line however they fare, so throwing here would
        // throw per line for the rest of the job while the byte
        // accounting froze. Count the attempted line, reopen the
        // log file on a fresh writer and retry the line once on
        // it; if the reopen or the retry fails, drop counted
        // (writerFailed above) until the next job starts a writer.
        loggedBytes += bytes
        val fresh = reopenWriterLocked(w)
        var landed = false
        if (fresh != null) {
            fresh.println(escaped)
            fresh.flush()
            landed = !fresh.checkError()
        }
        if (!writeErrorNoted) {
            writeErrorNoted = true
            Log.e(
                TAG,
                if (landed) {
                    "ERR: log writer failed; reopened the log file"
                } else {
                    "ERR: could not append log line to the log file; " +
                        "further lines will be dropped instead of saved"
                },
            )
        }
        if (!landed) {
            writerFailed = true
        }
        return landed
    }

    // The live log file reopened append on a fresh writer (a
    // failed writer's sticky error latch clears only with a new
    // writer), replacing writer. Null when no file is known or
    // the reopen itself fails. Call only with this object's lock
    // held.
    private fun reopenWriterLocked(previous: PrintWriter): PrintWriter? {
        val f = writerFile ?: return null
        runCatching { previous.close() }
        val fresh = runCatching { PrintWriter(FileWriter(f, true)) }.getOrNull()
            ?: return null
        writer = fresh
        return fresh
    }

    // The current job generation (see jobGeneration): a direct
    // append caller that cannot carry the service's job token --
    // the native log and seed callbacks in Cia3ds, firing from
    // inside a job's native call -- stamps its lines with the
    // generation live when its call started, so a line from a
    // job unwinding after a newer job's start bumped the
    // generation is dropped instead of splicing into the new
    // job's saved log.
    fun currentJobGeneration(): Int = jobGeneration.get()

    @Synchronized
    fun append(line: String, generation: Int = -1) {
        if (generation >= 0 && generation != jobGeneration.get()) {
            Log.e(
                TAG,
                "ERR: dropping log line from a previous job after " +
                    "the log boundary: ${panelLine(line)}",
            )
            return
        }
        val w = writer ?: return
        // PrintWriter swallows IO errors: checkError() inside
        // writeToWriterLocked is the only signal that a line
        // (ENOSPC, a dead writer) never reached the file, and it
        // logs the failure there (once per episode) instead of
        // letting it vanish silently while the UI log looks
        // complete.
        val failure = runCatching {
            writeToWriterLocked(w, line)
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
    // writing against the next job. The job generation is stamped
    // here too, synchronously and before the launch (see
    // jobGeneration): the drain counts alone cannot tell a line
    // queued just after the drain's last check from one queued
    // before the boundary, but the stamp can -- the boundary
    // bumps it before draining, so a line queued during the
    // boundary carries the new job's generation and its queued
    // write buffers it until the boundary has landed, instead of
    // racing the truncate or the close.
    fun appendUiLine(ctx: Context, line: String) {
        val generation = jobGeneration.get()
        uiLinesLaunched.incrementAndGet()
        uiLineScope.launch {
            try {
                writeUiLine(ctx, line, generation)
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

    // Marks a job boundary (start/stop) pending and moves to its
    // generation, before the drain: lines queued from here carry
    // the new generation and buffer in writeUiLine until the
    // boundary lands (see jobGeneration).
    private fun beginBoundary() {
        synchronized(this) {
            jobGeneration.incrementAndGet()
            boundaryPending = true
        }
    }

    // The queued write behind appendUiLine, generation-checked
    // under the lock (see jobGeneration): a current-generation
    // line arriving while its boundary is pending buffers until
    // the boundary flushes it after the header/close; a previous
    // generation's line during the drain writes to the writer it
    // was queued for, as before; a previous generation's line
    // arriving after its boundary finished is dropped and logged
    // rather than written under the next job's header.
    @Synchronized
    private fun writeUiLine(ctx: Context, line: String, generation: Int) {
        if (boundaryPending) {
            if (generation == jobGeneration.get()) {
                bufferedBoundaryLines.add(ctx to line)
                return
            }
        } else if (generation != jobGeneration.get()) {
            Log.e(
                TAG,
                "ERR: dropping UI log line queued for a previous job " +
                    "after the log boundary: ${panelLine(line)}",
            )
            return
        }
        writeUiLineLocked(ctx, line)
    }

    // UI lines queued during a job boundary, written in queue
    // order once the boundary has landed (after the new job's
    // header in start, with no writer in stop, where they take
    // the append-to-file branch like any post-job line). Call
    // only with this object's lock held.
    private fun flushBufferedBoundaryLinesLocked() {
        if (bufferedBoundaryLines.isEmpty()) return
        val lines = bufferedBoundaryLines.toList()
        bufferedBoundaryLines.clear()
        lines.forEach { (ctx, line) -> writeUiLineLocked(ctx, line) }
    }

    // One queued UI line against the writer/file live now. Call
    // only with this object's lock held.
    private fun writeUiLineLocked(ctx: Context, line: String) {
        val w = writer
        if (w != null) {
            // checkError() inside writeToWriterLocked: without
            // it a failed line (ENOSPC, a dead writer) vanishes
            // from the saved log silently (see append).
            val failure = runCatching {
                writeToWriterLocked(w, line)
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
            // The same byte cap on this append path, measured on
            // the file itself so a previous log it appends to
            // counts whole.
            val escaped = panelLine(line)
            val onDisk = runCatching { f.length() }.getOrDefault(0L)
            if (onDisk + logLineBytes(escaped) > MAX_LOG_FILE_BYTES) {
                noteDropLocked(onDisk) { marker ->
                    PrintWriter(FileWriter(f, true)).use {
                        it.println(marker)
                        it.flush()
                        if (it.checkError()) {
                            error("log writer in error state")
                        }
                    }
                }
            } else {
                PrintWriter(FileWriter(f, true)).use {
                    it.println(escaped)
                    it.flush()
                    if (it.checkError()) {
                        error("log writer in error state")
                    }
                }
                loggedBytes = onDisk + logLineBytes(escaped)
            }
        }.exceptionOrNull()
        if (failure != null) {
            Log.e(TAG, "ERR: could not append log line to the log file", failure)
        }
    }

    // Queued UI lines are drained before the close below, so a
    // line queued for this job lands in its log file rather than
    // taking the append-to-file branch after the writer is gone
    // (see appendUiLine). The generation is bumped and the
    // boundary marked pending before the drain, so a line queued
    // during the drain buffers and flushes after the close
    // instead of racing it (see jobGeneration).
    fun stop() {
        beginBoundary()
        try {
            drainUiLines()
            synchronized(this) {
                runCatching { writer?.flush(); writer?.close() }
                writer = null
                writerFile = null
                writerFailed = false
                writeErrorNoted = false
                if (droppedLogLines > 0L) {
                    Log.e(
                        TAG,
                        "ERR: $droppedLogLines log lines were dropped past " +
                            "the saved-log size cap ($MAX_LOG_FILE_BYTES bytes)",
                    )
                }
                boundaryPending = false
                flushBufferedBoundaryLinesLocked()
            }
        } finally {
            // As in start: a throw inside the boundary must not leave
            // boundaryPending set (see there).
            synchronized(this) {
                if (boundaryPending) {
                    boundaryPending = false
                    flushBufferedBoundaryLinesLocked()
                }
            }
        }
    }
}
