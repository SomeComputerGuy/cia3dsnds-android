// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.ui

import android.app.Application
import android.net.FakeUri
import androidx.compose.runtime.mutableStateOf
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.service.BatchResult
import io.github.cia3ds.service.MultiPickEntryInfo
import io.github.cia3ds.util.ArchiveStaging
import io.github.cia3ds.util.StagedArchiveSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

    // --- clear all files: the trash button beside Add files
    // returns the Decrypt tab to its initial state through the
    // same reset a replaced pick runs, keeping the visible log
    // exactly as it was, and stays disabled while a job is in
    // flight, under the bottom row's one enable rule
    // (inputControlsEnabled) ---

    @Test
    fun clearAllFilesReturnsToInitialStateKeepingTheLog() {
        val state = DecryptUiState(Application())
        state.inputMode = InputMode.SingleFile
        state.singleFileUri = FakeUri()
        state.singleFileName = "game.cia"
        state.singleFileSize = 123L
        state.lastResult = DecryptResult.Success
        state.percent = 42
        state.singleFileError = "boom"
        state.showThreeDsFormatHelp = true
        state.showClearFilesDialog = true
        state.logLines.addAll(listOf("header", "line one", "line two"))
        state.mirroredLogSize = 2
        assertTrue(state.canClearFiles)

        state.clearAllFiles()

        assertEquals(InputMode.None, state.inputMode)
        assertNull(state.singleFileUri)
        assertNull(state.singleFileName)
        assertEquals(-1L, state.singleFileSize)
        assertNull(state.lastResult)
        assertEquals(0, state.percent)
        assertNull(state.singleFileError)
        assertFalse(state.showThreeDsFormatHelp)
        assertFalse(state.showClearFilesDialog)
        assertEquals(NdsVerdict.Unknown, state.ndsVerdict)
        assertFalse(state.hasFilesAdded)
        assertFalse(state.canClearFiles)
        // The log is exactly as it was.
        assertEquals(listOf("header", "line one", "line two"), state.logLines.toList())
        assertEquals(2, state.mirroredLogSize)
    }

    @Test
    fun clearAllFilesKeepsTheBatchLogAsTheVisibleLog() {
        val state = DecryptUiState(Application())
        state.inputMode = InputMode.MultiPick
        state.multiPickEntries = listOf(
            MultiPickEntryInfo(FakeUri(), "a.cia", 1L),
            MultiPickEntryInfo(FakeUri(), "b.nds", 2L),
        )
        state.batchJob = true
        state.finishedBatchResults = listOf(
            BatchResult("a.cia", DecryptResult.Success),
        )
        state.logLines.add("header")
        state.batchLogLines.addAll(listOf("header", "== 1/2 a.cia ==", "ok"))

        state.clearAllFiles()

        assertEquals(InputMode.None, state.inputMode)
        assertTrue(state.multiPickEntries.isEmpty())
        assertFalse(state.batchJob)
        assertNull(state.finishedBatchResults)
        assertTrue(state.batchLogLines.isEmpty())
        // What the panel showed before the clear (the batch log)
        // is what it shows after: the same lines, under the same
        // header.
        assertEquals(
            listOf("header", "== 1/2 a.cia ==", "ok"),
            state.logLines.toList(),
        )
        assertEquals(2, state.mirroredLogSize)
    }

    @Test
    fun clearAllFilesIsDisabledWhileAJobIsInFlight() {
        val state = DecryptUiState(Application())
        // Nothing added: disabled, and clearing changes nothing.
        assertFalse(state.canClearFiles)
        state.singleFileUri = FakeUri()
        state.inputMode = InputMode.SingleFile
        assertTrue(state.canClearFiles)

        state.jobRunning = true
        assertFalse(state.canClearFiles)
        state.clearAllFiles()
        assertNotNull(state.singleFileUri)

        state.jobRunning = false
        state.preparingBatch = true
        assertFalse(state.canClearFiles)
        state.preparingBatch = false
        state.isRunning = true
        assertFalse(state.canClearFiles)
        state.isRunning = false
        assertTrue(state.canClearFiles)
    }

    @Test
    fun clearControlsAreDisabledWhileAScanOrSniffRuns() {
        // The trash icon uses the Add files button's enable rule
        // exactly (inputControlsEnabled in the state, plus the
        // composition's Bundle pre-start lock): a scan or sniff
        // still settling the showing input disables it too, and
        // clearing is then a no-op.
        val single = DecryptUiState(Application())
        single.inputMode = InputMode.SingleFile
        single.singleFileUri = FakeUri()
        assertTrue(single.inputControlsEnabled)
        assertTrue(single.canClearFiles)

        single.previewLoading = true
        assertFalse(single.inputControlsEnabled)
        assertFalse(single.canClearFiles)
        single.clearAllFiles()
        assertNotNull(single.singleFileUri)

        single.previewLoading = false
        assertTrue(single.inputControlsEnabled)
        assertTrue(single.canClearFiles)

        val multi = DecryptUiState(Application())
        multi.inputMode = InputMode.MultiPick
        multi.multiPickEntries = listOf(MultiPickEntryInfo(FakeUri(), "a.cia", 1L))
        assertTrue(multi.canClearFiles)

        multi.multiPickScanning = true
        assertFalse(multi.inputControlsEnabled)
        assertFalse(multi.canClearFiles)
        multi.clearAllFiles()
        assertEquals(1, multi.multiPickEntries.size)

        multi.multiPickScanning = false
        assertTrue(multi.canClearFiles)

        // A multi-pick whose settle scan threw before publishing
        // anything still counts as the showing input for clearing:
        // its lists are empty, but the trash beside Add files must
        // stay reachable to leave it, and stays disabled while the
        // scan window is still open like every other clear.
        val failed = DecryptUiState(Application())
        failed.inputMode = InputMode.MultiPick
        failed.multiPickScanFailed = true
        assertTrue(failed.hasFilesAdded)
        assertTrue(failed.canClearFiles)
        failed.multiPickScanning = true
        assertFalse(failed.canClearFiles)

        // The trash's clear itself recovers the failed state: it
        // lands back on the pick button with the flag dropped.
        failed.multiPickScanning = false
        failed.clearAllFiles()
        assertEquals(InputMode.None, failed.inputMode)
        assertFalse(failed.multiPickScanFailed)
        assertFalse(failed.hasFilesAdded)
        assertFalse(failed.canClearFiles)

        // The failed-scan term is mode-gated: the flag alone, with
        // no multi-pick showing, never counts as files added.
        val stale = DecryptUiState(Application())
        stale.multiPickScanFailed = true
        assertFalse(stale.hasFilesAdded)
        assertFalse(stale.canClearFiles)
    }

    @Test
    fun pendingDeliveryForAClearedFileIsDropped() {
        val cleared = FakeUri()
        val other = FakeUri()
        var released = false
        val slot = mutableStateOf<IncomingFile?>(
            IncomingFile(cleared, releaseGrant = { released = true }),
        )
        dropPendingDeliveriesForUris(slot, setOf(cleared))
        assertNull(slot.value)
        assertTrue(released)

        // A pending delivery for a file that was not cleared
        // stays in the slot, its grant share untouched.
        var otherReleased = false
        val otherSlot = mutableStateOf<IncomingFile?>(
            IncomingFile(other, releaseGrant = { otherReleased = true }),
        )
        dropPendingDeliveriesForUris(otherSlot, setOf(cleared))
        assertSame(other, otherSlot.value?.uri)
        assertFalse(otherReleased)
    }

    // --- a failed bundle probe drops its delivery identity-
    // checked: the slot's own delivery is released and cleared,
    // a successor in the slot is left alone (the fx-sk10-ui R69
    // drop the tab effects run on an unsettled probe) ---

    @Test
    fun dropIncomingIfCurrentReleasesOnlyTheSlotHolder() {
        val mine = IncomingFile(FakeUri(), releaseGrant = {})
        var released = false
        val dropping = IncomingFile(
            mine.uri, releaseGrant = { released = true },
        )
        val slot = mutableStateOf<IncomingFile?>(dropping)
        assertTrue(dropIncomingIfCurrent(slot, dropping))
        assertNull(slot.value)
        assertTrue(released)

        var successorReleased = false
        val successor = IncomingFile(
            FakeUri(), releaseGrant = { successorReleased = true },
        )
        val held = mutableStateOf<IncomingFile?>(successor)
        assertFalse(dropIncomingIfCurrent(held, dropping))
        assertSame(successor, held.value)
        assertFalse(successorReleased)
    }

    // --- every multi-pick removal bumps inputChangeGeneration,
    // including the partial ones that reset nothing: MainActivity's
    // restored-delivery probe snapshots the counter, and a survivor
    // must not publish over a selection shrunk while it ran
    // (fx-sk10-ui R70) ---

    @Test
    fun partialMultiPickRemovalBumpsTheInputChangeCounter() {
        val state = DecryptUiState(Application())
        state.inputMode = InputMode.MultiPick
        val first = MultiPickEntryInfo(FakeUri(), "a.cia", 1L)
        val second = MultiPickEntryInfo(FakeUri(), "b.cia", 2L)
        val third = MultiPickEntryInfo(FakeUri(), "c.cia", 3L)
        state.multiPickEntries = listOf(first, second, third)
        val before = state.inputChangeGeneration

        state.removeMultiPickEntry(first)

        assertEquals(2, state.multiPickEntries.size)
        assertEquals(InputMode.MultiPick, state.inputMode)
        assertEquals(before + 1, state.inputChangeGeneration)
    }
}
