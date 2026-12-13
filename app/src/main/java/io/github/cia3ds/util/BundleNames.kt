// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

// Tar entry naming for bundles this app writes, Azahar's bundler's
// own rules (loader.cpp entry naming): "{TID:016X} - {short
// title}.{ext}", title characters < 0x20, 0x7F and /\:*?"<>|
// replaced by '_', the title cut on a UTF-8 boundary so the whole
// name fits the 99-byte tar name field with room for a " (n)"
// duplicate suffix. Pure, like PackMatch.

// The characters a bundle entry title may not carry (Azahar's
// sanitise set, shared by the entry namer, the bundle file name
// and the unpack file name below, widened to the provider-bound
// name set in FileNames: C1 controls and the bidi/line separators
// a crafted title or entry name could otherwise smuggle into a
// bundle entry name or an unpacked file name).
private fun isEntryTitleCharBad(c: Char): Boolean =
    c.isUnsafeFileNameChar()

fun sanitiseTitleForEntry(title: String): String =
    title.map { if (isEntryTitleCharBad(it)) '_' else it }.joinToString("")

// The entry name for one part. extension is "cci" | "cxi" | "cia"
// (lowercase, no dot -- Azahar's main/CIA selection is
// case-sensitive lowercase, so the writer's names are too).
// taken holds the entry names already assigned in this bundle
// (exact, case-sensitive -- tar names are); the winner is recorded
// in it. Budget: 16 (title ID) + 3 (" - ") + 1 (".") + extension
// + the duplicate suffix, held back at 5 bytes minimum (" (1)")
// and growing with the suffix inside the loop, so every candidate
// fits the 99-byte field.
fun bundleEntryName(
    titleIdHex: String,
    shortTitle: String?,
    extension: String,
    taken: MutableSet<String>,
): String {
    val ext = extension.lowercase(Locale.ROOT).removePrefix(".")
    val name0 = upperTitleId(titleIdHex)
    val title = shortTitle?.let { sanitiseTitleForEntry(it) } ?: ""
    // The stem for a duplicate suffix of the given length: the
    // title budget shrinks as the suffix grows past the 5 bytes
    // held back for the first candidate, so " (100)" (6 bytes)
    // still fits the 99-byte field instead of writing a 100-byte
    // name the writer refuses.
    fun stemFor(suffixLength: Int): String {
        if (title.isEmpty()) return name0
        val budget =
            99 - (16 + 3 + suffixLength.coerceAtLeast(5) + 1 + ext.length)
        return name0 + " - " + truncateUtf8(title, budget.coerceAtLeast(0))
    }
    var candidate = "${stemFor(0)}.$ext"
    var suffix = 1
    while (candidate in taken) {
        val suffixText = " ($suffix)"
        candidate = "${stemFor(suffixText.length)}$suffixText.$ext"
        suffix += 1
    }
    taken += candidate
    return candidate
}

// Cuts text to at most maxBytes of UTF-8, dropping a trailing
// multi-byte character the cut lands inside (its lead byte and any
// continuation bytes already kept go with it), so the result is
// always valid UTF-8.
private fun truncateUtf8(text: String, maxBytes: Int): String {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return text
    var end = maxBytes
    while (end > 0) {
        // Start of the last character ending at end.
        var start = end - 1
        while (start > 0 && (bytes[start].toInt() and 0xC0) == 0x80) {
            start -= 1
        }
        val lead = bytes[start].toInt() and 0xFF
        val need = when {
            lead < 0x80 -> 1
            lead >= 0xF0 -> 4
            lead >= 0xE0 -> 3
            else -> 2
        }
        if (start + need <= end) break
        end = start
    }
    return String(bytes, 0, end, Charsets.UTF_8)
}

