package io.github.cia3ds.util

import io.github.cia3ds.jni.WiiuContainer
import io.github.cia3ds.jni.WiiuInfo
import io.github.cia3ds.jni.WiiuKeySource
import io.github.cia3ds.jni.WiiuOp
import io.github.cia3ds.jni.WiiuProbeState
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.ui.InputMode
import io.github.cia3ds.ui.WiiuFailureKind
import io.github.cia3ds.ui.WiiuFailureText
import io.github.cia3ds.ui.WiiuProbeFailure
import io.github.cia3ds.ui.wiiuCandidatesFingerprint
import io.github.cia3ds.ui.wiiuFailureKindOf
import io.github.cia3ds.ui.wiiuFailureTextOf
import io.github.cia3ds.ui.wiiuProbeFailureFor
import io.github.cia3ds.ui.wiiuSettleKeyIndependent
import io.github.cia3ds.ui.wiiuUnsupportedMarkOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WiiuFlowTest {

    @Test
    fun wiiuNamesAreSupportedInputs() {
        assertTrue("game.wud".isWiiuImageName())
        assertTrue("game.WUX".isWiiuImageName())
        assertTrue("folder/game.wud".isSupportedInputName())
        assertFalse("game.wudx".isSupportedInputName())
        assertEquals(PickFileKind.WiiuImage, classifyPickedName("game.wud"))
        assertEquals(PickFileKind.WiiuImage, classifyPickedName("game.wux"))
    }

    @Test
    fun multiPickSplitsWiiuAsSkipped() {
        val split = multiPickSplit(
            listOf("game.cia", "disc.wud", "other.wux", "archive.zip", "notes.txt")
        )
        assertEquals(listOf(0), split.supportedIndices)
        assertEquals(listOf(1, 2), split.skippedWiiuIndices)
        assertEquals(listOf(3), split.skippedArchiveIndices)
        assertEquals(listOf(4), split.skippedUnsupportedIndices)
    }

    @Test
    fun wiiuSpaceChargeIsDestinationOnly() {
        assertEquals(65727L, wiiuSpaceDestBytes(WiiuOp.Wua, 1000L, 25_000L))
        assertEquals(
            65727L + 2 * 273L,
            wiiuSpaceDestBytes(WiiuOp.Wua, 1000L, 25_000L, fileCount = 2),
        )
        assertEquals(
            65727L + 3000 * 273L,
            wiiuSpaceDestBytes(WiiuOp.Wua, 1000L, 25_000L, fileCount = 3000),
        )
        assertEquals(0L, wiiuSpaceDestBytes(WiiuOp.Wua, 0L, 25_000L))
        assertEquals(65536L, wiiuSpaceDestBytes(WiiuOp.Wux, 1000L, 25_000L))
        assertEquals(98304L, wiiuSpaceDestBytes(WiiuOp.Wux, 1000L, 32769L))
        assertEquals(25_000L, wiiuSpaceDestBytes(WiiuOp.Wud, 1000L, 25_000L))
        assertEquals(0L, wiiuSpaceDestBytes(WiiuOp.Ciso, 0L, 0L))
        assertTrue(wiiuSpaceDestBytes(WiiuOp.Ciso, 423_390_210L, 0L) >= 423_390_210L)
    }

    @Test
    fun wiiDiscTitlesAreRecognized() {
        val meta = TreeFileRead.Ok(
            "<menu><title_id>00050000101BD100</title_id><title_version>0</title_version></menu>"
                .toByteArray(),
        )
        val disc = wiiuInstalledProbeFromReads(null, meta, null, wiiDisc = true)
        assertTrue((disc as WiiuInstalledProbe.Settled).info.isWiiDisc)
        val other = wiiuInstalledProbeFromReads(null, meta, null)
        assertFalse((other as WiiuInstalledProbe.Settled).info.isWiiDisc)
        val raw = "container=nus\nstate=notitlekey\ntitle.0.titleId=00050000101bd100\ntitle.0.lockedTicket=1"
        assertTrue(WiiuInfo.fromNative(raw)!!.titles.single().lockedTicket)
    }

    @Test
    fun wiiuProbeInputRouting() {
        assertTrue(isWiiuProbeInput("game.wud", isFolderInput = false))
        assertTrue(isWiiuProbeInput("game.wux", isFolderInput = false))
        assertTrue(isWiiuProbeInput(null, isFolderInput = true))
        assertTrue(isWiiuProbeInput("any name", isFolderInput = true))
        assertFalse(isWiiuProbeInput("game.cia", isFolderInput = false))
        assertFalse(isWiiuProbeInput(null, isFolderInput = false))
    }

    @Test
    fun wiiuProbeFailureMapping() {
        assertEquals(
            WiiuProbeFailure.NotDisc,
            wiiuProbeFailureFor(WiiuInfo(state = WiiuProbeState.NotWiiu)),
        )
        assertEquals(
            WiiuProbeFailure.Corrupt,
            wiiuProbeFailureFor(
                WiiuInfo(container = WiiuContainer.Wud, state = WiiuProbeState.Corrupt),
            ),
        )
        assertEquals(
            null,
            wiiuProbeFailureFor(
                WiiuInfo(container = WiiuContainer.Wud, state = WiiuProbeState.Ready),
            ),
        )
        assertEquals(
            null,
            wiiuProbeFailureFor(
                WiiuInfo(container = WiiuContainer.Folder, state = WiiuProbeState.Ready),
            ),
        )
    }

    @Test
    fun wiiuCandidatesFingerprintTracksKeysAndTitleIds() {
        val keys = listOf("aa".repeat(16), "bb".repeat(16))
        val tids = longArrayOf(0L, 0x1234L)
        val hash = wiiuCandidatesFingerprint(keys, tids)
        assertEquals(hash, wiiuCandidatesFingerprint(keys.toList(), tids.copyOf()))
        assertNotEquals(
            hash,
            wiiuCandidatesFingerprint(keys + "cc".repeat(16), tids + 0L),
        )
        assertNotEquals(hash, wiiuCandidatesFingerprint(keys.dropLast(1), tids.dropLast(1).toLongArray()))
        assertNotEquals(
            hash,
            wiiuCandidatesFingerprint(keys, longArrayOf(0L, 0x9999L)),
        )
    }

    @Test
    fun wiiuChargedDestBytesFallsBackToInputSize() {
        assertEquals(1010L, wiiuChargedDestBytes(1010L, 25_000L))
        assertEquals(25_000L, wiiuChargedDestBytes(0L, 25_000L))
        assertEquals(25_000L, wiiuChargedDestBytes(-1L, 25_000L))
        assertEquals(0L, wiiuChargedDestBytes(0L, 0L))
        assertEquals(0L, wiiuChargedDestBytes(0L, -5L))
    }

    @Test
    fun wiiuInfoFromNativeSpeaksEnums() {
        val info = WiiuInfo.fromNative(
            """
            container=wux
            fileSize=100
            imageSize=25000
            state=ready
            discKeyIndex=3
            title.0.titleId=0005000010100000
            title.0.keySource=titlekey
            title.0.keyIndex=5
            title.1.titleId=0005000010100001
            title.1.keySource=common
            title.1.keyIndex=6
            title.2.titleId=0005000010100002
            title.2.keySource=none
            title.2.keyIndex=-1
            """.trimIndent()
        )
        assertEquals(WiiuContainer.Wux, info?.container)
        assertEquals(WiiuProbeState.Ready, info?.state)
        assertTrue(info!!.isWiiu)
        assertTrue(info.ready)
        assertEquals(WiiuKeySource.TitleKey, info.titles[0].keySource)
        assertEquals(WiiuKeySource.Common, info.titles[1].keySource)
        assertEquals(WiiuKeySource.None, info.titles[2].keySource)
    }

    @Test
    fun wiiuInfoFromNativeUnknownValuesNeverReadAsMatches() {
        val info = WiiuInfo.fromNative(
            """
            container=wud
            state=corrupt
            title.0.titleId=0005000010100000
            title.0.keySource=somethingnew
            title.0.keyIndex=1
            """.trimIndent()
        )
        assertEquals(WiiuContainer.Wud, info?.container)
        assertEquals(WiiuProbeState.Corrupt, info?.state)
        assertFalse(info!!.ready)
        assertEquals(WiiuKeySource.None, info.titles[0].keySource)

        val notWiiu = WiiuInfo.fromNative("state=notwiiu")
        assertEquals(WiiuContainer.Unknown, notWiiu?.container)
        assertEquals(WiiuProbeState.NotWiiu, notWiiu?.state)
        assertFalse(notWiiu!!.isWiiu)

        assertEquals(null, WiiuInfo.fromNative("container=wud"))
    }

    @Test
    fun wiiuFailureKindDerivation() {
        val disc = "game.wud"
        assertEquals(
            WiiuFailureKind.Disc,
            wiiuFailureKindOf(
                InputMode.SingleFile, disc, null,
                WiiuProbeFailure.Engine, null,
            ),
        )
        assertEquals(
            WiiuFailureKind.Folder,
            wiiuFailureKindOf(
                InputMode.WiiuFolder, null, null,
                WiiuProbeFailure.Engine, null,
            ),
        )
        assertEquals(
            WiiuFailureKind.Folder,
            wiiuFailureKindOf(
                InputMode.WiiuFolder, null, null, null, "Not a WiiU title folder",
            ),
        )
        val ready = WiiuInfo(container = WiiuContainer.Wud, state = WiiuProbeState.Ready)
        assertEquals(
            null,
            wiiuFailureKindOf(
                InputMode.SingleFile, disc, ready, null, null,
            ),
        )
        assertEquals(
            null,
            wiiuFailureKindOf(InputMode.SingleFile, disc, null, null, null),
        )
        assertEquals(
            null,
            wiiuFailureKindOf(
                InputMode.SingleFile, "game.cia", null,
                WiiuProbeFailure.Engine, null,
            ),
        )
    }

    @Test
    fun wiiuUnsupportedMarkDerivation() {
        assertTrue(
            wiiuUnsupportedMarkOf(
                InputMode.SingleFile, null, WiiuProbeFailure.NotDisc, null,
            ),
        )
        assertTrue(
            wiiuUnsupportedMarkOf(
                InputMode.WiiuFolder, null, null, "Not a WiiU title folder",
            ),
        )
        assertFalse(
            wiiuUnsupportedMarkOf(InputMode.WiiuFolder, null, null, null),
        )
        assertFalse(
            wiiuUnsupportedMarkOf(InputMode.SingleFile, null, null, null),
        )
        assertFalse(
            wiiuUnsupportedMarkOf(
                InputMode.SingleFile, null, WiiuProbeFailure.Engine, null,
            ),
        )
        assertFalse(
            wiiuUnsupportedMarkOf(
                InputMode.SingleFile, null, WiiuProbeFailure.Corrupt, null,
            ),
        )
        assertFalse(
            wiiuUnsupportedMarkOf(
                InputMode.WiiuFolder, null, WiiuProbeFailure.Engine, null,
            ),
        )
        assertFalse(
            wiiuUnsupportedMarkOf(
                InputMode.WiiuFolder, null, WiiuProbeFailure.Corrupt, null,
            ),
        )
        assertFalse(
            wiiuUnsupportedMarkOf(
                InputMode.WiiuFolder,
                WiiuInfo(container = WiiuContainer.Folder, state = WiiuProbeState.Ready),
                null, "Not a WiiU title folder",
            ),
        )
    }

    @Test
    fun wiiuFailureTextDerivation() {
        assertEquals(
            WiiuFailureText.DiscCorrupt,
            wiiuFailureTextOf(WiiuFailureKind.Disc, WiiuProbeFailure.Corrupt, null),
        )
        assertEquals(
            WiiuFailureText.FolderCorrupt,
            wiiuFailureTextOf(WiiuFailureKind.Folder, WiiuProbeFailure.Corrupt, null),
        )
        assertEquals(
            WiiuFailureText.DiscProbeFailed,
            wiiuFailureTextOf(WiiuFailureKind.Disc, WiiuProbeFailure.Engine, null),
        )
        assertEquals(
            WiiuFailureText.FolderProbeFailed,
            wiiuFailureTextOf(WiiuFailureKind.Folder, WiiuProbeFailure.Engine, null),
        )
        assertEquals(
            WiiuFailureText.NotSupported,
            wiiuFailureTextOf(WiiuFailureKind.Disc, WiiuProbeFailure.NotDisc, null),
        )
        assertEquals(
            WiiuFailureText.FolderMessage,
            wiiuFailureTextOf(
                WiiuFailureKind.Folder, null, "Not a WiiU title folder",
            ),
        )
        assertEquals(null, wiiuFailureTextOf(null, null, null))
        assertEquals(
            null,
            wiiuFailureTextOf(null, WiiuProbeFailure.Corrupt, null),
        )
    }

    @Test
    fun wiiuKeyIndependentSettlesSkipReprobe() {
        val installed = WiiuInfo(
            container = WiiuContainer.Folder, state = WiiuProbeState.Ready,
        )
        assertTrue(
            wiiuSettleKeyIndependent(
                InputMode.WiiuFolder, installed, null, null,
                WiiuFolderKind.Installed,
            ),
        )
        assertTrue(
            wiiuSettleKeyIndependent(
                InputMode.WiiuFolder, null, WiiuProbeFailure.Engine, null,
                WiiuFolderKind.Installed,
            ),
        )
        assertTrue(
            wiiuSettleKeyIndependent(
                InputMode.SingleFile, null, WiiuProbeFailure.NotDisc, null, null,
            ),
        )
        assertTrue(
            wiiuSettleKeyIndependent(
                InputMode.WiiuFolder, null, WiiuProbeFailure.Corrupt, null,
                WiiuFolderKind.Nus,
            ),
        )
        assertTrue(
            wiiuSettleKeyIndependent(
                InputMode.WiiuFolder, null, null, "Not a WiiU title folder", null,
            ),
        )
        val noKey = WiiuInfo(
            container = WiiuContainer.Wud, state = WiiuProbeState.NoDiscKey,
        )
        assertFalse(
            wiiuSettleKeyIndependent(
                InputMode.SingleFile, noKey, null, null, null,
            ),
        )
        assertFalse(
            wiiuSettleKeyIndependent(
                InputMode.SingleFile, null, WiiuProbeFailure.Engine, null, null,
            ),
        )
        assertFalse(
            wiiuSettleKeyIndependent(
                InputMode.WiiuFolder, null, null, null, WiiuFolderKind.Nus,
            ),
        )
        assertFalse(
            wiiuSettleKeyIndependent(
                InputMode.SingleFile, null, null, null, null,
            ),
        )
    }

    @Test
    fun wiiuTemplateNaming() {
        assertEquals(
            "Mario Kart 8-decrypted.wua",
            applyTemplate("{name}-decrypted", "Mario Kart 8", WiiuOp.Wua),
        )
        assertEquals(
            "WUP-P-ARPP.wud",
            applyTemplate("{name}", "WUP-P-ARPP", WiiuOp.Wud),
        )
        assertEquals(
            "Game.wux",
            applyTemplate("{name}.wux", "Game", WiiuOp.Wux),
        )
    }
}
