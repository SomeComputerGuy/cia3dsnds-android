package io.github.cia3ds.service

import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.SessionInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object AppLog {
    private const val MAX_LINES = 300_000
    private const val TRIM_LINES = 100_000

    private val headerLines = SessionInfo.header()
    private val _lines = MutableStateFlow(headerLines)
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    val listState = LazyListState()
    val following = mutableStateOf(true)

    private var itemOpen = false

    @Synchronized
    fun append(line: String) {
        var cur = _lines.value
        if (cur.size >= MAX_LINES) {
            val keepFrom = headerLines.size + TRIM_LINES
            cur = cur.subList(0, headerLines.size) +
                "... $TRIM_LINES lines dropped" +
                cur.subList(keepFrom, cur.size)
        }
        _lines.value = cur + line
    }

    fun uiLine(ctx: Context, line: String) {
        append(line)
        LogStream.appendUiLine(ctx, line)
    }

    @Synchronized
    fun beginItem(index: Int, total: Int, name: String) {
        if (itemOpen) append("")
        append("== ${index + 1}/$total $name ==")
        itemOpen = true
    }

    @Synchronized
    fun closeSections() {
        itemOpen = false
    }

    fun finishSummary(
        results: List<BatchResult>,
        summaryLine: (ok: Int, skipped: Int, failed: Int) -> String,
        fallbackLine: (BatchResult) -> List<String> = { emptyList() },
        alreadyDecryptedWord: () -> String,
        cancelledWord: () -> String,
    ): List<String> {
        closeSections()
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.count { it.result is DecryptResult.Failure }
        val summary = mutableListOf("", summaryLine(ok, skipped, failed))
        results.forEach { r ->
            when (val result = r.result) {
                is DecryptResult.Success ->
                    fallbackLine(r).forEach { summary += "${r.name}: $it" }
                is DecryptResult.AlreadyDecrypted ->
                    summary += "${r.name}: ${alreadyDecryptedWord()}"
                is DecryptResult.Cancelled ->
                    summary += "${r.name}: ${cancelledWord()}"
                is DecryptResult.Failure -> summary += "${r.name}: ${result.message}"
            }
        }
        summary.forEach { append(it) }
        return summary
    }

    @Synchronized
    fun reset() {
        _lines.value = headerLines
        itemOpen = false
        following.value = true
    }
}