// The suggested name for the bundle file itself (the CreateDocument
// suggestion in the Pack tab): the base game's name with the same
// sanitise set, leading/trailing dots and spaces trimmed, "bundle"
// when nothing usable is left. The filename template does not
// apply to bundles -- Pack names its output after the base game
// (see the Settings help text) -- and the provider may uniquify
// the suggestion; the returned uri is authoritative.
fun suggestedBundleFileName(displayStem: String, extension: String): String {
    val ext = extension.lowercase(Locale.ROOT).removePrefix(".")
    val stem = sanitiseTitleForEntry(displayStem)
        .trim { it == '.' || it.isWhitespace() }
    // The whole suggestion (stem + extension) fits the 255 UTF-8
    // byte provider limit, like sanitizeArchiveEntryName: a
    // max-length provider stem swapping .cci for .bcci must not
    // push the suggestion past it and fail at CreateDocument.
    val cleanStem = stem.ifBlank { "bundle" }
    val suffix = ".$ext"
    val stemBudget = 255 - suffix.toByteArray(Charsets.UTF_8).size
    var cappedStem = truncateUtf8(cleanStem, stemBudget.coerceAtLeast(0))
    // Past the cap the same capped-return treatment as
    // sanitizeArchiveEntryName: the cut can land after an embedded
    // copy of the suffix or inside a dot/space run, so strip the
    // embedded suffix again and re-trim, or the appended suffix
    // doubles it or lands after a trailing dot/space.
    if (cleanStem.toByteArray(Charsets.UTF_8).size > stemBudget &&
        suffix.isNotEmpty()
    ) {
        while (cappedStem.endsWith(suffix, ignoreCase = true)) {
            cappedStem = cappedStem.dropLast(suffix.length)
        }
        cappedStem = cappedStem.trimEnd { it == '.' || it.isWhitespace() }
    }
    return cappedStem + suffix
}

// The file name an unpacked entry is written under in the chosen
// folder: the entry's own name with the sanitise set replaced by
// '_' (Azahar's extractor does the same), leading/trailing dots
// and spaces stripped in any order (so no hidden file, no ".."
// and no dots-space residue can be formed), "file" when nothing
// usable remains, and the whole name capped at the 255 UTF-8
// byte provider limit, stem-truncated beside its extension, so
// createFile never refuses a long bundled entry name. No
// subfolders are ever created: a '/'
// in a foreign entry name already became '_' above.
fun sanitiseUnpackFileName(entryName: String): String {
    val cleaned = sanitiseTitleForEntry(entryName)
        .trim { it == '.' || it == ' ' }
    val name = cleaned.ifBlank { "file" }
    if (name.toByteArray(Charsets.UTF_8).size <= 255) return name
    // Past the cap: the stem gives way beside the extension, like
    // sanitizeArchiveEntryName and suggestedBundleFileName above;
    // an extension that alone fills the cap takes the whole name's
    // first 255 bytes instead.
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    val extBytes = ext.toByteArray(Charsets.UTF_8).size
    // Both capped returns trim trailing dots/spaces again: a cut
    // can land inside an interior dot/space run, where the trim
    // above (the name's own end) never reached.
    if (extBytes >= 255) {
        return truncateUtf8(name, 255)
            .trimEnd { it == '.' || it == ' ' }
            .ifBlank { "file" }
    }
    // The stem truncation can land right after an embedded copy
    // of the extension (247 a's + ".cia" + 50 b's + ".cia" caps
    // the stem at exactly the embedded ".cia"): strip again
    // after the cut or the appended ext doubles it.
    var cappedStem = truncateUtf8(stem, (255 - extBytes).coerceAtLeast(0))
    while (ext.isNotEmpty() && cappedStem.endsWith(ext, ignoreCase = true)) {
        cappedStem = cappedStem.dropLast(ext.length)
    }
    return (cappedStem + ext)
        .trimEnd { it == '.' || it == ' ' }
        .ifBlank { "file" }
}

// Azahar's Z3DSMetadata binary (zstd_compression.cpp AsBinary):
// a version byte (1), then items {type 1, name length u8, data
// length u16 LE, name bytes, data bytes}, then a 4-zero-byte
// terminator. Azahar writes its items in unordered-map order;
// this builder pins the fixed order titleinfo, mainfile, bundler,
// date so the blob is reproducible (readers parse by name, so the
// order does not matter to them). titleinfo is the 24-byte LE
// TitleInfo struct {tid u64, size u64, version u16, unused u16,
// type u32 0}: size is the main entry's NCCH content bytes when
// the sniff has them (the caller passes the sniffed contentSize,
// as Azahar writes); when it does not (a CIA main, whose sniff
// carries no content size) the caller passes the base source
// file's byte size instead -- exact for a part the job passes
// through unchanged, approximate for one it decrypts and rebuilds
// (the produced size is unknown until the job runs). The field is
// metadata only either way. version the NCCH header version.
// bundler and date are the caller's strings
// (the log-menu date pattern: SimpleDateFormat with Locale.US in
// UTC, "%Y-%m-%dT%H:%M:%SZ").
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
