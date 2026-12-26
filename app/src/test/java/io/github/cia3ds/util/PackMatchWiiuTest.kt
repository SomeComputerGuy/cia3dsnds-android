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
        assertEquals(null, derivedPlatformIsWiiu(null, null, null))
        assertEquals(false, derivedPlatformIsWiiu(null, false, null))
        assertEquals(true, derivedPlatformIsWiiu(null, true, null))
        assertEquals(false, derivedPlatformIsWiiu(null, null, false))
        assertEquals(true, derivedPlatformIsWiiu(true, false, false))
        assertEquals(false, derivedPlatformIsWiiu(false, true, true))
        assertEquals(null, derivedPlatformIsWiiu(null, null, null))
    }

    @Test
    fun archiveTitleDetectedByTmdNotByAppSuffix() {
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
        assertEquals(
            WiiuArchiveTitle.DuplicateTmd,
            wiiuArchiveTitle(
                listOf("Update/title.tmd", "Update/Title.TMD"),
            ),
        )
        assertEquals(
            WiiuArchiveTitle.Title("Update/backup"),
            wiiuArchiveTitle(listOf("Update/backup/title.tmd")),
        )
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
            WiiuArchiveTitle.Installed("Dump"),
            wiiuArchiveTitle(
                listOf(
                    "Dump/code/app.xml", "Dump/meta/meta.xml",
                    "Dump/content/00000000.app",
                    "__MACOSX/Dump/code/app.xml",
                    "__MACOSX/Dump/meta/meta.xml",
                    "__MACOSX/Dump/content/00000000.app",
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
        assertEquals(
            WiiuArchiveTitle.Title("Title"),
            wiiuArchiveTitle(
                listOf(
                    "Title/title.tmd", "Title/00000000.app",
                    "Title/code/app.xml", "Title/meta/meta.xml",
                ),
            ),
        )
        assertEquals(
            WiiuArchiveTitle.Installed("Title"),
            wiiuArchiveTitle(
                listOf(
                    "Title/title.tmd", "Title/00000000.app.dec",
                    "Title/code/app.xml", "Title/meta/meta.xml",
                ),
            ),
        )
    }

    @Test
    fun archiveRelPathIsCaseInsensitiveInOnePlace() {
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
        assertEquals(null, wiiuArchiveRelPath("Update/../x", "Update"))
        assertEquals(null, wiiuArchiveRelPath("Update/./title.tmd", "Update"))
        assertEquals(null, wiiuArchiveRelPath("Update/sub/../title.tmd", "Update"))
        assertEquals(null, wiiuArchiveRelPath("../title.tmd", ""))
        assertEquals(null, wiiuArchiveRelPath("./title.tmd", ""))
        assertEquals("title.tmd", wiiuArchiveRelPath("Update/title.tmd", "Update"))
    }

    @Test
    fun mixedCaseArchiveStagesAllContentsAtPickAndJob() {
        val names = listOf(
            "Update/title.tmd", "Update/title.tik",
            "update/00000000.app", "UPDATE/00000000.h3",
            "update/00000001.app", "Other/title.tmd",
        )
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
        assertTrue(wiiuArchiveProbeRel("TITLE.TMD", emptySet()))
        assertTrue(wiiuArchiveProbeRel("cetk", emptySet()))
        assertFalse(wiiuArchiveProbeRel("00000000.app", emptySet()))
        val ids = setOf(0x19, 0x2a)
        assertTrue(wiiuArchiveProbeRel("0000002a.app", ids))
        assertTrue(wiiuArchiveProbeRel("00000019.H3", ids))
        assertTrue(wiiuArchiveProbeRel("00000019.app", ids))
        assertFalse(wiiuArchiveProbeRel("00000000.app", ids))
        assertFalse(wiiuArchiveProbeRel("0000002b.app", ids))
        assertFalse(wiiuArchiveProbeRel("backup/title.tik", ids))
        assertFalse(wiiuArchiveProbeRel("backup/0000002a.app", ids))
    }

    @Test
    fun tmdContentIdsReadsEntriesByIndex() {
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
        assertEquals(null, wiiuTmdContentIds(tmd.copyOf(0xB04 + 0x30)))
        assertEquals(null, wiiuTmdContentIds(ByteArray(0xB04)))
        val noZero = tmd.copyOf()
        noZero[0xB04 + 0x30 + 0x04] = 0
        noZero[0xB04 + 0x30 + 0x05] = 7
        val ids = wiiuTmdContentIds(noZero)
        assertEquals(0x2a, ids?.get(7))
        assertEquals(null, ids?.get(0))
    }

    @Test
    fun stagePreflightAndFailureNaming() {
        assertTrue(wiiuStageFits(100L, 100L))
        assertTrue(wiiuStageFits(100L, null))
        assertFalse(wiiuStageFits(101L, 100L))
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
