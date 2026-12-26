// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import io.github.cia3ds.jni.TitleKind
import java.util.Locale

data class MatchPart(
    val titleId: String,
    val kind: TitleKind,
    val container: String,
    val isTwl: Boolean,
    val alreadyDecrypted: Boolean,
)

enum class RefusalKind {
    BaseMissingId,
    BaseNotGame,
    BaseIsDemo,
    BaseIsSystem,
    BaseIsDsiWare,
    PartIsDsiWare,
    PartMissingId,
    UpdateNotCia,
    DlcNotCia,
    UpdateWrongKind,
    UpdateMismatch,
    DlcWrongKind,
    DlcMismatch,
    DuplicateTitle,
    TooManyEntries,
    BaseEncryptedNcch,
    WiiuBaseNotGame,
    WiiuUpdateWrongKind,
    WiiuDlcWrongKind,
    WiiuSecondDlc,
}

data class Refusal(
    val kind: RefusalKind,
    val titleId: String = "",
    val otherTitleId: String = "",
    val partKind: TitleKind = TitleKind.Unknown,
)

sealed interface MatchOutcome {
    data object Empty : MatchOutcome
    data class Ok(val bundleExtension: String) : MatchOutcome
    data class Refused(val refusal: Refusal) : MatchOutcome
}

const val MAX_BUNDLE_ENTRIES = 50

fun tidHigh(tid: String): String =
    tid.take(8).lowercase(Locale.ROOT)

fun tidLow32(tid: String): String =
    tid.takeLast(8).lowercase(Locale.ROOT)

enum class PartSlot {
    Base,
    Update,
    Dlc,
}

private fun classifySlotByHigh(
    titleId: String, baseHigh: String, updateHigh: String, dlcHigh: String,
): PartSlot? = when (tidHigh(titleId)) {
    baseHigh -> PartSlot.Base
    updateHigh -> PartSlot.Update
    dlcHigh -> PartSlot.Dlc
    else -> null
}

fun classifyPartSlot(titleId: String): PartSlot? =
    classifySlotByHigh(titleId, "00040000", "0004000e", "0004008c")

fun isValidTitleId(tid: String): Boolean =
    tid.length == 16 && tid.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

fun upperTitleId(tid: String): String =
    tid.uppercase(Locale.ROOT)

internal fun isDsiWareTitleId(tid: String): Boolean {
    val high = tidHigh(tid).toIntOrNull(16) ?: return false
    return high and 0x0000_8000 != 0
}

private fun refused(
    kind: RefusalKind,
    titleId: String = "",
    otherTitleId: String = "",
    partKind: TitleKind = TitleKind.Unknown,
): MatchOutcome = MatchOutcome.Refused(Refusal(kind, titleId, otherTitleId, partKind))

