// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchLogTest {

    private fun visible(log: BatchLog): List<String> {
        val read = log.readFrom(-1)
        assertTrue(read.resynced)
        return read.lines
    }

    private fun applyRead(mirror: MutableList<String>, read: BatchLog.CursorRead) {
        if (read.resynced) mirror.clear()
        mirror.addAll(read.lines)
    }

    @Test
    fun visibleOrderIsHeaderSectionsThenSummary() {
        val log = BatchLog(listOf("H1", "H2"), maxLinesPerItem = 10)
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
        log.append("w")
        assertEquals(
            listOf("H", "== 1/2 a ==", "1", "2", "3", "", "== 2/2 b ==", "x", "y", "z"),
            visible(log),
        )
        val body0 = log.bodyFrom(0, 0)
        assertTrue(body0.found)
        assertEquals(listOf("1", "2", "3"), body0.lines)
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
        val body = log.bodyFrom(0, 0)
        assertEquals(listOf("L0", "L1", "L2", "L3", "L4"), body.lines)
        assertEquals(5, body.offset)

        val first = log.bodyFrom(0, 0)
        assertFalse(first.resynced)
        log.append("L12")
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

        log.append("3")
        log.append("4")
        val cursor = read.cursor
        read = log.readFrom(cursor)
        assertFalse(read.resynced)
        assertEquals(listOf("3", "4"), read.lines)
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)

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
        log.append("3")
        read = log.readFrom(read.cursor)
        assertFalse(read.resynced)
        assertTrue(read.lines.isEmpty())
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)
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
    fun bodyFromMissingSectionIsNotFound() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.append("pre")
        val read = log.bodyFrom(0, 0)
        assertFalse(read.found)
        assertTrue(read.lines.isEmpty())
        assertEquals(listOf("H", "pre"), visible(log))
    }

    @Test
    fun cancelLinesAfterCappedSectionFollowDroppedCounter() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 2)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        log.append("3")
        log.closeSections()
        log.append("limit reached")
        log.append("== batch cancelled ==")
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
        val log = BatchLog(listOf("H"), maxLinesPerItem = 2)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        log.append("3")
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
    fun controlCharactersInNamesAreEscapedInStoredLines() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.beginItem(0, 1, "a\nb\rc.cia")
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
                "H", "== 1/1 a\\nb\\rc.cia ==", "x\\ny",
                "", "done", "a\\nb.cia: boom\\nnow",
            ),
            visible(log),
        )
    }
}
