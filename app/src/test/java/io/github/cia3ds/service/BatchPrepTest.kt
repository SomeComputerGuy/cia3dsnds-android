// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchPrepTest {

    // --- output name clashes: prep must never take (let alone
    // delete) a name already in the folder ---

    @Test
    fun noClashKeepsCandidateAndRecordsIt() {
        val used = mutableSetOf<String>()
        val name = resolveBatchOutputName("Game-decrypted.cia", used, emptySet())
        assertEquals("Game-decrypted.cia", name)
        assertEquals(setOf("game-decrypted.cia"), used)
    }

    @Test
    fun existingNameInFolderIsRefusedAndUniquified() {
        // A picked source sitting in the output folder (template
        // "{name}", same folder): its name must not become the
        // output; the output takes the next free name instead.
        val used = mutableSetOf<String>()
        val name = resolveBatchOutputName("Game.nds", used, setOf("game.nds"))
        assertEquals("Game (2).nds", name)
    }

    @Test
    fun existingNameClashIsCaseInsensitive() {
        // listedOutNames lowercases the folder listing, so a file
        // stored as "GAME.CIA" arrives here as "game.cia"; the
        // candidate's own case must not let it slip past.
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
        // "Game.cia" and "Game (2).cia" already exist in the folder,
        // "Game (3).cia" was assigned earlier in this batch.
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
    fun reservationAloneUniquifiesLaterItems() {
        // Prep reserves names only (the folder listing is taken
        // before any file exists, and stays that listing for the
        // whole prep): a later item with the same candidate must
        // still uniquify against the earlier item's reservation
        // alone, so the service creating each file at its item's
        // start cannot hand one name to two items.
        val used = mutableSetOf<String>()
        val existing = emptySet<String>()
        assertEquals(
            "Game-decrypted.nds",
            resolveBatchOutputName("Game-decrypted.nds", used, existing),
        )
        assertEquals(
            "Game-decrypted (2).nds",
            resolveBatchOutputName("Game-decrypted.nds", used, existing),
        )
    }

    @Test
    fun leftoverPartDoesNotTakeFinalName() {
        // A ".part" stranded by a process death mid-item is in
        // the next prep's folder listing, but it is not the
        // finished output: the final name is still free and must
        // be reserved as-is, not uniquified to "(2)".
        val used = mutableSetOf<String>()
        val name = resolveBatchOutputName(
            "Game-decrypted.nds", used, setOf("game-decrypted.nds.part"),
        )
        assertEquals("Game-decrypted.nds", name)
    }

    @Test
    fun partNameAppendsPartToFinalName() {
        // The in-progress name carries the reserved name whole,
        // suffix last, so the success rename targets the exact
        // reserved final name.
        assertEquals("Game-decrypted.nds.part", batchOutputPartName("Game-decrypted.nds"))
        assertEquals("Game.part", batchOutputPartName("Game"))
    }

    // --- grouped-folder reuse: an existing folder from an earlier
    // run must be found again (and reused as a tree document, so
    // createFile works in it) instead of a second folder being
    // created beside it ---

    @Test
    fun groupedFolderMatchIgnoresCase() {
        // Output folder already holds "games/" from a previous
        // grouped run; batching "Games.zip" must reuse it, on the
        // case-insensitive providers (FAT/SD) this runs against.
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
        assertEquals(null, findGroupedFolderChild(children, "Other"))
    }

    // --- adoption origin revalidation: a folder recreated at
    // the same path must not inherit a stale app-created origin
    // (a later take-back would delete the user's own folder) ---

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
        // Empty but recreated (or emptied) since creation: the
        // modification time moved.
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = true,
                existingCreatedModifiedMs = 1_000L,
                folderModifiedMs = 2_000L,
                folderNonEmpty = false,
            ),
        )
        // Holding contents: not the empty folder the creator left.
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
        // No recorded creation time (the provider reported none):
        // an untouched-looking folder still cannot prove itself.
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = true,
                existingCreatedModifiedMs = 0L,
                folderModifiedMs = 0L,
                folderNonEmpty = false,
            ),
        )
        // Contents unknown (no listing answered).
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = true,
                existingCreatedModifiedMs = 1_000L,
                folderModifiedMs = 1_000L,
                folderNonEmpty = null,
            ),
        )
        // Never app-created to begin with.
        assertFalse(
            adoptedFolderKeepsAppCreated(
                existingAppCreated = false,
                existingCreatedModifiedMs = 1_000L,
                folderModifiedMs = 1_000L,
                folderNonEmpty = false,
            ),
        )
    }

    // --- grouped-folder adoptability: the resolution listing
    // matches the exact base name only, so a uniquified sibling
    // must not carry (or be blocked by) that name's live intent ---

    @Test
    fun exactGroupedFolderNameIsAdoptable() {
        assertTrue(groupedFolderAdoptableByIntent("Games", "Games"))
        // The finder's match ignores case, so the stamp does too.
        assertTrue(groupedFolderAdoptableByIntent("games", "Games"))
        assertTrue(groupedFolderAdoptableByIntent("GAMES", "Games"))
    }

    @Test
    fun uniquifiedSiblingIsNotAdoptable() {
        assertFalse(groupedFolderAdoptableByIntent("Games (1)", "Games"))
        assertFalse(groupedFolderAdoptableByIntent("Games (2)", "Games"))
        assertFalse(groupedFolderAdoptableByIntent("Other", "Games"))
        assertFalse(groupedFolderAdoptableByIntent("Games ", "Games"))
    }

    @Test
    fun unreportedFolderNameReadsAdoptable() {
        // The provider reported no name: blocking the take-back is
        // the safe side (see groupedFolderAdoptableByIntent).
        assertTrue(groupedFolderAdoptableByIntent(null, "Games"))
    }

    // --- cleanup decisions: which outputs are taken back, and
    // which items a cancel still owns ---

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

    @Test
    fun unfinishedItemsClampsOutOfRangeCounts() {
        val items = listOf("a", "b")
        // A stale count past the end takes back nothing (and cannot
        // slice out of bounds); a negative one takes back all.
        assertEquals(emptyList<String>(), unfinishedItems(items, 99))
        assertEquals(items, unfinishedItems(items, -1))
    }
}
