package io.github.cia3ds.wiiu

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WiiuKeyStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // Random test values, not real keys.
    private val keyA = "00112233445566778899aabbccddeeff"
    private val keyB = "ffeeddccbbaa99887766554433221100"
    private val keyC = "0123456789abcdef0123456789abcdef"

    private fun store(dir: File): WiiuKeyStore = WiiuKeyStore(dir)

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
    fun labelsAreSanitisedAndCappedOnStore() = runBlocking {
        val dir = tmp.newFolder()
        val dirty = "Ga\u0001me\n" + "x".repeat(500) + "‮evil"
        store(dir).add(listOf(parsed(keyA, label = dirty)), source = "fi\u0007le.txt")
        val stored = store(dir).keys().single()
        assertEquals(200, stored.label.length)
        assertFalse(stored.label.any { it.isISOControl() })
        assertFalse(stored.label.contains('‮'))
        assertTrue(stored.label.startsWith("Ga me x"))
        assertEquals("fi le.txt", stored.source)
        // A fresh instance reads the capped form back.
        assertEquals(200, store(dir).keys().single().label.length)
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
            KeyMatch(keyB, KeyRole.Title, product = null, name = null),
        )
        store.recordMatches(matches)
        assertEquals(bumped + 1, store.revision.value)
        val rows = store.keys().associateBy { it.key }
        assertEquals(KeyRole.Disc, rows[keyA]?.role)
        assertEquals("WUP-P-ARPP", rows[keyA]?.matchedProduct)
        assertEquals(KeyRole.Title, rows[keyB]?.role)

        // The same matches again: no write, no bump.
        store.recordMatches(matches)
        assertEquals(bumped + 1, store.revision.value)

        store.recordMatches(emptyList())
        assertEquals(bumped + 1, store.revision.value)
    }

    @Test
    fun staleConsoleFilesAreDeletedOnFirstUse() = runBlocking {
        val dir = tmp.newFolder()
        File(dir, "otp.bin").writeBytes(ByteArray(1024))
        File(dir, "seeprom.bin").writeBytes(ByteArray(512))
        val store = store(dir)
        // Construction does no file IO; the cleanup runs with the
        // first store operation instead.
        assertTrue(File(dir, "otp.bin").exists())
        store.keys()
        assertFalse(File(dir, "otp.bin").exists())
        assertFalse(File(dir, "seeprom.bin").exists())
    }

    @Test
    fun candidatesCarryDecodedDbKeysWithTitleIds() = runBlocking {
        val dir = tmp.newFolder()
        val store = store(dir)
        store.add(
            listOf(parsed(keyA, titleId = "0005000010101C00"), parsed(keyB)),
            source = "pasted",
        )

        val candidates = store.candidates()
        assertEquals(2, candidates.keys.size)
        assertEquals(keyA, candidates.dbKeyAt(0))
        assertEquals(0x0005000010101C00L, candidates.titleIdAt(0))
        assertArrayEquals(hexToBytes(keyA), candidates.keys[0])
        assertEquals(keyB, candidates.dbKeyAt(1))
        assertEquals(0L, candidates.titleIdAt(1))
        assertEquals(null, candidates.dbKeyAt(2))
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
}
