// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import io.github.cia3ds.jni.TitleKind
import java.util.Locale

// The pure matching rules for one Pack bundle: which parts may sit
// together in a bundle Azahar will boot, and why not when they may
// not. No Android types (only TitleKind), so the rules are JVM
// unit-testable like BatchPrep's name policy. The truth is the
// title ID itself: the high 32 bits say what a file is (game
// 00040000, update 0004000e, DLC 0004008c -- the same derivation
// TitleKind comes from natively), and the low 32 bits say which
// game it belongs to (Azahar's update lookup is
// 0004000E | (program_id & 0xFFFFFFFF), so an update or DLC whose
// low half differs from the base's would never be served to it).

// One picked part as the matcher sees it: sniffed facts only, in
// native container terms ("cia" | "ncsd" | "ncch").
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
    PartMissingId,
    PartIsDsiWare,
    UpdateNotCia,
    DlcNotCia,
    UpdateWrongKind,
    UpdateMismatch,
    SecondUpdate,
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
    // The refused part's own sniffed kind, for the wrong-kind
    // messages: carried from MatchPart.kind (the native
    // classify_kind derivation) instead of re-deriving a kind
    // from the title ID in the UI, where a second hand-copied
    // high-word table had already drifted from the native one.
    val partKind: TitleKind = TitleKind.Unknown,
)

sealed interface MatchOutcome {
    data object Empty : MatchOutcome
    data class Ok(val bundleExtension: String) : MatchOutcome
    data class Refused(val refusal: Refusal) : MatchOutcome
}

// Azahar lists at most 50 bundle entries (tar_file.cpp GetFileList),
// metadata included, so a bundle this app writes may hold at most
// 48 parts besides the metadata and the main ROM.
const val MAX_BUNDLE_ENTRIES = 50

fun tidHigh(tid: String): String =
    tid.take(8).lowercase(Locale.ROOT)

fun tidLow32(tid: String): String =
    tid.takeLast(8).lowercase(Locale.ROOT)

// The three part slots, in display order. A pick is sorted into
// its slot by title-ID high (see classifyPartSlot) whatever
// chooser it came from, so the parts can be picked in any order
// and always read Base game, Update, DLC.
enum class PartSlot {
    Base,
    Update,
    Dlc,
}

// The slot a part belongs in, from its title ID alone (the same
// highs matchParts checks): game 00040000, update 0004000e, DLC
// 0004008c. Null for every other high (and a missing ID): the
// caller keeps such a pick in the slot it was picked for, so the
// matcher's wrong-kind / demo / system refusals read as they
// always have instead of a second hand-copied wording here.
fun classifyPartSlot(titleId: String): PartSlot? = when (tidHigh(titleId)) {
    "00040000" -> PartSlot.Base
    "0004000e" -> PartSlot.Update
    "0004008c" -> PartSlot.Dlc
    else -> null
}

fun isValidTitleId(tid: String): Boolean =
    tid.length == 16 && tid.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

fun upperTitleId(tid: String): String =
    tid.uppercase(Locale.ROOT)

// DSiWare (TWL) title IDs carry bit 47 in the high word; the sniff's
// isTwl flag derives from it too, and this checks the ID itself so
// a part whose sniff said nothing still refuses correctly. Bit 47
// of the 64-bit ID is bit 15 of the high 32 bits (0x8000), the same
// test native applies as (title_id >> 47) & 1 (metadata_sniff.h).
// Internal so the Pack pick's toMatchPart shares this one test
// instead of re-copying the mask.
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

