// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import java.util.Locale

// File-name policy for picked inputs (single files, archive entries
// and incoming intents): which names are 3DS ROMs, plain NDS/DSi
// ROMs, CIA files or archives. Lives beside ZipArchive, the main
// consumer, so the extension lists exist exactly once. Every helper
// accepts a plain file name or an archive entry path
// ("folder/game.cci").

// A ".cci" is the same NCSD cartridge image as a ".3ds", just under the
// other usual name, so input-name checks treat the two alike.
fun String.isThreeDsRomName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".cci") || lower.endsWith(".3ds")
}

// Plain NDS/DSi ROM names (a DSiWare title inside a .cia does not
// qualify; only the sniff or the TWL prefix test can tell those).
fun String.isNdsRomName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".nds") || lower.endsWith(".dsi") || lower.endsWith(".srl")
}

fun String.isCiaName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".cia")
}

// Every file name the single-file picker and incoming intents accept.
fun String.isSupportedInputName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.isCiaName() || lower.isThreeDsRomName() || lower.isNdsRomName()
}

// The archive suffixes the pickers offer, each with the icon kind
// its format draws (see archiveIconKindOf): the plain containers,
// the compressed-tar spellings, and the single compression
// suffixes a lone ROM can carry ("game.nds.gz"). A suffix is how a
// picked file becomes an archive candidate (its first bytes are
// then read to pick the reader) and, for the formats with no
// reliable magic (v7 tar, .lzma alone), the only signal there is.
// The one table both reads use: ARCHIVE_SUFFIXES (the picker and
// name-derivation lists) is its suffixes in order, and the icon
// kind is its second column -- a compressed tar takes its
// compression's kind. Longer spellings come before the single
// suffixes they end in, so the first match is the whole spelling.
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

// The single-file compression suffixes: stripping one from an
// archive name derives the raw entry's name ("game.nds.gz" is the
// ROM "game.nds" behind a gzip filter).
private val COMPRESSION_SUFFIXES = listOf(".gz", ".bz2", ".xz", ".lzma", ".zst")

fun String.isArchiveName(): Boolean {
    val lower = substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
    return ARCHIVE_SUFFIXES.any { lower.endsWith(it) }
}

// True when the name says the file is one volume of a multi-part
// archive (".part1.rar", ".r00", ".7z.001", ".zip.001", ".z01"): the
// picker hands over one document per pick, so a volume on its own
// can never be read whole. A container-named volume is refused as
// multi-volume before any scan runs (see Archives.scanArchive and
// isContainerMultiVolumeArchiveName below); a bare ".rNN" / ".zNN"
// name reaches the scan's head-bytes magic gate first. The bare
// spellings follow the RAR and ZIP volume schemes, with one
// exception: ".z64" is the N64 ROM extension, not ZIP volume 64, so
// a bare ".z64" name is an ordinary non-game file here (the scan
// still refuses a bare volume whose head bytes carry its family's
// archive magic -- see Archives.bareVolumeMagicMatches).
private val MULTI_VOLUME_SUFFIX = Regex(
    """\.part\d+\.rar|\.r\d\d|\.(?:7z|zip|tar|rar)\.\d{3}|\.z(?!64)\d\d""",
    RegexOption.IGNORE_CASE,
)

fun String.isMultiVolumeArchiveName(): Boolean {
    val leaf = substringAfterLast('/').substringAfterLast('\\')
    return MULTI_VOLUME_SUFFIX.findAll(leaf).any { it.range.last == leaf.length - 1 }
}

// True when the name says the file is one volume of a multi-part
// archive under a NAMED container (".part1.rar", ".7z.001",
// ".zip.001", ".tar.001", ".rar.001"): the volumes the scan refuses
// by name alone, before reading anything (see Archives.scanArchive).
// A bare ".rNN" / ".zNN" name is not here: alone it is ambiguous
// ("game.r00" can be a renamed tar), so the scan lets it reach the
// head-bytes magic gate and refuses it only when its bytes confirm
// the family (Archives.bareVolumeMagicMatches).
private val CONTAINER_MULTI_VOLUME_SUFFIX = Regex(
    """\.part\d+\.rar|\.(?:7z|zip|tar|rar)\.\d{3}""",
    RegexOption.IGNORE_CASE,
)

fun String.isContainerMultiVolumeArchiveName(): Boolean {
    val leaf = substringAfterLast('/').substringAfterLast('\\')
    return CONTAINER_MULTI_VOLUME_SUFFIX.findAll(leaf).any { it.range.last == leaf.length - 1 }
}