fun matchParts(
    base: MatchPart?,
    update: MatchPart?,
    dlcs: List<MatchPart>,
): MatchOutcome {
    if (base == null && update == null && dlcs.isEmpty()) {
        return MatchOutcome.Empty
    }
    val reference = base ?: update ?: dlcs.first()

    if (base != null) {
        if (base.isTwl) {
            return refused(RefusalKind.BaseIsDsiWare, base.titleId)
        }
        if (base.kind == TitleKind.Demo) {
            return refused(RefusalKind.BaseIsDemo, base.titleId)
        }
        if (base.kind == TitleKind.System) {
            return refused(RefusalKind.BaseIsSystem, base.titleId)
        }
        if (tidHigh(base.titleId) != "00040000") {
            return refused(RefusalKind.BaseNotGame, base.titleId, partKind = base.kind)
        }
        if (base.container == "ncch" && !base.alreadyDecrypted) {
            return refused(RefusalKind.BaseEncryptedNcch, base.titleId)
        }
    }

    if (2 + (if (update != null) 1 else 0) + dlcs.size > MAX_BUNDLE_ENTRIES) {
        return refused(RefusalKind.TooManyEntries)
    }

    if (update != null) {
        if (update.isTwl) {
            return refused(RefusalKind.PartIsDsiWare, update.titleId)
        }
        if (update.container != "cia") {
            return refused(RefusalKind.UpdateNotCia, update.titleId)
        }
        if (tidHigh(update.titleId) != "0004000e") {
            return refused(
                RefusalKind.UpdateWrongKind, update.titleId,
                partKind = update.kind,
            )
        }
        if (tidLow32(update.titleId) != tidLow32(reference.titleId)) {
            return refused(
                RefusalKind.UpdateMismatch,
                update.titleId,
                reference.titleId,
            )
        }
    }

    val seenTitleIds = mutableSetOf<String>()
    base?.let { seenTitleIds += it.titleId.lowercase(Locale.ROOT) }
    update?.let { seenTitleIds += it.titleId.lowercase(Locale.ROOT) }
    for (dlc in dlcs) {
        if (dlc.isTwl) {
            return refused(RefusalKind.PartIsDsiWare, dlc.titleId)
        }
        if (dlc.container != "cia") {
            return refused(RefusalKind.DlcNotCia, dlc.titleId)
        }
        if (tidHigh(dlc.titleId) != "0004008c") {
            return refused(
                RefusalKind.DlcWrongKind, dlc.titleId,
                partKind = dlc.kind,
            )
        }
        if (tidLow32(dlc.titleId) != tidLow32(reference.titleId)) {
            return refused(
                RefusalKind.DlcMismatch,
                dlc.titleId,
                reference.titleId,
            )
        }
        if (!seenTitleIds.add(dlc.titleId.lowercase(Locale.ROOT))) {
            return refused(RefusalKind.DuplicateTitle, dlc.titleId)
        }
    }

    if (base == null) return MatchOutcome.Empty

    val ext = if (base.container == "ncch" && base.alreadyDecrypted) {
        "bcxi"
    } else {
        "bcci"
    }
    return MatchOutcome.Ok(ext)
}

enum class BundleVerdict {
    Valid,
    Invalid,
    None,
}

fun bundleVerdict(
    match: MatchOutcome,
    hasOptional: Boolean,
    hasSlotError: Boolean,
    anyPart: Boolean,
    anyLoading: Boolean,
): BundleVerdict {
    if (anyLoading || !anyPart) return BundleVerdict.None
    return when {
        match is MatchOutcome.Refused -> BundleVerdict.Invalid
        hasSlotError -> BundleVerdict.Invalid
        match is MatchOutcome.Ok && hasOptional ->
            BundleVerdict.Valid
        else -> BundleVerdict.None
    }
}

enum class ChooseKind {
    Game,
    Update,
    Dlc,
}

fun chooseKinds(hasBase: Boolean, hasUpdate: Boolean): List<ChooseKind> {
    val kinds = mutableListOf<ChooseKind>()
    if (!hasBase) kinds += ChooseKind.Game
    if (!hasUpdate) kinds += ChooseKind.Update
    kinds += ChooseKind.Dlc
    return kinds
}

fun chooseOriginSlot(hasBase: Boolean, hasUpdate: Boolean): PartSlot = when {
    !hasBase -> PartSlot.Base
    !hasUpdate -> PartSlot.Update
    else -> PartSlot.Dlc
}

fun classifyWiiuPartSlot(titleId: String): PartSlot? =
    classifySlotByHigh(titleId, "00050000", "0005000e", "0005000c")

fun wiiuTitleKind(titleId: String): TitleKind = when (tidHigh(titleId)) {
    "00050000" -> TitleKind.Game
    "0005000e" -> TitleKind.Patch
    "0005000c" -> TitleKind.DLC
    "00050002" -> TitleKind.Demo
    else -> TitleKind.Unknown
}

