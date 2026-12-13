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
    // same instance again) -- for Decrypt, also this tab's own
    // launched job's log by ownership -- never the other tab's
    // job log.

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
            mayCatchUpDecryptLog(running, false, foreign, seenBatch, seenSingle, false, false),
        )
        assertTrue(
            mayCatchUpDecryptLog(done, false, seenSingle, seenBatch, seenSingle, false, false),
        )
        assertTrue(
            mayCatchUpDecryptLog(done, true, seenBatch, seenBatch, seenSingle, false, false),
        )
        assertFalse(
            mayCatchUpDecryptLog(done, false, foreign, seenBatch, seenSingle, false, false),
        )
        assertFalse(
            mayCatchUpDecryptLog(done, true, foreign, seenBatch, seenSingle, false, false),
        )
        assertFalse(
            mayCatchUpDecryptLog(running, false, null, seenBatch, seenSingle, false, false),
        )
        // Ownership admits a never-seen-Running log of the job kind
        // this state launched (a conflated instant-fail), and only
        // that kind.
        assertTrue(
            mayCatchUpDecryptLog(done, false, foreign, seenBatch, seenSingle, false, true),
        )
        assertTrue(
            mayCatchUpDecryptLog(done, true, foreign, seenBatch, seenSingle, true, false),
        )
        assertFalse(
            mayCatchUpDecryptLog(done, true, foreign, seenBatch, seenSingle, false, true),
        )
        assertFalse(
            mayCatchUpDecryptLog(done, false, foreign, seenBatch, seenSingle, true, false),
        )
        // A pack job's log never qualifies, ownership or not.
        val packLog = BatchLog(listOf("header"), isPackJob = true)
        assertFalse(
            mayCatchUpDecryptLog(done, false, packLog, seenBatch, seenSingle, false, true),
        )
        assertFalse(
            mayCatchUpDecryptLog(running, false, packLog, seenBatch, seenSingle, false, false),
        )
    }

    // -- packPillKind: the bottom bar's start label. A picked
    // .wua bundle reads the Unpack branch exactly like a 3DS
    // bundle (the wua titles' checked state gates canUnpack in
    // PackActionBar, not this kind), including while listing.

    @Test
    fun packPillKindWuaBundleIsUnpack() {
        assertEquals(
            PackPillKind.Unpack,
            packPillKind(
                hasBundle = false,
                hasWuaBundle = true,
                baseLoading = false,
                basePresent = false,
                hasOptionalPart = false,
            ),
        )
        assertEquals(
            PackPillKind.LoadingBundle,
            packPillKind(
                hasBundle = false,
                hasWuaBundle = true,
                baseLoading = true,
                basePresent = false,
                hasOptionalPart = false,
            ),
        )
    }

    @Test
    fun packPillKindCollectBranches() {
        assertEquals(
            PackPillKind.Unpack,
            packPillKind(
                hasBundle = true,
                hasWuaBundle = false,
                baseLoading = false,
                basePresent = false,
                hasOptionalPart = false,
            ),
        )
        assertEquals(
            PackPillKind.NeedBase,
            packPillKind(
                hasBundle = false,
                hasWuaBundle = false,
                baseLoading = false,
                basePresent = false,
                hasOptionalPart = true,
            ),
        )
        assertEquals(
            PackPillKind.PickBase,
            packPillKind(
                hasBundle = false,
                hasWuaBundle = false,
                baseLoading = false,
                basePresent = false,
                hasOptionalPart = false,
            ),
        )
        assertEquals(
            PackPillKind.Pack,
            packPillKind(
                hasBundle = false,
                hasWuaBundle = false,
                baseLoading = false,
                basePresent = true,
                hasOptionalPart = true,
            ),
        )
        // A base still probing reads Pack, as before: the
        // tile carries the loading bar.
        assertEquals(
            PackPillKind.Pack,
            packPillKind(
                hasBundle = false,
                hasWuaBundle = false,
                baseLoading = true,
                basePresent = false,
                hasOptionalPart = false,
            ),
        )
    }

    @Test
    fun packWiiuStringsSayWhatExists() {
        // The folder button launches OpenDocumentTree only, and
        // the help bullet's archive is a NUS-folder archive (the
        // detector recognises title.tmd): the shipped strings
        // promise neither a folder-tree archive pick nor an
        // installed-folder archive.
        val candidates = listOf(
            "src/main/res/values/strings.xml",
            "app/src/main/res/values/strings.xml",
        )
        val file = candidates.map { java.io.File(it) }.firstOrNull {
            it.isFile
        }
        assertTrue("strings.xml not found from ${System.getProperty("user.dir")}", file != null)
        val xml = file!!.readText()
        assertTrue(xml.contains("Choose Wii U folder…"))
        assertFalse(xml.contains("folder or archive"))
        assertTrue(xml.contains("archive holding one NUS folder"))
        assertFalse(xml.contains("archive holding one such folder"))
    }
}
