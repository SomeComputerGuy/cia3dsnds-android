package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.jni.WiiuFolderTitle
import io.github.cia3ds.jni.WiiuTreeFolderAccess
import kotlinx.coroutines.CancellationException
import java.util.Locale

// One direct child of a picked Wii U title folder (or of a
// subfolder of one): a name and whether it is a directory. The
// shape detection below is a pure function over a listing of
// these, so it is unit-tested without a provider.
data class WiiuFolderChild(val name: String, val isDir: Boolean)

// The two title-folder shapes (RESEARCH.md 10.1): an encrypted
// NUS folder (title.tmd beside its contents) and an installed,
// already-decrypted folder (code/ content/ meta/).
enum class WiiuFolderKind { Nus, Installed }

// What a picked folder is, by its direct children: one of the two
// title shapes, a parent holding title folders one level down
// (picking the parent is not supported in Decrypt), or anything
// else.
enum class WiiuFolderDetection { Nus, Installed, SeveralTitles, NotTitle }

// The shape of one listing on its own, or null when it is neither
// title shape. Names are case-insensitive (dumpers disagree on
// hex and directory case). A NUS folder is recognised by its
// title.tmd file alone: the ticket may be absent (the title key
// can still come from a key-database row, RESEARCH.md 10.2) and a
// missing .app file is the engine's corrupt case, not a reason to
// call the folder something else. An installed folder needs meta/
// plus code/ or content/ (10.1).
private fun wiiuFolderShape(children: List<WiiuFolderChild>): WiiuFolderDetection? {
    val files = children.filter { !it.isDir }
        .mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) }
    if ("title.tmd" in files) return WiiuFolderDetection.Nus
    val dirs = children.filter { it.isDir }
        .mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) }
    if ("meta" in dirs && ("code" in dirs || "content" in dirs)) {
        return WiiuFolderDetection.Installed
    }
    return null
}

// Detect what a picked folder is from its direct children.
// subfolderListings carries the direct listing of each child
// directory, gathered only when the folder itself is no title:
// a title folder hidden one level down means the user picked its
// parent, which Decrypt does not take ("Pick one title folder").
fun detectWiiuFolder(
    children: List<WiiuFolderChild>,
    subfolderListings: Map<String, List<WiiuFolderChild>> = emptyMap(),
): WiiuFolderDetection {
    wiiuFolderShape(children)?.let { return it }
    for (child in children) {
        if (!child.isDir) continue
        val listing = subfolderListings[child.name] ?: continue
        if (wiiuFolderShape(listing) != null) return WiiuFolderDetection.SeveralTitles
    }
    return WiiuFolderDetection.NotTitle
}

// The outcome of preparing a picked tree folder for a probe or a
// job: a built title (with its kind and the size charged when the
// probe has reported none), or the reason it is not one title
// folder. Failed means the provider would not list or read the
// folder at all -- the retryable case, distinct from a folder
// that listed fine and simply is not a title.
sealed interface WiiuFolderPrep {
    data class Title(
        val title: WiiuFolderTitle,
        val kind: WiiuFolderKind,
        val sizeBytes: Long,
    ) : WiiuFolderPrep

    data object NotTitle : WiiuFolderPrep
    data object SeveralTitles : WiiuFolderPrep
    data object Failed : WiiuFolderPrep
}

// One direct child of a directory in a picked tree: its name, its
// document id, whether it is a directory, and its listed size
// (-1 when the provider reports none).
data class WiiuTreeChild(val name: String, val id: String, val isDir: Boolean, val size: Long)

// One directory of a picked tree, listed with a single
// DocumentsContract child query (RESEARCH.md 10.3 -- never
// DocumentFile.listFiles, which queries per property). Null when
// the query itself fails, empty when the directory is empty. The
// one child listing for picked Wii U title-folder trees (the
// folder access in jni/Cia3ds.kt lists through its own copy; see
// harness/wiiu-r1f-flow/REPORT.md for the change that unifies it).
fun listWiiuTreeChildren(
    ctx: Context,
    treeUri: Uri,
    parentId: String,
): List<WiiuTreeChild>? {
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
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
                val out = mutableListOf<WiiuTreeChild>()
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    val id = cursor.getString(idCol) ?: continue
                    val isDir =
                        cursor.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (cursor.isNull(sizeCol)) -1L else cursor.getLong(sizeCol)
                    out += WiiuTreeChild(name, id, isDir, size)
                }
                out
            } ?: null
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    }
}

// Read one small root file of a NUS folder (its TMD or ticket)
// through the tree, capped: a TMD or ticket larger than the cap
// is not one of ours. Null when unreadable or over the cap.
private fun readTreeFile(
    ctx: Context,
    treeUri: Uri,
    docId: String,
    capBytes: Int,
): ByteArray? = try {
    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
    ctx.contentResolver.openInputStream(docUri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > capBytes) return null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
} catch (t: Throwable) {
    if (t is CancellationException) throw t
    null
}

private const val WIIU_FOLDER_TMD_CAP = 1024 * 1024
private const val WIIU_FOLDER_TICKET_CAP = 1024 * 1024

