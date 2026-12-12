package io.github.cia3ds.util

import java.util.Locale

// File-name policy for picked inputs (single files, zip entries and
// incoming intents): which names are 3DS ROMs, plain NDS/DSi ROMs,
// CIA files or Wii U disc images. Lives beside ZipEntries, the main
// consumer, so the extension list exists exactly once. Every helper
// accepts a plain file name or a zip entry path ("folder/game.cci").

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

// Wii U disc image names. A Wii U image is a single-file input only:
// a multi-pick or a zip lists it as skipped (see multiPickSplit and
// the zip scan's own split in scanSettledZip) instead of batching it.
fun String.isWiiuImageName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".wud") || lower.endsWith(".wux")
}

// Whether a single input settles through the Wii U probe instead of
// the NDS sniff: a Wii U disc image by name, or a picked title
// folder (which never carries a single-file name or Uri, so this
// dispatch must come before any single-file guard).
fun isWiiuProbeInput(fileName: String?, isFolderInput: Boolean): Boolean =
    isFolderInput || fileName?.isWiiuImageName() == true

// Every file name the single-file picker and incoming intents accept.
fun String.isSupportedInputName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.isCiaName() || lower.isThreeDsRomName() || lower.isNdsRomName() ||
        lower.isWiiuImageName()
}

fun String.isZipName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".zip")
}

// How one picked file is treated: a .zip becomes the zip input (or,
// inside a multi-pick, a skipped entry -- a multi-pick never expands
// an archive), a supported name becomes a direct input, a Wii U
// image becomes the single-file Wii U input (inside a multi-pick it
// is skipped instead: one disc image at a time), anything else is
// rejected (single pick / incoming) or skipped (multi-pick).
enum class PickFileKind { Zip, Supported, Unsupported, WiiuImage }

fun classifyPickedName(name: String?): PickFileKind = when {
    name == null -> PickFileKind.Unsupported
    name.isZipName() -> PickFileKind.Zip
    name.isWiiuImageName() -> PickFileKind.WiiuImage
    name.isSupportedInputName() -> PickFileKind.Supported
    else -> PickFileKind.Unsupported
}

// The split of one multi-pick by classifyPickedName, as indices into
// the picked list (in pick order): the supported files that become
// batch items, and the skipped .zip / unsupported / Wii U image
// files, listed as skipped instead of expanded, batched or rejected
// as a whole.
data class MultiPickSplit(
    val supportedIndices: List<Int>,
    val skippedZipIndices: List<Int>,
    val skippedUnsupportedIndices: List<Int>,
    val skippedWiiuIndices: List<Int> = emptyList(),
)

fun multiPickSplit(names: List<String?>): MultiPickSplit {
    val supported = mutableListOf<Int>()
    val skippedZip = mutableListOf<Int>()
    val skippedUnsupported = mutableListOf<Int>()
    val skippedWiiu = mutableListOf<Int>()
    names.forEachIndexed { index, name ->
        when (classifyPickedName(name)) {
            PickFileKind.Supported -> supported += index
            PickFileKind.Zip -> skippedZip += index
            PickFileKind.WiiuImage -> skippedWiiu += index
            PickFileKind.Unsupported -> skippedUnsupported += index
        }
    }
    return MultiPickSplit(supported, skippedZip, skippedUnsupported, skippedWiiu)
}

// The extension of a picked file name, a zip entry path, or a
// "<zip> / <entry>" display name: "" when the last path segment has
// no dot. Lets the already-decrypted check tell a same-extension
// output (a no-op) from a conversion (.nds -> .dsi).
fun inputExtensionOf(displayName: String): String =
    displayName.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