// The bare RAR/ZIP volume suffixes (".r00", ".z01", ".z64") with no
// container named before them: the names the scan checks against
// the head bytes' archive magic before refusing multi-volume (see
// Archives.bareVolumeMagicMatches), ".z64" included -- a ".z64"
// carrying PK magic is a renamed ZIP volume, whatever its name
// alone says.
private val BARE_MULTI_VOLUME_SUFFIX = Regex(
    """\.(?:r|z)\d\d""",
    RegexOption.IGNORE_CASE,
)

fun String.hasBareMultiVolumeSuffix(): Boolean {
    val leaf = substringAfterLast('/').substringAfterLast('\\')
    return BARE_MULTI_VOLUME_SUFFIX.findAll(leaf).any { it.range.last == leaf.length - 1 }
}

// The characters a name handed to a provider must not carry: the
// FAT set a destination SD card refuses (`:*?"<>|` plus the path
// separators -- legal in a picked ext4/cloud name, so they must
// not ride there only to fail) and the C0/C1/DEL controls with
// the line-separator and bidi controls the panel escape masks
// (the embedding/override marks and the direction marks that
// reorder a displayed name). The one set the output-name builder
// (prefs/OutputNamingPrefs) strips and the filters below strip: a
// name reaching createDirectory/createFile with any of these fails
// there or lands under a provider-mangled name.
internal fun Char.isUnsafeFileNameChar(): Boolean =
    code < 0x20 || code in 0x7F..0x9F ||
        this in "/\\:*?\"<>|" || code == 0x061C || code == 0x200E ||
        code == 0x200F || code == 0x2028 || code == 0x2029 ||
        code in 0x202A..0x202E || code in 0x2066..0x206F

// The archive name with every archive suffix stripped, repeatedly:
// the grouped-output folder name ("game.tar.gz" -> "game", and a
// lone compressed ROM keeps its own suffix, "game.nds.gz" ->
// "game.nds"). "archive" when nothing is left, or only a dot
// segment is ("..zip" -> ".", "...zip" -> ".."): a "." / ".."
// folder name would reach createDirectory as-is. The stem is then
// handed to createDirectory verbatim, so it is made a safe single
// folder name here, at this one place every grouped folder is
// named: stripping a suffix can expose a trailing space or dot
// ("game .zip" -> "game", ".. .zip" -> ".."), unsafe characters
// are removed (isUnsafeFileNameChar above: the FAT set and the
// controls, so a picked "Game: USA.zip" groups under "Game USA"
// instead of failing folder creation for the whole batch on a
// FAT destination; removing one can expose a trailing space
// again, so the trim runs after the filter too), trailing dots
// and whitespace trimmed in one pass (an interleaved ending such
// as "game. . ." would stop a trim of one class at the other and
// leave a trailing dot), and the result is capped
// at 255 UTF-8 bytes, whole characters only, as the entry-name
// sanitiser below caps its leaves.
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
    if (cleaned.isBlank() || cleaned == "." || cleaned == "..") return "archive"
    // The dot check runs again after the truncation and its trims:
    // they can expose it (a stem padded past 255 bytes with spaces
    // ending in ".."), and a "." / ".." folder name would reach
    // createDirectory as-is.
    return cleaned.takeUtf8Bytes(255).trim()
        .trimEnd { it == '.' || it.isWhitespace() }
        .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "archive"
}

// The name of the raw single entry behind a compression filter:
// the archive name minus its one compression suffix ("game.nds.gz"
// -> "game.nds", "data.xz" -> "data"). A name carrying no
// compression suffix keeps its last segment whole; "archive" when
// nothing is left.
fun rawArchiveEntryName(archiveName: String): String {
    val fileName = archiveName.substringAfterLast('/').substringAfterLast('\\').trim()
    val lower = fileName.lowercase(Locale.ROOT)
    val suffix = COMPRESSION_SUFFIXES.firstOrNull { lower.endsWith(it) }
    val base = if (suffix != null) fileName.dropLast(suffix.length) else fileName
    return base.ifBlank { "archive" }
}

// The UTF-8 byte length of this string, counted per character
// (a surrogate pair is one 4-byte character): one forward walk, so
// sizing a hostile name costs a single pass however long it is.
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

// The longest prefix of this string fitting maxBytes of UTF-8,
// whole characters only: one forward walk that stops where the
// budget runs out, however long the string is. Internal beside
// the entry-name cap, so the output-name builder
// (prefs/OutputNamingPrefs) caps its names with the same walk.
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

