// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.util.panelLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class BatchLog(
    header: List<String>,
    private val maxLinesPerItem: Int = DEFAULT_MAX_LINES_PER_ITEM,
    val isPackJob: Boolean = false,
) {

    private class Section(val bodyStart: Int) {
        var stored = 0
        var dropped = 0
    }

    data class CursorRead(
        val lines: List<String>,
        val cursor: Int,
        val resynced: Boolean,
    )

    data class BodyRead(
        val lines: List<String>,
        val offset: Int,
        val resynced: Boolean,
        val found: Boolean,
    )

    private val lines = header.map { panelLine(it) }.toMutableList()
    private val sections = mutableListOf<Section>()
    private var sectionsEnded = false

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun closeSection(section: Section) {
        if (section.dropped > 0) {
            lines += "... ${section.dropped} lines dropped"
            section.stored++
            section.dropped = 0
        }
    }

    @Synchronized
    fun readFrom(cursor: Int): CursorRead {
        return if (cursor < 0 || cursor > lines.size) {
            CursorRead(lines.toList(), lines.size, resynced = true)
        } else {
            CursorRead(lines.subList(cursor, lines.size).toList(), lines.size, resynced = false)
        }
    }

    @Synchronized
    fun bodyFrom(itemIndex: Int, offset: Int): BodyRead {
        val section = sections.getOrNull(itemIndex)
            ?: return BodyRead(emptyList(), offset, resynced = false, found = false)
        val resynced = offset < 0 || offset > section.stored
        val from = if (resynced) 0 else offset
        val slice = lines.subList(section.bodyStart + from, section.bodyStart + section.stored).toList()
        return BodyRead(slice, section.stored, resynced, found = true)
    }

    @Synchronized
    fun beginItem(index: Int, total: Int, name: String) {
        sections.lastOrNull()?.let { closeSection(it) }
        val escapedName = panelLine(name)
        if (sections.isEmpty()) {
            lines += "== ${index + 1}/$total $escapedName =="
        } else {
            lines += ""
            lines += "== ${index + 1}/$total $escapedName =="
        }
        sections += Section(lines.size)
        _version.value++
    }

    @Synchronized
    fun closeSections() {
        sections.lastOrNull()?.let { closeSection(it) }
        sectionsEnded = true
        _version.value++
    }

    @Synchronized
    fun append(line: String) {
        val escaped = panelLine(line)
        val section = if (sectionsEnded) null else sections.lastOrNull()
        if (section == null) {
            lines += escaped
        } else if (section.stored < maxLinesPerItem) {
            lines += escaped
            section.stored++
        } else {
            section.dropped++
        }
        _version.value++
    }

    @Synchronized
    fun finish(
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
        val escapedSummary = summary.map { panelLine(it) }
        lines.addAll(escapedSummary)
        _version.value++
        return escapedSummary
    }

    companion object {
        const val DEFAULT_MAX_LINES_PER_ITEM = 50_000
    }
}
