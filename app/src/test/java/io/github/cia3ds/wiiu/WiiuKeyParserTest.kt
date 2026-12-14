package io.github.cia3ds.wiiu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WiiuKeyParserTest {

    private val keyA = "00112233445566778899aabbccddeeff"
    private val keyB = "ffeeddccbbaa99887766554433221100"
    private val keyC = "0123456789abcdef0123456789abcdef"

    @Test
    fun plainKeyPerLine() {
        val result = WiiuKeyParser.parseText(keyA)
        assertEquals(listOf(keyA), result.keys.map { it.key })
        assertEquals("", result.keys[0].label)
        assertEquals(0, result.ignoredLines)
    }

    @Test
    fun keysAreNormalisedToLowercase() {
        val result = WiiuKeyParser.parseText(keyA.uppercase())
        assertEquals(keyA, result.keys[0].key)
    }

    @Test
    fun hashCommentBecomesLabel() {
        val result = WiiuKeyParser.parseText("$keyA # Mario Kart 8")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("Mario Kart 8", result.keys[0].label)
    }

    @Test
    fun semicolonCommentBecomesLabel() {
        val result = WiiuKeyParser.parseText("$keyA ; some game")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("some game", result.keys[0].label)
    }

    @Test
    fun titleIdAndNameLine() {
        val result = WiiuKeyParser.parseText("0005000010101C00 $keyA Mario Kart 8")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("0005000010101c00", result.keys[0].titleId)
        assertEquals("Mario Kart 8", result.keys[0].label)
    }

    @Test
    fun tabTitleIdAndKeyWithHashCommentNoSpace() {
        val result = WiiuKeyParser.parseText("0005000010101C00\t$keyA#Mario Kart 8")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("0005000010101c00", result.keys[0].titleId)
        assertEquals("Mario Kart 8", result.keys[0].label)
        assertEquals(0, result.ignoredLines)
    }

    @Test
    fun leadingSpaceKeyOnlyLine() {
        val result = WiiuKeyParser.parseText(" $keyA # Mario Kart 8")
        assertEquals(keyA, result.keys[0].key)
        assertNull(result.keys[0].titleId)
        assertEquals("Mario Kart 8", result.keys[0].label)
        assertEquals(0, result.ignoredLines)
    }

    @Test
    fun spaceSeparatedTitleIdLine() {
        val result = WiiuKeyParser.parseText("0005000010101C00 $keyA # Mario Kart 8")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("0005000010101c00", result.keys[0].titleId)
        assertEquals("Mario Kart 8", result.keys[0].label)
        assertEquals(0, result.ignoredLines)
    }

    @Test
    fun productCodeLine() {
        val result = WiiuKeyParser.parseText("WUP-P-ARPP $keyB")
        assertEquals(keyB, result.keys[0].key)
        assertEquals("WUP-P-ARPP", result.keys[0].productCode)
        assertEquals("", result.keys[0].label)
    }

    @Test
    fun nameEqualsKeyLine() {
        val result = WiiuKeyParser.parseText("My Game = $keyC")
        assertEquals(keyC, result.keys[0].key)
        assertEquals("My Game", result.keys[0].label)
    }

    @Test
    fun csvLine() {
        val result = WiiuKeyParser.parseText("0005000010101C00,$keyA,Mario Kart 8")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("0005000010101c00", result.keys[0].titleId)
        assertEquals("Mario Kart 8", result.keys[0].label)
    }

    @Test
    fun tabSeparatedLine() {
        val result = WiiuKeyParser.parseText("0005000010101C00\t$keyA\tMario Kart 8")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("Mario Kart 8", result.keys[0].label)
    }

    @Test
    fun colonAndPipeSeparators() {
        val colon = WiiuKeyParser.parseText("name: $keyA")
        assertEquals(keyA, colon.keys[0].key)
        assertEquals("name", colon.keys[0].label)
        val pipe = WiiuKeyParser.parseText("$keyA | Mario Kart 8")
        assertEquals(keyA, pipe.keys[0].key)
        assertEquals("Mario Kart 8", pipe.keys[0].label)
    }

    @Test
    fun leftoverWordsAndCommentBothFormLabel() {
        val result = WiiuKeyParser.parseText("Big Game $keyA # Wii U")
        assertEquals("Big Game Wii U", result.keys[0].label)
    }

    @Test
    fun cemuSpacedKey() {
        val spaced = keyA.chunked(4).joinToString(" ")
        val result = WiiuKeyParser.parseText(spaced)
        assertEquals(listOf(keyA), result.keys.map { it.key })
        assertEquals(0, result.ignoredLines)
    }

    @Test
    fun cemuHyphenatedAndUnderscoredKey() {
        val hyphenated = keyA.chunked(4).joinToString("-")
        assertEquals(keyA, WiiuKeyParser.parseText(hyphenated).keys[0].key)
        val underscored = keyA.chunked(8).joinToString("_")
        assertEquals(keyA, WiiuKeyParser.parseText(underscored).keys[0].key)
    }

    @Test
    fun spacedKeyWithTitleIdAndName() {
        val spaced = keyA.chunked(4).joinToString(" ")
        val result = WiiuKeyParser.parseText("$spaced 0005000010101C00 Mario Kart 8")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("0005000010101c00", result.keys[0].titleId)
        assertEquals("Mario Kart 8", result.keys[0].label)
    }

    @Test
    fun hyphenatedKeyWithProductCode() {
        val hyphenated = keyA.chunked(4).joinToString("-")
        val result = WiiuKeyParser.parseText("WUP-P-ARPP $hyphenated")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("WUP-P-ARPP", result.keys[0].productCode)
        assertEquals("", result.keys[0].label)
    }

    @Test
    fun titleIdOnlyLineIsIgnored() {
        val result = WiiuKeyParser.parseText("0005000010101C00")
        assertTrue(result.keys.isEmpty())
        assertEquals(1, result.ignoredLines)
    }

    @Test
    fun junkLinesAreCountedNotReturned() {
        val text = listOf(
            "not a key at all",
            keyA.substring(0, 31),
            keyA + "0",
            "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz",
            keyB,
        ).joinToString("\n")
        val result = WiiuKeyParser.parseText(text)
        assertEquals(listOf(keyB), result.keys.map { it.key })
        assertEquals(4, result.ignoredLines)
    }

    @Test
    fun blankAndCommentOnlyLinesAreNotIgnored() {
        val text = "# Cemu keys.txt\n\n   \n# another comment\n$keyA\n"
        val result = WiiuKeyParser.parseText(text)
        assertEquals(listOf(keyA), result.keys.map { it.key })
        assertEquals(0, result.ignoredLines)
    }

    @Test
    fun crlfLineEndings() {
        val result = WiiuKeyParser.parseText("$keyA # Game\r\n$keyB\r\n")
        assertEquals(listOf(keyA, keyB), result.keys.map { it.key })
        assertEquals("Game", result.keys[0].label)
    }

    @Test
    fun secondKeyTokenIsNotLabelText() {
        val result = WiiuKeyParser.parseText("$keyA $keyB Game")
        assertEquals(keyA, result.keys[0].key)
        assertEquals("Game", result.keys[0].label)
    }

    @Test
    fun titleIdAndProductAbsentWhenNotPresent() {
        val parsed = WiiuKeyParser.parseText(keyA).keys[0]
        assertNull(parsed.titleId)
        assertNull(parsed.productCode)
    }

    @Test
    fun binarySixteenByteFileIsOneKeyLabelledWithFileName() {
        val bytes = ByteArray(16) { it.toByte() }
        val result = WiiuKeyParser.parseFile(bytes, "game.key")
        assertEquals(1, result.keys.size)
        assertEquals("000102030405060708090a0b0c0d0e0f", result.keys[0].key)
        assertEquals("game.key", result.keys[0].label)
    }

    @Test
    fun binary1024ByteFileIsNotAKeyFile() {
        val result = WiiuKeyParser.parseFile(ByteArray(1024), "dump.bin")
        assertEquals(emptyList<ParsedKey>(), result.keys)
    }

    @Test
    fun textFileOf1024BytesParsesAsText() {
        val head = "$keyA # Game A\n"
        val padding = "# pad\n".repeat(200)
        val text = (head + padding).take(1024)
        assertEquals(1024, text.toByteArray(Charsets.UTF_8).size)
        val result = WiiuKeyParser.parseFile(text.toByteArray(Charsets.UTF_8), "keys.txt")
        assertEquals(listOf(keyA), result.keys.map { it.key })
    }

    @Test
    fun sixteenByteTextSnippetIsNotABinaryKey() {
        val result = WiiuKeyParser.parseFile("0123456789abcdef".toByteArray(Charsets.UTF_8), "snip.txt")
        assertEquals(emptyList<ParsedKey>(), result.keys)
        assertEquals(1, result.ignoredLines)
    }

    @Test
    fun parsedKeyToStringDoesNotPrintTheKey() {
        val parsed = WiiuKeyParser.parseText(keyA).keys[0]
        assertFalse(parsed.toString().contains(keyA))
    }

    @Test
    fun textFileGoesThroughTextParser() {
        val bytes = "$keyB # Disc B\njunk line\n".toByteArray(Charsets.UTF_8)
        val result = WiiuKeyParser.parseFile(bytes, "keys.txt")
        assertEquals(listOf(keyB), result.keys.map { it.key })
        assertEquals("Disc B", result.keys[0].label)
        assertEquals(1, result.ignoredLines)
    }

    @Test
    fun cemuSampleFile() {
        val text = buildString {
            append("# this file contains keys needed for decryption of disc file system data (WUD/WUX)\r\n")
            append("# 1 key per line, any text after a '#' character is considered a comment\r\n")
            append("$keyA # Mario Kart 8 (USA)\r\n")
            append("$keyB # Example Game\n")
        }
        val result = WiiuKeyParser.parseText(text)
        assertEquals(listOf(keyA, keyB), result.keys.map { it.key })
        assertEquals("Mario Kart 8 (USA)", result.keys[0].label)
        assertEquals(0, result.ignoredLines)
    }
}
