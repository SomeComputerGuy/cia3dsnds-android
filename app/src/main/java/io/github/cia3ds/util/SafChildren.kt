package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException

data class SafChild(
    val name: String,
    val id: String,
    val isDir: Boolean,
    val size: Long,
)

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
                val sizeCol = cursor.getColumnIndex(projection[3])
                val out = mutableListOf<SafChild>()
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    val id = cursor.getString(idCol) ?: continue
                    val isDir =
                        cursor.getString(mimeCol) ==
                            DocumentsContract.Document.MIME_TYPE_DIR
                    val size =
                        if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                    out += SafChild(name, id, isDir, size)
                }
                out
            }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    }
}