fun matchWiiuParts(
    baseTitleId: String?,
    updateTitleId: String?,
    dlcTitleId: String?,
): MatchOutcome {
    if (baseTitleId == null && updateTitleId == null && dlcTitleId == null) {
        return MatchOutcome.Empty
    }
    val reference = baseTitleId ?: updateTitleId ?: dlcTitleId!!

    fun checkPart(
        titleId: String?,
        expectedHigh: String,
        wrongKind: RefusalKind,
        missingKind: RefusalKind,
        mismatchKind: RefusalKind?,
    ): MatchOutcome? {
        if (titleId == null) return null
        if (!isValidTitleId(titleId)) {
            return refused(missingKind)
        }
        if (tidHigh(titleId) != expectedHigh) {
            return refused(
                wrongKind, titleId,
                partKind = wiiuTitleKind(titleId),
            )
        }
        if (mismatchKind != null &&
            tidLow32(titleId) != tidLow32(reference)
        ) {
            return refused(mismatchKind, titleId, reference)
        }
        return null
    }

    checkPart(
        baseTitleId, "00050000", RefusalKind.WiiuBaseNotGame,
        RefusalKind.BaseMissingId, null,
    )?.let { return it }
    checkPart(
        updateTitleId, "0005000e", RefusalKind.WiiuUpdateWrongKind,
        RefusalKind.PartMissingId, RefusalKind.UpdateMismatch,
    )?.let { return it }
    checkPart(
        dlcTitleId, "0005000c", RefusalKind.WiiuDlcWrongKind,
        RefusalKind.PartMissingId, RefusalKind.DlcMismatch,
    )?.let { return it }
    if (baseTitleId == null) return MatchOutcome.Empty
    return MatchOutcome.Ok("wua")
}

fun derivedPlatformIsWiiu(
    baseIsWiiu: Boolean?,
    updateIsWiiu: Boolean?,
    dlcIsWiiu: Boolean?,
): Boolean? = baseIsWiiu ?: updateIsWiiu ?: dlcIsWiiu

fun wiiuWuaIdentityMismatch(
    rootTitleId: String,
    appTitleId: String?,
    rootVersion: Int,
    appVersion: Int?,
): Boolean {
    if (!appTitleId.isNullOrBlank() &&
        !appTitleId.equals(rootTitleId, ignoreCase = true)
    ) {
        return true
    }
    return appVersion != null && appVersion != rootVersion
}

sealed interface WiiuArchiveTitle {
    data object None : WiiuArchiveTitle
    data class Title(val prefix: String) : WiiuArchiveTitle
    data class Installed(val prefix: String) : WiiuArchiveTitle
    data object MultiTitle : WiiuArchiveTitle
    data object DuplicateTmd : WiiuArchiveTitle
}

fun wiiuArchiveTitle(entryNames: List<String>): WiiuArchiveTitle {
    val tmds = entryNames.filter { name ->
        name.substringAfterLast('/').lowercase(Locale.ROOT) == "title.tmd" &&
            !name.substringBefore('/').equals("__MACOSX", ignoreCase = true)
    }
    if (tmds.isEmpty()) return wiiuInstalledArchiveTitle(entryNames)
    val prefixes = tmds.mapTo(HashSet()) { name ->
        name.substringBeforeLast('/', "").lowercase(Locale.ROOT)
    }
    if (prefixes.size > 1) return WiiuArchiveTitle.MultiTitle
    if (tmds.size > 1) return WiiuArchiveTitle.DuplicateTmd
    val titlePrefix = tmds.single().substringBeforeLast('/', "")
    val installed = wiiuInstalledArchiveTitle(entryNames)
    if (installed == WiiuArchiveTitle.MultiTitle) return WiiuArchiveTitle.MultiTitle
    if (installed is WiiuArchiveTitle.Installed &&
        !installed.prefix.equals(titlePrefix, ignoreCase = true)
    ) {
        return WiiuArchiveTitle.MultiTitle
    }
    return if (wiiuArchiveIsEncrypted(entryNames, titlePrefix)) {
        WiiuArchiveTitle.Title(titlePrefix)
    } else {
        installed
    }
}

fun wiiuArchiveIsEncrypted(entryNames: List<String>, prefix: String): Boolean {
    val names = entryNames.mapNotNull { name ->
        wiiuArchiveRelPath(name, prefix)?.lowercase(Locale.ROOT)
    }
    val hasContents = names.any { '/' !in it && it.endsWith(".app") }
    val isDecrypted = names.any { it.startsWith("meta/") } &&
        names.any { it.startsWith("code/") || it.startsWith("content/") }
    return "title.tmd" in names && (hasContents || !isDecrypted)
}

