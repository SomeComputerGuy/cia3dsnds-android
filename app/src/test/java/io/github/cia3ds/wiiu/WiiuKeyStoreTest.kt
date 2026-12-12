package io.github.cia3ds.wiiu

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

class WiiuKeyStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // Random test values, not real keys.
    private val keyA = "00112233445566778899aabbccddeeff"
    private val keyB = "ffeeddccbbaa99887766554433221100"
    private val keyC = "0123456789abcdef0123456789abcdef"

    private fun store(dir: File): WiiuKeyStore =
        WiiuKeyStore(dir) { _: Uri -> null }

    private fun parsed(key: String, label: String = "", titleId: String? = null, productCode: String? = null) =
        ParsedKey(key = key, label = label, titleId = titleId, productCode = productCode)

    @Test
    fun addRoundTripsAcrossInstances() = runBlocking {
        val dir = tmp.newFolder()
        val first = store(dir)
        val result = first.add(
            listOf(
                parsed(keyA, label = "Game A", titleId = "0005000010101C00"),
                parsed(keyB, label = "Game B"),
            ),
            source = "pasted",
        )
        assertEquals(2, result.added)
        assertEquals(0, result.alreadyStored)

        // A fresh instance reads the same rows back from keys.json.
        val reloaded = store(dir).keys()
        assertEquals(2, reloaded.size)
        val a = reloaded.first { it.key == keyA }
        assertEquals("Game A", a.label)
        assertEquals("0005000010101c00", a.titleId)
        assertEquals("pasted", a.source)
        assertTrue(a.addedAt > 0)
        assertFalse(a.toString().contains(keyA))
    }

    @Test
    fun corruptKeysFileIsKeptAsideNotOverwritten() = runBlocking {
        val dir = tmp.newFolder()
        File(dir, "keys.json").writeText("this is not json")
        val store = store(dir)

        assertEquals(emptyList<WiiuKey>(), store.keys())
        // The empty database is not served silently: loadError
        // says the file on disk could not be loaded.
        assertTrue(store.loadError.value)
        assertTrue(store.revision.value > 0)
        val bad = File(dir, "keys.json.bad")
        assertTrue(bad.isFile)
        assertEquals("this is not json", bad.readText())
        assertFalse(File(dir, "keys.json").exists())

        // The database then starts fresh beside the quarantine,
        // and a successful persist clears the load-error state.
        store.add(listOf(parsed(keyA, label = "Game A")), source = "pasted")
        assertEquals(listOf(keyA), store.keys().map { it.key })
        assertFalse(store.loadError.value)
        assertEquals(listOf(keyA), store(dir).keys().map { it.key })
        assertFalse(store(dir).loadError.value)
        assertEquals("this is not json", bad.readText())
    }

    @Test
    fun unreadableKeysFileIsCachedUntilAnExplicitStoreAction() = runBlocking {
        val dir = tmp.newFolder()
        File(dir, "keys.json").writeText("this is not json")
        // Quarantine is blocked: the .bad slot is a non-empty
        // directory, so it can neither be deleted nor replaced.
        val badDir = File(dir, "keys.json.bad")
        assertTrue(badDir.mkdir())
        File(badDir, "child").writeText("x")
        val store = store(dir)

        assertEquals(emptyList<WiiuKey>(), store.keys())
        assertTrue(store.loadError.value)
        assertTrue(store.candidates().keys.isEmpty())

        // Repair the file underneath the store (a valid database
        // holding keyA). Reads still serve the cached failure: no
        // re-read, no re-quarantine, no new revision transition.
        val repaired =
            "[{\"key\":\"$keyA\",\"label\":\"Game A\",\"source\":\"pasted\",\"addedAt\":1}]"
        File(dir, "keys.json").writeText(repaired)
        val revisionBefore = store.revision.value
        assertEquals(emptyList<WiiuKey>(), store.keys())
        assertTrue(store.candidates().keys.isEmpty())
        assertTrue(store.loadError.value)
        assertEquals(revisionBefore, store.revision.value)
        assertEquals(repaired, File(dir, "keys.json").readText())

        // An explicit store action retries the load, finds the
        // repaired database, and persists alongside it.
        store.add(listOf(parsed(keyB, label = "Game B")), source = "pasted")
        assertEquals(setOf(keyA, keyB), store.keys().map { it.key }.toSet())
        assertFalse(store.loadError.value)
    }

    @Test
    fun reAddDedupsAndFillsEmptyFieldsOnce() = runBlocking {
        val dir = tmp.newFolder()
        val store = store(dir)
        store.add(listOf(parsed(keyA)), source = "pasted")
        val bumped = store.revision.value

        val again = store.add(
            listOf(parsed(keyA, label = "Game A", titleId = "0005000010101C00", productCode = "WUP-P-ARPP")),
            source = "pasted",
        )
        assertEquals(0, again.added)
        assertEquals(1, again.alreadyStored)
        assertEquals(bumped + 1, store.revision.value)
        val row = store.keys().single()
        assertEquals("Game A", row.label)
        assertEquals("0005000010101c00", row.titleId)
        assertEquals("WUP-P-ARPP", row.productCode)

        // Re-adding the identical row changes nothing: no bump.
        store.add(
            listOf(parsed(keyA, label = "Game A", titleId = "0005000010101C00", productCode = "WUP-P-ARPP")),
            source = "pasted",
        )
        assertEquals(bumped + 1, store.revision.value)
    }

    @Test
    fun productCodeIsPersistedAndSeedsAnEmptyLabel() = runBlocking {
        val dir = tmp.newFolder()
        val store = store(dir)
        val parsedLine = WiiuKeyParser.parseText("WUP-P-ARPP $keyB").keys.single()
        store.add(listOf(parsedLine), source = "pasted")

        val row = store(dir).keys().single()
        assertEquals("WUP-P-ARPP", row.productCode)
        assertEquals("WUP-P-ARPP", row.label)
    }

    @Test
    fun recordMatchesBatchesIntoOneBumpAndNoOpsWhenUnchanged() = runBlocking {
        val dir = tmp.newFolder()
        val store = store(dir)
        store.add(listOf(parsed(keyA), parsed(keyB)), source = "pasted")
        val bumped = store.revision.value

        val matches = listOf(
            KeyMatch(keyA, KeyRole.Disc, product = "WUP-P-ARPP", name = "Game A"),
            KeyMatch(keyB, KeyRole.Common, product = null, name = null),
        )
        store.recordMatches(matches)
        assertEquals(bumped + 1, store.revision.value)
        val rows = store.keys().associateBy { it.key }
        assertEquals(KeyRole.Disc, rows[keyA]?.role)
        assertEquals("WUP-P-ARPP", rows[keyA]?.matchedProduct)
        assertEquals(KeyRole.Common, rows[keyB]?.role)

        // The same matches again: no write, no bump.
        store.recordMatches(matches)
        assertEquals(bumped + 1, store.revision.value)

        store.recordMatches(emptyList())
        assertEquals(bumped + 1, store.revision.value)
    }

    @Test
    fun consoleFileImportChecksSizeAndKeepsPreviousCopy() = runBlocking {
        val dir = tmp.newFolder()
        val store = store(dir)
        val otp = ByteArray(1024) { (it * 7 % 256).toByte() }

        val imported = store.importConsoleFile(ConsoleFile.Otp) { ByteArrayInputStream(otp) }
        assertEquals(ConsoleImportResult.Success(1024), imported)
        assertArrayEquals(otp, File(dir, "otp.bin").readBytes())

        val short = store.importConsoleFile(ConsoleFile.Otp) {
            ByteArrayInputStream(ByteArray(100))
        }
        assertEquals(ConsoleImportResult.WrongSize(1024, 100), short)
        assertArrayEquals(otp, File(dir, "otp.bin").readBytes())

        val oversized = store.importConsoleFile(ConsoleFile.Otp) {
            ByteArrayInputStream(ByteArray(2000))
        }
        val wrongOversized = oversized as ConsoleImportResult.WrongSize
        assertEquals(1024, wrongOversized.expected)
        assertTrue(wrongOversized.actual > 1024)
        assertArrayEquals(otp, File(dir, "otp.bin").readBytes())

        val failingStream = object : InputStream() {
            override fun read(): Int = throw IOException("boom")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("boom")
        }
        assertEquals(
            ConsoleImportResult.Failed,
            store.importConsoleFile(ConsoleFile.Otp) { failingStream },
        )
        assertArrayEquals(otp, File(dir, "otp.bin").readBytes())
    }

    @Test
    fun candidatesPutOtpFirstWithDecodedDbKeys() = runBlocking {
        val dir = tmp.newFolder()
        val store = store(dir)
        val otp = ByteArray(1024)
        // The common key sits at 0x0E0: bytes 0xA0..0xAF.
        for (i in 0 until 16) otp[0x0E0 + i] = (0xA0 + i).toByte()
        store.importConsoleFile(ConsoleFile.Otp) { ByteArrayInputStream(otp) }
        store.add(
            listOf(parsed(keyA, titleId = "0005000010101C00"), parsed(keyB)),
            source = "pasted",
        )

        val candidates = store.candidates()
        assertEquals(3, candidates.keys.size)
        assertEquals(KeyOrigin.Otp, candidates.originAt(0))
        assertArrayEquals(ByteArray(16) { (0xA0 + it).toByte() }, candidates.keys[0])
        assertEquals(0L, candidates.titleIdAt(0))
        assertEquals(KeyOrigin.Db(keyA), candidates.originAt(1))
        assertEquals(0x0005000010101C00L, candidates.titleIdAt(1))
        assertEquals(KeyOrigin.Db(keyB), candidates.originAt(2))
        assertEquals(0L, candidates.titleIdAt(2))
        assertFalse(candidates.originAt(1).toString().contains(keyA))

        // Removing otp.bin drops its candidate again.
        assertTrue(store.removeConsoleFile(ConsoleFile.Otp))
        assertNull(store.consoleFileInfo(ConsoleFile.Otp))
        val withoutOtp = store.candidates()
        assertEquals(2, withoutOtp.keys.size)
        assertEquals(KeyOrigin.Db(keyA), withoutOtp.originAt(0))
        // Removing what is not there is still success, no bump needed.
        assertTrue(store.removeConsoleFile(ConsoleFile.Otp))
    }

    @Test
    fun removeConsoleFileReportsFailureWhenItCannotDelete() = runBlocking {
        val dir = tmp.newFolder()
        val store = store(dir)
        store.importConsoleFile(ConsoleFile.Seeprom) {
            ByteArrayInputStream(ByteArray(512) { 1 })
        }
        dir.setWritable(false)
        try {
            assertFalse(store.removeConsoleFile(ConsoleFile.Seeprom))
        } finally {
            dir.setWritable(true)
        }
        assertTrue(File(dir, "seeprom.bin").isFile)
    }
}
