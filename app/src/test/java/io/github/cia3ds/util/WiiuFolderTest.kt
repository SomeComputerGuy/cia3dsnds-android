package io.github.cia3ds.util

import io.github.cia3ds.jni.WiiuContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WiiuFolderTest {

    private fun file(name: String) = WiiuFolderChild(name, isDir = false)
    private fun dir(name: String) = WiiuFolderChild(name, isDir = true)

    @Test
    fun nusFolderByItsTmd() {
        val children = listOf(
            file("title.tmd"), file("title.tik"),
            file("00000001.app"), file("00000001.h3"),
        )
        assertEquals(WiiuFolderDetection.Nus, detectWiiuFolder(children))
    }

    @Test
    fun nusFolderWithCetkAndWithoutTicket() {
        val withCetk = listOf(file("title.tmd"), file("cetk"), file("0000000a.app"))
        assertEquals(WiiuFolderDetection.Nus, detectWiiuFolder(withCetk))
        val noTicket = listOf(file("title.tmd"), file("0000000a.app"))
        assertEquals(WiiuFolderDetection.Nus, detectWiiuFolder(noTicket))
    }

    @Test
    fun folderDetectionIsCaseInsensitive() {
        val nus = listOf(file("TITLE.TMD"), file("Title.Tik"), file("00000001.APP"))
        assertEquals(WiiuFolderDetection.Nus, detectWiiuFolder(nus))
        val installed = listOf(dir("CODE"), dir("Content"), dir("META"))
        assertEquals(WiiuFolderDetection.Installed, detectWiiuFolder(installed))
    }

    @Test
    fun installedFolderNeedsMetaPlusCodeOrContent() {
        assertEquals(
            WiiuFolderDetection.Installed,
            detectWiiuFolder(listOf(dir("code"), dir("meta"))),
        )
        assertEquals(
            WiiuFolderDetection.Installed,
            detectWiiuFolder(listOf(dir("content"), dir("meta"))),
        )
        assertEquals(
            WiiuFolderDetection.NotTitle,
            detectWiiuFolder(listOf(dir("meta"))),
        )
        assertEquals(
            WiiuFolderDetection.NotTitle,
            detectWiiuFolder(listOf(dir("code"), dir("content"))),
        )
        assertEquals(
            WiiuFolderDetection.NotTitle,
            detectWiiuFolder(listOf(file("code"), file("meta"))),
        )
    }

    @Test
    fun nusShapeWinsOverInstalledDirs() {
        val children = listOf(
            file("title.tmd"), file("00000000.app"),
            dir("code"), dir("content"), dir("meta"),
        )
        assertEquals(WiiuFolderDetection.Nus, detectWiiuFolder(children))
    }

    @Test
    fun decryptedFolderKeepingItsTmdIsInstalled() {
        val children = listOf(
            file("title.tmd"), file("title.tik"), file("title.cert"),
            file("00000000.app.dec"), dir("code"), dir("content"), dir("meta"),
        )
        assertEquals(WiiuFolderDetection.Installed, detectWiiuFolder(children))
        val tmdOnly = listOf(file("title.tmd"), dir("meta"))
        assertEquals(WiiuFolderDetection.Nus, detectWiiuFolder(tmdOnly))
    }

    @Test
    fun parentOfTitleFoldersIsSeveralTitles() {
        val children = listOf(dir("game-one"), dir("game-two"), file("readme.txt"))
        assertEquals(WiiuFolderDetection.NotTitle, detectWiiuFolder(children))
        val subListings = mapOf(
            "game-one" to listOf(file("title.tmd"), file("title.tik")),
            "game-two" to listOf(dir("code"), dir("meta")),
        )
        assertEquals(
            WiiuFolderDetection.SeveralTitles,
            detectWiiuFolder(children, subListings),
        )
        val oneChild = listOf(dir("game-one"))
        assertEquals(
            WiiuFolderDetection.SeveralTitles,
            detectWiiuFolder(oneChild, subListings),
        )
    }

    @Test
    fun nonTitleSubfoldersStayNotTitle() {
        val children = listOf(dir("docs"), dir("misc"))
        val subListings = mapOf(
            "docs" to listOf(file("notes.txt")),
            "misc" to listOf(dir("meta")),
        )
        assertEquals(
            WiiuFolderDetection.NotTitle,
            detectWiiuFolder(children, subListings),
        )
    }

    @Test
    fun emptyAndRandomFoldersAreNotTitle() {
        assertEquals(WiiuFolderDetection.NotTitle, detectWiiuFolder(emptyList()))
        assertEquals(
            WiiuFolderDetection.NotTitle,
            detectWiiuFolder(listOf(file("game.cci"), file("notes.txt"))),
        )
    }

    @Test
    fun installedXmlTagValuesMirrorNative() {
        val xml = "<meta><longname_en type=\"string\">A &amp; B&lt;C&gt;</longname_en>" +
            "<title_id>0005000010101c00</title_id></meta>"
        assertEquals("A & B<C>", wiiuXmlTagValue(xml, "longname_en"))
        assertEquals("0005000010101c00", wiiuXmlTagValue(xml, "title_id"))
        assertNull(wiiuXmlTagValue("<title_id2>x</title_id2>", "title_id"))
        assertEquals("&lt;", wiiuXmlUnescape("&amp;lt;"))
        assertEquals("\"'", wiiuXmlUnescape("&quot;&apos;"))
        assertEquals(
            "a b c",
            wiiuMetaFieldValue("<longname_en>a\tb\nc</longname_en>", "longname_en"),
        )
        assertEquals("", wiiuMetaFieldValue(null, "longname_en"))
    }

    @Test
    fun installedHexAndDecimalParsingMirrorsNative() {
        assertEquals(0x0005000010101C00UL, wiiuParseHexU64(" 0005000010101c00\n"))
        assertEquals(0xFFUL, wiiuParseHexU64("ff"))
        assertNull(wiiuParseHexU64(""))
        assertNull(wiiuParseHexU64("12345678901234567"))
        assertNull(wiiuParseHexU64("12xz"))
        assertEquals(42u, wiiuParseDecimalU32(" 42 "))
        assertNull(wiiuParseDecimalU32("0x2a"))
        assertNull(wiiuParseDecimalU32("4294967296"))
    }

    @Test
    fun installedIdentityPrefersAppXmlThenMeta() {
        val app = "<app><title_id>0005000010101c00</title_id>" +
            "<title_version>1c000</title_version></app>"
        val meta = "<meta><title_id>0005000010101d00</title_id>" +
            "<title_version>99</title_version></meta>"
        assertEquals(
            0x0005000010101C00UL to 0xC000,
            wiiuInstalledIdentity(app, meta),
        )
        assertEquals(
            0x0005000010101D00UL to 99,
            wiiuInstalledIdentity(null, meta),
        )
        assertEquals(
            0x0005000010101C00UL to 99,
            wiiuInstalledIdentity(
                "<app><title_id>0005000010101c00</title_id></app>", meta,
            ),
        )
        assertNull(wiiuInstalledIdentity("<app><title_id>0</title_id></app>", null))
        assertNull(wiiuInstalledIdentity(null, null))
        assertNull(
            wiiuInstalledIdentity(
                "<app><title_id>junk</title_id></app>",
                "<meta><title_version>3</title_version></meta>",
            ),
        )
    }

    @Test
    fun folderContainersParseFromNative() {
        assertEquals(WiiuContainer.Nus, WiiuContainer.fromNative("nus"))
        assertEquals(WiiuContainer.Folder, WiiuContainer.fromNative("folder"))
        assertEquals(WiiuContainer.Wud, WiiuContainer.fromNative("wud"))
        assertEquals(WiiuContainer.Unknown, WiiuContainer.fromNative("other"))
        assertEquals(WiiuContainer.Unknown, WiiuContainer.fromNative(null))
    }

    private fun safFile(name: String, id: String = name) =
        SafChild(name, id, isDir = false, size = 100L)

    private fun safDir(name: String, id: String = name) =
        SafChild(name, id, isDir = true, size = -1L)

    @Test
    fun batchScanRootTitleFolderIsOneGame() {
        val listings = mapOf(
            "root" to listOf(
                safFile("title.tmd"), safFile("title.tik"), safFile("00000001.app"),
            ),
        )
        assertEquals(
            WiiuBatchFolderScan.RootTitle(WiiuFolderKind.Nus),
            scanBatchFolderListings("root") { listings[it] },
        )
    }

    @Test
    fun batchScanFindsGamesAtAnyDepthWithoutDescendingIntoTitles() {
        val listings = mapOf(
            "root" to listOf(
                safFile("top.nds", "id-top"),
                safFile("disc.wux", "id-disc"),
                safFile("notes.txt", "id-notes"),
                safFile("packed.zip", "id-packed"),
                safDir("sub", "id-sub"),
                safDir("Smash [Game] [0005000010144F00]", "id-nus"),
                safDir("Installed Game", "id-installed"),
            ),
            "id-sub" to listOf(
                safFile("inner.cia", "id-inner"),
                safFile("deep.dsi", "id-deep"),
            ),
            "id-nus" to listOf(
                safFile("title.tmd", "id-nus-tmd"),
                safFile("00000001.app", "id-nus-app"),
                safFile("inside.nds", "id-nus-inside"),
            ),
            "id-installed" to listOf(
                safDir("meta", "id-installed-meta"),
                safDir("code", "id-installed-code"),
            ),
        )
        val scan = scanBatchFolderListings("root") { listings[it] }
        val entries = scan as WiiuBatchFolderScan.Entries
        assertEquals(
            listOf("id-top", "id-disc", "id-inner", "id-deep"),
            entries.files.map { it.id },
        )
        assertEquals(
            listOf("id-nus" to WiiuFolderKind.Nus, "id-installed" to WiiuFolderKind.Installed),
            entries.titles.map { it.child.id to it.kind },
        )
    }

    @Test
    fun batchScanEmptyAndUnreadableFolders() {
        val empty = mapOf(
            "root" to listOf(safFile("readme.txt"), safDir("sub", "id-sub")),
            "id-sub" to emptyList(),
        )
        assertEquals(
            WiiuBatchFolderScan.Empty,
            scanBatchFolderListings("root") { empty[it] },
        )
        assertEquals(
            WiiuBatchFolderScan.Failed,
            scanBatchFolderListings("root") { null },
        )
        val unreadableSubdir = mapOf(
            "root" to listOf(safDir("sub", "id-sub"), safFile("game.3ds", "id-game")),
        )
        val scan = scanBatchFolderListings("root") { unreadableSubdir[it] }
        assertEquals(WiiuBatchFolderScan.Failed, scan)
    }
}
