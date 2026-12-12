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
        // cetk names the same ticket; and no ticket at all is
        // still a NUS folder (its title key may come from a
        // key-database row instead).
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
        // meta/ alone, or code/ alone, is not a title folder.
        assertEquals(
            WiiuFolderDetection.NotTitle,
            detectWiiuFolder(listOf(dir("meta"))),
        )
        assertEquals(
            WiiuFolderDetection.NotTitle,
            detectWiiuFolder(listOf(dir("code"), dir("content"))),
        )
        // Files named like the directories do not count.
        assertEquals(
            WiiuFolderDetection.NotTitle,
            detectWiiuFolder(listOf(file("code"), file("meta"))),
        )
    }

    @Test
    fun nusShapeWinsOverInstalledDirs() {
        val children = listOf(
            file("title.tmd"), dir("code"), dir("content"), dir("meta"),
        )
        assertEquals(WiiuFolderDetection.Nus, detectWiiuFolder(children))
    }

    @Test
    fun parentOfTitleFoldersIsSeveralTitles() {
        val children = listOf(dir("game-one"), dir("game-two"), file("readme.txt"))
        // No subfolder listings gathered: not detectable as such.
        assertEquals(WiiuFolderDetection.NotTitle, detectWiiuFolder(children))
        val subListings = mapOf(
            "game-one" to listOf(file("title.tmd"), file("title.tik")),
            "game-two" to listOf(dir("code"), dir("meta")),
        )
        assertEquals(
            WiiuFolderDetection.SeveralTitles,
            detectWiiuFolder(children, subListings),
        )
        // A single title one level down is the same picked-the-
        // parent case.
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
        // Attributes on the open tag, entities in the text.
        val xml = "<meta><longname_en type=\"string\">A &amp; B&lt;C&gt;</longname_en>" +
            "<title_id>0005000010101c00</title_id></meta>"
        assertEquals("A & B<C>", wiiuXmlTagValue(xml, "longname_en"))
        assertEquals("0005000010101c00", wiiuXmlTagValue(xml, "title_id"))
        // A longer tag name sharing the prefix is not a match.
        assertNull(wiiuXmlTagValue("<title_id2>x</title_id2>", "title_id"))
        // One pass: an escaped entity stays escaped text.
        assertEquals("&lt;", wiiuXmlUnescape("&amp;lt;"))
        assertEquals("\"'", wiiuXmlUnescape("&quot;&apos;"))
        // Meta fields flatten CR/LF/TAB to spaces.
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
        // app.xml supplies both (hex, version masked to 16 bits).
        assertEquals(
            0x0005000010101C00UL to 0xC000,
            wiiuInstalledIdentity(app, meta),
        )
        // No app.xml: meta supplies both (ID hex, version decimal).
        assertEquals(
            0x0005000010101D00UL to 99,
            wiiuInstalledIdentity(null, meta),
        )
        // app.xml with only an ID: meta supplies the version.
        assertEquals(
            0x0005000010101C00UL to 99,
            wiiuInstalledIdentity(
                "<app><title_id>0005000010101c00</title_id></app>", meta,
            ),
        )
        // A zero or unparseable ID settles nothing.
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
}
