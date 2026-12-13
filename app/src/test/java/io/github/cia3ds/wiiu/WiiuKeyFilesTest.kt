package io.github.cia3ds.wiiu

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.GZIPOutputStream

// readKeyFiles' content dispatch (the gzip package-vs-text decision
// and the JSON-to-text fallback included), over plain streams: the
// reader takes (name, opener) sources, so no content resolver is
// involved. The vault pieces it dispatches to are covered by
// WiiuVaultTest; these tests pin which piece each file shape
// reaches, and that a batch stores nothing when one file fails.
class WiiuKeyFilesTest {

    private val keyOne = "000102030405060708090a0b0c0d0e0f"
    private val keyTwo = "101112131415161718191a1b1c1d1e1f"
    private val tid = "0005000010101c00"

    private val noTickets: (ByteArray, ByteArray) -> ByteArray? =
        { _, _ -> null }

    private fun source(name: String, bytes: ByteArray): Pair<String, () -> InputStream?> =
        name to { ByteArrayInputStream(bytes) }

    private fun success(read: KeyFilesRead): KeyFilesRead.Success {
        assertTrue(read is KeyFilesRead.Success)
        return read as KeyFilesRead.Success
    }

    // Minimal tar writer (same layout WiiuVaultTest builds):
    // 512-byte headers with a valid ustar checksum, zero padding,
    // and the two zero blocks that end an archive.
    private fun tarHeader(name: String, size: Int): ByteArray {
        val header = ByteArray(512)
        name.toByteArray(Charsets.UTF_8)
            .copyInto(header, 0, 0, minOf(100, name.length))
        fun octal(value: Int, offset: Int, length: Int) {
            "%0${length - 1}o".format(value).toByteArray(Charsets.US_ASCII)
                .copyInto(header, offset, 0, length - 1)
        }
        octal(420, 100, 8)
        octal(size, 124, 12)
        header[156] = '0'.code.toByte()
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        var sum = 0
        for (b in header) sum += b.toInt() and 0xFF
        "%06o\u0000 ".format(sum).toByteArray(Charsets.US_ASCII)
            .copyInto(header, 148)
        return header
    }

