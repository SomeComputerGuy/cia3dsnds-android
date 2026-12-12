// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import org.junit.Assert.assertArrayEquals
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
        // "é" is 2 UTF-8 bytes; the budget for a .cci name is
        // 71 bytes, so 35 fit (70 bytes) and the 36th would be
        // cut mid-character if it were kept.
        val taken = mutableSetOf<String>()
        val name = bundleEntryName(
            "00040000000EDF00", "é".repeat(100), "cci", taken,
        )
        assertTrue(utf8(name).size <= 99)
        assertEquals(
            "00040000000EDF00 - ${"é".repeat(35)}.cci",
            name,
        )
        // The result is valid UTF-8 (a round-trip is identity).
        assertEquals(name, String(utf8(name), Charsets.UTF_8))
    }

    @Test
    fun threeByteTitleTruncatesOnBoundary() {
        // A CJK character is 3 UTF-8 bytes; 23 fit the 71-byte
        // budget (69 bytes) and the 24th would be cut mid-
        // character if kept. The fitted name is exactly
        // 19 (prefix) + 69 (title) + 4 (".cci") = 92 bytes.
        val taken = mutableSetOf<String>()
        val name = bundleEntryName(
            "00040000000EDF00", "あ".repeat(60), "cci", taken,
        )
        assertTrue(utf8(name).size <= 99)
        assertEquals(92, utf8(name).size)
        assertEquals(
            "00040000000EDF00 - ${"あ".repeat(23)}.cci",
            name,
        )
        assertEquals(name, String(utf8(name), Charsets.UTF_8))
    }

    @Test
    fun fourByteTitleTruncatesOnBoundary() {
        // U+1F3AE is 4 UTF-8 bytes; 17 fit the 71-byte budget.
        val taken = mutableSetOf<String>()
        val name = bundleEntryName(
            "00040000000EDF00", "🎮".repeat(40), "cia", taken,
        )
        assertTrue(utf8(name).size <= 99)
        assertEquals(
            "00040000000EDF00 - ${"🎮".repeat(17)}.cia",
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
    fun longNameWithDuplicateSuffixStaysWithin99() {
        val taken = mutableSetOf<String>()
        bundleEntryName("00040000000EDF00", "é".repeat(100), "cci", taken)
        val dup = bundleEntryName(
            "00040000000EDF00", "é".repeat(100), "cci", taken,
        )
        assertTrue(utf8(dup).size <= 99)
        assertTrue(dup.endsWith(" (1).cci"))
    }

    @Test
    fun threeDigitDuplicateSuffixStillFits99() {
        // The base budget holds back 5 bytes, which " (1)".." (99)"
        // fit -- but " (100)" is 6 bytes: the loop must shave the
        // title by that byte instead of writing a 100-byte name
        // the writer refuses.
        val taken = mutableSetOf<String>()
        val names = (1..102).map {
            bundleEntryName("00040000000EDF00", "A".repeat(100), "cci", taken)
        }
        names.forEach { assertTrue(utf8(it).size <= 99) }
        assertEquals("00040000000EDF00 - ${"A".repeat(71)}.cci", names[0])
        assertEquals("00040000000EDF00 - ${"A".repeat(71)} (10).cci", names[10])
        assertEquals("00040000000EDF00 - ${"A".repeat(70)} (100).cci", names[100])
        assertEquals("00040000000EDF00 - ${"A".repeat(70)} (101).cci", names[101])
        assertEquals(102, names.toSet().size)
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
        // The whole suggestion fits 255 UTF-8 bytes, extension
        // included, cutting only the stem on a character boundary.
        assertEquals(
            "a".repeat(250) + ".bcci",
            suggestedBundleFileName("a".repeat(300), "bcci"),
        )
        assertEquals(
            "é".repeat(125) + ".bcci",
            suggestedBundleFileName("é".repeat(200), "bcci"),
        )
    }

    @Test
    fun metadataBlobGoldenVector() {
        // The exact bytes the host twin of this builder produces
        // (pack-native's bundle_driver metablob command, same
        // inputs): the Kotlin blob must equal them byte for byte.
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

    @Test
    fun metadataBlobParsesBack() {
        val blob = buildBundleMetadata(
            mainTitleIdHex = "0004000e00126300",
            mainSize = 987654321L,
            mainRawVersion = 7,
            mainEntryName = "0004000E00126300 - Game.cia",
            bundler = "CIA/NDS Decryptor 1.0",
            dateUtc = "2026-01-02T03:04:05Z",
        )
        assertEquals(0x01, blob[0].toInt() and 0xFF)
        var pos = 1
        val names = mutableListOf<String>()
        var titleInfo: ByteArray? = null
        while (pos + 4 <= blob.size &&
            !(blob[pos].toInt() == 0 && blob[pos + 1].toInt() == 0 &&
                blob[pos + 2].toInt() == 0 && blob[pos + 3].toInt() == 0)
        ) {
            assertEquals(0x01, blob[pos].toInt() and 0xFF)
            val nameLen = blob[pos + 1].toInt() and 0xFF
            val dataLen = (blob[pos + 2].toInt() and 0xFF) or
                ((blob[pos + 3].toInt() and 0xFF) shl 8)
            val name = String(blob, pos + 4, nameLen, Charsets.UTF_8)
            names += name
            if (name == "titleinfo") {
                titleInfo = blob.copyOfRange(
                    pos + 4 + nameLen, pos + 4 + nameLen + dataLen,
                )
            }
            pos += 4 + nameLen + dataLen
        }
        assertEquals(
            listOf("titleinfo", "mainfile", "bundler", "date"),
            names,
        )
        assertEquals(blob.size, pos + 4)
        val info = titleInfo!!
        assertEquals(24, info.size)
        fun u64le(at: Int): Long {
            var v = 0L
            for (i in 0 until 8) {
                v = v or ((info[at + i].toLong() and 0xFF) shl (8 * i))
            }
            return v
        }
        assertEquals(0x0004000E00126300L, u64le(0))
        assertEquals(987654321L, u64le(8))
        assertEquals(7, (info[16].toInt() and 0xFF) or ((info[17].toInt() and 0xFF) shl 8))
        assertArrayEquals(ByteArray(4), info.copyOfRange(20, 24))
    }
}
