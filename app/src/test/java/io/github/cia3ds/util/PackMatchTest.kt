// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import io.github.cia3ds.jni.TitleKind
import org.junit.Assert.assertEquals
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

    private fun smashUpdatePart() =
        part("0004000E000EDF00", TitleKind.Patch)

    private fun smashDlcPart() = part("0004008C000EDF00", TitleKind.DLC)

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
    fun dsiWareBaseRefused() {
        assertEquals(
            RefusalKind.BaseIsDsiWare,
            refusedKind(
                matchParts(
                    part("000480044B535945", TitleKind.TWL, isTwl = true),
                    null, emptyList(),
                )
            ),
        )
    }

    @Test
    fun baseMissingIdRefused() {
        assertEquals(
            RefusalKind.BaseMissingId,
            refusedKind(matchParts(part("", TitleKind.Game), null, emptyList())),
        )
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
    fun wrongKindRefusalsCarryPartKind() {
        val baseOutcome = matchParts(
            part("0004009D000EDF00", TitleKind.Unknown),
            null, emptyList(),
        )
        val baseRefusal = (baseOutcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.BaseNotGame, baseRefusal.kind)
        assertEquals(TitleKind.Unknown, baseRefusal.partKind)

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
            listOf(part("00040002000EDF00", TitleKind.Demo)),
        )
        val dlcRefusal = (dlcOutcome as MatchOutcome.Refused).refusal
        assertEquals(RefusalKind.DlcWrongKind, dlcRefusal.kind)
        assertEquals(TitleKind.Demo, dlcRefusal.partKind)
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
    }

    @Test
    fun dlcMissingIdAndDsiWareRefused() {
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
    }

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
        assertEquals(null, classifyPartSlot("00040002000EDF00"))
        assertEquals(null, classifyPartSlot("0004001000000000"))
        assertEquals(null, classifyPartSlot(""))
    }

    @Test
    fun partsWithoutBaseAgreeIsEmptyNotOk() {
        assertEquals(
            MatchOutcome.Empty,
            matchParts(null, smashUpdatePart(), listOf(smashDlcPart())),
        )
    }

    @Test
    fun dlcMismatchAgainstUpdateWithoutBaseRefused() {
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
    fun verdictStates() {
        val ok = matchParts(smashBase(), smashUpdatePart(), listOf(smashDlcPart()))
        assertTrue(ok is MatchOutcome.Ok)
        assertEquals(
            BundleVerdict.Valid,
            bundleVerdict(ok, hasOptional = true, hasSlotError = false,
                anyPart = true, anyLoading = false),
        )
        val baseOnly = matchParts(smashBase(), null, emptyList())
        assertEquals(
            BundleVerdict.None,
            bundleVerdict(baseOnly, hasOptional = false, hasSlotError = false,
                anyPart = true, anyLoading = false),
        )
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
        assertEquals(
            BundleVerdict.Invalid,
            bundleVerdict(ok, hasOptional = true, hasSlotError = true,
                anyPart = true, anyLoading = false),
        )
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
}
