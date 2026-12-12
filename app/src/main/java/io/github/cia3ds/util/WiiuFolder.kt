package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.jni.WiiuContainer
import io.github.cia3ds.jni.WiiuFolderTitle
import io.github.cia3ds.jni.WiiuInfo
import io.github.cia3ds.jni.WiiuProbeState
import io.github.cia3ds.jni.WiiuTitle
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
        // The files the build enumerated (an installed folder's
        // whole tree): the WUA space charge's per-file allowance
        // (wiiuSpaceDestBytes) on the run-time size. 0 for a NUS
        // folder, whose files live inside its contents -- the
        // probe's own file count rides on the item for those.
        val fileCount: Int = 0,
    ) : WiiuFolderPrep

    data object NotTitle : WiiuFolderPrep
    data object SeveralTitles : WiiuFolderPrep
    data object Failed : WiiuFolderPrep
}

// Read one small root file of a NUS folder (its TMD or ticket)
// through the tree, capped. The outcome keeps an oversized file
// (corrupt data, the engine's verdict) apart from an unreadable
// one (a provider failure): the installed-folder probe below
// settles those two differently, exactly as the native probe
// does (rc 34 past the bound, an IO failure past neither).
private sealed interface TreeFileRead {
    data class Ok(val bytes: ByteArray) : TreeFileRead
    data object TooLarge : TreeFileRead
    data object Unreadable : TreeFileRead
}

private fun readTreeFileCapped(
    ctx: Context,
    treeUri: Uri,
    docId: String,
    capBytes: Int,
): TreeFileRead = try {
    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
    ctx.contentResolver.openInputStream(docUri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > capBytes) return TreeFileRead.TooLarge
            out.write(buf, 0, n)
        }
        return TreeFileRead.Ok(out.toByteArray())
    }
    TreeFileRead.Unreadable
} catch (t: Throwable) {
    if (t is CancellationException) throw t
    TreeFileRead.Unreadable
}

// The same read as a plain nullable: bytes when the file read,
// null when it did not (unreadable or over the cap). The NUS
// build treats both alike, as it always has.
private fun readTreeFile(
    ctx: Context,
    treeUri: Uri,
    docId: String,
    capBytes: Int,
): ByteArray? = (readTreeFileCapped(ctx, treeUri, docId, capBytes)
    as? TreeFileRead.Ok)?.bytes

private const val WIIU_FOLDER_TMD_CAP = 1024 * 1024
private const val WIIU_FOLDER_TICKET_CAP = 1024 * 1024

// Build the title for a folder already detected as `kind`, from
// its root listing (the caller listed it once and reuses the
// listing here for the NUS bytes and size): the built title, or
// the reason it no longer builds as that kind -- a NUS folder
// whose title.tmd is gone reads as no title, one whose TMD
// cannot be read as a provider failure. Call on an IO thread:
// the installed enumeration walks the tree.
private fun buildWiiuFolderTitleFromListing(
    ctx: Context,
    treeUri: Uri,
    kind: WiiuFolderKind,
    root: List<SafChild>,
): WiiuFolderPrep {
    val access = WiiuTreeFolderAccess(ctx.applicationContext, treeUri, root)
    return when (kind) {
        WiiuFolderKind.Nus -> {
            val byLowerName = root.filter { !it.isDir }
                .associateBy { it.name.lowercase(Locale.ROOT) }
            val tmdChild = byLowerName["title.tmd"] ?: return WiiuFolderPrep.NotTitle
            val tmd = readTreeFile(ctx, treeUri, tmdChild.id, WIIU_FOLDER_TMD_CAP)
                ?: return WiiuFolderPrep.Failed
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
            var files = 0
            for (i in 0 until access.fileCount()) {
                files++
                val fileSize = access.fileSize(i)
                if (fileSize > 0) size += fileSize
            }
            WiiuFolderPrep.Title(title, kind, size, files)
        }
    }
}

// How many child directories the not-a-title path lists while
// looking for the parent-of-titles case: the verdict must stay
// cheap on the error path (one provider query per subfolder of a
// wrongly picked downloads root would be hundreds).
private const val WIIU_FOLDER_PARENT_SCAN_CAP = 16

// What a picked tree folder is, with the root listing the verdict
// was taken from (so the caller builds or probes from the listing
// it already paid for, never a second root query).
private sealed interface WiiuFolderDetect {
    data class TitleShape(
        val kind: WiiuFolderKind,
        val root: List<SafChild>,
    ) : WiiuFolderDetect

