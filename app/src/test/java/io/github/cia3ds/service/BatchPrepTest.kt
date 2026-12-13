// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchPrepTest {

    @Test
    fun noClashKeepsCandidateAndRecordsIt() {
        val used = mutableSetOf<String>()
        val name = resolveBatchOutputName("Game-decrypted.cia", used, emptySet())
        assertEquals("Game-decrypted.cia", name)
        assertEquals(setOf("game-decrypted.cia"), used)
    }

    @Test
    fun existingNameInFolderIsRefusedAndUniquified() {
        val used = mutableSetOf<String>()
        val name = resolveBatchOutputName("Game.nds", used, setOf("game.nds"))
        assertEquals("Game (2).nds", name)
    }

    @Test
    fun existingNameClashIsCaseInsensitive() {
        val used = mutableSetOf<String>()
        val name = resolveBatchOutputName("GAME.CIA", used, setOf("game.cia"))
        assertEquals("GAME (2).CIA", name)
    }

    @Test
    fun batchDuplicateUniquifiesAgainstAssignedNames() {
        val used = mutableSetOf<String>()
        assertEquals("Game.cia", resolveBatchOutputName("Game.cia", used, emptySet()))
        assertEquals("Game (2).cia", resolveBatchOutputName("Game.cia", used, emptySet()))
        assertEquals("Game (3).cia", resolveBatchOutputName("Game.cia", used, emptySet()))
    }

    @Test
    fun uniquifySkipsNamesTakenInBothSets() {
        val used = mutableSetOf("game (3).cia")
        val existing = setOf("game.cia", "game (2).cia")
        val name = resolveBatchOutputName("Game.cia", used, existing)
        assertEquals("Game (4).cia", name)
        assertTrue("game (4).cia" in used)
    }

    @Test
    fun nameWithoutExtensionUniquifiesWithoutDot() {
        val used = mutableSetOf<String>()
        val name = resolveBatchOutputName("Game", used, setOf("game"))
        assertEquals("Game (2)", name)
    }

    @Test
    fun leftoverPartDoesNotTakeFinalName() {
        val used = mutableSetOf<String>()
        val name = resolveBatchOutputName(
            "Game-decrypted.nds", used, setOf("game-decrypted.nds.part"),
        )
        assertEquals("Game-decrypted.nds", name)
    }

    @Test
    fun partNameAppendsPartToFinalName() {
        assertEquals("Game-decrypted.nds.part", batchOutputPartName("Game-decrypted.nds"))
    }

    @Test
    fun groupedFolderMatchIgnoresCase() {
        val children = listOf(
            ListedChild("games", "child:games", true),
            ListedChild("notes.txt", "child:notes", false),
        )
        assertEquals(
            "child:games",
            findGroupedFolderChild(children, "Games")?.documentId,
        )
    }

    @Test
    fun groupedFolderMatchRequiresDirectory() {
        val children = listOf(
            ListedChild("Games", "child:games-file", false),
        )
        assertEquals(null, findGroupedFolderChild(children, "Games"))
    }

    @Test
    fun adoptedFolderKeepsOriginWhenUntouchedAndEmpty() {
        assertTrue(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = true,
                existingCreatedModifiedMs = 1_000L,
                folderModifiedMs = 1_000L,
                folderNonEmpty = false,
            ),
        )
    }

    @Test
    fun adoptedFolderDropsOriginWhenRecreatedOrChanged() {
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = true,
                existingCreatedModifiedMs = 1_000L,
                folderModifiedMs = 2_000L,
                folderNonEmpty = false,
            ),
        )
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = true,
                existingCreatedModifiedMs = 1_000L,
                folderModifiedMs = 1_000L,
                folderNonEmpty = true,
            ),
        )
    }

    @Test
    fun adoptedFolderDropsOriginWithoutProof() {
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = true,
                existingCreatedModifiedMs = 0L,
                folderModifiedMs = 0L,
                folderNonEmpty = false,
            ),
        )
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = true,
                existingCreatedModifiedMs = 1_000L,
                folderModifiedMs = 1_000L,
                folderNonEmpty = null,
            ),
        )
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = false,
                existingCreatedModifiedMs = 1_000L,
                folderModifiedMs = 1_000L,
                folderNonEmpty = false,
            ),
        )
    }

    @Test
    fun onlySuccessKeepsItsOutput() {
        assertFalse(shouldDeleteBatchOutput(DecryptResult.Success))
        assertTrue(shouldDeleteBatchOutput(DecryptResult.AlreadyDecrypted))
        assertTrue(shouldDeleteBatchOutput(DecryptResult.Failure("boom")))
    }

    @Test
    fun unfinishedItemsFromCompletedCount() {
        val items = listOf("a", "b", "c", "d")
        assertEquals(items, unfinishedItems(items, 0))
        assertEquals(listOf("c", "d"), unfinishedItems(items, 2))
        assertEquals(emptyList<String>(), unfinishedItems(items, items.size))
    }
}
