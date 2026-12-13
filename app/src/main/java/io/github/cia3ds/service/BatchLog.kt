// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.util.panelLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Every line stored here is made safe to print as one panel
// line by the shared util.panelLine (see LogStream.kt), applied
// at every store in this class (the header, item titles,
// appended lines and the finish summary), so no caller --
// service or UI mirror feeding this store -- can smuggle a line
// break past this choke point. The saved file takes the same
// escaping from the same function, so panel and file agree.

// The whole-batch log: the session header, then one section per
// item ("== n/total name ==" followed by that item's log lines),
// then the finish summary. The service owns one of these per job
// and exposes it outside the per-tick BatchState (see
// DecryptionService.batchLog), so publishing a progress tick never
// copies the log: appending a line is O(1) (list growth aside,
// which amortizes), and the reader (the UI mirror) pulls only the
// lines after its cursor with readFrom, however many ticks it
// slept through. Each item's section body is bounded the way the
// per-file log always was, but the bound never moves a line: once
// a body reaches maxLinesPerItem it stops growing -- further lines
// are counted, not stored -- and closing the section (the next
// item beginning, or the sections ending: finish, cancel, or an
// unexpected error) appends one "... N lines dropped" line
// carrying the count. The bodies together are bounded too
// (maxTotalBodyLines): past that total the oldest closed
// section's body is evicted whole, replaced by one
// "... N lines evicted" line, so a crafted batch of many verbose
// items cannot exhaust the heap mid-job; the open (last) section
// is never evicted under the writer, and its own per-item cap
// bounds it. The bound is over multi-line bodies: a section with
// at most one stored body line is never a victim (evicting it
// nets zero stored lines), so a batch of many one-line items can
// stand past maxTotalBodyLines by its item count -- one stored
// line (plus its never-dropped title) per item legitimately
// remains, and the victim cursor below keeps the eviction scan
// amortised O(1) instead of rescanning those sections per append.
// Lines written after the sections end are
// job-level lines (a cancel reason, an error, a late refusal):
// they go to the uncapped tail after every section, never into
// a closed section, so the panel order matches the saved log
// (LogStream) order. The visible sequence is therefore
// append-only in cursor space: every stored line keeps the
// absolute position it was assigned, eviction only swaps a
// closed body's stored lines for its one placeholder at the
// body's first position, and a reader's cursor stays valid
// however far the writer overran or evicted, so a read is a
// slice from the cursor, never a whole-log resync copy (a
// resync is still returned when the cursor cannot map:
// negative, past the end, or strictly inside a body range an
// eviction has since replaced).
//
// Storage is the visible segments themselves: the header (plus any
// lines logged before the first item), one Section per item, and
// the tail (the finish summary, plus any job-level lines written
// after the sections ended). Assembling the visible sequence
// happens only on a read, and a slice read skips whole segments
// by size, copying just the slice.
//
// Readers run on the UI thread while the job appends on IO, so
// every entry point is synchronized. The cursor protocol is one
// synchronized snapshot: readFrom fixes the slice (segment list
// references with their from/until stored indexes, and the new
// cursor) under the lock, then copies the lines off-lock --
// lines are immutable strings, a segment list only ever grows
// by appends at indexes the snapshot has already passed, and an
// eviction swaps a closed section's list reference rather than
// mutating the list a snapshot may hold -- so a line appended
// mid-read is in the slice or after the cursor, never skipped
// nor delivered twice, and the UI thread never holds the lock
// across a whole-log copy while the IO job blocks in append.
// Only a cursor that cannot map resyncs (the whole log):
// out of range, or strictly inside an evicted body range.
// Positions never shift under a valid cursor. bodyFrom is the
// same protocol for one item's body (the single-file reader).
//
// version is bumped once per mutation and collected by the UI:
// as a StateFlow it conflates, so a burst of engine lines between
// two UI passes lands as one catch-up read, not one publish (and
// one whole-log copy) per line. The log lines themselves are
// held exactly once, here: a finished item's lines are its
// section's body, read on demand with bodyFrom -- BatchResult
// carries no second copy.
class BatchLog(
    header: List<String>,
    private val maxLinesPerItem: Int = DEFAULT_MAX_LINES_PER_ITEM,
    // True for a Pack-tab (bundle create/unpack) job, false for a
    // Decrypt-tab job: the Decrypt mirror reads this to tell its
    // own job's log from a pack job's when a held terminal state
    // outlives a Running pass it never saw (see mayCatchUpDecryptLog).
    val isPackJob: Boolean = false,
    // The total stored body lines kept across every section
    // before the oldest closed bodies are evicted (see the class
    // comment). Defaults to four items' caps; the one open
    // section can stand past it by at most its own per-item cap.
    private val maxTotalBodyLines: Int = DEFAULT_MAX_TOTAL_BODY_LINES,
) {

    // One item's section: its title lines (the blank separator and
    // the "== n/total name ==" line, never dropped) followed by the
    // body list. The body stops growing at the cap: lines past it
    // are counted in dropped, not stored, so no stored line ever
    // moves. closeBody appends the one "... N lines dropped" line
    // when the section ends (see the class comment). Eviction
    // (evictBody) swaps the whole stored body for its one
    // placeholder line: the lines it replaced keep their absolute
    // positions in the cursor space (bodyAbsStart, evictedCount
    // of them), and the placeholder stands at the body's first
    // position; lines appended after an eviction (only possible
    // on the still-open section, which this class never evicts,
    // so in practice none) would stand after the placeholder at
    // their own absolute positions.
    private class Section(
        val titleLines: List<String>,
        maxLines: Int,
        // This section's first title line's absolute position in
        // the whole-log cursor space (assigned by beginItem).
        val titleAbsStart: Int,
    ) {
        private val cap = maxLines.coerceAtLeast(0)
        // The stored body. Append-only while live; eviction
        // replaces the reference wholesale (see above), never
        // mutates a list a reader snapshot may hold.
        private var bodyList = mutableListOf<String>()
        var dropped = 0
            private set
        private var droppedLineAdded = false
        // Visible body lines ever assigned a position (stored
        // ones, the dropped-counter line, and -- after an
        // eviction -- the lines the placeholder replaced):
        // the body half of the absolute cursor space.
        var bodyEver = 0
            private set
        // Body lines the placeholder replaced at eviction (0
        // until then): stored index 0 is the placeholder at
        // body position 0, stored index i > 0 stands at body
        // position evictedCount + i - 1.
        var evictedCount = 0
            private set
        var evicted = false
            private set

        val bodyAbsStart: Int get() = titleAbsStart + titleLines.size
        // The stored body list itself (for a reader snapshot;
        // see the class comment on lock scope).
        val storedBody: List<String> get() = bodyList
        val storedSize: Int get() = bodyList.size
        // A reader offset in absolute body positions mapped to
        // a stored index: before the body, at its start.
        fun storedIndexFor(absPosInBody: Int): Int = when {
            !evicted -> absPosInBody.coerceIn(0, bodyList.size)
            absPosInBody <= 0 -> 0
            absPosInBody <= evictedCount -> 1.coerceAtMost(bodyList.size)
            else -> (1 + (absPosInBody - evictedCount)).coerceIn(0, bodyList.size)
        }
        // True when a reader position in absolute body positions
        // falls strictly inside the range the placeholder
        // replaced: the reader holds a partial body whose later
        // lines are gone, so the post-eviction slice cannot append
        // to its mirror without an invisible gap (the placeholder
        // itself would never reach it) -- the read must resync
        // whole instead. Position 0 (the placeholder's own place)
        // and the range's end (the first post-eviction line's
        // place) map cleanly and do not count.
        fun cursorInsideEvicted(absPosInBody: Int): Boolean =
            evicted && absPosInBody > 0 && absPosInBody < evictedCount

        // Appends one body line, or counts it dropped once the body
        // is at its cap. True when the line was stored (it took
        // the next absolute position).
        fun append(line: String): Boolean {
            if (bodyList.size < cap || evicted) {
                bodyList += line
                bodyEver++
                return true
            }
            dropped++
            return false
        }

        // Ends the body: a section that dropped lines gains its one
        // counter line (the only line past the cap). Idempotent, so
        // closing twice (beginItem after finish, say) adds nothing.
        // True when the counter line was stored.
        fun closeBody(): Boolean {
            if (dropped > 0 && !droppedLineAdded) {
                bodyList += "... $dropped lines dropped"
                droppedLineAdded = true
                bodyEver++
                return true
            }
            return false
        }

        // Evicts the stored body whole: swaps it for the one
        // placeholder line naming how many visible lines it
        // replaced. Returns the net stored lines given back
        // (old stored size minus the placeholder). The caller
        // holds the BatchLog lock and owns the accounting.
        fun evictBody(): Int {
            val replaced = bodyList.size
            evictedCount = bodyEver
            evicted = true
            bodyList = mutableListOf("... $evictedCount lines evicted")
            return replaced - 1
        }
    }

    // The result of one cursor read: the lines to mirror, the
    // cursor to pass back next time, whether lines is the whole
    // log (the caller's cursor was out of range, so its mirror
    // must be replaced rather than appended to), and the number
    // of section bodies evicted so far. The eviction count is
    // what lets a mirror that already holds an evicted body's
    // lines tell that its slice no longer matches the store:
    // the slice appends cleanly (the cursor still maps), but the
    // mirrored lines the placeholder replaced are gone from the
    // store, so the mirror must replace itself whole (one
    // readFrom(0)) instead of appending -- otherwise it keeps
    // every evicted line and defeats the eviction bound it
    // mirrors.
    data class CursorRead(
        val lines: List<String>,
        val cursor: Int,
        val resynced: Boolean,
        val evictedBodies: Int = 0,
    )

    // The bodyFrom twin, for one item's body: lines, the new body
    // offset, the resync flag, and whether the section exists at
    // all.
    data class BodyRead(
        val lines: List<String>,
        val offset: Int,
        val resynced: Boolean,
        val found: Boolean,
    )

    // One snapshot segment: a stored list with the stored-index
    // range to copy off-lock (see the class comment).
    private class SegmentSnapshot(
        val lines: List<String>,
        val from: Int,
        val until: Int,
    )

    // The header and any pre-first-item lines (the engine-load
    // failure path), then the sections, then the tail: the finish
    // summary and any job-level lines written after the sections
    // ended. Only a section body is ever capped or evicted;
    // everything else only grows.
    private val headLines = header.map { panelLine(it) }.toMutableList()
    private val sections = mutableListOf<Section>()
    private val tailLines = mutableListOf<String>()
    // Set by closeSections (which finish also uses): the item
    // phase is over, so append routes to the tail, not to the
    // last section.
    private var sectionsEnded = false
    // Absolute positions assigned so far, across head, titles,
    // bodies (stored lines and eviction-replaced ones) and tail:
    // the cursor space readFrom works in. It never decreases --
    // eviction swaps stored lines for a placeholder inside the
    // positions already assigned, it does not free them.
    private var everLines = headLines.size
    // Stored body lines right now (the eviction budget): the
    // placeholder an evicted body keeps counts as its one line.
    private var storedBodyLines = 0
    // Section bodies evicted so far (see CursorRead): a mirror
    // compares it across reads to spot an eviction behind its
    // cursor.
    private var evictedBodies = 0
    // Monotonic victim cursor into sections: every section below
    // it is evicted already or can never become a victim (a
    // closed body of at most one stored line, whose eviction
    // would net zero), and closed bodies never grow again -- only
    // the last section appends, and it is the protected open one.
    // Advancing past each considered section once keeps the
    // eviction scan amortised O(1) per append instead of
    // rescanning the evicted head on every append past the cap.
    private var victimIndex = 0

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    // Closes one section body, charging its counter line (when
    // it gains one) to the cursor space and the stored budget.
    // Caller holds the lock (via a synchronized entry point).
    private fun closeSectionLocked(section: Section) {
        if (section.closeBody()) {
            everLines++
            storedBodyLines++
        }
    }

    // Evicts oldest closed bodies whole while the stored bodies
    // stand past the total cap (see the class comment). The one
    // open section (the last, while the sections have not ended)
    // is never a victim: the writer may still append to it, and
    // its per-item cap bounds it. The victim cursor walks
    // sections monotonically (see victimIndex): a closed section
    // of at most one stored line is passed for good -- evicting
    // it nets zero stored lines but a placeholder would still
    // replace its line -- so past the cap every append does not
    // rescan the already-evicted head, and the loop breaks when
    // the cursor reaches the open section or the end. Caller
    // holds the lock.
    private fun evictIfNeededLocked() {
        while (storedBodyLines > maxTotalBodyLines) {
            val open = if (sectionsEnded) null else sections.lastOrNull()
            var victim: Section? = null
            while (victimIndex < sections.size) {
                val section = sections[victimIndex]
                if (section === open) break
                victimIndex++
                if (!section.evicted && section.storedSize > 1) {
                    victim = section
                    break
                }
            }
            victim ?: break
            storedBodyLines -= victim.evictBody()
            evictedBodies++
        }
    }

    // Appends lines to the tail, charging the cursor space.
    // Caller holds the lock.
    private fun addTailLocked(lines: List<String>) {
        tailLines.addAll(lines)
        everLines += lines.size
    }

    // One synchronized cursor snapshot: the segment ranges at
    // and after [cursor] (absolute positions) and the cursor to
    // continue from, fixed under the lock; the caller copies the
    // ranges off-lock. A cursor that cannot map (negative, past
    // the end, or strictly inside a body range an eviction has
    // since replaced -- the reader's partial body cannot append
    // the post-eviction lines without hiding the gap) snapshots
    // the whole log with resynced set instead of a slice.
    // One cursor snapshot fixed under the lock: the segment
    // ranges to copy off-lock, the cursor to continue from,
    // the resync flag and the eviction count at that moment
    // (see CursorRead).
    private class CursorSnapshot(
        val segments: List<SegmentSnapshot>,
        val cursor: Int,
        val resynced: Boolean,
        val evictedBodies: Int,
    )

    private fun snapshotFrom(cursor: Int): CursorSnapshot {
        val total = everLines
        // Sections stand in cursor order (each titleAbsStart is
        // assigned after every earlier section's lines), so the
        // slice starts at the last section begun at or before
        // fromAbs, found by binary search: sections before it end
        // at or before fromAbs, so their title and body slices are
        // empty. A catch-up read must not walk every section under
        // the lock to skip segments it copies none of -- the
        // writer's victim cursor made appends amortised O(1), and
        // the reader twin keeps the same shape.
        var sectionIndex = sections.binarySearchBy(cursor) { it.titleAbsStart }
        if (sectionIndex < 0) sectionIndex = -sectionIndex - 2
        if (sectionIndex < 0) sectionIndex = 0
        var resynced = cursor < 0 || cursor > total
        if (!resynced) {
            val section = sections.getOrNull(sectionIndex)
            if (section != null &&
                section.cursorInsideEvicted(cursor - section.bodyAbsStart)
            ) {
                resynced = true
            }
        }
        val fromAbs = if (resynced) 0 else cursor
        if (resynced) sectionIndex = 0
        val segments = mutableListOf<SegmentSnapshot>()
        fun take(lines: List<String>, absStart: Int) {
            val from = (fromAbs - absStart).coerceIn(0, lines.size)
            if (from < lines.size) {
                segments += SegmentSnapshot(lines, from, lines.size)
            }
        }
        take(headLines, 0)
        for (i in sectionIndex until sections.size) {
            val section = sections[i]
            take(section.titleLines, section.titleAbsStart)
            // The body's stored lines at and after fromAbs: the
            // stored-index mapping handles an evicted body (its
            // placeholder plus any post-eviction lines).
            val bodyFrom = section.storedIndexFor(fromAbs - section.bodyAbsStart)
            if (bodyFrom < section.storedSize) {
                segments += SegmentSnapshot(
                    section.storedBody, bodyFrom, section.storedSize,
                )
            }
        }
        // The tail's first line stands right after the last
        // section (or the head, when there are no sections).
        val tailAbsStart = total - tailLines.size
        take(tailLines, tailAbsStart)
        return CursorSnapshot(segments, total, resynced, evictedBodies)
    }

    fun readFrom(cursor: Int): CursorRead {
        val snapshot = synchronized(this) { snapshotFrom(cursor) }
        val segments = snapshot.segments
        // Off-lock copy (see the class comment): every range was
        // sized under the lock, and the lists behind it only
        // grow past those ranges or swap wholesale on eviction.
        val out = mutableListOf<String>()
        for (segment in segments) {
            for (i in segment.from until segment.until) {
                out += segment.lines[i]
            }
        }
        return CursorRead(out, snapshot.cursor, snapshot.resynced, snapshot.evictedBodies)
    }

    // The same protocol for one item's body, at a body offset
    // (absolute body positions): the single-file reader's cursor.
    // A missing section reads as not found, with no lines. An
    // offset at 0 on an evicted body reads its placeholder (at
    // body position 0) and any post-eviction lines; an offset
    // strictly inside the replaced range resyncs whole (the
    // reader's partial body cannot append the post-eviction
    // lines without hiding the gap), and the returned offset is
    // the body's ever length either way.
    fun bodyFrom(itemIndex: Int, offset: Int): BodyRead {
        val snapshot = synchronized(this) {
            val section = sections.getOrNull(itemIndex)
                ?: return@synchronized null
            val resynced = offset < 0 || offset > section.bodyEver ||
                section.cursorInsideEvicted(offset)
            val fromAbs = if (resynced) 0 else offset
            val from = section.storedIndexFor(fromAbs)
            Triple(
                SegmentSnapshot(section.storedBody, from, section.storedSize),
                section.bodyEver,
                resynced,
            )
        } ?: return BodyRead(emptyList(), offset, resynced = false, found = false)
        val (segment, newOffset, resynced) = snapshot
        val out = mutableListOf<String>()
        for (i in segment.from until segment.until) {
            out += segment.lines[i]
        }
        return BodyRead(out, newOffset, resynced, found = true)
    }

    @Synchronized
    fun beginItem(index: Int, total: Int, name: String) {
        // Starting the next item closes the previous section: its
        // dropped-counter line (if any) lands at the end of its
        // body, before this title.
        sections.lastOrNull()?.let { closeSectionLocked(it) }
        val escapedName = panelLine(name)
        val title = if (sections.isEmpty()) {
            listOf("== ${index + 1}/$total $escapedName ==")
        } else {
            listOf("", "== ${index + 1}/$total $escapedName ==")
        }
        sections += Section(title, maxLinesPerItem, everLines)
        everLines += title.size
        _version.value++
    }

    // Ends the item sections: closes the last one (its
    // dropped-counter line, if any, becomes its body's last
    // line) and marks them ended, so lines appended from here
    // on are job-level lines and land in the uncapped tail,
    // after every section -- in the same order the log file
    // gets them. The finished, cancelled and unexpected-error
    // paths all end the sections this way before writing their
    // job-level lines or summary, so a section at its cap shows
    // its counter instead of silently swallowing those lines as
    // dropped, and a late line after finish (the
    // still-stopping refusal) lands after the summary it
    // follows in time rather than inside the closed section
    // above it. Idempotent: ending twice adds nothing the
    // second time.
    @Synchronized
    fun closeSections() {
        sections.lastOrNull()?.let { closeSectionLocked(it) }
        sectionsEnded = true
        _version.value++
    }

    @Synchronized
    fun append(line: String) {
        val escaped = panelLine(line)
        val section = sections.lastOrNull()
        when {
            // The sections have ended (finish, cancel, error):
            // a job-level line, never into a closed section.
            sectionsEnded -> {
                tailLines += escaped
                everLines++
            }
            // Before the first item (the engine-load failure
            // path): belongs to no section and is never capped.
            section == null -> {
                headLines += escaped
                everLines++
            }
            else -> if (section.append(escaped)) {
                everLines++
                storedBodyLines++
                evictIfNeededLocked()
            }
        }
        _version.value++
    }

    // Appends the summary line (formatted by the caller from the
    // shared batch_done_summary string, so the log and the bottom
    // bar always read the same) and one line per failed or skipped
    // item with its reason, in batch order; returns the lines added
    // so the caller can put the same lines in the log file. A
    // successful item contributes the caller's fallback lines (the
    // format/trim notices the single view shows prominently), so a
    // batch success saved under a fallback is visible in the
    // summary instead of reading as plain "ok". The two reason
    // words for skipped and cancelled items arrive from the caller
    // like the summary line (alreadyDecryptedWord/cancelledWord,
    // localized there): a hardcoded English word here would render
    // in the in-app panel beside localized neighbours in every
    // other locale.
    @Synchronized
    fun finish(
        results: List<BatchResult>,
        summaryLine: (ok: Int, skipped: Int, failed: Int) -> String,
        fallbackLine: (BatchResult) -> List<String> = { emptyList() },
        alreadyDecryptedWord: () -> String,
        cancelledWord: () -> String,
    ): List<String> {
        // Finishing ends the sections (their last dropped-counter
        // line, if any, lands before this summary, and lines
        // appended after finish go to the tail after it).
        closeSections()
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.count { it.result is DecryptResult.Failure }
        val summary = mutableListOf("", summaryLine(ok, skipped, failed))
        results.forEach { r ->
            val name = panelLine(r.name)
            when (val result = r.result) {
                is DecryptResult.Success ->
                    fallbackLine(r).forEach { summary += "$name: ${panelLine(it)}" }
                is DecryptResult.AlreadyDecrypted ->
                    summary += "$name: ${alreadyDecryptedWord()}"
                is DecryptResult.Cancelled ->
                    summary += "$name: ${cancelledWord()}"
                is DecryptResult.Failure -> summary += "$name: ${panelLine(result.message)}"
            }
        }
        val escapedSummary = summary.map { panelLine(it) }
        addTailLocked(escapedSummary)
        _version.value++
        return escapedSummary
    }

    companion object {
        const val DEFAULT_MAX_LINES_PER_ITEM = 50_000
        const val DEFAULT_MAX_TOTAL_BODY_LINES = 200_000
    }
}