    data object NotTitle : WiiuFolderDetect
    data object SeveralTitles : WiiuFolderDetect
    data object Failed : WiiuFolderDetect
}

// Detect a picked tree folder: one root listing, plus at most
// WIIU_FOLDER_PARENT_SCAN_CAP child listings only when the
// folder itself is no title. Call on an IO thread.
private fun detectWiiuFolderTree(ctx: Context, treeUri: Uri): WiiuFolderDetect {
    val appCtx = ctx.applicationContext
    val rootId = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return WiiuFolderDetect.Failed
    }
    val root = listSafChildren(appCtx, treeUri, rootId) ?: return WiiuFolderDetect.Failed
    val children = root.map { WiiuFolderChild(it.name, it.isDir) }
    return when (val shape = wiiuFolderShape(children)) {
        WiiuFolderDetection.Nus -> WiiuFolderDetect.TitleShape(
            WiiuFolderKind.Nus, root,
        )
        WiiuFolderDetection.Installed -> WiiuFolderDetect.TitleShape(
            WiiuFolderKind.Installed, root,
        )
        else -> {
            // No title shape of its own: look one level down for
            // the parent-of-titles case before calling it nothing,
            // within the scan cap above (a parent whose title
            // folders sit past the cap reports as not a title).
            val subListings = mutableMapOf<String, List<WiiuFolderChild>>()
            for (child in root.filter { it.isDir }.take(WIIU_FOLDER_PARENT_SCAN_CAP)) {
                val listing = listSafChildren(appCtx, treeUri, child.id) ?: continue
                subListings[child.name] =
                    listing.map { WiiuFolderChild(it.name, it.isDir) }
                // One nested title is enough for the verdict, and
                // detectWiiuFolder stops at the first it finds:
                // stop listing here too.
                if (wiiuFolderShape(subListings.getValue(child.name)) != null) break
            }
            when (detectWiiuFolder(children, subListings)) {
                WiiuFolderDetection.SeveralTitles -> WiiuFolderDetect.SeveralTitles
                else -> WiiuFolderDetect.NotTitle
            }
        }
    }
}

// Detect and build the title for a picked tree folder. Call on
// an IO thread. An installed folder's build enumerates its
// whole code/ content/ meta/ tree (the run streams every file);
// the Decrypt probe uses prepareWiiuFolderForProbe instead.
fun prepareWiiuFolder(ctx: Context, treeUri: Uri): WiiuFolderPrep {
    val appCtx = ctx.applicationContext
    return when (val detect = detectWiiuFolderTree(appCtx, treeUri)) {
        is WiiuFolderDetect.TitleShape -> buildWiiuFolderTitleFromListing(
            appCtx, treeUri, detect.kind, detect.root,
        )
        WiiuFolderDetect.NotTitle -> WiiuFolderPrep.NotTitle
        WiiuFolderDetect.SeveralTitles -> WiiuFolderPrep.SeveralTitles
        WiiuFolderDetect.Failed -> WiiuFolderPrep.Failed
    }
}

// Rebuild the title for a folder job at run time from the tree
// Uri and the kind the UI detected at pick time (the service
// re-reads candidates at run time; the folder is re-read the
// same way, never carried as bytes), keeping the prep verdict:
// which failure stopped the build (a folder that no longer
// builds as that kind, or one the provider would not read) is
// the caller's to name, not one collapsed message. A root
// listing that no longer has the kind's shape is no title; the
// bytes past that are the build's own verdict. Call on an IO
// thread.
fun buildWiiuFolderTitlePrep(
    ctx: Context,
    treeUri: Uri,
    kind: WiiuFolderKind,
): WiiuFolderPrep {
    val appCtx = ctx.applicationContext
    val rootId = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return WiiuFolderPrep.Failed
    }
    val root = listSafChildren(appCtx, treeUri, rootId) ?: return WiiuFolderPrep.Failed
    val shape = wiiuFolderShape(root.map { WiiuFolderChild(it.name, it.isDir) })
    val expected = when (kind) {
        WiiuFolderKind.Nus -> WiiuFolderDetection.Nus
        WiiuFolderKind.Installed -> WiiuFolderDetection.Installed
    }
    if (shape != expected) return WiiuFolderPrep.NotTitle
    return buildWiiuFolderTitleFromListing(appCtx, treeUri, kind, root)
}