    private fun tarOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, data) in entries) {
            out.write(tarHeader(name, data.size))
            out.write(data)
            out.write(ByteArray((512 - data.size % 512) % 512))
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private fun jsonBytes(): ByteArray =
        """[{"titleID":"$tid","titleKey":"$keyOne","name":"Game","region":"USA"}]"""
            .toByteArray(Charsets.UTF_8)

    @Test
    fun plainTarPackageDispatchesToTheVault() = runBlocking {
        val tar = tarOf("host/json" to jsonBytes(), "host/index.html" to ByteArray(3))
        val result = success(readKeyFiles(listOf(source("pkg.tar", tar)), noTickets))
        assertEquals(listOf(keyOne), result.items.map { it.parsed.key })
        assertEquals(listOf("pkg.tar"), result.items.map { it.source })
        assertEquals(1, result.ignoredEntries)
    }

    @Test
    fun gzipTarPackageDispatchesToTheVault() = runBlocking {
        val tar = tarOf("host/json" to jsonBytes())
        val result = success(
            readKeyFiles(listOf(source("pkg.tar.gz", gzip(tar))), noTickets),
        )
        assertEquals(listOf(keyOne), result.items.map { it.parsed.key })
        assertEquals(0, result.ignoredEntries)
    }

    @Test
    fun gzippedTextFallsBackToTextKeys() = runBlocking {
        val text = gzip("$keyOne # Game One\n$keyTwo # Game Two\n".toByteArray(Charsets.UTF_8))
        val result = success(readKeyFiles(listOf(source("keys.txt.gz", text)), noTickets))
        assertEquals(listOf(keyOne, keyTwo), result.items.map { it.parsed.key })
        assertEquals(0, result.ignoredLines)
    }

    @Test
    fun looseJsonDispatchesToTheVault() = runBlocking {
        val result = success(readKeyFiles(listOf(source("json", jsonBytes())), noTickets))
        assertEquals(listOf(keyOne), result.items.map { it.parsed.key })
        assertEquals(tid, result.items.single().parsed.titleId)
    }

    @Test
    fun jsonThatDoesNotParseFallsBackToTextKeys() = runBlocking {
        // Sniffs as JSON ('[' then '{') but is not one: the text
        // parser takes the same bytes instead of failing the batch.
        val bytes = "[{ $keyOne\n".toByteArray(Charsets.UTF_8)
        val result = success(readKeyFiles(listOf(source("odd", bytes)), noTickets))
        assertEquals(listOf(keyOne), result.items.map { it.parsed.key })
    }

    @Test
    fun textKeyFileDispatchesToTheTextParser() = runBlocking {
        val bytes = "$keyOne Game One\nnot a key line\n".toByteArray(Charsets.UTF_8)
        val result = success(readKeyFiles(listOf(source("keys.txt", bytes)), noTickets))
        assertEquals(listOf(keyOne), result.items.map { it.parsed.key })
        assertEquals(1, result.ignoredLines)
    }

    @Test
    fun binarySixteenByteFileIsOneKey() = runBlocking {
        val bytes = ByteArray(16) { (it * 37 + 1).toByte() }
        val result = success(readKeyFiles(listOf(source("game.key", bytes)), noTickets))
        val parsed = result.items.single().parsed
        assertEquals(bytes.toHex(), parsed.key)
        assertEquals("game.key", parsed.label)
    }

    @Test
    fun binarySixteenByteFileStartingWithGzipMagicIsOneKey() = runBlocking {
        // A 16-byte binary key whose bytes start 1f 8b must stay one
        // key: no valid gzip member is that short.
        val bytes = ByteArray(16) { (it * 37 + 1).toByte() }
        bytes[0] = 0x1f
        bytes[1] = 0x8b.toByte()
        val result = success(readKeyFiles(listOf(source("game.key", bytes)), noTickets))
        assertEquals(bytes.toHex(), result.items.single().parsed.key)
    }

    @Test
    fun truncatedGzippedTextIsCorruptNotReadFailed() = runBlocking {
        // Decompressed text past the 512-byte peek, compressed
        // stream cut short: corruption surfacing in the text read
        // is Corrupt, like everywhere else in the gzip path.
        val text = buildString {
            var state = 123456789
            repeat(400) {
                state = state * 1103515245 + 12345
                append("%08x\n".format(state and 0x7FFFFFFF))
            }
            append(keyOne).append('\n')
        }.toByteArray(Charsets.UTF_8)
        val compressed = gzip(text)
        val truncated = compressed.copyOf(compressed.size * 3 / 5)
        val read = readKeyFiles(listOf(source("keys.txt.gz", truncated)), noTickets)
        assertEquals(KeyFilesRead.Corrupt, read)
    }

    @Test
    fun openerFailureIsReadFailed() = runBlocking {
        val missing = readKeyFiles(listOf("gone" to { null }), noTickets)
        assertEquals(KeyFilesRead.ReadFailed, missing)
        val throwing = readKeyFiles(
            listOf("gone" to { throw IllegalStateException("no stream") }),
            noTickets,
        )
        assertEquals(KeyFilesRead.ReadFailed, throwing)
    }

    @Test
    fun textTooLargeStopsTheBatch() = runBlocking {
        val big = ByteArray(1024 * 1024 + 1) { 'a'.code.toByte() }
        val read = readKeyFiles(listOf(source("big.txt", big)), noTickets)
        assertEquals(KeyFilesRead.TextTooLarge, read)
    }

    @Test
    fun oneBadFileStopsTheWholeBatch() = runBlocking {
        // Good text, then garbage behind a gzip magic: the batch
        // fails as corrupt and stores nothing (no Success at all).
        val good = "$keyOne\n".toByteArray(Charsets.UTF_8)
        val bad = byteArrayOf(0x1f, 0x8b.toByte()) + ByteArray(100) { 0x61 }
        val read = readKeyFiles(
            listOf(source("good.txt", good), source("bad.gz", bad)),
            noTickets,
        )
        assertEquals(KeyFilesRead.Corrupt, read)
    }
}
