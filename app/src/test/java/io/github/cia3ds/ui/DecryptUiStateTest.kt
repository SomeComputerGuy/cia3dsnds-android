// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.ui

import android.app.Application
import io.github.cia3ds.util.ArchiveStaging
import io.github.cia3ds.util.StagedArchiveSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

class DecryptUiStateTest {

    // --- the pick's staged-archive session: a started job takes
    // it on its items and closes it at job end, so the pick
    // drops its reference at hand-off and the next run of the
    // same pick stages through a fresh session instead of the
    // closed one (which refuses every stage as unreadable) ---

    @Test
    fun handedOffSessionIsDroppedAndTheNextRunStagesAfresh() {
        val state = DecryptUiState(Application())
        val firstFile = File.createTempFile("arc-stage-test", ".stage").apply {
            writeBytes(ByteArray(300) { 1 })
        }
        val secondFile = File.createTempFile("arc-stage-test", ".stage").apply {
            writeBytes(ByteArray(300) { 1 })
        }
        try {
            val first = state.archiveSessionOrCreate()
            // One session per pick while no job has taken it.
            assertSame(first, state.archiveSessionOrCreate())
            // Dropping a session no job took (a direct file's,
            // say) leaves the pick's own session in place.
            state.dropArchiveSession(StagedArchiveSession())
            assertSame(first, state.archiveSessionOrCreate())
            // The first run stages through the pick's session.
            val staged = runBlocking {
                first.stageForKey("archive") { ArchiveStaging.Staged(firstFile) }
            }
            assertEquals(ArchiveStaging.Staged(firstFile), staged)
            // Hand-off at dispatch, then the job closes it at job end.
            state.dropArchiveSession(first)
            first.close()
            // A re-run of the same pick gets a fresh session --
            // not the closed one -- and stages successfully.
            val second = state.archiveSessionOrCreate()
            assertNotSame(first, second)
            val restaged = runBlocking {
                second.stageForKey("archive") { ArchiveStaging.Staged(secondFile) }
            }
            assertEquals(ArchiveStaging.Staged(secondFile), restaged)
            second.close()
        } finally {
            firstFile.delete()
            secondFile.delete()
        }
    }

    // --- the archive skipped-entries log line: every name up to
    // the cap, then a "+N more" for the rest, so a huge archive's
    // skipped files cannot flood the log ---

    @Test
    fun skippedNamesTextListsAllNamesUnderTheCap() {
        assertEquals(
            "notes.txt",
            archiveSkippedNamesText(listOf("notes.txt")) { "+$it more" },
        )
        val twenty = (1..20).map { "file$it.txt" }
        assertEquals(
            twenty.joinToString(", "),
            archiveSkippedNamesText(twenty) { "+$it more" },
        )
    }

    @Test
    fun skippedNamesTextCapsAtTwentyWithTheRemainderCounted() {
        val names = (1..25).map { "file$it.txt" }
        assertEquals(
            names.take(20).joinToString(", ") + " +5 more",
            archiveSkippedNamesText(names) { "+$it more" },
        )
    }
}
