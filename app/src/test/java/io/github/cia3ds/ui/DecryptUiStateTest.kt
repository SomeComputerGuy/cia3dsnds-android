// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.ui

import android.app.Application
import android.net.FakeUri
import androidx.compose.runtime.mutableStateOf
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.service.BatchResult
import io.github.cia3ds.service.MultiPickEntryInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DecryptUiStateTest {

    @Test
    fun wiiuOutputNameComesFromTheInputFolderName() {
        assertEquals(
            "Super Smash Bros for Wii U [Game] [0005000010144F00]",
            wiiuOutputBaseNameOf(
                "Super Smash Bros for Wii U [Game] [0005000010144F00]",
                "ignored.wud",
            ),
        )
        assertEquals(
            "installed folder",
            wiiuOutputBaseNameOf("  installed folder  ", null),
        )
    }

    @Test
    fun wiiuOutputNameComesFromTheInputFileNameWithoutItsExtension() {
        assertEquals(
            "Legend of Zelda, The - The Wind Waker HD (USA)",
            wiiuOutputBaseNameOf(
                null,
                "Legend of Zelda, The - The Wind Waker HD (USA).wux",
            ),
        )
        assertEquals("my.game", wiiuOutputBaseNameOf(null, "my.game.wud"))
        assertEquals("decrypted", wiiuOutputBaseNameOf(null, null))
        assertEquals("decrypted", wiiuOutputBaseNameOf(" ", ".wux"))
    }

    @Test
    fun droppedArchiveSessionIsReplacedOnNextUse() {
        val state = DecryptUiState(Application())
        val first = state.archiveSessionOrCreate()
        assertSame(first, state.archiveSessionOrCreate())
        state.dropArchiveSession(first)
        val second = state.archiveSessionOrCreate()
        assertNotSame(first, second)
    }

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
        assertEquals(
            listOf("header", "== 1/2 a.cia ==", "ok"),
            state.logLines.toList(),
        )
        assertEquals(2, state.mirroredLogSize)
    }

    @Test
    fun clearAllFilesIsDisabledWhileAJobIsInFlight() {
        val state = DecryptUiState(Application())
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

        val failed = DecryptUiState(Application())
        failed.inputMode = InputMode.MultiPick
        failed.multiPickScanFailed = true
        assertTrue(failed.hasFilesAdded)
        assertTrue(failed.canClearFiles)
        failed.multiPickScanning = true
        assertFalse(failed.canClearFiles)

        failed.multiPickScanning = false
        failed.clearAllFiles()
        assertEquals(InputMode.None, failed.inputMode)
        assertFalse(failed.multiPickScanFailed)
        assertFalse(failed.hasFilesAdded)
        assertFalse(failed.canClearFiles)
    }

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