// Decides one candidate bundle. Evaluation order is pinned (first
// refusal wins): base sanity (when a base is present), the entry
// cap, the update, then the DLCs in pick order. Versions never
// refuse -- Azahar does not check them when serving an update or
// DLC, and updates are cumulative -- so MatchPart carries no
// version at all (the display version lives on PackPartInfo,
// beside the tile).
//
// Parts may be picked in any order, so an update or DLC can be
// present before the base game: the belonging checks then run
// between whatever parts are present (the base when there is one,
// else the update, else the first DLC is the reference the low
// halves must agree with). Present parts that agree but no base
// yet is Empty (still waiting for the base), never Ok.
fun matchParts(
    base: MatchPart?,
    update: MatchPart?,
    dlcs: List<MatchPart>,
): MatchOutcome {
    if (base == null && update == null && dlcs.isEmpty()) {
        return MatchOutcome.Empty
    }
    val reference = base ?: update ?: dlcs.first()

    // Base sanity, when a base is present. The demo/system
    // readings run before the generic not-a-game backstop so a
    // demo (high 00040002) reads as a demo, not as a generic
    // wrong kind.
    if (base != null) {
        if (!isValidTitleId(base.titleId)) {
            return refused(RefusalKind.BaseMissingId)
        }
        if (base.isTwl || isDsiWareTitleId(base.titleId)) {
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
        // An encrypted bare NCCH base (.cxi/.app) cannot be packed:
        // the decrypt pipeline behind the pack job takes CIA and
        // NCSD inputs only and refuses a bare NCCH at both its
        // sniff points, so accepting it here would fail the job
        // after the user commits. Refuse up front, with that
        // reason, instead. (A decrypted NCCH packs as-is below.)
        if (base.container == "ncch" && !base.alreadyDecrypted) {
            return refused(RefusalKind.BaseEncryptedNcch, base.titleId)
        }
    }

    // The writer's cap: metadata + main + parts (see
    // MAX_BUNDLE_ENTRIES). Checked before the parts so an over-long
    // pick list refuses for its size, not its last member's kind.
    if (2 + (if (update != null) 1 else 0) + dlcs.size > MAX_BUNDLE_ENTRIES) {
        return refused(RefusalKind.TooManyEntries)
    }

    if (update != null) {
        if (!isValidTitleId(update.titleId)) {
            return refused(RefusalKind.PartMissingId)
        }
        if (update.isTwl || isDsiWareTitleId(update.titleId)) {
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
        if (!isValidTitleId(dlc.titleId)) {
            return refused(RefusalKind.PartMissingId)
        }
        if (dlc.isTwl || isDsiWareTitleId(dlc.titleId)) {
            return refused(RefusalKind.PartIsDsiWare, dlc.titleId)
        }
        if (dlc.container != "cia") {
            return refused(RefusalKind.DlcNotCia, dlc.titleId)
        }
        // A second update for this game in a DLC slot: the one
        // update slot is taken (or this file is simply in the wrong
        // slot when it is not) -- either way it is not DLC, and
        // when an update already rides along the user-facing reason
        // is the duplicate, so it is told apart here.
        if (tidHigh(dlc.titleId) == "0004000e" &&
            update != null &&
            tidLow32(dlc.titleId) == tidLow32(reference.titleId)
        ) {
            return refused(RefusalKind.SecondUpdate, dlc.titleId)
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
        // Azahar serves only the first CIA registered for a title
        // ID, so a repeated ID (base, update or an earlier DLC)
        // would silently shadow the later file: refuse it.
        if (!seenTitleIds.add(dlc.titleId.lowercase(Locale.ROOT))) {
            return refused(RefusalKind.DuplicateTitle, dlc.titleId)
        }
    }

    // The parts present agree, but a bundle needs its base game:
    // still the empty state until one lands in the base slot.
    if (base == null) return MatchOutcome.Empty

    // A decrypted bare CXI packs as the main of a .bcxi; everything
    // else produces (or already is) a CCI main in a .bcci (an
    // encrypted CXI never reaches here: refused above).
    val ext = if (base.container == "ncch" && base.alreadyDecrypted) {
        "bcxi"
    } else {
        "bcci"
    }
    return MatchOutcome.Ok(ext)
}

// What the collect-mode verdict spot under the slots says: the
// picked files belong together, they do not, or nothing yet (no
// part picked, parts still loading, a base-only pick, or parts
// that agree but no base has landed -- the bottom bar already
// says that one). A pick still showing its error on a slot
// suppresses the valid verdict: the screen must not claim the
// files belong together while a refused file sits on screen
// (the refused file itself is in no slot, so creating a bundle
// from the valid tiles without it stays as it was). The detailed
// refusal reason is not this spot's text (it goes to the log
// once, at the UI layer); this is only the state of it.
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
    if (!anyPart && !anyLoading) return BundleVerdict.None
    return when {
        match is MatchOutcome.Refused -> BundleVerdict.Invalid
        hasSlotError && anyPart -> BundleVerdict.Invalid
        match is MatchOutcome.Ok && hasOptional && !hasSlotError ->
            BundleVerdict.Valid
        else -> BundleVerdict.None
    }
}

// What the one choose button below the tiles can still accept,
// named in Base / Update / DLC order: the missing kinds, with
// DLC always addable (up to the entry cap the matcher refuses
// past). The button's origin slot is the first missing kind
// (the trailing DLC selector once base and update are in), so a
// part that classifies to nothing lands where its refusal reads
// for the kind the label asked for.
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

// The Wii U twin of the rules above (RESEARCH-WIIU.md section 3):
// base 00050000, update 0005000E and DLC 0005000C over the same
// low 32 bits (Cemu joins them by title ID across a .wua, only a
// base title may carry update/DLC). One update slot and one DLC
// slot: Cemu keeps the highest version per title ID and mounts
// only the first AOC title, so a second pick for a filled slot
// is never used. This matcher takes a single DLC title ID, so it
// cannot see a second DLC pair: the second-DLC backstop for parts
// already present lives in PackUiState.matchOutcome (PackScreen),
// which refuses WiiUSecondDlc before calling here. Versions
// never refuse.

/** The slot a Wii U title ID belongs in, from its high word. */
fun classifyWiiuPartSlot(titleId: String): PartSlot? = when (tidHigh(titleId)) {
    "00050000" -> PartSlot.Base
    "0005000e" -> PartSlot.Update
    "0005000c" -> PartSlot.Dlc
    else -> null
}

/** Display kind for a Wii U title ID (the tile/refusal wording). */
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

    if (baseTitleId != null) {
        if (!isValidTitleId(baseTitleId)) {
            return refused(RefusalKind.BaseMissingId)
        }
        if (tidHigh(baseTitleId) != "00050000") {
            return refused(
                RefusalKind.WiiuBaseNotGame, baseTitleId,
                partKind = wiiuTitleKind(baseTitleId),
            )
        }
    }
    if (updateTitleId != null) {
        if (!isValidTitleId(updateTitleId)) {
            return refused(RefusalKind.PartMissingId)
        }
        if (tidHigh(updateTitleId) != "0005000e") {
            return refused(
                RefusalKind.WiiuUpdateWrongKind, updateTitleId,
                partKind = wiiuTitleKind(updateTitleId),
            )
        }
        if (tidLow32(updateTitleId) != tidLow32(reference)) {
            return refused(
                RefusalKind.UpdateMismatch, updateTitleId, reference,
            )
        }
    }
    if (dlcTitleId != null) {
        if (!isValidTitleId(dlcTitleId)) {
            return refused(RefusalKind.PartMissingId)
        }
        if (tidHigh(dlcTitleId) != "0005000c") {
            return refused(
                RefusalKind.WiiuDlcWrongKind, dlcTitleId,
                partKind = wiiuTitleKind(dlcTitleId),
            )
        }
        if (tidLow32(dlcTitleId) != tidLow32(reference)) {
            return refused(
                RefusalKind.DlcMismatch, dlcTitleId, reference,
            )
        }
    }
    // Present parts agree, but a bundle needs its base title.
    if (baseTitleId == null) return MatchOutcome.Empty
    return MatchOutcome.Ok("wua")
}

// The platform the present parts imply, in base / update / DLC
// order (the same reference order matchParts uses): each argument
// is that slot's part-is-Wii-U flag, or null when the slot holds
// no part. True = Wii U, false = 3DS, null = no part yet. Derived
// at every landing and clear so a refused pick (which lands
// nothing) can never flip it and clearing the last part clears
// it -- a stored latch set mid-landing deadlocked the tab
// against itself after a refused Wii U pick.
fun derivedPlatformIsWiiu(
    baseIsWiiu: Boolean?,
    updateIsWiiu: Boolean?,
    dlcIsWiiu: Boolean?,
): Boolean? = baseIsWiiu ?: updateIsWiiu ?: dlcIsWiiu

// Whether a .wua title's code/app.xml identity disagrees with its
// root-folder identity (RESEARCH-WIIU.md section 3: "app.xml
// title_id must equal the TMD/folder TID (else corrupt or
// mislabelled)"). Cemu mounts by app.xml, so a title packed
// under a root that names a different title/version would land
// as that other title. Null app fields mean app.xml carried no
// identity (or none was read): the root identity stands, as in
// the native prepare. Title IDs compare case-insensitively.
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

// Where one NUS title sits inside a picked archive, settled from
// the scanned entry names alone (the archive stays format-blind:
// zip, 7z and tar scans all feed this one rule). A title.tmd at
// one prefix makes the archive a Wii U title archive -- its
// {contentId}.app contents are NUS contents, never 3DS ROM
// candidates, whatever their suffixes say. No title.tmd anywhere
// is the 3DS route's business (None). Title folders spelled in
// any case ("Update/Title.TMD") are one folder: grouping is by
// the lowercased prefix, while Title keeps the spelling the
// scan recorded for staging. Two title.tmd entries under one
// prefix (a case-variant duplicate) refuse explicitly instead
// of picking one arbitrarily.
sealed interface WiiuArchiveTitle {
    data object None : WiiuArchiveTitle
    data class Title(val prefix: String) : WiiuArchiveTitle
    data object MultiTitle : WiiuArchiveTitle
    data object DuplicateTmd : WiiuArchiveTitle
}

fun wiiuArchiveTitle(entryNames: List<String>): WiiuArchiveTitle {
    val tmds = entryNames.filter { name ->
        name.substringAfterLast('/').lowercase(Locale.ROOT) == "title.tmd"
    }
    if (tmds.isEmpty()) return WiiuArchiveTitle.None
    val prefixes = tmds.mapTo(HashSet()) { name ->
        name.substringBeforeLast('/', "").lowercase(Locale.ROOT)
    }
    if (prefixes.size > 1) return WiiuArchiveTitle.MultiTitle
    if (tmds.size > 1) return WiiuArchiveTitle.DuplicateTmd
    return WiiuArchiveTitle.Title(tmds.single().substringBeforeLast('/', ""))
}

// The path of one archive entry relative to its title's prefix,
// for staging the title folder: null when the entry is not under
// that prefix (compared case-insensitively, in the one place, so
// a mixed-case folder name can never falsely read as missing), or
// when the relative path carries a "." or ".." segment -- such an
// entry stages nowhere, in the pick's probe staging and the job's
// whole staging alike (the one rule both share). The prefix's own
// directory entry reads "".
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

// The TMD contents by index (content index -> content ID), or
// null when these bytes are no TMD for this read. Selection
// only: it picks which .app files the pick stages for its probe,
// never the title's identity -- wiiuProbeFolder settles that over
// the staged title, so a wrong guess here can only stage the
// probe incomplete, never mislabel the title. Bounds mirror the
// native TMD parser (wiiuParseTmd: count at +0x1DE, 0x30-byte
// entries from +0xB04, index at +0x04, content ID at +0x00) with
// no cap of its own. A duplicate index keeps the first entry
// (the native probe refuses the title as corrupt either way).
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

// Whether one staged-relative entry path is one of the files the
// engine probe reads: the TMD, the ticket, and the contents in
// `contentIds` (.app/.h3 each). The probe opens content 0 for the
// FST and key proof, then extracts meta/meta.xml and
// meta/iconTex.tga from the FST -- files that live in the first
// file cluster (content index 1) in the layouts dumps carry, so
// the pick stages contents 0 and 1; a title whose meta cluster
// sits later probes corrupt on this staging and the pick retries
// over the whole staged title (the engine's verdict on the
// complete title, as for folder picks). Root files only: a
// nested namesake never satisfies the probe. An empty set stages
// the TMD and ticket alone (before the staged TMD settles which
// contents index 0 and 1 are).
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

// Whether a disc/.wua pick fits its cache free space (null free =
// the StatFs failed, so the staging itself settles it).
// The one preflight both the pick's probe staging and the job's
// whole staging apply before extracting a byte.
fun wiiuStageFits(neededBytes: Long, freeBytes: Long?): Boolean =
    freeBytes == null || neededBytes.coerceAtLeast(0L) <= freeBytes

// How a disc/.wua pick reads an input that may be pipe-backed
// (non-seekable): a seekable input probes in place (Direct); a
// pipe-backed one is staged whole to a cache copy the probe and
// the job then read (Stage) -- preflighted at its known size
// (an unknown size stages and lets the copy itself settle an
// ENOSPC), and a known size past the cache's free space refuses
// as the stage-no-space wording (NoSpace), never as corrupt or
// "not a .wua": the input was never given a fair read.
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

// How a failed archived-title staging reports at the pick: no
// space is its own refusal (the stage_no_space wording), every
// other failure the corrupt-title refusal. The archive refusals
// themselves stay the scan/extract taxonomy's.
enum class WiiuArchiveStageFailure { NoSpace, Failed }

fun wiiuArchiveStageFailure(reason: ArchiveRefusal): WiiuArchiveStageFailure =
    if (reason == ArchiveRefusal.NotEnoughSpace) {
        WiiuArchiveStageFailure.NoSpace
    } else {
        WiiuArchiveStageFailure.Failed
    }

