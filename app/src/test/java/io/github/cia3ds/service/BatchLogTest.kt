// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

class BatchLogTest {

    // The whole visible log, asked for as one resync read (a
    // negative cursor, which can never map).
    private fun visible(log: BatchLog): List<String> {
        val read = log.readFrom(-1)
        assertTrue(read.resynced)
        return read.lines
    }

    // Applies one cursor read to a mirror the way the UI does:
    // replace on resync, append otherwise.
    private fun applyRead(mirror: MutableList<String>, read: BatchLog.CursorRead) {
        if (read.resynced) mirror.clear()
        mirror.addAll(read.lines)
    }

    @Test
    fun visibleOrderIsHeaderSectionsThenSummary() {
        val log = BatchLog(listOf("H1", "H2"), maxLinesPerItem = 10)
        // Before the first item: belongs to no section (the
        // engine-load failure path) and is never capped.
        log.append("pre")
        log.beginItem(0, 2, "a.cia")
        log.append("a1")
        log.append("a2")
        log.beginItem(1, 2, "b.cia")
        log.append("b1")
        val results = listOf(
            BatchResult("a.cia", DecryptResult.Success),
            BatchResult("b.cia", DecryptResult.Failure("boom")),
        )
        val summary = log.finish(
            results,
            { ok, skipped, failed -> "ok=$ok skipped=$skipped failed=$failed" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        assertEquals(listOf("", "ok=1 skipped=0 failed=1", "b.cia: boom"), summary)
        assertEquals(
            listOf(
                "H1", "H2", "pre",
                "== 1/2 a.cia ==", "a1", "a2",
                "", "== 2/2 b.cia ==", "b1",
                "", "ok=1 skipped=0 failed=1", "b.cia: boom",
            ),
            visible(log),
        )
    }

    @Test
    fun alreadyDecryptedCountsSkippedWithItsReasonLine() {
        // A mixed batch: an encrypted item decrypts, an
        // already-decrypted same-type item is skipped (not
        // failed), and the summary counts it skipped with its
        // per-item reason line, in batch order.
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.beginItem(0, 3, "enc.cia")
        log.beginItem(1, 3, "dec.nds")
        log.beginItem(2, 3, "bad.cia")
        val results = listOf(
            BatchResult("enc.cia", DecryptResult.Success),
            BatchResult("dec.nds", DecryptResult.AlreadyDecrypted),
            BatchResult("bad.cia", DecryptResult.Failure("boom")),
        )
        val summary = log.finish(
            results,
            { ok, skipped, failed -> "ok=$ok skipped=$skipped failed=$failed" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        assertEquals(
            listOf("", "ok=1 skipped=1 failed=1", "dec.nds: already decrypted", "bad.cia: boom"),
            summary,
        )
    }

    @Test
    fun bodyStopsAtCapAndCountsDroppedLines() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 3)
        log.beginItem(0, 2, "a")
        log.append("1")
        log.append("2")
        log.append("3")
        log.beginItem(1, 2, "b")
        log.append("x")
        log.append("y")
        log.append("z")
        log.append("w") // past the cap: counted, not stored
        // The open section shows no counter yet, and section a
        // kept every line: the cap never reaches back into a
        // stored line, titles included.
        assertEquals(
            listOf("H", "== 1/2 a ==", "1", "2", "3", "", "== 2/2 b ==", "x", "y", "z"),
            visible(log),
        )
        val body0 = log.bodyFrom(0, 0)
        assertTrue(body0.found)
        assertEquals(listOf("1", "2", "3"), body0.lines)
        // Closing the log ends section b with its one counter line,
        // before the summary.
        val summary = log.finish(
            emptyList(),
            { ok, skipped, failed -> "ok=$ok skipped=$skipped failed=$failed" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        assertEquals(listOf("", "ok=0 skipped=0 failed=0"), summary)
        assertEquals(
            listOf(
                "H", "== 1/2 a ==", "1", "2", "3",
                "", "== 2/2 b ==", "x", "y", "z", "... 1 lines dropped",
                "", "ok=0 skipped=0 failed=0",
            ),
            visible(log),
        )
    }

    @Test
    fun bodyFromSlicesByOffsetAndStopsAtCap() {
        val log = BatchLog(emptyList(), maxLinesPerItem = 5)
        log.beginItem(0, 1, "a")
        for (i in 0 until 12) log.append("L$i")
        // Only the first five survive, in order: the rest are
        // counted dropped, never stored over them.
        val body = log.bodyFrom(0, 0)
        assertEquals(listOf("L0", "L1", "L2", "L3", "L4"), body.lines)
        assertEquals(5, body.offset)

        val first = log.bodyFrom(0, 0)
        assertFalse(first.resynced)
        log.append("L12") // past the cap: dropped, positions unmoved
        val caughtUp = log.bodyFrom(0, first.offset)
        assertFalse(caughtUp.resynced)
        assertTrue(caughtUp.lines.isEmpty())
        assertEquals(5, caughtUp.offset)
    }

    @Test
    fun incrementalCursorReadNeverResyncsWithValidCursor() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 4)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        val mirror = mutableListOf<String>()
        var read = log.readFrom(0)
        assertFalse(read.resynced)
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)

        // Two appends, neither over the cap: a pure tail slice.
        log.append("3")
        log.append("4")
        val cursor = read.cursor
        read = log.readFrom(cursor)
        assertFalse(read.resynced)
        assertEquals(listOf("3", "4"), read.lines)
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)

        // Caught up: empty slice, same cursor.
        val caughtUp = log.readFrom(read.cursor)
        assertFalse(caughtUp.resynced)
        assertTrue(caughtUp.lines.isEmpty())
        assertEquals(read.cursor, caughtUp.cursor)
    }

