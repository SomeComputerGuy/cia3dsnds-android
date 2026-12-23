package androidx.documentfile.provider

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.cia3ds.desktop.DesktopFiles
import java.io.File

class DocumentFile private constructor(val uri: Uri, private val tree: Uri?) {
    private val file: File get() = DesktopFiles.fileOf(uri)

    val name: String? get() = file.takeIf { it.exists() }?.let(DesktopFiles::displayName)
    val isDirectory: Boolean get() = file.isDirectory
    val isFile: Boolean get() = file.isFile

    fun exists(): Boolean = file.exists()

    fun length(): Long = file.takeIf { it.isFile }?.length() ?: 0L

    fun lastModified(): Long = file.lastModified()

    fun delete(): Boolean = DesktopFiles.delete(file)

    fun listFiles(): Array<DocumentFile> =
        (file.listFiles() ?: emptyArray()).map(::child).toTypedArray()

    fun findFile(name: String): DocumentFile? = listFiles().firstOrNull { it.name == name }

    fun createFile(mime: String, name: String): DocumentFile? =
        DesktopFiles.create(file, name, directory = false)?.let(::child)

    fun createDirectory(name: String): DocumentFile? =
        DesktopFiles.create(file, name, directory = true)?.let(::child)

    private fun child(entry: File): DocumentFile {
        val root = checkNotNull(tree) { "not a folder: $uri" }
        return DocumentFile(DocumentsContract.buildDocumentUriUsingTree(root, entry.path), root)
    }

    companion object {
        fun fromSingleUri(ctx: Context, uri: Uri): DocumentFile? = DocumentFile(uri, null)

        fun fromTreeUri(ctx: Context, uri: Uri): DocumentFile? {
            val id = if (DocumentsContract.isDocumentUri(ctx, uri)) {
                DocumentsContract.getDocumentId(uri)
            } else {
                DocumentsContract.getTreeDocumentId(uri)
            }
            return DocumentFile(DocumentsContract.buildDocumentUriUsingTree(uri, id), uri)
        }
    }
}
