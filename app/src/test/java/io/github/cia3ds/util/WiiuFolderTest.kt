package io.github.cia3ds.util

import io.github.cia3ds.jni.WiiuContainer
import org.junit.Assert.assertEquals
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
    fun folderContainersParseFromNative() {
        assertEquals(WiiuContainer.Nus, WiiuContainer.fromNative("nus"))
        assertEquals(WiiuContainer.Folder, WiiuContainer.fromNative("folder"))
        assertEquals(WiiuContainer.Wud, WiiuContainer.fromNative("wud"))
        assertEquals(WiiuContainer.Unknown, WiiuContainer.fromNative("other"))
        assertEquals(WiiuContainer.Unknown, WiiuContainer.fromNative(null))
    }
}
