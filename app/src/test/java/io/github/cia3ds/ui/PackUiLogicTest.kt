// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.ui

import android.app.Application
import io.github.cia3ds.jni.BundleEntry
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.service.BatchLog
import io.github.cia3ds.service.PackJobMode
import io.github.cia3ds.service.PackJobRequest
import io.github.cia3ds.service.PackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertEquals(-1, azaharMainIndex(filler + entry("game.cci")))
        val at49 = (0 until 49).map { entry("dlc$it.cia") } + entry("game.cci")
        assertEquals(49, azaharMainIndex(at49))
    }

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

    private fun log() = BatchLog(listOf("header"))

    private fun packLog() = BatchLog(listOf("header"), isPackJob = true)

    @Test
    fun packLogCatchUpGating() {
        val seen = packLog()
        val foreign = packLog()
        val decryptLog = log()
        val running = PackState.Running(1, "", PackJobMode.Pack)
        val done = PackState.Done(
            DecryptResult.Success, PackJobMode.Pack, "out.bcci",
        )
        assertTrue(mayCatchUpPackLog(running, foreign, seen, false))
        assertTrue(mayCatchUpPackLog(done, seen, seen, false))
        assertFalse(mayCatchUpPackLog(done, foreign, seen, false))
        assertFalse(
            mayCatchUpPackLog(PackState.Cancelled(PackJobMode.Pack), foreign, seen, false),
        )
        assertFalse(mayCatchUpPackLog(running, null, seen, false))
        assertTrue(mayCatchUpPackLog(done, foreign, seen, true))
        assertTrue(
            mayCatchUpPackLog(PackState.Cancelled(PackJobMode.Pack), foreign, seen, true),
        )
        assertFalse(mayCatchUpPackLog(running, decryptLog, seen, false))
        assertFalse(mayCatchUpPackLog(done, decryptLog, decryptLog, true))
    }

    @Test
    fun continueLowSpaceSetsIgnoreLowSpaceOnTheRequest() {
        val state = PackUiState(Application())
        val packRequest = PackJobRequest(
            mode = PackJobMode.Pack,
            displayName = "out.bcci",
        )
        assertFalse(packRequest.ignoreLowSpace)
        state.pendingLowSpace = PackPendingSpace(packRequest, 10L, 100L)
        state.continueLowSpace()
        assertNull(state.pendingLowSpace)
        val packPending = state.pendingStart
        assertTrue(packPending is PackPendingStart.Pack)
        assertTrue(packPending!!.request.ignoreLowSpace)
        assertEquals("out.bcci", packPending.request.displayName)

        state.pendingStart = null
        val unpackRequest = PackJobRequest(
            mode = PackJobMode.Unpack,
            displayName = "game.bcci",
        )
        assertFalse(unpackRequest.ignoreLowSpace)
        state.pendingLowSpace = PackPendingSpace(unpackRequest, 10L, 100L)
        state.continueLowSpace()
        assertNull(state.pendingLowSpace)
        val unpackPending = state.pendingStart
        assertTrue(unpackPending is PackPendingStart.Unpack)
        assertTrue(unpackPending!!.request.ignoreLowSpace)
        assertEquals("game.bcci", unpackPending.request.displayName)
    }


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