// Build the title for a folder already detected as `kind`, from
// its root listing (the caller listed it once and reuses the
// listing here for the NUS bytes and size). Null when the bytes
// the engine needs cannot be read. Call on an IO thread: the
// installed enumeration walks the tree.
private fun buildWiiuFolderTitleFromListing(
    ctx: Context,
    treeUri: Uri,
    kind: WiiuFolderKind,
    root: List<WiiuTreeChild>,
): WiiuFolderPrep.Title? {
    val access = WiiuTreeFolderAccess(ctx.applicationContext, treeUri)
    return when (kind) {
        WiiuFolderKind.Nus -> {
            val byLowerName = root.filter { !it.isDir }
                .associateBy { it.name.lowercase(Locale.ROOT) }
            val tmdChild = byLowerName["title.tmd"] ?: return null
            val tmd = readTreeFile(ctx, treeUri, tmdChild.id, WIIU_FOLDER_TMD_CAP) ?: return null
            val ticketChild = byLowerName["title.tik"] ?: byLowerName["cetk"]
            val ticket = ticketChild?.let {
                readTreeFile(ctx, treeUri, it.id, WIIU_FOLDER_TICKET_CAP)
            }
            // The size charged when the probe reports none: its
            // contents' bytes (the .app files), as listed.
            val size = root.filter { !it.isDir && it.size > 0 }
                .filter { it.name.lowercase(Locale.ROOT).endsWith(".app") }
                .sumOf { it.size }
            WiiuFolderPrep.Title(WiiuFolderTitle.nus(access, tmd, ticket), kind, size)
        }
        WiiuFolderKind.Installed -> {
            // titleId/version stay 0: native prefers code/app.xml,
            // then meta/meta.xml (RESEARCH.md 10.4, one path).
            val title = WiiuFolderTitle.plain(access, dirs = access.dirs())
            var size = 0L
            for (i in 0 until access.fileCount()) {
                val fileSize = access.fileSize(i)
                if (fileSize > 0) size += fileSize
            }
            WiiuFolderPrep.Title(title, kind, size)
        }
    }
}

// How many child directories the not-a-title path lists while
// looking for the parent-of-titles case: the verdict must stay
// cheap on the error path (one provider query per subfolder of a
// wrongly picked downloads root would be hundreds).
private const val WIIU_FOLDER_PARENT_SCAN_CAP = 16

// Detect and build the title for a picked tree folder (one
// root listing, plus at most WIIU_FOLDER_PARENT_SCAN_CAP child
// listings only when the folder itself is no title). Call on an
// IO thread.
fun prepareWiiuFolder(ctx: Context, treeUri: Uri): WiiuFolderPrep {
    val appCtx = ctx.applicationContext
    val rootId = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return WiiuFolderPrep.Failed
    }
    val root = listWiiuTreeChildren(appCtx, treeUri, rootId) ?: return WiiuFolderPrep.Failed
    val children = root.map { WiiuFolderChild(it.name, it.isDir) }
    return when (val shape = wiiuFolderShape(children)) {
        WiiuFolderDetection.Nus -> buildWiiuFolderTitleFromListing(
            appCtx, treeUri, WiiuFolderKind.Nus, root,
        ) ?: WiiuFolderPrep.Failed
        WiiuFolderDetection.Installed -> buildWiiuFolderTitleFromListing(
            appCtx, treeUri, WiiuFolderKind.Installed, root,
        ) ?: WiiuFolderPrep.Failed
        else -> {
            // No title shape of its own: look one level down for
            // the parent-of-titles case before calling it nothing,
            // within the scan cap above (a parent whose title
            // folders sit past the cap reports as not a title).
            val subListings = mutableMapOf<String, List<WiiuFolderChild>>()
            for (child in root.filter { it.isDir }.take(WIIU_FOLDER_PARENT_SCAN_CAP)) {
                val listing = listWiiuTreeChildren(appCtx, treeUri, child.id) ?: continue
                subListings[child.name] =
                    listing.map { WiiuFolderChild(it.name, it.isDir) }
                // One nested title is enough for the verdict, and
                // detectWiiuFolder stops at the first it finds:
                // stop listing here too.
                if (wiiuFolderShape(subListings.getValue(child.name)) != null) break
            }
            when (detectWiiuFolder(children, subListings)) {
                WiiuFolderDetection.SeveralTitles -> WiiuFolderPrep.SeveralTitles
                else -> WiiuFolderPrep.NotTitle
            }
        }
    }
}

// Rebuild the title for a folder job at run time from the tree
// Uri and the kind the UI detected at pick time (the service
// re-reads candidates at run time; the folder is re-read the
// same way, never carried as bytes). Null when the folder no
// longer builds as that kind. Call on an IO thread.
fun buildWiiuFolderTitle(ctx: Context, treeUri: Uri, kind: WiiuFolderKind): WiiuFolderTitle? {
    val appCtx = ctx.applicationContext
    val rootId = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return null
    }
    val root = listWiiuTreeChildren(appCtx, treeUri, rootId) ?: return null
    return buildWiiuFolderTitleFromListing(appCtx, treeUri, kind, root)?.title
}

// The picked folder's display name: the tree document's name,
// or the picked directory's own name from its document id when
// the provider gives none. One lookup, not an enumeration.
fun wiiuTreeDisplayName(ctx: Context, treeUri: Uri): String {
    val fromDoc = try {
        DocumentFile.fromTreeUri(ctx.applicationContext, treeUri)?.name
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    }?.trim()?.ifBlank { null }
    if (fromDoc != null) return fromDoc
    val docId = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    } ?: return "folder"
    return docId.substringAfterLast('/').substringAfterLast(':').ifBlank { "folder" }
}
