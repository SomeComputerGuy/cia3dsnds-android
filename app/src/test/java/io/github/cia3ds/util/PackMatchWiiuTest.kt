// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import org.junit.Assert.assertEquals
import org.junit.Test

class PackMatchWiiuTest {

    private fun refusedKind(outcome: MatchOutcome): RefusalKind {
        val refused = outcome as MatchOutcome.Refused
        return refused.refusal.kind
    }

    private val base = "0005000010101c00"
    private val update = "0005000e10101c00"
    private val dlc = "0005000c10101c00"

    @Test
    fun nothingIsEmpty() {
        assertEquals(MatchOutcome.Empty, matchWiiuParts(null, null, null))
    }

    @Test
    fun baseAloneOkWua() {
        assertEquals(MatchOutcome.Ok("wua"), matchWiiuParts(base, null, null))
    }

    @Test
    fun fullSetOkWua() {
        assertEquals(
            MatchOutcome.Ok("wua"),
            matchWiiuParts(base, update, dlc),
        )
    }

    @Test
    fun updateBeforeBaseStillEmptyThenOk() {
        assertEquals(
            MatchOutcome.Empty,
            matchWiiuParts(null, update, dlc),
        )
        assertEquals(
            MatchOutcome.Ok("wua"),
            matchWiiuParts(base, update, dlc),
        )
    }

    @Test
    fun baseMustBeGameTitle() {
        // A demo (00050002) or an update picked as base refuses.
        assertEquals(
            RefusalKind.WiiuBaseNotGame,
            refusedKind(matchWiiuParts("0005000210101c00", null, null)),
        )
        assertEquals(
            RefusalKind.WiiuBaseNotGame,
            refusedKind(matchWiiuParts(update, null, null)),
        )
        assertEquals(
            RefusalKind.WiiuBaseNotGame,
            refusedKind(matchWiiuParts(dlc, null, null)),
        )
    }

    @Test
    fun updateWrongKindRefused() {
        assertEquals(
            RefusalKind.WiiuUpdateWrongKind,
            refusedKind(matchWiiuParts(base, base, null)),
        )
        assertEquals(
            RefusalKind.WiiuUpdateWrongKind,
            refusedKind(matchWiiuParts(base, dlc, null)),
        )
    }

    @Test
    fun dlcWrongKindRefused() {
        assertEquals(
            RefusalKind.WiiuDlcWrongKind,
            refusedKind(matchWiiuParts(base, null, update)),
        )
    }

    @Test
    fun mismatchedLow32Refused() {
        val otherUpdate = "0005000e1010ab00"
        val otherDlc = "0005000c1010ab00"
        assertEquals(
            RefusalKind.UpdateMismatch,
            refusedKind(matchWiiuParts(base, otherUpdate, null)),
        )
        assertEquals(
            RefusalKind.DlcMismatch,
            refusedKind(matchWiiuParts(base, null, otherDlc)),
        )
        // Without the base, the parts must still agree with each
        // other (the update is the reference then).
        assertEquals(
            RefusalKind.DlcMismatch,
            refusedKind(matchWiiuParts(null, update, otherDlc)),
        )
    }

    @Test
    fun missingOrMalformedIdRefused() {
        assertEquals(
            RefusalKind.BaseMissingId,
            refusedKind(matchWiiuParts("", null, null)),
        )
        assertEquals(
            RefusalKind.PartMissingId,
            refusedKind(matchWiiuParts(base, "xyz", null)),
        )
        assertEquals(
            RefusalKind.PartMissingId,
            refusedKind(matchWiiuParts(base, null, "0005000c")),
        )
    }

    @Test
    fun classifySlots() {
        assertEquals(PartSlot.Base, classifyWiiuPartSlot(base))
        assertEquals(PartSlot.Update, classifyWiiuPartSlot(update))
        assertEquals(PartSlot.Dlc, classifyWiiuPartSlot(dlc))
        assertEquals(null, classifyWiiuPartSlot("0005000210101c00"))
        assertEquals(null, classifyWiiuPartSlot(""))
    }
}
