package io.github.cia3ds.desktop

import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.Collections

object DesktopFiles {
    private const val AUTHORITY = "local"
    private const val CHILDREN = "children"
    private val untouchedOutputs: MutableSet<File> = Collections.synchronizedSet(mutableSetOf())

    fun documentUri(file: File): Uri =
        Uri("content", AUTHORITY, listOf("document", file.absolutePath), null)

    fun treeUri(dir: File): Uri =
        DocumentsContract.buildTreeDocumentUri(AUTHORITY, dir.absolutePath)

    fun outputUri(file: File): Uri {
        val target = file.absoluteFile
        if (!target.createNewFile()) untouchedOutputs += target
        return documentUri(target)
    }

    fun markWritten(file: File) {
        untouchedOutputs -= file.absoluteFile
    }

    fun fileOf(uri: Uri): File = when {
        uri.scheme == "file" -> File(uri.path!!)
        DocumentsContract.isTreeUri(uri) && uri.segments.size == 2 -> File(uri.segments[1])
        uri.segments.size >= 4 -> File(uri.segments[3])
        uri.segments.size == 2 -> File(uri.segments[1])
        else -> throw FileNotFoundException(uri.toString())
    }

    fun displayName(file: File): String = file.name.ifEmpty { file.path }

    fun query(uri: Uri, projection: Array<String>?): Cursor {
        val file = fileOf(uri)
        val listed = if (uri.segments.lastOrNull() == CHILDREN && uri.segments.size == 5) {
            file.listFiles()?.toList() ?: throw FileNotFoundException(file.path)
        } else {
            if (!file.exists()) throw FileNotFoundException(file.path)
            listOf(file)
        }
        val columns = projection?.toList() ?: listOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS,
        )
        return Cursor(columns, listed.map { entry ->
            val isDir = entry.isDirectory
            mapOf(
                Document.COLUMN_DOCUMENT_ID to entry.path,
                Document.COLUMN_DISPLAY_NAME to displayName(entry),
                Document.COLUMN_MIME_TYPE to
                    if (isDir) Document.MIME_TYPE_DIR else "application/octet-stream",
                Document.COLUMN_SIZE to if (isDir) null else entry.length(),
                Document.COLUMN_FLAGS to Document.FLAG_SUPPORTS_RENAME,
            )
        })
    }

    @Synchronized
    fun create(dir: File, name: String, directory: Boolean): File? {
        if (!dir.isDirectory) return null
        val target = uniqueChild(dir, validName(name), directory)
        val made = if (directory) target.mkdir() else target.createNewFile()
        return target.takeIf { made }
    }

    @Synchronized
    fun rename(uri: Uri, name: String): Uri {
        val source = fileOf(uri)
        val target = uniqueChild(source.parentFile, validName(name), source.isDirectory)
        Files.move(source.toPath(), target.toPath())
        return if (DocumentsContract.isTreeUri(uri)) {
            DocumentsContract.buildDocumentUriUsingTree(uri, target.path)
        } else {
            documentUri(target)
        }
    }

    fun delete(file: File): Boolean {
        if (untouchedOutputs.remove(file.absoluteFile)) return true
        return file.delete()
    }

    private fun uniqueChild(dir: File, name: String, directory: Boolean): File {
        val dot = if (directory) -1 else name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val suffix = if (dot > 0) name.substring(dot) else ""
        return generateSequence(0) { it + 1 }
            .map { dir.resolve(if (it == 0) name else "$stem ($it)$suffix") }
            .first { !it.exists() }
    }

    private fun validName(name: String): String {
        val clean = name.map { if (it < ' ' || it in "\"*/:<>?\\|\u007f") '_' else it }
            .joinToString("")
        return clean.trimEnd(' ', '.').ifEmpty { "_" }
    }
}
