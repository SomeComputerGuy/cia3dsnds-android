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

    @Test
    fun platformDerivedFromPresentParts() {
        // No part yet: null, either platform may start.
        assertEquals(null, derivedPlatformIsWiiu(null, null, null))
        // A 3DS update picked first makes the selection 3DS (a
        // following Wii U base is then the clash, in that pick
        // order too); a Wii U update first makes it Wii U.
        assertEquals(false, derivedPlatformIsWiiu(null, false, null))
        assertEquals(true, derivedPlatformIsWiiu(null, true, null))
        assertEquals(false, derivedPlatformIsWiiu(null, null, false))
        // Base wins the reference order once present.
        assertEquals(true, derivedPlatformIsWiiu(true, false, false))
        assertEquals(false, derivedPlatformIsWiiu(false, true, true))
        // Clearing every part derives null again (the pick-twice
        // unwrap: Wii U update cleared, then a 3DS base starts).
        assertEquals(null, derivedPlatformIsWiiu(null, null, null))
    }

    @Test
    fun archiveTitleDetectedByTmdNotByAppSuffix() {
        // A NUS folder in any case: its .app contents are Wii U
        // contents, never 3DS ROM candidates, so the archive is
        // a Wii U title archive under its recorded prefix.
        assertEquals(
            WiiuArchiveTitle.Title("Update"),
            wiiuArchiveTitle(
                listOf(
                    "Update/title.tmd", "Update/title.tik",
                    "Update/00000000.app", "Update/00000000.h3",
                ),
            ),
        )
        assertEquals(
            WiiuArchiveTitle.Title(""),
            wiiuArchiveTitle(listOf("title.tmd", "00000000.app")),
        )
        // No title.tmd: no Wii U title here (the 3DS route's
        // business), even with .app entries present.
        assertEquals(
            WiiuArchiveTitle.None,
            wiiuArchiveTitle(listOf("game.cia", "00000000.app")),
        )
        assertEquals(WiiuArchiveTitle.None, wiiuArchiveTitle(emptyList()))
    }

    @Test
    fun archiveTitleMultiAndDuplicateRefused() {
        assertEquals(
            WiiuArchiveTitle.MultiTitle,
            wiiuArchiveTitle(
                listOf("a/title.tmd", "b/title.tmd", "a/00000000.app"),
            ),
        )
        // Two title.tmd spellings in one folder: one duplicate,
        // refused explicitly, never an arbitrary single() pick.
        assertEquals(
            WiiuArchiveTitle.DuplicateTmd,
            wiiuArchiveTitle(
                listOf("Update/title.tmd", "Update/Title.TMD"),
            ),
        )
        // A lone tmd below a wrapper folder is still that one
        // title (its prefix stages to the title root); the
        // ticket, by contrast, must sit at that root when the
        // job reads it -- the staged probe enforces it there.
        assertEquals(
            WiiuArchiveTitle.Title("Update/backup"),
            wiiuArchiveTitle(listOf("Update/backup/title.tmd")),
        )
    }

    @Test
    fun archiveRelPathIsCaseInsensitiveInOnePlace() {
        // The mixed-case folder that used to read as missing
        // content: one case-insensitive prefix rule strips it.
        assertEquals(
            "title.tmd",
            wiiuArchiveRelPath("Update/title.tmd", "Update"),
        )
        assertEquals(
            "00000000.app",
            wiiuArchiveRelPath("UPDATE/00000000.app", "Update"),
        )
        assertEquals("", wiiuArchiveRelPath("Update", "Update"))
        assertEquals(null, wiiuArchiveRelPath("Other/title.tmd", "Update"))
        assertEquals(null, wiiuArchiveRelPath("Update2/title.tmd", "Update"))
        assertEquals(
            "Update/title.tmd",
            wiiuArchiveRelPath("Update/title.tmd", ""),
        )
    }

    @Test
    fun wuaIdentityMismatchByAppXml() {
        val root = "0005000010101c00"
        // app.xml naming the update while the root names the
        // base: the pair the engine would pack under the
        // update's identity arrives mismatched.
        assertEquals(
            true,
            wiiuWuaIdentityMismatch(root, "0005000e10101c00", 16, 304),
        )
        assertEquals(false, wiiuWuaIdentityMismatch(root, root, 16, 16))
        assertEquals(
            false,
            wiiuWuaIdentityMismatch(root.uppercase(), root, 16, null),
        )
        assertEquals(false, wiiuWuaIdentityMismatch(root, null, 16, null))
        assertEquals(true, wiiuWuaIdentityMismatch(root, root, 16, 17))
    }
}
