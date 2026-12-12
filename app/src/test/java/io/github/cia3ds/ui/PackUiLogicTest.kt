// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.ui

import io.github.cia3ds.jni.BundleEntry
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.service.BatchLog
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.PackJobMode
import io.github.cia3ds.service.PackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackUiLogicTest {

    private fun entry(
        name: String,
        titleId: String = "",
        kind: TitleKind = TitleKind.Unknown,
        version: String = "",
        size: Long = 100L,
    ) = BundleEntry(
        name = name,
        size = size,
        offset = 0L,
        titleId = titleId,
        kind = kind,
        version = version,
        alreadyDecrypted = true,
        isTwl = false,
        container = "cia",
    )

    // -- azaharMainIndex: Azahar's GetFileList (first 50) +
    // case-sensitive main-extension selection, mirrored exactly.

    @Test
    fun mainIndexFindsFirstMainExtension() {
        val entries = listOf(
            entry("metadata"),
            entry("00040000000EDF00 - Game.cia"),
            entry("00040000000EDF00 - Game.cci"),
            entry("00040000000EDF00 - Game.cxi"),
        )
        assertEquals(2, azaharMainIndex(entries))
    }

    @Test
    fun mainIndexIsCaseSensitive() {
        val entries = listOf(entry("GAME.CCI"), entry("game.CCI"))
        assertEquals(-1, azaharMainIndex(entries))
    }

    @Test
    fun mainIndexIncludesCompressedExtensions() {
        assertEquals(
            1,
            azaharMainIndex(listOf(entry("a.cia"), entry("game.zcci"))),
        )
        assertEquals(
            1,
            azaharMainIndex(listOf(entry("a.cia"), entry("game.zcxi"))),
        )
    }

    @Test
    fun mainIndexStopsAtFirst50() {
        val filler = (0 until 60).map { entry("dlc$it.cia") }
        // A main at index 60 is past Azahar's GetFileList cap.
        assertEquals(-1, azaharMainIndex(filler + entry("game.cci")))
        // A main at index 49 is the last one Azahar can see.
        val at49 = (0 until 49).map { entry("dlc$it.cia") } + entry("game.cci")
        assertEquals(49, azaharMainIndex(at49))
    }

    // -- packEntrySubtitleParts: no title ID repeated when the
    // entry name already carries it.

    @Test
    fun subtitleDropsTitleIdAlreadyInName() {
        val e = entry(
            "00040000000EDF00 - Game.cci",
            titleId = "00040000000EDF00",
            kind = TitleKind.Game,
            version = "17408",
            size = 3_250_000_000L,
        )
        assertEquals(
            listOf("Game", "v17408", "3.0 GB"),
            packEntrySubtitleParts(e),
        )
    }

    @Test
    fun subtitleKeepsTitleIdWhenNameLacksIt() {
        val e = entry(
            "game.cci",
            titleId = "00040000000edf00",
            kind = TitleKind.Game,
            version = "1",
        )
        assertEquals(
            listOf("Game", "v1", "00040000000EDF00", "100 B"),
            packEntrySubtitleParts(e),
        )
    }

    // -- mayCatchUpPackLog / mayCatchUpDecryptLog: a held
    // terminal adopts only a log seen under Running (or that
    // same instance again), never the other tab's job log.

    private fun log() = BatchLog(listOf("header"))

    @Test
    fun packLogCatchUpGating() {
        val seen = log()
        val foreign = log()
        val running = PackState.Running(1, "", PackJobMode.Pack)
        val done = PackState.Done(
            DecryptResult.Success, PackJobMode.Pack, "out.bcci",
        )
        assertTrue(mayCatchUpPackLog(running, foreign, seen))
        assertTrue(mayCatchUpPackLog(done, seen, seen))
        assertFalse(mayCatchUpPackLog(done, foreign, seen))
        assertFalse(
            mayCatchUpPackLog(PackState.Cancelled(PackJobMode.Pack), foreign, seen),
        )
        assertFalse(mayCatchUpPackLog(running, null, seen))
    }

    @Test
    fun decryptLogCatchUpGating() {
        val seenSingle = log()
        val seenBatch = log()
        val foreign = log()
        val running = BatchState.Running(
            index = 0,
            total = 1,
            currentName = "in.cia",
            requestedFormat = OutputFormat.Cia,
            requestedNdsFormat = NdsOutputFormat.Nds,
            isBatch = false,
        )
        val done = BatchState.Done(
            results = emptyList(),
            requestedFormat = OutputFormat.Cia,
            requestedNdsFormat = NdsOutputFormat.Nds,
            isBatch = false,
        )
        assertTrue(
            mayCatchUpDecryptLog(running, false, foreign, seenBatch, seenSingle),
        )
        assertTrue(
            mayCatchUpDecryptLog(done, false, seenSingle, seenBatch, seenSingle),
        )
        assertTrue(
            mayCatchUpDecryptLog(done, true, seenBatch, seenBatch, seenSingle),
        )
        assertFalse(
            mayCatchUpDecryptLog(done, false, foreign, seenBatch, seenSingle),
        )
        assertFalse(
            mayCatchUpDecryptLog(done, true, foreign, seenBatch, seenSingle),
        )
        assertFalse(
            mayCatchUpDecryptLog(running, false, null, seenBatch, seenSingle),
        )
    }
}