// The built title for a folder job at run time, null when the
// folder no longer builds as that kind. Call on an IO thread.
fun buildWiiuFolderTitle(ctx: Context, treeUri: Uri, kind: WiiuFolderKind): WiiuFolderTitle? =
    (buildWiiuFolderTitlePrep(ctx, treeUri, kind) as? WiiuFolderPrep.Title)?.title

// ---- The installed-folder probe, in Kotlin ----
//
// An installed (decrypted) folder's probe reads only its
// identity files -- code/app.xml, meta/meta.xml and
// meta/iconTex.tga -- so it stays headers-and-metadata like
// every other probe here (RESEARCH.md 10.4 sanctions this path):
// a handful of queries along the code/ and meta/ paths from the
// root listing, never the whole-tree enumeration the run
// streams. The rules below mirror the native plain probe
// (native/wiiu/wiiu_folders.cpp probePlain/resolvePlainIds and
// wiiu_disc.cpp's tag/hex helpers) field for field, so the
// settled info matches the one native used to return; what the
// shallow look cannot see (a corrupt path or duplicate deep in
// the tree) the run still validates before writing. The total
// data size and file count stay unknown (0) here: only the
// run's full enumeration measures them, and the service charges
// the run's own size then.

// The engine's caps for the same files (kMetaMaxBytes /
// kIconMaxBytes in wiiu_folders.cpp): past the cap is corrupt
// data, not a read failure.
private const val WIIU_INSTALLED_META_CAP = 256 * 1024
private const val WIIU_INSTALLED_ICON_CAP = 4 * 1024 * 1024

// One XML tag's text, unescaped: the open tag is "<tag" followed
// by '>' or whitespace up to the closing '>' (real tags carry
// attributes), then the text up to "</tag>". Pure over the
// document text, so it is unit-tested.
internal fun wiiuXmlTagValue(xml: String, tag: String): String? {
    val open = "<$tag"
    var from = 0
    while (true) {
        val at = xml.indexOf(open, from)
        if (at < 0) return null
        val after = at + open.length
        if (after < xml.length && (xml[after] == '>' || xml[after] == ' ' ||
                xml[after] == '\t' || xml[after] == '\r' || xml[after] == '\n')
        ) {
            val tagEnd = xml.indexOf('>', after)
            if (tagEnd < 0) return null
            val close = "</$tag>"
            val end = xml.indexOf(close, tagEnd + 1)
            if (end < 0) return null
            return wiiuXmlUnescape(xml.substring(tagEnd + 1, end))
        }
        from = after
    }
}

// The five entities the native unescape knows, in one pass (an
// escaped "&amp;lt;" stays "&lt;", never "<").
internal fun wiiuXmlUnescape(text: String): String {
    if ('&' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        if (text[i] == '&') {
            when {
                text.startsWith("&amp;", i) -> {
                    out.append('&'); i += 5; continue
                }
                text.startsWith("&lt;", i) -> {
                    out.append('<'); i += 4; continue
                }
                text.startsWith("&gt;", i) -> {
                    out.append('>'); i += 4; continue
                }
                text.startsWith("&quot;", i) -> {
                    out.append('"'); i += 6; continue
                }
                text.startsWith("&apos;", i) -> {
                    out.append('\''); i += 6; continue
                }
            }
        }
        out.append(text[i])
        i++
    }
    return out.toString()
}

// A hex title ID or version: surrounding space/tab/CR/LF
// ignored, 1..16 hex digits (the native wiiuParseHexU64 rule).
internal fun wiiuParseHexU64(text: String): ULong? {
    val trimmed = text.trim(' ', '\t', '\r', '\n')
    if (trimmed.isEmpty() || trimmed.length > 16) return null
    var value = 0UL
    for (c in trimmed) {
        val digit = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> return null
        }
        value = (value shl 4) or digit.toULong()
    }
    return value
}

// meta.xml's title_version is a decimal unsigned int (app.xml's
// is hex): the native parseMetaVersion rule, overflow included.
internal fun wiiuParseDecimalU32(text: String): UInt? {
    val trimmed = text.trim(' ', '\t', '\r', '\n')
    if (trimmed.isEmpty()) return null
    var value = 0UL
    for (c in trimmed) {
        if (c !in '0'..'9') return null
        value = value * 10UL + (c - '0').toULong()
        if (value > 0xFFFFFFFFUL) return null
    }
    return value.toUInt()
}

