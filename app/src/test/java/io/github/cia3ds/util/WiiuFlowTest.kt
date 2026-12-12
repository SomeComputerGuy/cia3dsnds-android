package io.github.cia3ds.util

import io.github.cia3ds.jni.WiiuContainer
import io.github.cia3ds.jni.WiiuInfo
import io.github.cia3ds.jni.WiiuKeySource
import io.github.cia3ds.jni.WiiuOp
import io.github.cia3ds.jni.WiiuProbeState
import io.github.cia3ds.prefs.applyTemplate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(listOf(3), split.skippedZipIndices)
        assertEquals(listOf(4), split.skippedUnsupportedIndices)
    }

    @Test
    fun wiiuSpaceChargeIsDestinationOnly() {
        // WUA: the GM data bytes plus 1% archive metadata.
        assertEquals(1010L, wiiuSpaceDestBytes(WiiuOp.Wua, 1000L, 25_000L))
        assertEquals(0L, wiiuSpaceDestBytes(WiiuOp.Wua, 0L, 25_000L))
        // WUX/WUD: the uncompressed image size, whatever the
        // picked file's own (compressed) size is.
        assertEquals(25_000L, wiiuSpaceDestBytes(WiiuOp.Wux, 1000L, 25_000L))
        assertEquals(25_000L, wiiuSpaceDestBytes(WiiuOp.Wud, 1000L, 25_000L))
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
