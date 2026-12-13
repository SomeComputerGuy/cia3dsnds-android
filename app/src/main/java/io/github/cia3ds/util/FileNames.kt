// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import java.util.Locale

fun String.isThreeDsRomName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".cci") || lower.endsWith(".3ds")
}

fun String.isNdsRomName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".nds") || lower.endsWith(".dsi") || lower.endsWith(".srl")
}

fun String.isCiaName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".cia")
}

fun String.isWiiuImageName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".wud") || lower.endsWith(".wux")
}

fun isWiiuProbeInput(fileName: String?, isFolderInput: Boolean): Boolean =
    isFolderInput || fileName?.isWiiuImageName() == true

fun String.isSupportedInputName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.isCiaName() || lower.isThreeDsRomName() || lower.isNdsRomName() ||
        lower.isWiiuImageName()
}

private val ARCHIVE_SUFFIX_KINDS = listOf(
    ".tar.gz" to ArchiveIconKind.Tgz,
    ".tar.bz2" to ArchiveIconKind.Bz2,
    ".tar.xz" to ArchiveIconKind.Xz,
    ".tar.zst" to ArchiveIconKind.Zst,
    ".tar.lzma" to ArchiveIconKind.Lzma,
    ".zip" to ArchiveIconKind.Zip,
    ".7z" to ArchiveIconKind.SevenZ,
    ".rar" to ArchiveIconKind.Rar,
    ".tar" to ArchiveIconKind.Tar,
    ".tgz" to ArchiveIconKind.Tgz,
    ".tbz2" to ArchiveIconKind.Bz2,
    ".tbz" to ArchiveIconKind.Bz2,
    ".txz" to ArchiveIconKind.Xz,
    ".tzst" to ArchiveIconKind.Zst,
    ".gz" to ArchiveIconKind.Gz,
    ".bz2" to ArchiveIconKind.Bz2,
    ".xz" to ArchiveIconKind.Xz,
    ".lzma" to ArchiveIconKind.Lzma,
    ".zst" to ArchiveIconKind.Zst,
)

private val ARCHIVE_SUFFIXES = ARCHIVE_SUFFIX_KINDS.map { it.first }

private val COMPRESSION_SUFFIXES = listOf(".gz", ".bz2", ".xz", ".lzma", ".zst")

fun String.isArchiveName(): Boolean {
    val lower = substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
    return ARCHIVE_SUFFIXES.any { lower.endsWith(it) }
}

private val MULTI_VOLUME_SUFFIX = Regex(
    """\.part\d+\.rar|\.r\d\d|\.(?:7z|zip|tar|rar)\.\d{3}|\.z(?!64)\d\d""",
    RegexOption.IGNORE_CASE,
)

fun String.isMultiVolumeArchiveName(): Boolean {
    val leaf = substringAfterLast('/').substringAfterLast('\\')
    return MULTI_VOLUME_SUFFIX.findAll(leaf).any { it.range.last == leaf.length - 1 }
}

internal fun Char.isUnsafeFileNameChar(): Boolean =
    code < 0x20 || code in 0x7F..0x9F ||
        this in "/\\:*?\"<>|"

fun archiveGroupedBaseName(archiveName: String): String {
    var base = archiveName.substringAfterLast('/').substringAfterLast('\\').trim()
    while (true) {
        val lower = base.lowercase(Locale.ROOT)
        val suffix = ARCHIVE_SUFFIXES.firstOrNull { lower.endsWith(it) } ?: break
        base = base.dropLast(suffix.length)
    }
    val cleaned = base
        .filter { !it.isUnsafeFileNameChar() }
        .trim()
        .trimEnd { it == '.' || it.isWhitespace() }
    return cleaned.takeUtf8Bytes(255).trim()
        .trimEnd { it == '.' || it.isWhitespace() }
        .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "archive"
}

fun rawArchiveEntryName(archiveName: String): String {
    val fileName = archiveName.substringAfterLast('/').substringAfterLast('\\').trim()
    val lower = fileName.lowercase(Locale.ROOT)
    val suffix = COMPRESSION_SUFFIXES.firstOrNull { lower.endsWith(it) }
    val base = if (suffix != null) fileName.dropLast(suffix.length) else fileName
    return base.ifBlank { "archive" }
}

private fun String.utf8ByteLength(): Int {
    var total = 0
    var i = 0
    while (i < length) {
        val c = this[i]
        when {
            c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate() -> {
                total += 4
                i += 2
            }
            c.code < 0x80 -> {
                total += 1
                i += 1
            }
            c.code < 0x800 -> {
                total += 2
                i += 1
            }
            else -> {
                total += 3
                i += 1
            }
        }
    }
    return total
}