    @Test
    fun droppedLinesBetweenReadsDoNotResync() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 2)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        val mirror = mutableListOf<String>()
        var read = log.readFrom(0)
        applyRead(mirror, read)

        // One append over the cap is counted, not stored: no
        // position in the mirror moves, so the old cursor stays a
        // plain (empty) tail slice -- no whole-log resync.
        log.append("3")
        read = log.readFrom(read.cursor)
        assertFalse(read.resynced)
        assertTrue(read.lines.isEmpty())
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)

        // Closing the section appends its counter line as a normal
        // tail line.
        log.finish(
            emptyList(),
            { _, _, _ -> "done" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        read = log.readFrom(read.cursor)
        assertFalse(read.resynced)
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)
        assertEquals("... 1 lines dropped", mirror[mirror.size - 3])
    }

    @Test
    fun outOfRangeCursorResyncs() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.beginItem(0, 1, "a")
        log.append("1")
        val pastEnd = log.readFrom(99)
        assertTrue(pastEnd.resynced)
        assertEquals(visible(log), pastEnd.lines)
        val negative = log.readFrom(-1)
        assertTrue(negative.resynced)
        assertEquals(visible(log), negative.lines)
    }

    @Test
    fun bodyFromMissingSectionIsNotFound() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.append("pre")
        val read = log.bodyFrom(0, 0)
        assertFalse(read.found)
        assertTrue(read.lines.isEmpty())
        // The pre-item line still shows in the whole log.
        assertEquals(listOf("H", "pre"), visible(log))
    }

    @Test
    fun zeroCapDropsEveryBodyLine() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 0)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        assertEquals(listOf("H", "== 1/1 a =="), visible(log))
        val read = log.readFrom(0)
        // Both lines dropped, nothing stored: no resync, the
        // cursor was already at the (unchanged) end of the body.
        assertFalse(read.resynced)
        // Closing the section leaves only its counter line.
        log.finish(
            emptyList(),
            { _, _, _ -> "done" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        assertEquals(
            listOf("H", "== 1/1 a ==", "... 2 lines dropped", "", "done"),
            visible(log),
        )
    }

    @Test
    fun cancelLinesAfterCappedSectionFollowDroppedCounter() {
        // The cancel path: the section is at its cap, so the
        // reason lines that follow must not be counted dropped
        // inside it -- closeSections first puts its counter line
        // at the body's end, and the job-level lines land after
        // it in the uncapped tail, in log-file order.
        val log = BatchLog(listOf("H"), maxLinesPerItem = 2)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        log.append("3") // past the cap: counted, not stored
        log.closeSections()
        log.append("limit reached")
        log.append("== batch cancelled ==")
        // Ending the sections twice adds no second counter line.
        log.closeSections()
        assertEquals(
            listOf(
                "H", "== 1/1 a ==", "1", "2", "... 1 lines dropped",
                "limit reached", "== batch cancelled ==",
            ),
            visible(log),
        )
    }

    @Test
    fun errorLineAfterClosingSectionsPrecedesSummary() {
        // The unexpected-error path: close, write the error line,
        // then finish -- the summary settleDone appends lands
        // after the error line in the tail, as in the log file.
        val log = BatchLog(listOf("H"), maxLinesPerItem = 2)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        log.append("3")
        log.closeSections()
        log.append("ERR: boom")
        log.finish(
            emptyList(),
            { _, _, _ -> "done" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        assertEquals(
            listOf(
                "H", "== 1/1 a ==", "1", "2", "... 1 lines dropped",
                "ERR: boom", "", "done",
            ),
            visible(log),
        )
    }

    @Test
    fun lineAppendedAfterFinishLandsAfterSummary() {
        // A late job-level line after finish (the still-stopping
        // refusal, written while the job settles): it lands in
        // the tail after the summary it follows in time, never
        // inside the closed section above it -- and it shows
        // even though that section is at its cap.
        val log = BatchLog(listOf("H"), maxLinesPerItem = 2)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        log.append("3") // past the cap
        log.finish(
            listOf(BatchResult("a", DecryptResult.Success)),
            { _, _, _ -> "done" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        log.append("refused")
        assertEquals(
            listOf(
                "H", "== 1/1 a ==", "1", "2", "... 1 lines dropped",
                "", "done", "refused",
            ),
            visible(log),
        )
    }

    @Test
    fun cursorMirrorMatchesNaiveModelUnderRandomOps() {
        val cap = 7
        val log = BatchLog(listOf("H"), maxLinesPerItem = cap)
        log.append("pre")
        // Naive model: head lines, then per-section title+body that
        // stops at the cap, with excess counted and one counter
        // line when the section closes.
        val head = mutableListOf("H", "pre")
        val modelSections = mutableListOf<Pair<List<String>, MutableList<String>>>()
        val modelDropped = mutableListOf<Int>()
        fun closeModelSection() {
            if (modelSections.isNotEmpty() && modelDropped.last() > 0) {
                modelSections.last().second += "... ${modelDropped.last()} lines dropped"
                modelDropped[modelDropped.lastIndex] = 0
            }
        }
        val mirror = mutableListOf<String>()
        var cursor = 0
        var counter = 0
        val random = Random(42)
        repeat(300) {
            if (modelSections.isEmpty() || (modelSections.size < 4 && random.nextInt(5) == 0)) {
                val index = modelSections.size
                closeModelSection()
                log.beginItem(index, 4, "item$index")
                val title = if (index == 0) {
                    listOf("== 1/4 item0 ==")
                } else {
                    listOf("", "== ${index + 1}/4 item$index ==")
                }
                modelSections += title to mutableListOf()
                modelDropped += 0
            } else {
                val line = "L${counter++}"
                log.append(line)
                val body = modelSections.last().second
                if (body.size < cap) {
                    body += line
                } else {
                    modelDropped[modelDropped.lastIndex] += 1
                }
            }
            if (random.nextInt(3) == 0) {
                val read = log.readFrom(cursor)
                applyRead(mirror, read)
                cursor = read.cursor
                val expected = head + modelSections.flatMap { (title, body) -> title + body }
                assertEquals(expected, mirror)
            }
        }
        // Final catch-up lands exactly on the model, summary and all.
        closeModelSection()
        log.finish(
            listOf(BatchResult("item0", DecryptResult.Failure("x"))),
            { ok, skipped, failed -> "s:$ok/$skipped/$failed" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        val read = log.readFrom(cursor)
        applyRead(mirror, read)
        val expected = head + modelSections.flatMap { (title, body) -> title + body } +
            listOf("", "s:0/0/1", "item0: x")
        assertEquals(expected, mirror)
    }

    @Test
    fun concurrentReaderNeverSkipsALine() {
        // The race the one-lock read exists for: the producer
        // appends (past the cap, where lines are counted, not
        // stored) while the reader applies cursor reads. Whatever
        // interleaving happens, a final catch-up must land the
        // mirror exactly on the log the producer finished with --
        // a line skipped between two lock acquisitions would show
        // up here.
        val log = BatchLog(listOf("H"), maxLinesPerItem = 100)
        log.beginItem(0, 1, "a")
        val mirror = mutableListOf<String>()
        val done = AtomicBoolean(false)
        var cursor = 0
        val reader = Thread {
            while (!done.get()) {
                val read = log.readFrom(cursor)
                applyRead(mirror, read)
                cursor = read.cursor
            }
        }
        val producer = Thread {
            for (i in 0 until 20_000) log.append("L$i")
            done.set(true)
        }
        reader.start()
        producer.start()
        producer.join(30_000)
        reader.join(30_000)
        assertFalse("producer thread stuck", producer.isAlive)
        assertFalse("reader thread stuck", reader.isAlive)
        // One last catch-up after both threads stopped (the joins
        // above hand the reader's mirror safely to this thread).
        val finalRead = log.readFrom(cursor)
        applyRead(mirror, finalRead)
        assertEquals(visible(log), mirror)
    }

    @Test
    fun controlCharactersInNamesAreEscapedInStoredLines() {
        // A CR/LF-carrying name must not forge extra panel lines:
        // titles, appended lines and finish summary lines are
        // escaped at the BatchLog store (CR/LF as backslash-r /
        // backslash-n, other controls as '?', tab kept).
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.beginItem(0, 1, "a\nb\rc\u0001d\te.cia")
        log.append("x\ny")
        val summary = log.finish(
            listOf(BatchResult("a\nb.cia", DecryptResult.Failure("boom\nnow"))),
            { _, _, _ -> "done" },
            alreadyDecryptedWord = { "already decrypted" },
            cancelledWord = { "cancelled" },
        )
        assertEquals(listOf("", "done", "a\\nb.cia: boom\\nnow"), summary)
        assertEquals(
            listOf(
                "H", "== 1/1 a\\nb\\rc?d\te.cia ==", "x\\ny",
                "", "done", "a\\nb.cia: boom\\nnow",
            ),
            visible(log),
        )
    }

    @Test
    fun oldestClosedBodiesAreEvictedPastTheTotalCap() {
        // Bodies past maxTotalBodyLines evict oldest-closed-first,
        // whole, behind one placeholder line; titles and the open
        // section stay, and a cursor caught up before the eviction
        // keeps slicing the remainder without resyncing.
        val log = BatchLog(
            listOf("H"), maxLinesPerItem = 10, maxTotalBodyLines = 6,
        )
        val mirror = mutableListOf<String>()
        log.beginItem(0, 3, "a")
        log.append("a1")
        log.append("a2")
        var read = log.readFrom(0)
        applyRead(mirror, read)
        log.beginItem(1, 3, "b")
        log.append("b1")
        log.append("b2")
        log.append("b3")
        log.beginItem(2, 3, "c")
        log.append("c1")
        log.append("c2")
        log.append("c3")
        // Stored bodies: a=2, b=3, c=3 (8 > 6): appending past
        // the cap evicts a's closed body whole (placeholder,
        // stored drops by one), then b's on the next append.
        val all = visible(log)
        assertEquals("H", all[0])
        assertEquals("... 2 lines evicted", log.bodyFrom(0, 0).lines.single())
        assertEquals(2, log.bodyFrom(0, 0).offset)
        assertEquals("... 3 lines evicted", log.bodyFrom(1, 0).lines.single())
        assertEquals(3, log.bodyFrom(1, 0).offset)
        assertEquals(listOf("c1", "c2", "c3"), log.bodyFrom(2, 0).lines)
        // A fresh (resync) mirror lands on the degraded log.
        mirror.clear()
        read = log.readFrom(-1)
        applyRead(mirror, read)
        assertEquals(all, mirror)
        // The pre-eviction cursor (at the end of a's body, 4)
        // still maps: the slice is everything stored after it.
        val tail = log.readFrom(4)
        assertFalse(tail.resynced)
    }
}
