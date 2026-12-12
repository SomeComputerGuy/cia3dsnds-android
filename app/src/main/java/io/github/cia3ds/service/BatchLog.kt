// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
// carrying the count. Lines written after the sections end are
// job-level lines (a cancel reason, an error, a late refusal):
// they go to the uncapped tail after every section, never into
// a closed section, so the panel order matches the saved log
// (LogStream) order. The visible sequence is therefore
// append-only and a reader's cursor stays valid however far the
// writer overran the cap, so a read is a slice from the cursor,
// never a whole-log resync copy.
//
// Storage is the visible segments themselves: the header (plus any
// lines logged before the first item), one Section per item, and
// the tail (the finish summary, plus any job-level lines written
// after the sections ended). Assembling the visible sequence happens
// only on a read, and a slice read skips whole segments by size,
// copying just the slice.
//
// Readers run on the UI thread while the job appends on IO, so
// every entry point is synchronized. The cursor protocol is one
// synchronized read: readFrom copies the lines at and after the
// caller's cursor under the same lock acquisition that fixes the
// new cursor, so a line appended mid-read is in the slice or
// after the cursor, never skipped nor delivered twice. Only an
// out-of-range cursor resyncs (the whole log); positions never
// shift under a valid cursor. bodyFrom is the same protocol for
// one item's body (the single-file reader).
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
) {

    // One item's section: its title lines (the blank separator and
    // the "== n/total name ==" line, never dropped) followed by the
    // body list. The body stops growing at the cap: lines past it
    // are counted in dropped, not stored, so no stored line ever
    // moves. closeBody appends the one "... N lines dropped" line
    // when the section ends (see the class comment).
    private class Section(val titleLines: List<String>, maxLines: Int) {
        private val cap = maxLines.coerceAtLeast(0)
        private val body = mutableListOf<String>()
        var dropped = 0
            private set
        private var droppedLineAdded = false

        val size: Int get() = body.size

        operator fun get(index: Int): String = body[index]

        fun slice(from: Int, until: Int): List<String> = body.subList(from, until).toList()

        // Appends one body line, or counts it dropped once the body
        // is at its cap.
        fun append(line: String) {
            if (body.size < cap) {
                body += line
            } else {
                dropped++
            }
        }

        // Ends the body: a section that dropped lines gains its one
        // counter line (the only line past the cap). Idempotent, so
        // closing twice (beginItem after finish, say) adds nothing.
        fun closeBody() {
            if (dropped > 0 && !droppedLineAdded) {
                body += "... $dropped lines dropped"
                droppedLineAdded = true
            }
        }
    }

    // The result of one cursor read: the lines to mirror, the
    // cursor to pass back next time, and whether lines is the
    // whole log (the caller's cursor was out of range, so its
    // mirror must be replaced rather than appended to).
    data class CursorRead(
        val lines: List<String>,
        val cursor: Int,
        val resynced: Boolean,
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

    // The header and any pre-first-item lines (the engine-load
    // failure path), then the sections, then the tail: the finish
    // summary and any job-level lines written after the sections
    // ended. Only a section body is ever capped; everything else
    // only grows.
    private val headLines = header.toMutableList()
    private val sections = mutableListOf<Section>()
    private val tailLines = mutableListOf<String>()
    // Set by closeSections (which finish also uses): the item
    // phase is over, so append routes to the tail, not to the
    // last section.
    private var sectionsEnded = false

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun visibleCountLocked(): Int =
        headLines.size + tailLines.size + sections.sumOf { it.titleLines.size + it.size }

    // Copies the visible lines from [start] on: whole segments are
    // skipped by size, so the copy is sized by what the caller has
    // not read yet. Caller holds the lock (via readFrom).
    private fun collectFrom(start: Int): List<String> {
        val out = mutableListOf<String>()
        var skip = start
        fun take(lines: List<String>) {
            if (skip >= lines.size) {
                skip -= lines.size
                return
            }
            for (i in skip until lines.size) out += lines[i]
            skip = 0
        }
        take(headLines)
        for (section in sections) {
            take(section.titleLines)
            if (skip >= section.size) {
                skip -= section.size
            } else {
                for (i in skip until section.size) out += section[i]
                skip = 0
            }
        }
        take(tailLines)
        return out
    }

    // One synchronized cursor read: the visible lines at and after
    // [cursor] and the cursor to continue from, copied under the
    // one lock. An out-of-range cursor (negative, or past the end:
    // it cannot map to this log) returns the whole log with
    // resynced set instead of a slice.
    @Synchronized
    fun readFrom(cursor: Int): CursorRead {
        val total = visibleCountLocked()
        val resynced = cursor < 0 || cursor > total
        val lines = if (resynced) collectFrom(0) else collectFrom(cursor)
        return CursorRead(lines, total, resynced)
    }

    // The same protocol for one item's body, at a body offset: the
    // single-file reader's cursor. A missing section reads as not
    // found, with no lines.
    @Synchronized
    fun bodyFrom(itemIndex: Int, offset: Int): BodyRead {
        val section = sections.getOrNull(itemIndex)
            ?: return BodyRead(emptyList(), offset, resynced = false, found = false)
        val resynced = offset < 0 || offset > section.size
        val from = if (resynced) 0 else offset
        return BodyRead(
            section.slice(from, section.size),
            section.size,
            resynced,
            found = true,
        )
    }

    @Synchronized
    fun beginItem(index: Int, total: Int, name: String) {
        // Starting the next item closes the previous section: its
        // dropped-counter line (if any) lands at the end of its
        // body, before this title.
        sections.lastOrNull()?.closeBody()
        val title = if (sections.isEmpty()) {
            listOf("== ${index + 1}/$total $name ==")
        } else {
            listOf("", "== ${index + 1}/$total $name ==")
        }
        sections += Section(title, maxLinesPerItem)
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
        sections.lastOrNull()?.closeBody()
        sectionsEnded = true
        _version.value++
    }

    @Synchronized
    fun append(line: String) {
        val section = sections.lastOrNull()
        when {
            // The sections have ended (finish, cancel, error):
            // a job-level line, never into a closed section.
            sectionsEnded -> tailLines += line
            // Before the first item (the engine-load failure
            // path): belongs to no section and is never capped.
            section == null -> headLines += line
            else -> section.append(line)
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
            when (val result = r.result) {
                is DecryptResult.Success ->
                    fallbackLine(r).forEach { summary += "${r.name}: $it" }
                is DecryptResult.AlreadyDecrypted ->
                    summary += "${r.name}: ${alreadyDecryptedWord()}"
                is DecryptResult.Cancelled ->
                    summary += "${r.name}: ${cancelledWord()}"
                is DecryptResult.Failure -> summary += "${r.name}: ${result.message}"
            }
        }
        tailLines += summary
        _version.value++
        return summary
    }

    companion object {
        const val DEFAULT_MAX_LINES_PER_ITEM = 50_000
    }
}
