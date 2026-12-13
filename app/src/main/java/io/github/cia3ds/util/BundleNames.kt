// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

fun sanitiseTitleForEntry(title: String): String =
    title.map {
        if (it.code < 0x20 || it.code == 0x7F || it in "/\\:*?\"<>|") '_' else it
    }.joinToString("")

fun bundleEntryName(
    titleIdHex: String,
    shortTitle: String?,
    extension: String,
    taken: MutableSet<String>,
): String {
    val ext = extension.lowercase(Locale.ROOT).removePrefix(".")
    val name0 = upperTitleId(titleIdHex)
    val title = shortTitle?.let { sanitiseTitleForEntry(it) } ?: ""
    val budget = 99 - (16 + 3 + 5 + 1 + ext.length)
    val stem = if (title.isEmpty()) {
        name0
    } else {
        name0 + " - " + title.takeUtf8Bytes(budget)
    }
    var candidate = "$stem.$ext"
    var suffix = 1
    while (candidate in taken) {
        candidate = "$stem ($suffix).$ext"
        suffix += 1
    }
    taken += candidate
    return candidate
}

fun suggestedBundleFileName(displayStem: String, extension: String): String {
    val ext = extension.lowercase(Locale.ROOT).removePrefix(".")
    val stem = sanitiseTitleForEntry(displayStem)
        .trim { it == '.' || it.isWhitespace() }
    val cleanStem = stem.ifBlank { "bundle" }
    val suffix = ".$ext"
    val stemBudget = 255 - suffix.toByteArray(Charsets.UTF_8).size
    return cleanStem.takeUtf8Bytes(stemBudget.coerceAtLeast(0)) + suffix
}

fun sanitiseUnpackFileName(entryName: String): String {
    val cleaned = sanitiseTitleForEntry(entryName)
        .trim { it == '.' || it == ' ' }
    val name = cleaned.ifBlank { "file" }
    if (name.toByteArray(Charsets.UTF_8).size <= 255) return name
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    val extBytes = ext.toByteArray(Charsets.UTF_8).size
    if (extBytes >= 255) return name.takeUtf8Bytes(255).ifBlank { "file" }
    return (stem.takeUtf8Bytes(255 - extBytes) + ext).ifBlank { "file" }
}

fun buildBundleMetadata(
    mainTitleIdHex: String,
    mainSize: Long,
    mainRawVersion: Int,
    mainEntryName: String,
    bundler: String,
    dateUtc: String,
): ByteArray {
    val titleInfo = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
        putLong(java.lang.Long.parseUnsignedLong(mainTitleIdHex, 16))
        putLong(mainSize)
        putShort(mainRawVersion.toShort())
        putShort(0)
        putInt(0)
    }.array()
    val out = mutableListOf<Byte>()
    out += 0x01.toByte()
    fun item(name: String, data: ByteArray) {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        out += 0x01.toByte()
        out += nameBytes.size.toByte()
        out += (data.size and 0xFF).toByte()
        out += ((data.size shr 8) and 0xFF).toByte()
        nameBytes.forEach { out += it }
        data.forEach { out += it }
    }
    item("titleinfo", titleInfo)
    item("mainfile", mainEntryName.toByteArray(Charsets.UTF_8))
    item("bundler", bundler.toByteArray(Charsets.UTF_8))
    item("date", dateUtc.toByteArray(Charsets.UTF_8))
    repeat(4) { out += 0.toByte() }
    return out.toByteArray()
}
