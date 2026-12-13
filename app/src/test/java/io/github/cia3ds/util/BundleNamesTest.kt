// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BundleNamesTest {

    private fun utf8(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)

    @Test
    fun plainEntryName() {
        val taken = mutableSetOf<String>()
        assertEquals(
            "00040000000EDF00 - Super Smash Bros. for Nintendo 3DS.cci",
            bundleEntryName(
                "00040000000edf00",
                "Super Smash Bros. for Nintendo 3DS",
                "cci",
                taken,
            ),
        )
    }

    @Test
    fun entryNameSanitisesTitleChars() {
        val taken = mutableSetOf<String>()
        val dirty = "A/B\\C:D*E?F\"G<H>I|J\u0001\u007FK"
        assertEquals(
            "00040000000EDF00 - A_B_C_D_E_F_G_H_I_J__K.cci",
            bundleEntryName("00040000000EDF00", dirty, "cci", taken),
        )
        assertEquals(
            "A_B_C_D_E_F_G_H_I_J__K",
            sanitiseTitleForEntry(dirty),
        )
    }

    @Test
    fun emptyTitleIsTidOnly() {
        val taken = mutableSetOf<String>()
        assertEquals(
            "0004000E00126300.cia",
            bundleEntryName("0004000e00126300", null, "cia", taken),
        )
        assertEquals(
            "0004000E00126300.cia",
            bundleEntryName("0004000E00126300", "", "cia", mutableSetOf()),
        )
    }

    @Test
    fun longMultibyteTitleTruncatesOnBoundary() {
        val taken = mutableSetOf<String>()
        val name = bundleEntryName(
            "00040000000EDF00", "é".repeat(100), "cci", taken,
        )
        assertTrue(utf8(name).size <= 99)
        assertEquals(
            "00040000000EDF00 - ${"é".repeat(35)}.cci",
            name,
        )
        assertEquals(name, String(utf8(name), Charsets.UTF_8))
    }

    @Test
    fun duplicateEntryNamesGetSuffixes() {
        val taken = mutableSetOf<String>()
        val first = bundleEntryName(
            "00040000000EDF00", "Game", "cci", taken,
        )
        val second = bundleEntryName(
            "00040000000EDF00", "Game", "cci", taken,
        )
        val third = bundleEntryName(
            "00040000000EDF00", "Game", "cci", taken,
        )
        assertEquals("00040000000EDF00 - Game.cci", first)
        assertEquals("00040000000EDF00 - Game (1).cci", second)
        assertEquals("00040000000EDF00 - Game (2).cci", third)
    }

    @Test
    fun unpackNameSanitisesAndStripsLeadingDots() {
        assertEquals("a_b_c.cci", sanitiseUnpackFileName("a/b\\c.cci"))
        assertEquals("…_evil.cci", sanitiseUnpackFileName("…/evil.cci"))
        assertEquals("hidden.cci", sanitiseUnpackFileName("...hidden.cci"))
        assertEquals("file", sanitiseUnpackFileName(".."))
        assertEquals("file", sanitiseUnpackFileName(""))
        assertEquals("normal.cci", sanitiseUnpackFileName("normal.cci"))
        assertEquals("metadata", sanitiseUnpackFileName("metadata"))
    }

    @Test
    fun suggestedBundleName() {
        assertEquals("My Game.bcci", suggestedBundleFileName("My Game", "bcci"))
        assertEquals("A_B.bcci", suggestedBundleFileName("A/B", "BCCI"))
        assertEquals("bundle.bcci", suggestedBundleFileName(" .. ", "bcci"))
        assertEquals("bundle.bcxi", suggestedBundleFileName("", "bcxi"))
        assertEquals(
            "a".repeat(250) + ".bcci",
            suggestedBundleFileName("a".repeat(300), "bcci"),
        )
    }

    @Test
    fun metadataBlobGoldenVector() {
        val blob = buildBundleMetadata(
            mainTitleIdHex = "00040000000EDF00",
            mainSize = 123456789L,
            mainRawVersion = 42,
            mainEntryName = "00040000000EDF00 - Game.cci",
            bundler = "CIA/NDS Decryptor 9.9",
            dateUtc = "2026-12-11T00:00:00Z",
        )
        val goldenHex = "0101091800" +
            "7469746c65696e666f" +
            "00df0e0000000400" +
            "15cd5b0700000000" +
            "2a00000000000000" +
            "01081b00" +
            "6d61696e66696c65" +
            "30303034303030303030304544463030202d2047616d652e636369" +
            "01071500" +
            "62756e646c6572" +
            "4349412f4e445320446563727970746f7220392e39" +
            "01041400" +
            "64617465" +
            "323032362d31322d31315430303a30303a30305a" +
            "00000000"
        assertEquals(141, blob.size)
        assertEquals(
            goldenHex,
            blob.joinToString("") { "%02x".format(it.toInt() and 0xFF) },
        )
    }
}