// The identity an installed folder settles (title ID, version),
// or null when neither file supplies a nonzero title ID -- the
// native corrupt case. code/app.xml first (both fields hex,
// the version masked to 16 bits), then meta/meta.xml for
// whichever field app.xml lacked (its ID hex, its version
// decimal, masked the same way). Pure over the two documents'
// texts (null when the file is absent), so it is unit-tested.
internal fun wiiuInstalledIdentity(appXml: String?, metaXml: String?): Pair<ULong, Int>? {
    var titleId = 0UL
    var version = 0
    var haveId = false
    var haveVersion = false
    if (appXml != null) {
        wiiuXmlTagValue(appXml, "title_id")?.let { text ->
            wiiuParseHexU64(text)?.takeIf { it != 0UL }?.let {
                titleId = it; haveId = true
            }
        }
        wiiuXmlTagValue(appXml, "title_version")?.let { text ->
            wiiuParseHexU64(text)?.let {
                version = (it and 0xFFFFUL).toInt(); haveVersion = true
            }
        }
    }
    if ((!haveId || !haveVersion) && metaXml != null) {
        if (!haveId) {
            wiiuXmlTagValue(metaXml, "title_id")?.let { text ->
                wiiuParseHexU64(text)?.takeIf { it != 0UL }?.let {
                    titleId = it; haveId = true
                }
            }
        }
        if (!haveVersion) {
            wiiuXmlTagValue(metaXml, "title_version")?.let { text ->
                wiiuParseDecimalU32(text)?.let {
                    version = (it and 0xFFFFu).toInt(); haveVersion = true
                }
            }
        }
    }
    return if (titleId != 0UL) titleId to version else null
}

// One meta.xml field as the card's title carries it: the tag's
// text with CR/LF/TAB flattened to spaces (the native
// wiiuMetaField rule).
internal fun wiiuMetaFieldValue(metaXml: String?, tag: String): String {
    val xml = metaXml ?: return ""
    return wiiuXmlTagValue(xml, tag)
        ?.map { if (it == '\r' || it == '\n' || it == '\t') ' ' else it }
        ?.joinToString("") ?: ""
}

// The outcome of the Kotlin installed-folder probe: a settled
// info (its state says ready or corrupt), or a provider failure
// that settled nothing.
internal sealed interface WiiuInstalledProbe {
    data class Settled(val info: WiiuInfo) : WiiuInstalledProbe
    data object Failed : WiiuInstalledProbe
}

private fun wiiuInstalledCorruptInfo(): WiiuInfo = WiiuInfo(
    container = WiiuContainer.Folder,
    sectorSize = 0x8000,
    state = WiiuProbeState.Corrupt,
)

