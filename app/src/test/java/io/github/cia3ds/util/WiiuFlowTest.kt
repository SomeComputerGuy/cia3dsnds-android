package io.github.cia3ds.util

import io.github.cia3ds.jni.WiiuOp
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
