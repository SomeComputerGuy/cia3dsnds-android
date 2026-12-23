package io.github.cia3ds.desktop

import android.content.ContentResolver
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.util.fdPath
import io.github.cia3ds.util.listSafChildren
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val ctx = DesktopServices.application

    @Test
    fun descriptorRoundTripKeepsEveryByte() {
        val file = folder.root.resolve("Pokémon ポケ + 100% #1.bin")
        val bytes = ByteArray(200_000) { (it * 31).toByte() }
        ParcelFileDescriptor.AutoCloseOutputStream(
            ContentResolver.openFileDescriptor(DesktopFiles.outputUri(file), "rwt")!!,
        ).use { it.write(bytes) }
        assertArrayEquals(bytes, file.readBytes())
        val read = ParcelFileDescriptor.AutoCloseInputStream(
            ContentResolver.openFileDescriptor(DesktopFiles.documentUri(file), "r")!!,
        ).use { it.readBytes() }
        assertArrayEquals(bytes, read)
    }

    @Test
    fun descriptorReportsSizePositionAndPath() {
        val file = folder.root.resolve("ポケ.bin").apply { writeText("a\r\nb\u001ac") }
        ContentResolver.openFileDescriptor(DesktopFiles.documentUri(file), "r")!!.use { pfd ->
            assertEquals(file.length(), Os.fstat(pfd.fileDescriptor).st_size)
            assertTrue(OsConstants.S_ISREG(Os.fstat(pfd.fileDescriptor).st_mode))
            assertEquals(2, Os.lseek(pfd.fileDescriptor, 2, OsConstants.SEEK_SET))
            assertArrayEquals(file.readBytes(), File(fdPath(pfd)).readBytes())
            assertTrue(StatFs(fdPath(pfd)).availableBytes > 0)
            assertEquals(Os.statvfs(folder.root.path).f_fsid, Os.statvfs(fdPath(pfd)).f_fsid)
        }
    }

    @Test
    fun treeListsCreatesRenamesAndDeletes() {
        val tree = DesktopFiles.treeUri(folder.root)
        val dir = DocumentFile.fromTreeUri(ctx, tree)!!
        val first = dir.createFile("application/octet-stream", "Game: One.3ds")!!
        assertEquals("Game_ One.3ds", first.name)
        val second = dir.createFile("application/octet-stream", "Game: One.3ds")!!
        assertEquals("Game_ One (1).3ds", second.name)
        val renamed = DocumentsContract.renameDocument(ContentResolver, second.uri, "Two.3ds")!!
        assertEquals("Two.3ds", DocumentFile.fromSingleUri(ctx, renamed)!!.name)
        val sub = dir.createDirectory("sub")!!
        sub.createFile("application/octet-stream", "inside.bin")
        val listed = listSafChildren(ctx, tree, DocumentsContract.getTreeDocumentId(tree))!!
        assertEquals(setOf("Game_ One.3ds", "Two.3ds", "sub"), listed.map { it.name }.toSet())
        assertTrue(listed.single { it.name == "sub" }.isDir)
        assertTrue(DocumentFile.fromSingleUri(ctx, renamed)!!.delete())
        assertFalse(sub.delete())
    }

    @Test
    fun existingOutputSurvivesUntilItIsWritten() {
        val file = folder.root.resolve("keep.3ds").apply { writeText("mine") }
        val uri = DesktopFiles.outputUri(file)
        assertTrue(DocumentFile.fromSingleUri(ctx, uri)!!.delete())
        assertEquals("mine", file.readText())
        val again = DesktopFiles.outputUri(file)
        ContentResolver.openFileDescriptor(again, "rwt")!!.close()
        assertTrue(DocumentFile.fromSingleUri(ctx, again)!!.delete())
        assertFalse(file.exists())
    }

    @Test
    fun urisSurviveParsing() {
        val uri = DesktopFiles.documentUri(folder.root.resolve("a b+c%/é.nds"))
        assertEquals(uri, android.net.Uri.parse(uri.toString()))
        assertNotEquals(uri, DesktopFiles.documentUri(folder.root))
    }
}