private fun wiiuInstalledArchiveTitle(entryNames: List<String>): WiiuArchiveTitle {
    val kindsByPrefix = mutableMapOf<String, MutableSet<String>>()
    val prefixByLower = mutableMapOf<String, String>()
    for (name in entryNames) {
        if (name.endsWith("/")) continue
        val parts = name.split('/')
        if (parts.first().equals("__MACOSX", ignoreCase = true)) continue
        for (i in parts.indices) {
            val seg = parts[i].lowercase(Locale.ROOT)
            if (seg != "code" && seg != "content" && seg != "meta") continue
            if (i < parts.size - 1) {
                val prefix = parts.subList(0, i).joinToString("/")
                val lower = prefix.lowercase(Locale.ROOT)
                prefixByLower.putIfAbsent(lower, prefix)
                kindsByPrefix.getOrPut(lower) { mutableSetOf() } += seg
            }
            break
        }
    }
    val complete = kindsByPrefix.filterValues { kinds ->
        "meta" in kinds && ("code" in kinds || "content" in kinds)
    }
    return when {
        complete.isEmpty() -> WiiuArchiveTitle.None
        complete.size > 1 -> WiiuArchiveTitle.MultiTitle
        else -> WiiuArchiveTitle.Installed(
            prefixByLower.getValue(complete.keys.single()),
        )
    }
}

fun wiiuArchiveRelPath(entryName: String, prefix: String): String? {
    val rel = when {
        prefix.isEmpty() -> entryName
        entryName.equals(prefix, ignoreCase = true) -> ""
        else -> {
            val head = "$prefix/"
            if (entryName.length > head.length &&
                entryName.regionMatches(0, head, 0, head.length, ignoreCase = true)
            ) {
                entryName.substring(head.length)
            } else {
                return null
            }
        }
    }
    if (rel.split('/').any { it == "." || it == ".." }) return null
    return rel
}

fun wiiuTmdContentIds(tmd: ByteArray): Map<Int, Int>? {
    if (tmd.size < 0x204 + 64 * 36) return null
    fun be16(at: Int): Int =
        ((tmd[at].toInt() and 0xFF) shl 8) or (tmd[at + 1].toInt() and 0xFF)
    fun be32(at: Int): Int =
        ((tmd[at].toInt() and 0xFF) shl 24) or
            ((tmd[at + 1].toInt() and 0xFF) shl 16) or
            ((tmd[at + 2].toInt() and 0xFF) shl 8) or
            (tmd[at + 3].toInt() and 0xFF)
    val count = be16(0x1DE)
    if (count == 0) return null
    if (0xB04 + count * 0x30 > tmd.size) return null
    val byIndex = mutableMapOf<Int, Int>()
    for (i in 0 until count) {
        val at = 0xB04 + i * 0x30
        val index = be16(at + 0x04)
        if (index !in byIndex) byIndex[index] = be32(at)
    }
    return byIndex
}

fun wiiuArchiveProbeRel(rel: String, contentIds: Set<Int>): Boolean {
    if (rel.contains('/')) return false
    val lower = rel.lowercase(Locale.ROOT)
    if (lower == "title.tmd" || lower == "title.tik" || lower == "cetk") {
        return true
    }
    return contentIds.any { id ->
        val stem = "%08x".format(Locale.ROOT, id)
        lower == "$stem.app" || lower == "$stem.h3"
    }
}

fun wiiuStageFits(neededBytes: Long, freeBytes: Long?): Boolean =
    freeBytes == null || neededBytes.coerceAtLeast(0L) <= freeBytes

enum class WiiuPickStaging { Direct, Stage, NoSpace }

fun wiiuPickStaging(
    needsStaging: Boolean,
    knownBytes: Long,
    freeBytes: Long?,
): WiiuPickStaging = when {
    !needsStaging -> WiiuPickStaging.Direct
    wiiuStageFits(knownBytes, freeBytes) -> WiiuPickStaging.Stage
    else -> WiiuPickStaging.NoSpace
}

enum class WiiuArchiveStageFailure { NoSpace, Failed }

fun wiiuArchiveStageFailure(reason: ArchiveRefusal): WiiuArchiveStageFailure =
    if (reason == ArchiveRefusal.NotEnoughSpace) {
        WiiuArchiveStageFailure.NoSpace
    } else {
        WiiuArchiveStageFailure.Failed
    }

