// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import io.github.cia3ds.jni.WuaTitleInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun archiveInstalledTitleDetectedByShape() {
        assertEquals(
            WiiuArchiveTitle.Installed("Dump"),
            wiiuArchiveTitle(
                listOf(
                    "Dump/code/app.xml", "Dump/meta/meta.xml",
                    "Dump/content/00000000.app",
                ),
            ),
        )
        assertEquals(
            WiiuArchiveTitle.Installed(""),
            wiiuArchiveTitle(listOf("meta/meta.xml", "code/app.xml")),
        )
        assertEquals(
            WiiuArchiveTitle.None,
            wiiuArchiveTitle(listOf("meta/meta.xml")),
        )
        assertEquals(
            WiiuArchiveTitle.None,
            wiiuArchiveTitle(listOf("code/app.xml", "content/x")),
        )
        assertEquals(
            WiiuArchiveTitle.MultiTitle,
            wiiuArchiveTitle(
                listOf(
                    "a/meta/meta.xml", "a/code/app.xml",
                    "b/meta/meta.xml", "b/content/x",
                ),
            ),
        )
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

    @Test
    fun archiveRelPathSkipsDotSegments() {
        // An entry escaping (or wandering through) the title root
        // stages nowhere -- the one rule the pick's probe staging
        // and the job's whole staging share.
        assertEquals(null, wiiuArchiveRelPath("Update/../x", "Update"))
        assertEquals(null, wiiuArchiveRelPath("Update/./title.tmd", "Update"))
        assertEquals(null, wiiuArchiveRelPath("Update/sub/../title.tmd", "Update"))
        assertEquals(null, wiiuArchiveRelPath("../title.tmd", ""))
        assertEquals(null, wiiuArchiveRelPath("./title.tmd", ""))
        assertEquals("title.tmd", wiiuArchiveRelPath("Update/title.tmd", "Update"))
    }

    @Test
    fun mixedCaseArchiveStagesAllContentsAtPickAndJob() {
        // The selection the shared staging applies ("Update/" in
        // the folder's case, "update/" in the contents'): every
        // content stages on the job (include all), and the pick's
        // probe subset is the TMD, ticket and content 0 alone.
        val names = listOf(
            "Update/title.tmd", "Update/title.tik",
            "update/00000000.app", "UPDATE/00000000.h3",
            "update/00000001.app", "Other/title.tmd",
        )
        // Other/title.tmd would make this multi-title (refused by
        // the detector above); the staging selection runs over
        // the one title's names.
        val titleNames = names.dropLast(1)
        val prefix =
            (wiiuArchiveTitle(titleNames) as WiiuArchiveTitle.Title).prefix
        val rels = titleNames.mapNotNull { wiiuArchiveRelPath(it, prefix) }
        assertEquals(
            listOf(
                "title.tmd", "title.tik",
                "00000000.app", "00000000.h3", "00000001.app",
            ),
            rels,
        )
        val probeRels = rels.filter { wiiuArchiveProbeRel(it, setOf(0, 1)) }
        // This toy archive's contents are exactly indexes 0 and 1,
        // so its probe subset is every staged file.
        assertEquals(
            listOf(
                "title.tmd", "title.tik",
                "00000000.app", "00000000.h3", "00000001.app",
            ),
            probeRels,
        )
    }

    @Test
    fun probeRelSelectsOnlyRootProbeFiles() {
        // Before the TMD settles contents 0 and 1: TMD and ticket
        // only.
        assertTrue(wiiuArchiveProbeRel("TITLE.TMD", emptySet()))
        assertTrue(wiiuArchiveProbeRel("cetk", emptySet()))
        assertFalse(wiiuArchiveProbeRel("00000000.app", emptySet()))
        // With indexes 0/1 settled (here IDs 0x2a and 0x19): their
        // .app/.h3 only, never a sibling content.
        val ids = setOf(0x19, 0x2a)
        assertTrue(wiiuArchiveProbeRel("0000002a.app", ids))
        assertTrue(wiiuArchiveProbeRel("00000019.H3", ids))
        assertTrue(wiiuArchiveProbeRel("00000019.app", ids))
        assertFalse(wiiuArchiveProbeRel("00000000.app", ids))
        assertFalse(wiiuArchiveProbeRel("0000002b.app", ids))
        // Nested namesakes never satisfy the staged-root probe.
        assertFalse(wiiuArchiveProbeRel("backup/title.tik", ids))
        assertFalse(wiiuArchiveProbeRel("backup/0000002a.app", ids))
    }

    @Test
    fun tmdContentIdsReadsEntriesByIndex() {
        // A synthetic TMD: count 2 at +0x1DE, entries from +0xB04
        // (index 1 first, then index 0 -- order in file is not
        // index order).
        val tmd = ByteArray(0xB04 + 2 * 0x30)
        fun put16(at: Int, v: Int) {
            tmd[at] = (v shr 8).toByte()
            tmd[at + 1] = v.toByte()
        }
        fun put32(at: Int, v: Int) {
            tmd[at] = (v shr 24).toByte()
            tmd[at + 1] = (v shr 16).toByte()
            tmd[at + 2] = (v shr 8).toByte()
            tmd[at + 3] = v.toByte()
        }
        put16(0x1DE, 2)
        put32(0xB04, 0x11111111)
        put16(0xB04 + 0x04, 1)
        put32(0xB04 + 0x30, 0x2a)
        put16(0xB04 + 0x30 + 0x04, 0)
        assertEquals(
            mapOf(1 to 0x11111111, 0 to 0x2a),
            wiiuTmdContentIds(tmd),
        )
        // Truncated for its own content list, count 0: no TMD for
        // this read (the engine probe refuses it as corrupt).
        assertEquals(null, wiiuTmdContentIds(tmd.copyOf(0xB04 + 0x30)))
        assertEquals(null, wiiuTmdContentIds(ByteArray(0xB04)))
        // No index 0 spelled: the map simply has no 0 (the pick
        // stages no content 0 and the engine settles the title).
        val noZero = tmd.copyOf()
        noZero[0xB04 + 0x30 + 0x04] = 0
        noZero[0xB04 + 0x30 + 0x05] = 7
        val ids = wiiuTmdContentIds(noZero)
        assertEquals(0x2a, ids?.get(7))
        assertEquals(null, ids?.get(0))
    }

    @Test
    fun stagePreflightAndFailureNaming() {
        // Cache free space settles the probe staging before a
        // byte is extracted; unknown free space defers to the
        // staging itself.
        assertTrue(wiiuStageFits(100L, 100L))
        assertTrue(wiiuStageFits(100L, null))
        assertFalse(wiiuStageFits(101L, 100L))
        // ENOSPC refuses as the no-space wording, never as corrupt;
        // every other staging failure is the corrupt refusal.
        assertEquals(
            WiiuArchiveStageFailure.NoSpace,
            wiiuArchiveStageFailure(ArchiveRefusal.NotEnoughSpace),
        )
        assertEquals(
            WiiuArchiveStageFailure.Failed,
            wiiuArchiveStageFailure(ArchiveRefusal.Damaged),
        )
        assertEquals(
            WiiuArchiveStageFailure.Failed,
            wiiuArchiveStageFailure(ArchiveRefusal.Unreadable),
        )
    }

    @Test
    fun wuaListerAppXmlFieldsParseAndMismatchRefuses() {
        // The lister text for a root naming the base whose app.xml
        // names the update: the parsed pair mismatches, so the
        // pick refuses it (resolveWuaIo's one check).
        val text = """
            title.0.root=0005000010101c00_v16
            title.0.titleId=0005000010101c00
            title.0.version=16
            title.0.name=Game
            title.0.shortName=Game
            title.0.dataBytes=100
            title.0.fileCount=2
            title.0.appTitleId=0005000e10101c00
            title.0.appVersion=304
        """.trimIndent()
        val titles = WuaTitleInfo.fromNative(text)
        assertEquals(1, titles?.size)
        val title = titles!!.single()
        assertEquals("0005000e10101c00", title.appTitleId)
        assertEquals(304, title.appVersion)
        assertTrue(
            wiiuWuaIdentityMismatch(
                title.titleId,
                title.appTitleId.ifBlank { null },
                title.version,
                title.appVersion.takeIf { it >= 0 },
            ),
        )
        // No app.xml identity lines: blank/-1, and no mismatch.
        val bare = WuaTitleInfo.fromNative(
            "title.0.root=r\ntitle.0.titleId=0005000010101c00\n" +
                "title.0.version=16\n",
        )!!.single()
        assertEquals("", bare.appTitleId)
        assertEquals(-1, bare.appVersion)
        assertFalse(
            wiiuWuaIdentityMismatch(
                bare.titleId,
                bare.appTitleId.ifBlank { null },
                bare.version,
                bare.appVersion.takeIf { it >= 0 },
            ),
        )
    }

    @Test
    fun pipeBackedDiscAndWuaStageOrRefuseAsNoSpace() {
        // A seekable input probes in place. A pipe-backed one
        // stages whole when its known size fits the cache (and
        // stages at an unknown size, letting the copy settle);
        // a known oversize refuses as its own no-space verdict,
        // never as a direct (unfair) probe.
        assertEquals(
            WiiuPickStaging.Direct,
            wiiuPickStaging(false, 100L, 0L),
        )
        assertEquals(
            WiiuPickStaging.Stage,
            wiiuPickStaging(true, 100L, 100L),
        )
        assertEquals(
            WiiuPickStaging.Stage,
            wiiuPickStaging(true, -1L, 0L),
        )
        assertEquals(
            WiiuPickStaging.Stage,
            wiiuPickStaging(true, 100L, null),
        )
        assertEquals(
            WiiuPickStaging.NoSpace,
            wiiuPickStaging(true, 101L, 100L),
        )
    }

    @Test
    fun archiveWithoutTmdStaysThe3dsRoutes() {
        // No title.tmd anywhere: None -- the Wii U archive route
        // hands the pick's one scan and session back unclosed
        // (its return sits before that route's try/finally), so
        // resolveArchiveIo owns the session for the 3DS route
        // over the same scan.
        assertEquals(
            WiiuArchiveTitle.None,
            wiiuArchiveTitle(listOf("game.cia", "roms/mario.nds", "a/b.txt")),
        )
        assertEquals(
            WiiuArchiveTitle.None,
            wiiuArchiveTitle(emptyList()),
        )
    }
}
