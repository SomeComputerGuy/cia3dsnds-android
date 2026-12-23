package android.provider

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.github.cia3ds.desktop.DesktopFiles

object OpenableColumns {
    const val DISPLAY_NAME = "_display_name"
    const val SIZE = "_size"
}

object DocumentsContract {
    object Document {
        const val COLUMN_DOCUMENT_ID = "document_id"
        const val COLUMN_DISPLAY_NAME = "_display_name"
        const val COLUMN_MIME_TYPE = "mime_type"
        const val COLUMN_SIZE = "_size"
        const val COLUMN_FLAGS = "flags"
        const val MIME_TYPE_DIR = "vnd.android.document/directory"
        const val FLAG_SUPPORTS_RENAME = 64
    }

    fun isTreeUri(uri: Uri): Boolean =
        uri.scheme == "content" && uri.segments.firstOrNull() == "tree"

    fun isDocumentUri(ctx: Context, uri: Uri): Boolean =
        uri.scheme == "content" && documentIdOrNull(uri) != null

    fun getTreeDocumentId(uri: Uri): String {
        require(isTreeUri(uri)) { "Invalid URI: $uri" }
        return uri.segments[1]
    }

    fun getDocumentId(uri: Uri): String =
        requireNotNull(documentIdOrNull(uri)) { "Invalid URI: $uri" }

    private fun documentIdOrNull(uri: Uri): String? {
        val parts = uri.segments
        return when {
            parts.size == 2 && parts[0] == "document" -> parts[1]
            parts.size == 4 && parts[0] == "tree" && parts[2] == "document" -> parts[3]
            else -> null
        }
    }

    fun buildTreeDocumentUri(authority: String, id: String): Uri =
        Uri("content", authority, listOf("tree", id), null)

    fun buildDocumentUriUsingTree(tree: Uri, id: String): Uri =
        Uri("content", tree.authority, listOf("tree", getTreeDocumentId(tree), "document", id), null)

    fun buildChildDocumentsUriUsingTree(tree: Uri, id: String): Uri =
        Uri(
            "content", tree.authority,
            listOf("tree", getTreeDocumentId(tree), "document", id, "children"), null,
        )

    fun renameDocument(resolver: ContentResolver, uri: Uri, name: String): Uri? =
        DesktopFiles.rename(uri, name)
}