// Probe an installed folder from its root listing: list code/
// (when present) and meta/ beside the root, read the identity
// files under the engine's caps, and settle the same info the
// native plain probe settles. Oversized identity files and a
// missing title ID are corrupt settles; a listing or read the
// provider refuses is a failure. Call on an IO thread.
private fun probeWiiuInstalledFolder(
    ctx: Context,
    treeUri: Uri,
    root: List<SafChild>,
): WiiuInstalledProbe {
    val appCtx = ctx.applicationContext
    fun dirLower(name: String): SafChild? =
        root.firstOrNull { it.isDir && it.name.equals(name, ignoreCase = true) }

    val codeDir = dirLower("code")
    val codeChildren = if (codeDir != null) {
        listSafChildren(appCtx, treeUri, codeDir.id) ?: return WiiuInstalledProbe.Failed
    } else {
        emptyList()
    }
    val metaDir = dirLower("meta") ?: return WiiuInstalledProbe.Failed
    val metaChildren =
        listSafChildren(appCtx, treeUri, metaDir.id) ?: return WiiuInstalledProbe.Failed

    fun fileLower(children: List<SafChild>, name: String): SafChild? =
        children.firstOrNull { !it.isDir && it.name.equals(name, ignoreCase = true) }

    // One identity file by its listing entry, or null when the
    // listing has no such file (a plain missing file). A present
    // file's capped read keeps its two failure kinds apart for
    // the caller: oversized settles corrupt, unreadable fails.
    fun readListed(children: List<SafChild>, name: String, capBytes: Int): TreeFileRead? {
        val child = fileLower(children, name) ?: return null
        return readTreeFileCapped(appCtx, treeUri, child.id, capBytes)
    }

    val appXml = when (val read = readListed(codeChildren, "app.xml", WIIU_INSTALLED_META_CAP)) {
        null -> null
        TreeFileRead.TooLarge ->
            return WiiuInstalledProbe.Settled(wiiuInstalledCorruptInfo())
        TreeFileRead.Unreadable -> return WiiuInstalledProbe.Failed
        is TreeFileRead.Ok -> read.bytes.toString(Charsets.UTF_8)
    }
    val metaXml = when (val read = readListed(metaChildren, "meta.xml", WIIU_INSTALLED_META_CAP)) {
        null -> null
        TreeFileRead.TooLarge ->
            return WiiuInstalledProbe.Settled(wiiuInstalledCorruptInfo())
        TreeFileRead.Unreadable -> return WiiuInstalledProbe.Failed
        is TreeFileRead.Ok -> read.bytes.toString(Charsets.UTF_8)
    }

    val identity = wiiuInstalledIdentity(appXml, metaXml)
        ?: return WiiuInstalledProbe.Settled(wiiuInstalledCorruptInfo())

    val icon = when (val read = readListed(metaChildren, "iconTex.tga", WIIU_INSTALLED_ICON_CAP)) {
        null -> null
        TreeFileRead.TooLarge ->
            return WiiuInstalledProbe.Settled(wiiuInstalledCorruptInfo())
        TreeFileRead.Unreadable -> return WiiuInstalledProbe.Failed
        is TreeFileRead.Ok -> read.bytes
    }

    val shortName = wiiuMetaFieldValue(metaXml, "shortname_en")
    val name = wiiuMetaFieldValue(metaXml, "longname_en").ifEmpty { shortName }
    val (titleId, version) = identity
    return WiiuInstalledProbe.Settled(
        WiiuInfo(
            container = WiiuContainer.Folder,
            sectorSize = 0x8000,
            state = WiiuProbeState.Ready,
            titles = listOf(
                WiiuTitle(
                    titleId = titleId.toString(16).padStart(16, '0'),
                    version = version,
                    name = name,
                    shortName = shortName,
                    publisher = wiiuMetaFieldValue(metaXml, "publisher_en"),
                ),
            ),
            iconBytes = icon,
        ),
    )
}

// What preparing a picked folder for the Decrypt probe settles:
// a built NUS title (probed natively, its build reads only the
// root files), a settled installed-folder info (probed in
// Kotlin above, no tree walk), or the reason the folder is no
// title at all. The Decrypt probe is the only caller: Pack
// keeps prepareWiiuFolder's native probe over the built title.
internal sealed interface WiiuFolderProbePrep {
    data class Nus(val title: WiiuFolderTitle, val sizeBytes: Long) : WiiuFolderProbePrep
    data class Installed(val info: WiiuInfo) : WiiuFolderProbePrep

    data object NotTitle : WiiuFolderProbePrep
    data object SeveralTitles : WiiuFolderProbePrep
    data object Failed : WiiuFolderProbePrep
}

// Detect and prepare a picked tree folder for the Decrypt
// probe. Call on an IO thread.
internal fun prepareWiiuFolderForProbe(
    ctx: Context,
    treeUri: Uri,
): WiiuFolderProbePrep {
    val appCtx = ctx.applicationContext
    return when (val detect = detectWiiuFolderTree(appCtx, treeUri)) {
        is WiiuFolderDetect.TitleShape -> when (detect.kind) {
            WiiuFolderKind.Nus -> when (
                val built = buildWiiuFolderTitleFromListing(
                    appCtx, treeUri, WiiuFolderKind.Nus, detect.root,
                )
            ) {
                is WiiuFolderPrep.Title -> WiiuFolderProbePrep.Nus(
                    built.title, built.sizeBytes,
                )
                WiiuFolderPrep.NotTitle -> WiiuFolderProbePrep.NotTitle
                else -> WiiuFolderProbePrep.Failed
            }
            WiiuFolderKind.Installed -> when (
                val probe = probeWiiuInstalledFolder(appCtx, treeUri, detect.root)
            ) {
                is WiiuInstalledProbe.Settled -> WiiuFolderProbePrep.Installed(probe.info)
                WiiuInstalledProbe.Failed -> WiiuFolderProbePrep.Failed
            }
        }
        WiiuFolderDetect.NotTitle -> WiiuFolderProbePrep.NotTitle
        WiiuFolderDetect.SeveralTitles -> WiiuFolderProbePrep.SeveralTitles
        WiiuFolderDetect.Failed -> WiiuFolderProbePrep.Failed
    }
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