// The longest suffix of this string fitting maxBytes of UTF-8,
// whole characters only: one backward walk. The entry-name cap
// takes the leaf's tail, so the extension the name checks read
// survives a stem far past the cap.
private fun String.takeLastUtf8Bytes(maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    var total = 0
    var i = length
    while (i > 0) {
        val pair = i >= 2 && this[i - 2].isHighSurrogate() && this[i - 1].isLowSurrogate()
        val c = if (pair) this[i - 2] else this[i - 1]
        val bytes = when {
            pair -> 4
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            else -> 3
        }
        if (total + bytes > maxBytes) break
        total += bytes
        i -= if (pair) 2 else 1
    }
    return if (i == 0) this else substring(i)
}

// The one entry-name sanitiser: an archive entry's path is never
// used as a path, only its last segment is ever shown or named
// from (split on both '/' and '\\', so a Windows-made entry path
// and a traversal "../" alike collapse to the leaf). Unsafe
// characters are removed (isUnsafeFileNameChar above -- the same
// set the grouped-folder name strips, so an entry name here
// never carries characters a later output name built from it
// would fail on), "." / ".." / empty results fall back to
// fallbackBase (the archive's own base name), trailing dots and
// whitespace are trimmed in one pass (a leaf like "game.nds." or
// "game.nds " would otherwise drop as unsupported downstream and
// can fail or be mangled at a provider createFile; a leaf of only
// dots/spaces trims to blank and falls back the same way), and
// the result is capped at 255 UTF-8 bytes including the
// extension -- the stem keeps its first bytes beside the extension (the excess comes off
// the stem's end), never splitting a multi-byte character or the
// extension the name checks read; an extension that alone fills the
// 255 bytes takes the whole name's first 255 bytes instead. The
// leaf is first capped at its last 4096 UTF-8 bytes (the native
// core likewise keeps only the last 4096 bytes of a longer entry
// path, archive_core.cpp), so a crafted entry name
// of tens of KiB costs one short pass here, never a quadratic
// re-encode per dropped character off the 255-byte cap loop.
fun sanitizeArchiveEntryName(rawName: String, fallbackBase: String): String {
    val leaf = rawName.substringAfterLast('/').substringAfterLast('\\')
        .filter { !it.isUnsafeFileNameChar() }
        .takeLastUtf8Bytes(4096)
    val name = (if (leaf.isBlank() || leaf == "." || leaf == "..") fallbackBase else leaf)
        .filter { !it.isUnsafeFileNameChar() }
        .trimEnd { it == '.' || it.isWhitespace() }
    if (name.isBlank() || name == "." || name == "..") {
        // Only dots/spaces were left ("...", " . ."): fall back,
        // trimmed the same way, or "archive" when the fallback
        // is nothing usable either.
        return fallbackBase.filter { !it.isUnsafeFileNameChar() }
            .trimEnd { it == '.' || it.isWhitespace() }
            .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "archive"
    }
    if (name.utf8ByteLength() <= 255) return name
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    val extBytes = ext.utf8ByteLength()
    // Both capped returns trim trailing dots/spaces again: a cut
    // can land inside an interior dot/space run, where the trim
    // above (the name's own end) never reached.
    if (extBytes >= 255) {
        // No room for any stem beside an absurd extension: cap the
        // whole name at 255 bytes, whole characters only.
        return name.takeUtf8Bytes(255)
            .trimEnd { it == '.' || it.isWhitespace() }
            .ifBlank { "archive" }
    }
    // The stem truncation can land right after an embedded copy
    // of the extension (247 a's + ".cia" + 50 b's + ".cia" caps
    // the stem at exactly the embedded ".cia"): strip again
    // after the cut or the appended ext doubles it. The
    // applyTemplate twin in prefs/OutputNamingPrefs.
    var cappedStem = stem.takeUtf8Bytes(255 - extBytes)
    while (ext.isNotEmpty() && cappedStem.endsWith(ext, ignoreCase = true)) {
        cappedStem = cappedStem.dropLast(ext.length)
    }
    return (cappedStem + ext).trimEnd { it == '.' || it.isWhitespace() }
        .ifBlank { "archive" }
}

