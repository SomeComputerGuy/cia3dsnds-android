package io.github.cia3ds.wiiu

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class WiiuVaultTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // Random test values, not real keys.
    private val random = Random(42)

    private fun randomBytes(count: Int): ByteArray =
        ByteArray(count).also { random.nextBytes(it) }

    private fun randomHexKey(): String = randomBytes(16).toHex()

    private val commonKey = randomBytes(16)

    // The test stand-in for the app's bundled-key unwrap: AES-128-CBC
    // under the random commonKey above (IV = title ID + zero bytes).
    private val unwrapTicketKey: (ByteArray, ByteArray) -> ByteArray? =
        { encrypted, titleId ->
            val iv = ByteArray(16)
            titleId.copyInto(iv)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(commonKey, "AES"), IvParameterSpec(iv))
            cipher.doFinal(encrypted)
        }
    private val jsonKeyOne = randomHexKey()
    private val jsonKeyTwo = randomHexKey()
    private val ticketKeyOne = randomHexKey()
    private val ticketKeyBig = randomHexKey()
    private val ticketKeyPersonalized = randomHexKey()
    private val ticketKeyLong = randomHexKey()

    private val tidOne = "0005000010101c00"
    private val tidTwo = "0005000010102d00"
    private val tidThree = "0005000010103e00"
    private val tidFive = "0005000010105a00"
    private val tidTicketOne = "0005000010101100"
    private val tidTicketBig = "0005000010102200"
    private val tidPersonalized = "0005000010103300"
    private val tidLong = "0005000010104400"

    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            hex.substring(2 * i, 2 * i + 2).toInt(16).toByte()
        }

    // One ticket carrying `titleKeyHex` encrypted under `common`,
    // padded (with any cert-chain bytes past the ticket) to `size`.
    private fun ticket(
        titleId: String,
        titleKeyHex: String,
        personalized: Boolean = false,
        size: Int = 848,
    ): ByteArray {
        val out = ByteArray(size)
        out[0] = 0x00
        out[1] = 0x01
        out[2] = 0x00
        out[3] = 0x04
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        val iv = ByteArray(16)
        hexBytes(titleId).copyInto(iv)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(commonKey, "AES"),
            IvParameterSpec(iv),
        )
        cipher.doFinal(hexBytes(titleKeyHex)).copyInto(out, TICKET_KEY_OFFSET)
        if (personalized) {
            out[TICKET_DEVICE_OFFSET] = 0x12
            out[TICKET_DEVICE_OFFSET + 1] = 0x34
        }
        hexBytes(titleId).copyInto(out, TICKET_TITLE_ID_OFFSET)
        return out
    }

    private fun tarHeader(
        name: String,
        size: Int,
        type: Char = '0',
        prefix: String = "",
    ): ByteArray {
        val header = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        nameBytes.copyInto(header, 0, 0, minOf(100, nameBytes.size))
        fun octal(value: Int, offset: Int, length: Int) {
            val digits = "%0${length - 1}o".format(value).toByteArray(Charsets.US_ASCII)
            digits.copyInto(header, offset, 0, digits.size)
        }
        octal(420, 100, 8) // 0644
        octal(size, 124, 12)
        octal(0, 136, 12)
        header[156] = type.code.toByte()
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(header, 263)
        val prefixBytes = prefix.toByteArray(Charsets.UTF_8)
        prefixBytes.copyInto(header, 345, 0, minOf(155, prefixBytes.size))
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        var sum = 0
        for (b in header) sum += b.toInt() and 0xFF
        "%06o\u0000 ".format(sum).toByteArray(Charsets.US_ASCII)
            .copyInto(header, 148)
        return header
    }

    private fun tarEntry(
        name: String,
        data: ByteArray,
        type: Char = '0',
        declaredSize: Int = data.size,
    ): ByteArray {
        val padding = (512 - declaredSize % 512) % 512
        return tarHeader(name, declaredSize, type) + data + ByteArray(padding)
    }

    private fun tarOf(vararg entries: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (entry in entries) out.write(entry)
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private fun jsonText(): String = """
        [
          {"titleID":"$tidOne","titleKey":"$jsonKeyOne","name":"Game One","region":"USA","ticket":"1"},
          {"titleID":"$tidTwo","titleKey":null,"name":"No Key","region":"EUR","ticket":"0"},
          {"titleID":"$tidThree","titleKey":"not-a-key","name":"Bad Key","region":"JPN","ticket":"0"},
          {"titleID":"123","titleKey":"$jsonKeyTwo","name":"Bad Id","region":"USA","ticket":"0"},
          {"titleID":"$tidFive","titleKey":"$jsonKeyTwo","name":"","region":"EUR","ticket":"1"}
        ]
    """.trimIndent()

    // The package from the task: junk, a json with null/invalid
    // rows, an absolute-path and a `..` entry carrying valid-looking
    // json, a GNU long-name record, and tickets of several sizes
    // (one personalized, one duplicating a json row's key).
    private fun sampleTar(): ByteArray {
        val longName = "host/ticket/" + "x".repeat(150) + ".tik"
        val longLinkData = (longName + "\u0000").toByteArray(Charsets.UTF_8)
        val evilJson = """[{"titleID":"0005000010999900","titleKey":"$jsonKeyTwo","name":"Evil","region":"USA","ticket":"1"}]"""
        return tarOf(
            tarEntry("host/", ByteArray(0), type = '5'),
            tarEntry("host/index.html", "<html>junk</html>".toByteArray()),
            tarEntry("host/css/", ByteArray(0), type = '5'),
            tarEntry("host/json", jsonText().toByteArray(Charsets.UTF_8)),
            tarEntry("../evil/json", evilJson.toByteArray(Charsets.UTF_8)),
            tarEntry("/abs/json", evilJson.toByteArray(Charsets.UTF_8)),
            // The GNU long-name record names the next entry, whose
            // own header field holds only the first 100 bytes.
            tarEntry("././@LongLink", longLinkData, type = 'L'),
            tarEntry(longName.take(100), ticket(tidLong, ticketKeyLong)),
            tarEntry("host/ticket/", ByteArray(0), type = '5'),
            tarEntry("host/ticket/$tidTicketOne.tik", ticket(tidTicketOne, ticketKeyOne)),
            tarEntry(
                "host/ticket/$tidTicketBig.tik",
                ticket(tidTicketBig, ticketKeyBig, size = 2640),
            ),
            tarEntry(
                "host/ticket/$tidPersonalized.tik",
                ticket(tidPersonalized, ticketKeyPersonalized, personalized = true),
            ),
            tarEntry("host/ticket/$tidOne.tik", ticket(tidOne, jsonKeyOne)),
        )
    }

    @Test
    fun packageImportsJsonAndTicketsAndSkipsTheRest() = runBlocking {
        val result = WiiuVaultParser.parseArchive(
            GZIPInputStream(ByteArrayInputStream(gzip(sampleTar()))),
            unwrapTitleKey = unwrapTicketKey,
        )
        // 2 json rows + 4 unwrapped tickets (one repeats a json key).
        assertEquals(6, result.keys.size)
        assertEquals(listOf(ticketKeyLong), result.keys.filter { it.titleId == tidLong }.map { it.key })
        val byTitleId = result.keys.groupBy { it.titleId }
        assertEquals(listOf(jsonKeyOne), byTitleId[tidOne]?.map { it.key }?.distinct())
        assertEquals(2, byTitleId[tidOne]?.size)
        assertEquals(listOf(jsonKeyTwo), byTitleId[tidFive]?.map { it.key })
        assertEquals(listOf(ticketKeyOne), byTitleId[tidTicketOne]?.map { it.key })
        assertEquals(listOf(ticketKeyBig), byTitleId[tidTicketBig]?.map { it.key })
        assertNull(byTitleId[tidPersonalized])
        assertNull(byTitleId["0005000010999900"])
        // Labels: name plus region, region alone when there is no name.
        assertEquals("Game One (USA)", byTitleId[tidOne]?.first()?.label)
        assertEquals("EUR", byTitleId[tidFive]?.first()?.label)
        // Ignored: index.html, the 3 dir entries, the 2 unsafe
        // entries, and the 3 unusable json rows.
        assertEquals(9, result.ignoredEntries)
        assertEquals(1, result.skippedPersonalized)
        assertFalse(result.toString().contains(jsonKeyOne))
    }

    @Test
    fun plainTarImportsTickets() = runBlocking {
        val result = WiiuVaultParser.parseArchive(
            ByteArrayInputStream(sampleTar()),
            unwrapTitleKey = unwrapTicketKey,
        )
        assertEquals(6, result.keys.size)
        assertEquals(9, result.ignoredEntries)
        assertEquals(1, result.skippedPersonalized)
    }

    @Test
    fun paxPathRecordNamesTheNextEntry() = runBlocking {
        // Python tarfile's default PAX format: a pax header carrying
        // path= for a >100-char name, then an entry whose own name
        // field is truncated and does not end in .tik at all.
        val longPath = "host/ticket/" + "y".repeat(150) + ".tik"
        fun paxRecord(body: String): ByteArray {
            val record = " $body\n"
            var length = record.length + 1
            while (true) {
                val total = "$length$record".length
                if (total == length) break
                length = total
            }
            return "$length$record".toByteArray(Charsets.UTF_8)
        }
        val tar = tarOf(
            tarEntry("host/ticket/PaxHeaders.0/x", paxRecord("path=$longPath"), type = 'x'),
            tarEntry("host/ticket/truncated-name", ticket(tidLong, ticketKeyLong)),
            tarEntry("host/ticket/$tidTicketOne.tik", ticket(tidTicketOne, ticketKeyOne)),
        )
        val result = WiiuVaultParser.parseArchive(
            ByteArrayInputStream(tar),
            unwrapTitleKey = unwrapTicketKey,
        )
        assertEquals(listOf(ticketKeyLong), result.keys.filter { it.titleId == tidLong }.map { it.key })
        assertEquals(listOf(ticketKeyOne), result.keys.filter { it.titleId == tidTicketOne }.map { it.key })
        assertEquals(0, result.ignoredEntries)
    }

    @Test
    fun looseJsonParsesRows() {
        val result = WiiuVaultParser.parseJson(jsonText())
        assertEquals(2, result.keys.size)
        assertEquals(3, result.ignoredEntries)
        assertEquals(0, result.skippedPersonalized)
    }

    @Test
    fun looseTicketUnwrapsAndSkipsPersonalized() {
        val plain = ticket(tidTicketOne, ticketKeyOne)
        val unwrapped = WiiuVaultParser.parseTicket(plain, unwrapTicketKey)
        assertEquals(listOf(ticketKeyOne), unwrapped.keys.map { it.key })
        assertEquals(listOf(tidTicketOne), unwrapped.keys.map { it.titleId })

        val personalized = WiiuVaultParser.parseTicket(
            ticket(tidPersonalized, ticketKeyPersonalized, personalized = true),
            unwrapTicketKey,
        )
        assertTrue(personalized.keys.isEmpty())
        assertEquals(1, personalized.skippedPersonalized)

        // Not a ticket by content: an ignored entry, not a skip.
        val garbage = WiiuVaultParser.parseTicket(ByteArray(848) { 0x61 }, unwrapTicketKey)
        assertEquals(1, garbage.ignoredEntries)
        assertFalse(WiiuVaultParser.isTicket(ByteArray(848) { 0x61 }))
        assertTrue(WiiuVaultParser.isTicket(ticket(tidTicketBig, ticketKeyBig, size = 2640)))
    }

    @Test
    fun sniffDecidesByContent() {
        // A valid gzip member is at least 20 bytes, so a shorter
        // payload behind the magic (e.g. a 16-byte binary key whose
        // bytes start 1f 8b) is not claimed as gzip.
        assertNull(WiiuVaultParser.sniff(byteArrayOf(0x1f, 0x8b.toByte(), 0)))
        assertEquals(
            VaultKind.GzipTar,
            WiiuVaultParser.sniff(byteArrayOf(0x1f, 0x8b.toByte()) + ByteArray(18)),
        )
        assertEquals(VaultKind.Tar, WiiuVaultParser.sniff(tarHeader("host/json", 3)))
        assertEquals(
            VaultKind.Json,
            WiiuVaultParser.sniff(" \n\t[{\"titleID\"".toByteArray()),
        )
        assertEquals(
            VaultKind.Json,
            WiiuVaultParser.sniff(
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), '['.code.toByte(), '{'.code.toByte()),
            ),
        )
        // An empty JSON array is still JSON; a '[' opening neither
        // an object row nor the empty array is a text file.
        assertEquals(VaultKind.Json, WiiuVaultParser.sniff("[]".toByteArray()))
        assertEquals(VaultKind.Json, WiiuVaultParser.sniff("[ \n ]".toByteArray()))
        assertNull(WiiuVaultParser.sniff("[section]\n$tidOne $jsonKeyOne".toByteArray()))
        assertNull(WiiuVaultParser.sniff("[not json".toByteArray()))
        assertEquals(VaultKind.Ticket, WiiuVaultParser.sniff(ticket(tidTicketOne, ticketKeyOne)))
        // Signature bytes in a 16-byte file are a binary key, not a ticket.
        assertNull(WiiuVaultParser.sniff(byteArrayOf(0x00, 0x01, 0x00, 0x04) + ByteArray(12)))
        assertNull(WiiuVaultParser.sniff("$tidOne $jsonKeyOne # a keys.txt line".toByteArray()))
        assertNull(WiiuVaultParser.sniff(ByteArray(0)))
        // A tar header with a broken checksum is not a tar.
        val broken = tarHeader("host/json", 3)
        broken[10] = (broken[10].toInt() xor 1).toByte()
        assertNull(WiiuVaultParser.sniff(broken))
    }

    @Test
    fun capsStopTheImport() = runBlocking {
        suspend fun expectTooLarge(tar: ByteArray) {
            val error = try {
                WiiuVaultParser.parseArchive(ByteArrayInputStream(tar), unwrapTicketKey)
                null
            } catch (e: VaultImportException) {
                e
            }
            assertEquals(VaultImportError.TooLarge, error?.error)
        }
        // json entry past its 16 MiB cap (declared size decides).
        expectTooLarge(
            tarOf(tarEntry("host/json", ByteArray(0), declaredSize = WiiuVaultParser.MAX_JSON_BYTES + 1)),
        )
        // .tik entry past its 64 KiB cap.
        expectTooLarge(
            tarOf(
                tarEntry(
                    "host/ticket/x.tik",
                    ByteArray(0),
                    declaredSize = WiiuVaultParser.MAX_TICKET_BYTES + 1,
                ),
            ),
        )
        // One entry past the whole-import decompressed cap.
        expectTooLarge(
            tarOf(tarEntry("host/big.bin", ByteArray(0), declaredSize = WiiuVaultParser.MAX_DECOMPRESSED_BYTES + 1)),
        )
        // Past 20000 tar headers.
        val many = ByteArrayOutputStream()
        val dir = tarHeader("host/", 0, type = '5')
        repeat(20001) { many.write(dir) }
        many.write(ByteArray(1024))
        expectTooLarge(many.toByteArray())
    }

    @Test
    fun truncatedAndGarbageArchivesAreCorrupt() = runBlocking {
        suspend fun expectCorrupt(bytes: ByteArray, gzipped: Boolean) {
            // The gzip header is read at construction: garbage
            // behind the magic fails there, which in production is
            // the reader's Corrupt (see readKeyFiles).
            val error = try {
                val stream = if (gzipped) {
                    GZIPInputStream(ByteArrayInputStream(bytes))
                } else {
                    ByteArrayInputStream(bytes)
                }
                WiiuVaultParser.parseArchive(stream, unwrapTicketKey)
                null
            } catch (e: VaultImportException) {
                e
            } catch (e: Exception) {
                VaultImportException(VaultImportError.Corrupt)
            }
            assertEquals(VaultImportError.Corrupt, error?.error)
        }
        // Truncated mid-entry: header promises 100 bytes, 10 arrive.
        expectCorrupt(
            tarHeader("host/index.html", 100) + ByteArray(10),
            gzipped = false,
        )
        // Truncated mid-header.
        expectCorrupt(tarHeader("host/json", 3).copyOf(100), gzipped = false)
        // Truncated exactly at an entry boundary: a whole entry,
        // then EOF where the zero-block terminator belongs. The
        // keys parsed so far must not be importable.
        expectCorrupt(
            tarEntry("host/json", jsonText().toByteArray(Charsets.UTF_8)),
            gzipped = false,
        )
        expectCorrupt(
            gzip(tarEntry("host/json", jsonText().toByteArray(Charsets.UTF_8))),
            gzipped = true,
        )
        // An empty stream has no terminator either.
        expectCorrupt(ByteArray(0), gzipped = false)
        // Non-gzip garbage behind a gzip magic, and plain garbage.
        expectCorrupt(byteArrayOf(0x1f, 0x8b.toByte()) + ByteArray(100) { 0x61 }, gzipped = true)
        expectCorrupt(ByteArray(512) { 0x61 }, gzipped = false)
        // Malformed json text (a loose json starting '[' but not JSON).
        val error = assertThrows(VaultImportException::class.java) {
            WiiuVaultParser.parseJson("[not json")
        }
        assertEquals(VaultImportError.Corrupt, error.error)
    }

    @Test
    fun packageImportsIntoTheStore() = runBlocking {
        val dir = tmp.newFolder()
        val store = WiiuKeyStore(dir)
        val parsed = WiiuVaultParser.parseArchive(
            GZIPInputStream(ByteArrayInputStream(gzip(sampleTar()))),
            unwrapTitleKey = unwrapTicketKey,
        )
        val added = store.addAll(parsed.keys.map { SourcedKey(it, "vault.tar.gz") })
        assertEquals(5, added.added)
        assertEquals(1, added.alreadyStored)
        val rows = store.keys().associateBy { it.titleId }
        assertEquals(jsonKeyOne, rows[tidOne]?.key)
        assertEquals("Game One (USA)", rows[tidOne]?.label)
        assertEquals("vault.tar.gz", rows[tidOne]?.source)
        assertEquals(ticketKeyBig, rows[tidTicketBig]?.key)
        assertEquals(ticketKeyLong, rows[tidLong]?.key)
        assertEquals(5, store.keys().size)
    }

    private companion object {
        const val TICKET_KEY_OFFSET = 0x1BF
        const val TICKET_DEVICE_OFFSET = 0x1D8
        const val TICKET_TITLE_ID_OFFSET = 0x1DC
    }
}