internal fun String.takeUtf8Bytes(maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    var total = 0
    var i = 0
    while (i < length) {
        val c = this[i]
        val pair = c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()
        val bytes = when {
            pair -> 4
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            else -> 3
        }
        if (total + bytes > maxBytes) break
        total += bytes
        i += if (pair) 2 else 1
    }
    return if (i == length) this else substring(0, i)
}

fun sanitizeArchiveEntryName(rawName: String, fallbackBase: String): String {
    var name = rawName.substringAfterLast('/').substringAfterLast('\\')
        .filter { !it.isUnsafeFileNameChar() }
        .trimEnd { it == '.' || it.isWhitespace() }
    if (name.isBlank()) {
        name = fallbackBase.filter { !it.isUnsafeFileNameChar() }
            .trimEnd { it == '.' || it.isWhitespace() }
    }
    if (name.isBlank()) return "archive"
    if (name.utf8ByteLength() <= 255) return name
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    val extBytes = ext.utf8ByteLength()
    if (extBytes >= 255) return name.takeUtf8Bytes(255)
    return stem.takeUtf8Bytes(255 - extBytes) + ext
}

fun sanitizeArchiveEntryPath(rawName: String, fallbackBase: String): String {
    val isDirectory = rawName.endsWith('/') || rawName.endsWith('\\')
    val segments = rawName.replace('\\', '/')
        .split('/')
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .map { sanitizeArchiveEntryName(it, fallbackBase) }
    if (segments.isEmpty()) {
        val fallback = sanitizeArchiveEntryName(rawName, fallbackBase)
        return if (isDirectory) "$fallback/" else fallback
    }
    val path = segments.joinToString("/")
    return if (isDirectory) "$path/" else path
}

enum class PickFileKind { Archive, Supported, Unsupported, WiiuImage }

fun classifyPickedName(name: String?): PickFileKind = when {
    name == null -> PickFileKind.Unsupported
    name.isWiiuImageName() -> PickFileKind.WiiuImage
    name.isSupportedInputName() -> PickFileKind.Supported
    name.isArchiveName() || name.isMultiVolumeArchiveName() -> PickFileKind.Archive
    else -> PickFileKind.Unsupported
}

data class MultiPickSplit(
    val supportedIndices: List<Int>,
    val skippedArchiveIndices: List<Int>,
    val skippedUnsupportedIndices: List<Int>,
    val skippedWiiuIndices: List<Int> = emptyList(),
)

fun multiPickSplit(names: List<String?>): MultiPickSplit {
    val supported = mutableListOf<Int>()
    val skippedArchive = mutableListOf<Int>()
    val skippedUnsupported = mutableListOf<Int>()
    val skippedWiiu = mutableListOf<Int>()
    names.forEachIndexed { index, name ->
        when (classifyPickedName(name)) {
            PickFileKind.Supported -> supported += index
            PickFileKind.Archive -> skippedArchive += index
            PickFileKind.WiiuImage -> skippedWiiu += index
            PickFileKind.Unsupported -> skippedUnsupported += index
        }
    }
    return MultiPickSplit(supported, skippedArchive, skippedUnsupported, skippedWiiu)
}

fun inputExtensionOf(displayName: String): String =
    displayName.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)

fun String.isBundleName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".bcci") || lower.endsWith(".bcxi") || lower.endsWith(".bcia")
}

fun String.isPackRomName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.isCiaName() || lower.isThreeDsRomName() ||
        lower.endsWith(".cxi") || lower.endsWith(".app")
}

enum class ArchiveIconKind { Zip, SevenZ, Rar, Tar, Tgz, Bz2, Xz, Gz, Zst, Lzma, Unknown }

fun archiveIconKindOf(name: String?): ArchiveIconKind {
    val leaf = (name ?: return ArchiveIconKind.Unknown)
        .substringAfterLast('/').substringAfterLast('\\')
    val lower = leaf.lowercase(Locale.ROOT)
    val volume = MULTI_VOLUME_SUFFIX.findAll(lower)
        .firstOrNull { it.range.last == lower.length - 1 }
    if (volume != null) {
        return when {
            lower.contains(".7z.") -> ArchiveIconKind.SevenZ
            lower.contains(".tar.") -> ArchiveIconKind.Tar
            volume.value.startsWith(".z", ignoreCase = true) -> ArchiveIconKind.Zip
            else -> ArchiveIconKind.Rar
        }
    }
    return ARCHIVE_SUFFIX_KINDS.firstOrNull { (suffix, _) -> lower.endsWith(suffix) }?.second
        ?: ArchiveIconKind.Unknown
}