// How one picked file is treated: an archive name becomes the
// archive input (inside a multi-pick, a skipped entry -- a
// multi-pick never expands an archive; a multi-volume name is
// refused by the archive scan before it reads anything), a
// supported name becomes a direct input (ROM names keep priority:
// a ".nds" is a ROM whatever its first bytes say), anything else
// is rejected (single pick / incoming, after the magic sniff in
// Archives) or skipped (multi-pick).
enum class PickFileKind { Archive, Supported, Unsupported }

fun classifyPickedName(name: String?): PickFileKind = when {
    name == null -> PickFileKind.Unsupported
    name.isSupportedInputName() -> PickFileKind.Supported
    // A multi-volume suffix (.r00, .7z.001) names no container on
    // its own, but it is still an archive pick: it lands here so
    // the archive scan refuses it as multi-volume (by name for a
    // container-named volume, by head-bytes magic for a bare one).
    name.isArchiveName() || name.isMultiVolumeArchiveName() -> PickFileKind.Archive
    else -> PickFileKind.Unsupported
}

// The split of one multi-pick by classifyPickedName, as indices into
// the picked list (in pick order): the supported files that become
// batch items, and the skipped archive / unsupported files, listed
// as skipped instead of expanded or rejected as a whole.
data class MultiPickSplit(
    val supportedIndices: List<Int>,
    val skippedArchiveIndices: List<Int>,
    val skippedUnsupportedIndices: List<Int>,
)

fun multiPickSplit(names: List<String?>): MultiPickSplit {
    val supported = mutableListOf<Int>()
    val skippedArchive = mutableListOf<Int>()
    val skippedUnsupported = mutableListOf<Int>()
    names.forEachIndexed { index, name ->
        when (classifyPickedName(name)) {
            PickFileKind.Supported -> supported += index
            PickFileKind.Archive -> skippedArchive += index
            PickFileKind.Unsupported -> skippedUnsupported += index
        }
    }
    return MultiPickSplit(supported, skippedArchive, skippedUnsupported)
}

// The extension of a picked file name, an archive entry path, or a
// "<archive> / <entry>" display name: "" when the last path segment
// has no dot. Lets the already-decrypted check tell a
// same-extension output (a no-op) from a conversion (.nds -> .dsi).
fun inputExtensionOf(displayName: String): String =
    displayName.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)

// ROM bundle names (Pack mode): .bcci (CCI main), .bcxi (CXI main)
// and .bcia (CIA-only). Case-insensitive like every helper here --
// a renamed or uppercased bundle is still recognised by name, and
// the Pack base slot additionally accepts bundles detected by
// content under any name.
fun String.isBundleName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".bcci") || lower.endsWith(".bcxi") || lower.endsWith(".bcia")
}

// The ROM containers a Pack slot takes (besides a bundle in the
// base slot and a one-ROM archive): .cia, .cci/.3ds and .cxi/.app.
fun String.isPackRomName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.isCiaName() || lower.isThreeDsRomName() ||
        lower.endsWith(".cxi") || lower.endsWith(".app")
}

// The archive format a tile icon is drawn for: one entry per icon
// the app ships (the vivid file-icon-vectors set, MIT -- see
// NOTICE), plus Zst/Lzma, which have no icon in the set and take
// the zip icon's body with their type drawn by the UI instead, and
// Unknown, for a name no suffix matched: the same label-less body
// with no type drawn at all.
enum class ArchiveIconKind { Zip, SevenZ, Rar, Tar, Tgz, Bz2, Xz, Gz, Zst, Lzma, Unknown }

// The icon kind for one picked archive name: the one place the
// format behind a name is decided for display, over the same
// suffix table the pickers classify by (ARCHIVE_SUFFIX_KINDS
// above). A compressed tar takes its compression's icon (.tar.gz
// and .tgz alike), a lone compressed file its own; a multi-volume
// name (.7z.001, .r00) takes its container's, by the volume match
// isMultiVolumeArchiveName reads. Anything else -- an archive
// accepted by its head bytes under a name no suffix matched
// (comic.cbr is RAR behind that name, dump.bin a 7z), a missing
// name -- is Unknown: the label-less body every format-less icon
// here shares, with no type label drawn, never a guessed format.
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
            // A ".zip.001" volume and a ".z01" volume alike: the
            // volume match is the zip family's own spelling.
            volume.value.startsWith(".z", ignoreCase = true) -> ArchiveIconKind.Zip
            else -> ArchiveIconKind.Rar
        }
    }
    return ARCHIVE_SUFFIX_KINDS.firstOrNull { (suffix, _) -> lower.endsWith(suffix) }?.second
        ?: ArchiveIconKind.Unknown
}
