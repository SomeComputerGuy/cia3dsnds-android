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
    BaseNotGame,
    BaseIsDemo,
    BaseIsSystem,
    BaseIsDsiWare,
    PartIsDsiWare,
    UpdateNotCia,
    DlcNotCia,
    UpdateWrongKind,
    UpdateMismatch,
    DlcWrongKind,
    DlcMismatch,
    DuplicateTitle,
    TooManyEntries,
    BaseEncryptedNcch,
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

fun classifyPartSlot(titleId: String): PartSlot? = when (tidHigh(titleId)) {
    "00040000" -> PartSlot.Base
    "0004000e" -> PartSlot.Update
    "0004008c" -> PartSlot.Dlc
    else -> null
}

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
        match is MatchOutcome.Ok && hasOptional && !hasSlotError ->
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
