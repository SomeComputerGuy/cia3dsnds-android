package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class AppLogTest {

    @Before
    fun resetLog() {
        AppLog.reset()
    }

    @Test
    fun appendKeepsLinesInOrder() {
        AppLog.append("one")
        AppLog.append("two")
        assertEquals(listOf("one", "two"), AppLog.lines.value)
    }

    @Test
    fun beginItemSeparatesItems() {
        AppLog.beginItem(0, 2, "a.cia")
        AppLog.append("body")
        AppLog.beginItem(1, 2, "b.cia")
        assertEquals(
            listOf("== 1/2 a.cia ==", "body", "", "== 2/2 b.cia =="),
            AppLog.lines.value,
        )
    }

    @Test
    fun beginItemAfterCloseSectionsHasNoBlankLine() {
        AppLog.beginItem(0, 1, "a.cia")
        AppLog.closeSections()
        AppLog.beginItem(0, 1, "b.cia")
        assertEquals(
            listOf("== 1/1 a.cia ==", "== 1/1 b.cia =="),
            AppLog.lines.value,
        )
    }

    @Test
    fun finishSummaryAppendsAndReturnsSummary() {
        val summary = AppLog.finishSummary(
            listOf(
                BatchResult("a.cia", DecryptResult.Success),
                BatchResult("b.cia", DecryptResult.Failure("nope")),
            ),
            { ok, skipped, failed -> "done $ok $skipped $failed" },
            alreadyDecryptedWord = { "already" },
            cancelledWord = { "cancelled" },
        )
        assertEquals(listOf("", "done 1 0 1", "b.cia: nope"), summary)
        assertEquals(summary, AppLog.lines.value)
    }

    @Test
    fun resetRestoresFollowing() {
        AppLog.following.value = false
        AppLog.append("x")
        AppLog.reset()
        assertEquals(emptyList<String>(), AppLog.lines.value)
        assertEquals(true, AppLog.following.value)
    }
}
