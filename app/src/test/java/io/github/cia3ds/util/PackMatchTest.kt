// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import io.github.cia3ds.jni.TitleKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackMatchTest {

    private fun part(
        tid: String,
        kind: TitleKind,
        container: String = "cia",
        isTwl: Boolean = false,
        decrypted: Boolean = false,
    ): MatchPart = MatchPart(tid, kind, container, isTwl, decrypted)

    private fun smashBase(
        container: String = "ncsd",
        decrypted: Boolean = true,
    ): MatchPart = part(
        "00040000000EDF00", TitleKind.Game,
        container = container, decrypted = decrypted,
    )

    private fun refusedKind(outcome: MatchOutcome): RefusalKind {
        val refused = outcome as MatchOutcome.Refused
        return refused.refusal.kind
    }

    @Test
    fun noBaseIsEmpty() {
        assertEquals(MatchOutcome.Empty, matchParts(null, null, emptyList()))
    }

    @Test
    fun baseGameAloneOkBcci() {
        assertEquals(
            MatchOutcome.Ok("bcci"),
            matchParts(smashBase(), null, emptyList()),
        )
    }

    @Test
    fun baseCiaOkBcci() {
        assertEquals(
            MatchOutcome.Ok("bcci"),
            matchParts(
                part("00040000000EDF00", TitleKind.Game, container = "cia"),
                null, emptyList(),
            ),
        )
    }

    @Test
    fun decryptedNcchBaseOkBcxi() {
        assertEquals(
            MatchOutcome.Ok("bcxi"),
            matchParts(
                part(
                    "00040000000EDF00", TitleKind.Game,
                    container = "ncch", decrypted = true,
                ),
                null, emptyList(),
            ),
        )
    }

    @Test
    fun encryptedNcchBaseRefused() {
        // An encrypted bare CXI cannot be packed: the pack job's
        // decrypt pipeline takes CIA/NCSD inputs only and refuses
        // a bare NCCH, so the matcher refuses it up front with
        // that reason instead of Ok-ing a job that would fail.
        assertEquals(
            RefusalKind.BaseEncryptedNcch,
            refusedKind(
                matchParts(
                    part(
                        "00040000000EDF00", TitleKind.Game,
                        container = "ncch", decrypted = false,
                    ),
                    null, emptyList(),
                ),
            ),
        )
    }

    @Test
    fun demoBaseRefused() {
        assertEquals(
            RefusalKind.BaseIsDemo,
            refusedKind(
                matchParts(
                    part("00040002000EDF00", TitleKind.Demo),
                    null, emptyList(),
                )
            ),
        )
    }

    @Test
    fun systemBaseRefused() {
        assertEquals(
            RefusalKind.BaseIsSystem,
            refusedKind(
                matchParts(
                    part("0004001000000000", TitleKind.System),
                    null, emptyList(),
                )
            ),
        )
    }

    @Test
    fun dlcTitleAsBaseRefusedNotGame() {
        assertEquals(
            RefusalKind.BaseNotGame,
            refusedKind(
                matchParts(
                    part("0004008C000EDF00", TitleKind.DLC),
                    null, emptyList(),
                )
            ),
        )
    }

    @Test
    fun dsiWareBaseRefused() {
        // System Flaw dump on the dev host: bit 47 set in the TID.
        assertEquals(
            RefusalKind.BaseIsDsiWare,
            refusedKind(
                matchParts(
                    part("000480044B535945", TitleKind.TWL, isTwl = true),
                    null, emptyList(),
                )
            ),
        )
        // The TID alone (bit 47) refuses even without the sniff flag.
        assertEquals(
            RefusalKind.BaseIsDsiWare,
            refusedKind(
                matchParts(
                    part("000480044B535945", TitleKind.Unknown),
                    null, emptyList(),
                )
            ),
        )
        // The sniff flag alone (a valid game title ID with no
        // bit 47) refuses too: each disjunct in each slot is
        // pinned, as in the update and DLC slots below.
        assertEquals(
            RefusalKind.BaseIsDsiWare,
            refusedKind(
                matchParts(
                    part(
                        "00040000000EDF00", TitleKind.Game, isTwl = true,
                    ),
                    null, emptyList(),
                )
            ),
        )
    }

    @Test
    fun baseMissingIdRefused() {
        for (bad in listOf("", "xyz", "00040000000EDF0", "00040000000EDF000")) {
            assertEquals(
                RefusalKind.BaseMissingId,
                refusedKind(matchParts(part(bad, TitleKind.Game), null, emptyList())),
            )
        }
    }

    @Test
    fun updateMatchOk() {
        assertEquals(
            MatchOutcome.Ok("bcci"),
            matchParts(
                smashBase(),
                part("0004000E000EDF00", TitleKind.Patch),
                emptyList(),
            ),
        )
    }

    @Test
    fun smashPlusMh4uUpdateMismatch() {
        // The real pair on the dev host: Smash base with the MH4U
        // update refuses, naming both titles.
        val outcome = matchParts(
            smashBase(),
            part("0004000E00126300", TitleKind.Patch),
            emptyList(),
        )
        val refusal = (outcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.UpdateMismatch, refusal.kind)
        assertEquals("0004000E00126300", refusal.titleId)
        assertEquals("00040000000EDF00", refusal.otherTitleId)
    }

    @Test
    fun dlcHighInUpdateSlotWrongKind() {
        assertEquals(
            RefusalKind.UpdateWrongKind,
            refusedKind(
                matchParts(
                    smashBase(),
                    part("0004008C000EDF00", TitleKind.DLC),
                    emptyList(),
                )
            ),
        )
    }

    @Test
    fun updateInDlcSlotWrongKindWithoutUpdateSlot() {
        assertEquals(
            RefusalKind.DlcWrongKind,
            refusedKind(
                matchParts(
                    smashBase(),
                    null,
                    listOf(part("0004000E000EDF00", TitleKind.Patch)),
                )
            ),
        )
    }

    @Test
    fun wrongKindRefusalsCarryPartKind() {
        // The refusal carries the part's own sniffed kind for the
        // wrong-kind wording, never a UI re-derivation from the
        // title ID (the two disagreed on the drifted highs).
        val baseOutcome = matchParts(
            part("0004008C000EDF00", TitleKind.DLC),
            null, emptyList(),
        )
        val baseRefusal = (baseOutcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.BaseNotGame, baseRefusal.kind)
        assertEquals(TitleKind.DLC, baseRefusal.partKind)

        // 0004009d classifies Unknown natively (metadata_sniff
        // classify_kind); the old UI table called it System.
        val updateOutcome = matchParts(
            smashBase(),
            part("0004009D000EDF00", TitleKind.Unknown),
            emptyList(),
        )
        val updateRefusal = (updateOutcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.UpdateWrongKind, updateRefusal.kind)
        assertEquals(TitleKind.Unknown, updateRefusal.partKind)

        val dlcOutcome = matchParts(
            smashBase(),
            null,
            listOf(part("00040000000EDF00", TitleKind.Game)),
        )
        val dlcRefusal = (dlcOutcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.DlcWrongKind, dlcRefusal.kind)
        assertEquals(TitleKind.Game, dlcRefusal.partKind)
    }

    @Test
    fun systemHigh00040030BaseRefusedAsSystem() {
        // 00040030 is System in the native classify_kind table.
        assertEquals(
            RefusalKind.BaseIsSystem,
            refusedKind(
                matchParts(
                    part("0004003000000000", TitleKind.System),
                    null, emptyList(),
                )
            ),
        )
    }

    @Test
    fun secondUpdateInDlcSlotRefusedAsDuplicate() {
        // Q6: with the one update slot taken, another update for
        // the same title (even mis-slotted as DLC) refuses as the
        // second update it is -- keep the newest.
        assertEquals(
            RefusalKind.SecondUpdate,
            refusedKind(
                matchParts(
                    smashBase(),
                    part("0004000E000EDF00", TitleKind.Patch),
                    listOf(part("0004000E000EDF00", TitleKind.Patch)),
                )
            ),
        )
    }

    @Test
    fun otherGamesUpdateInDlcSlotRefusedAsWrongKind() {
        // An update for a different game (the MH4U update beside a
        // Smash update) in the DLC slot is not a second update for
        // this game: the low-32 conjunct keeps it a plain
        // wrong-kind pick, not the duplicate refusal.
        assertEquals(
            RefusalKind.DlcWrongKind,
            refusedKind(
                matchParts(
                    smashBase(),
                    part("0004000E000EDF00", TitleKind.Patch),
                    listOf(part("0004000E00126300", TitleKind.Patch)),
                )
            ),
        )
    }

    @Test
    fun dlcMatchOk() {
        assertEquals(
            MatchOutcome.Ok("bcci"),
            matchParts(
                smashBase(),
                null,
                listOf(part("0004008C000EDF00", TitleKind.DLC)),
            ),
        )
    }

    @Test
    fun dlcMismatchRefused() {
        val outcome = matchParts(
            smashBase(),
            null,
            listOf(part("0004008C00126300", TitleKind.DLC)),
        )
        val refusal = (outcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.DlcMismatch, refusal.kind)
        assertEquals("0004008C00126300", refusal.titleId)
        assertEquals("00040000000EDF00", refusal.otherTitleId)
    }

    @Test
    fun sameDlcTwiceDuplicate() {
        val dlc = part("0004008C000EDF00", TitleKind.DLC)
        assertEquals(
            RefusalKind.DuplicateTitle,
            refusedKind(matchParts(smashBase(), null, listOf(dlc, dlc))),
        )
    }

    @Test
    fun updateAndDlcMustBeCia() {
        assertEquals(
            RefusalKind.UpdateNotCia,
            refusedKind(
                matchParts(
                    smashBase(),
                    part("0004000E000EDF00", TitleKind.Patch, container = "ncsd"),
                    emptyList(),
                )
            ),
        )
        assertEquals(
            RefusalKind.DlcNotCia,
            refusedKind(
                matchParts(
                    smashBase(),
                    null,
                    listOf(
                        part(
                            "0004008C000EDF00", TitleKind.DLC,
                            container = "ncsd",
                        )
                    ),
                )
            ),
        )
    }

    @Test
    fun tooManyEntriesRefused() {
        // metadata + main + update + 48 DLC = 51 entries: over
        // Azahar's 50 cap. The count check runs before per-part
        // checks, so the DLCs need not be distinct here.
        val dlc = part("0004008C000EDF00", TitleKind.DLC)
        assertEquals(
            RefusalKind.TooManyEntries,
            refusedKind(
                matchParts(
                    smashBase(),
                    part("0004000E000EDF00", TitleKind.Patch),
                    List(48) { dlc },
                )
            ),
        )
    }

    @Test
    fun justUnderCapIsNotTooMany() {
        // 47 DLCs + update = 50 entries exactly: the count check
        // passes (a literal 47-distinct-and-matching DLC set
        // cannot exist -- one DLC title ID per game -- so the
        // repeated matching title refuses as a duplicate instead,
        // which is what proves the count itself was accepted).
        val dlc = part("0004008C000EDF00", TitleKind.DLC)
        assertEquals(
            RefusalKind.DuplicateTitle,
            refusedKind(
                matchParts(
                    smashBase(),
                    part("0004000E000EDF00", TitleKind.Patch),
                    List(47) { dlc },
                )
            ),
        )
    }

    @Test
    fun updateAndDlcTogetherOk() {
        assertEquals(
            MatchOutcome.Ok("bcci"),
            matchParts(
                smashBase(),
                part("0004000E000EDF00", TitleKind.Patch),
                listOf(part("0004008C000EDF00", TitleKind.DLC)),
            ),
        )
    }

    @Test
    fun partMissingIdAndDsiWareRefused() {
        assertEquals(
            RefusalKind.PartMissingId,
            refusedKind(
                matchParts(smashBase(), part("", TitleKind.Patch), emptyList())
            ),
        )
        assertEquals(
            RefusalKind.PartIsDsiWare,
            refusedKind(
                matchParts(
                    smashBase(),
                    part("000480044B535945", TitleKind.TWL, isTwl = true),
                    emptyList(),
                )
            ),
        )
        // Each disjunct alone: the title-ID bit without the sniff
        // flag, and the sniff flag without the bit.
        assertEquals(
            RefusalKind.PartIsDsiWare,
            refusedKind(
                matchParts(
                    smashBase(),
                    part("000480044B535945", TitleKind.Unknown),
                    emptyList(),
                )
            ),
        )
        assertEquals(
            RefusalKind.PartIsDsiWare,
            refusedKind(
                matchParts(
                    smashBase(),
                    part(
                        "0004000E000EDF00", TitleKind.Patch, isTwl = true,
                    ),
                    emptyList(),
                )
            ),
        )
    }

    @Test
    fun dlcMissingIdAndDsiWareRefused() {
        // The DLC loop carries its own copies of the update slot's
        // missing-id / DSiWare checks; pin them in the DLC list so
        // dropping one cannot hide behind the update-slot cases
        // (it would surface as DlcWrongKind instead).
        assertEquals(
            RefusalKind.PartMissingId,
            refusedKind(
                matchParts(
                    smashBase(), null,
                    listOf(part("", TitleKind.DLC)),
                )
            ),
        )
        assertEquals(
            RefusalKind.PartIsDsiWare,
            refusedKind(
                matchParts(
                    smashBase(), null,
                    listOf(
                        part("000480044B535945", TitleKind.TWL, isTwl = true),
                    ),
                )
            ),
        )
        // Each disjunct alone, as in the update slot: the
        // title-ID bit without the sniff flag, and the flag
        // without the bit.
        assertEquals(
            RefusalKind.PartIsDsiWare,
            refusedKind(
                matchParts(
                    smashBase(), null,
                    listOf(part("000480044B535945", TitleKind.Unknown)),
                )
            ),
        )
        assertEquals(
            RefusalKind.PartIsDsiWare,
            refusedKind(
                matchParts(
                    smashBase(), null,
                    listOf(
                        part(
                            "0004008C000EDF00", TitleKind.DLC, isTwl = true,
                        ),
                    ),
                )
            ),
        )
    }

    // -- any-order picking: classification by title-ID high, and
    // matching between whatever parts are present -------------

    @Test
    fun classifyPartSlotByTitleIdHigh() {
        assertEquals(
            PartSlot.Base, classifyPartSlot("00040000000EDF00"),
        )
        assertEquals(
            PartSlot.Update, classifyPartSlot("0004000E000EDF00"),
        )
        assertEquals(
            PartSlot.Dlc, classifyPartSlot("0004008C000EDF00"),
        )
        // Case never matters (tidHigh lowercases).
        assertEquals(
            PartSlot.Update, classifyPartSlot("0004000e00126300"),
        )
        // Every other high (and a missing ID) classifies to
        // nothing: the pick stays in the slot it was picked for
        // and the matcher refuses it there, as before.
        assertEquals(null, classifyPartSlot("00040002000EDF00"))
        assertEquals(null, classifyPartSlot("0004001000000000"))
        assertEquals(null, classifyPartSlot(""))
    }

    // Sorts picked parts into slots the way installPart does
    // (classify by title ID, unclassified stays in its picked
    // slot) and returns the three slots: the pure half of the
    // any-order picking the UI tests exercise through the tiles.
    private fun sortedSlots(
        picks: List<Pair<MatchPart, PartSlot>>,
    ): Triple<MatchPart?, MatchPart?, List<MatchPart>> {
        var base: MatchPart? = null
        var update: MatchPart? = null
        val dlcs = mutableListOf<MatchPart>()
        for ((part, origin) in picks) {
            when (classifyPartSlot(part.titleId) ?: origin) {
                PartSlot.Base -> base = part
                PartSlot.Update -> update = part
                PartSlot.Dlc -> dlcs += part
            }
        }
        return Triple(base, update, dlcs)
    }

    private fun smashUpdatePart() =
        part("0004000E000EDF00", TitleKind.Patch)

    private fun smashDlcPart() = part("0004008C000EDF00", TitleKind.DLC)

    @Test
    fun updateFirstThenBaseSortsAndMatches() {
        // Update picked first (through the first chooser), base
        // second: the slots read base + update and match.
        val (base, update, dlcs) = sortedSlots(
            listOf(
                smashUpdatePart() to PartSlot.Base,
                smashBase() to PartSlot.Base,
            ),
        )
        assertEquals(MatchOutcome.Ok("bcci"), matchParts(base, update, dlcs))
    }

    @Test
    fun dlcFirstThenBaseSortsAndMatches() {
        val (base, update, dlcs) = sortedSlots(
            listOf(
                smashDlcPart() to PartSlot.Base,
                smashBase() to PartSlot.Update,
            ),
        )
        assertEquals(1, dlcs.size)
        assertEquals(MatchOutcome.Ok("bcci"), matchParts(base, update, dlcs))
    }

    @Test
    fun mixedMultiPickSortsIntoSlots() {
        // One multi-pick, chosen DLC + update + base + the same
        // DLC again: sorted into base/update/DLC slots in display
        // order, and the repeated DLC refuses as a duplicate.
        val picks = listOf(
            smashDlcPart() to PartSlot.Base,
            smashUpdatePart() to PartSlot.Base,
            smashBase() to PartSlot.Dlc,
            smashDlcPart() to PartSlot.Base,
        )
        val (base, update, dlcs) = sortedSlots(picks)
        assertEquals("00040000000EDF00", base?.titleId)
        assertEquals("0004000E000EDF00", update?.titleId)
        assertEquals(2, dlcs.size)
        assertEquals(
            RefusalKind.DuplicateTitle,
            refusedKind(matchParts(base, update, dlcs)),
        )
        // Without the repeat the same pick matches.
        val (b2, u2, d2) = sortedSlots(picks.dropLast(1))
        assertEquals(MatchOutcome.Ok("bcci"), matchParts(b2, u2, d2))
    }

    @Test
    fun partsWithoutBaseAgreeIsEmptyNotOk() {
        // Update + DLC picked, no base yet: they belong together,
        // but a bundle still needs its base game.
        assertEquals(
            MatchOutcome.Empty,
            matchParts(null, smashUpdatePart(), listOf(smashDlcPart())),
        )
        assertEquals(
            MatchOutcome.Empty,
            matchParts(null, null, listOf(smashDlcPart())),
        )
        assertEquals(
            MatchOutcome.Empty,
            matchParts(null, smashUpdatePart(), emptyList()),
        )
    }

    @Test
    fun dlcMismatchAgainstUpdateWithoutBaseRefused() {
        // No base: the DLC is measured against the update (the
        // reference present), and the refusal names both titles.
        val outcome = matchParts(
            null,
            smashUpdatePart(),
            listOf(part("0004008C00126300", TitleKind.DLC)),
        )
        val refusal = (outcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.DlcMismatch, refusal.kind)
        assertEquals("0004008C00126300", refusal.titleId)
        assertEquals("0004000E000EDF00", refusal.otherTitleId)
    }

    @Test
    fun secondDlcMismatchAgainstFirstWithoutBaseRefused() {
        // Two DLCs for different games and nothing else: the
        // second is measured against the first.
        val outcome = matchParts(
            null,
            null,
            listOf(
                smashDlcPart(),
                part("0004008C00126300", TitleKind.DLC),
            ),
        )
        val refusal = (outcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.DlcMismatch, refusal.kind)
        assertEquals("0004008C00126300", refusal.titleId)
        assertEquals("0004008C000EDF00", refusal.otherTitleId)
    }

    @Test
    fun secondUpdateWithoutBaseRefusedAsDuplicate() {
        // An update-kind file in the DLC list beside a picked
        // update refuses as the second update it is, with no
        // base present either.
        assertEquals(
            RefusalKind.SecondUpdate,
            refusedKind(
                matchParts(
                    null,
                    smashUpdatePart(),
                    listOf(smashUpdatePart()),
                ),
            ),
        )
    }

    @Test
    fun titleIdHelpers() {
        assertTrue(isValidTitleId("00040000000EDF00"))
        assertTrue(isValidTitleId("0004000e00126300"))
        assertFalse(isValidTitleId("00040000000EDF0"))
        assertFalse(isValidTitleId("00040000000EDF000"))
        assertFalse(isValidTitleId("00040000000EDFG0"))
        assertFalse(isValidTitleId(""))
        assertEquals("0004000e", tidHigh("0004000E00126300"))
        assertEquals("00126300", tidLow32("0004000E00126300"))
        assertEquals("0004000E00126300", upperTitleId("0004000e00126300"))
    }

    // The verdict spot's three states, through the real matcher:
    // parts that belong together read Valid only once an update
    // or DLC rides along; a refusal reads Invalid; and nothing
    // reads (None) while no base has landed, on a base-only pick,
    // or with nothing picked at all.
    @Test
    fun verdictValidWhenPartsBelongTogether() {
        val ok = matchParts(smashBase(), smashUpdatePart(), listOf(smashDlcPart()))
        assertTrue(ok is MatchOutcome.Ok)
        assertEquals(
            BundleVerdict.Valid,
            bundleVerdict(ok, hasOptional = true, hasSlotError = false,
                anyPart = true, anyLoading = false),
        )
        // A base alone belongs together too, but there is
        // nothing to verdict yet: no optional part, no line.
        val baseOnly = matchParts(smashBase(), null, emptyList())
        assertEquals(
            BundleVerdict.None,
            bundleVerdict(baseOnly, hasOptional = false, hasSlotError = false,
                anyPart = true, anyLoading = false),
        )
    }

    @Test
    fun verdictInvalidOnRefusalAndSlotError() {
        val refused = matchParts(
            smashBase(),
            part("0004000E00126300", TitleKind.Patch),
            emptyList(),
        )
        assertTrue(refused is MatchOutcome.Refused)
        assertEquals(
            BundleVerdict.Invalid,
            bundleVerdict(refused, hasOptional = true, hasSlotError = false,
                anyPart = true, anyLoading = false),
        )
        // A refused pick still on a slot suppresses Valid even
        // when the tiles that landed do belong together.
        val ok = matchParts(smashBase(), smashUpdatePart(), listOf(smashDlcPart()))
        assertEquals(
            BundleVerdict.Invalid,
            bundleVerdict(ok, hasOptional = true, hasSlotError = true,
                anyPart = true, anyLoading = false),
        )
    }

    @Test
    fun verdictNoneWithoutBaseOrParts() {
        // Update + DLC picked first, agreeing, no base yet: the
        // matcher says Empty (never Ok) and the spot stays blank;
        // the bottom bar carries the missing-base wording.
        val noBase = matchParts(null, smashUpdatePart(), listOf(smashDlcPart()))
        assertEquals(MatchOutcome.Empty, noBase)
        assertEquals(
            BundleVerdict.None,
            bundleVerdict(noBase, hasOptional = true, hasSlotError = false,
                anyPart = true, anyLoading = false),
        )
        assertEquals(
            BundleVerdict.None,
            bundleVerdict(MatchOutcome.Empty, hasOptional = false,
                hasSlotError = false, anyPart = false, anyLoading = false),
        )
    }

    @Test
    fun chooseKindsNameTheMissingKinds() {
        assertEquals(
            listOf(ChooseKind.Game, ChooseKind.Update, ChooseKind.Dlc),
            chooseKinds(hasBase = false, hasUpdate = false),
        )
        assertEquals(
            listOf(ChooseKind.Game, ChooseKind.Dlc),
            chooseKinds(hasBase = false, hasUpdate = true),
        )
        assertEquals(
            listOf(ChooseKind.Update, ChooseKind.Dlc),
            chooseKinds(hasBase = true, hasUpdate = false),
        )
        assertEquals(
            listOf(ChooseKind.Dlc),
            chooseKinds(hasBase = true, hasUpdate = true),
        )
    }

    @Test
    fun chooseOriginIsTheFirstMissingKind() {
        assertEquals(PartSlot.Base, chooseOriginSlot(false, false))
        assertEquals(PartSlot.Base, chooseOriginSlot(false, true))
        assertEquals(PartSlot.Update, chooseOriginSlot(true, false))
        assertEquals(PartSlot.Dlc, chooseOriginSlot(true, true))
    }
}
