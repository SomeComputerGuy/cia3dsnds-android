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
        // WUA: the data padded to whole 64 KiB blocks (each block
        // stores at most its input size), plus one 40-byte offset
        // record, the 144-byte footer and at most 7 bytes of
        // alignment padding: 65536 + 40 + 144 + 7.
        assertEquals(65727L, wiiuSpaceDestBytes(WiiuOp.Wua, 1000L, 25_000L))
        // The stated per-file allowance (273 bytes) rides on top.
        assertEquals(
            65727L + 2 * 273L,
            wiiuSpaceDestBytes(WiiuOp.Wua, 1000L, 25_000L, fileCount = 2),
        )
        // An installed title folder's few thousand files: the
        // allowance the run-time build's enumerated fileCount
        // charges (see WiiuFolderPrep.Title.fileCount).
        assertEquals(
            65727L + 3000 * 273L,
            wiiuSpaceDestBytes(WiiuOp.Wua, 1000L, 25_000L, fileCount = 3000),
        )
        assertEquals(0L, wiiuSpaceDestBytes(WiiuOp.Wua, 0L, 25_000L))
        // WUX: header+index aligned up to the 0x8000 sector array
        // start, plus one full sector per disc sector (every
        // sector unique): align_up(0x20 + 4, 0x8000) + 0x8000 for a
        // one-sector image, whatever the picked file's own size.
        assertEquals(65536L, wiiuSpaceDestBytes(WiiuOp.Wux, 1000L, 25_000L))
        assertEquals(98304L, wiiuSpaceDestBytes(WiiuOp.Wux, 1000L, 32769L))
        // WUD: exactly the uncompressed image size.
        assertEquals(25_000L, wiiuSpaceDestBytes(WiiuOp.Wud, 1000L, 25_000L))
    }

    @Test
    fun wiiuProbeInputRouting() {
        // A disc image by name, and a folder input (which never
        // has a single-file name) both route to the Wii U probe;
        // anything else takes the sniff.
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
        // Same candidates again (a match recording changed no
        // key or title ID): the same fingerprint.
        assertEquals(hash, wiiuCandidatesFingerprint(keys.toList(), tids.copyOf()))
        // A key added, deleted or re-titled moves it.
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
        // A real estimate charges itself at both space checks.
        assertEquals(1010L, wiiuChargedDestBytes(1010L, 25_000L))
        // A zero estimate means unknown: charge the input size, the
        // fallback both layers share (never a silent zero charge).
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
        // An unrecognized key source is None, never a Common match.
        assertEquals(WiiuKeySource.None, info.titles[0].keySource)

        val notWiiu = WiiuInfo.fromNative("state=notwiiu")
        assertEquals(WiiuContainer.Unknown, notWiiu?.container)
        assertEquals(WiiuProbeState.NotWiiu, notWiiu?.state)
        assertFalse(notWiiu!!.isWiiu)

        // No state line at all: no info, as before.
        assertEquals(null, WiiuInfo.fromNative("container=wud"))
    }

    @Test
    fun wiiuFailureKindDerivation() {
        val disc = "game.wud"
        // A failed disc probe is the Disc kind; a failed or
        // no-title folder settle is the Folder kind.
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
                InputMode.WiiuFolder, null, null, null, "Not a Wii U title folder",
            ),
        )
        // Settled, pending and non-Wii U inputs derive nothing.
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
        // NotDisc always marks; a folder that settled as no title
        // (its folderError is set) marks; a pending folder or disc
        // (no failure, no folder error yet) never marks -- still
        // probing is not settled-not-a-title; an unreadable/
        // corrupt disc or folder and a settled info do not.
        assertTrue(
            wiiuUnsupportedMarkOf(
                InputMode.SingleFile, null, WiiuProbeFailure.NotDisc, null,
            ),
        )
        assertTrue(
            wiiuUnsupportedMarkOf(
                InputMode.WiiuFolder, null, null, "Not a Wii U title folder",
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
                null, "Not a Wii U title folder",
            ),
        )
    }

    @Test
    fun wiiuFailureTextDerivation() {
        // One mapping for card and pill: a corrupt settle keeps its
        // own line per input kind, an unreadable settle keeps its
        // own, NotDisc is the unsupported line, and a folder's own
        // settle message wins over the probe failure kinds.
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
                WiiuFailureKind.Folder, null, "Not a Wii U title folder",
            ),
        )
        // Pending and settled inputs derive no failure line.
        assertEquals(null, wiiuFailureTextOf(null, null, null))
        assertEquals(
            null,
            wiiuFailureTextOf(null, WiiuProbeFailure.Corrupt, null),
        )
    }

    @Test
    fun wiiuSpaceGateHonoursLowSpaceContinue() {
        val low = SpaceCheckResult.Low(available = 10L, needed = 100L)
        // A low-space Continue already warned at the UI preflight:
        // the service gate must not refuse the same job again.
        assertEquals(null, wiiuSpaceRefusal(true, low))
        assertEquals(low, wiiuSpaceRefusal(false, low))
        // Ok and Unknown never refuse, Continue or not.
        val ok = SpaceCheckResult.Ok(available = 100L, needed = 10L)
        assertEquals(null, wiiuSpaceRefusal(false, ok))
        assertEquals(null, wiiuSpaceRefusal(true, ok))
        assertEquals(null, wiiuSpaceRefusal(false, SpaceCheckResult.Unknown))
    }

    @Test
    fun wiiuKeyIndependentSettlesSkipReprobe() {
        val installed = WiiuInfo(
            container = WiiuContainer.Folder, state = WiiuProbeState.Ready,
        )
        // A settled installed folder needs no keys.
        assertTrue(
            wiiuSettleKeyIndependent(
                InputMode.WiiuFolder, installed, null, null,
                WiiuFolderKind.Installed,
            ),
        )
        // An installed folder still pending or failed: its kind
        // is known and it needs no keys either way.
        assertTrue(
            wiiuSettleKeyIndependent(
                InputMode.WiiuFolder, null, WiiuProbeFailure.Engine, null,
                WiiuFolderKind.Installed,
            ),
        )
        // Structural verdicts no key change can alter.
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
        // A folder that settled as no title.
        assertTrue(
            wiiuSettleKeyIndependent(
                InputMode.WiiuFolder, null, null, "Not a Wii U title folder", null,
            ),
        )
        // Key-dependent settles still re-probe: a disc awaiting
        // keys, an engine failure, a NUS folder awaiting a title
        // key, a pending probe with no settle yet.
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
