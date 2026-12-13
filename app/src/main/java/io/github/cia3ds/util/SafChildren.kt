package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException

// One direct child of a tree document, from the single child query
// below: display name, document id (for rebuilding a child uri
// without a second query), whether it is a directory, and its
// size (-1 when the provider reports none).
data class SafChild(
    val name: String,
    val id: String,
    val isDir: Boolean,
    val size: Long,
)

// The children of parentId under treeUri in ONE DocumentsContract
// query on its child-documents uri, projecting only the columns
// the listings need. DocumentFile.listFiles() instead issues a
// separate resolver query per child just to read each property --
// thousands of binder calls on a big folder before any work
// starts. Null means the query itself failed (provider error, no
// cursor); an empty list means the directory is empty. Callers
// must keep those two apart: a failed listing is never an empty
// folder. CancellationException always propagates.
fun listSafChildren(
    ctx: Context,
    treeUri: Uri,
    parentId: String,
): List<SafChild>? {
    val childrenUri =
        DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
    val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
    )
    return try {
        ctx.contentResolver.query(childrenUri, projection, null, null, null)
            ?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(projection[0])
                val nameCol = cursor.getColumnIndexOrThrow(projection[1])
                val mimeCol = cursor.getColumnIndexOrThrow(projection[2])
                val sizeCol = cursor.getColumnIndexOrThrow(projection[3])
                val out = mutableListOf<SafChild>()
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    val id = cursor.getString(idCol) ?: continue
                    val isDir =
                        cursor.getString(mimeCol) ==
                            DocumentsContract.Document.MIME_TYPE_DIR
                    val size =
                        if (cursor.isNull(sizeCol)) -1L else cursor.getLong(sizeCol)
                    out += SafChild(name, id, isDir, size)
                }
                out
            }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    }
}
