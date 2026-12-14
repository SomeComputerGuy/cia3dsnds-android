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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

data class WiiuFolderChild(val name: String, val isDir: Boolean)

enum class WiiuFolderKind { Nus, Installed }

enum class WiiuFolderDetection { Nus, Installed, SeveralTitles, NotTitle }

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

sealed interface WiiuFolderPrep {
    data class Title(
        val title: WiiuFolderTitle,
        val kind: WiiuFolderKind,
        val sizeBytes: Long,
        val fileCount: Int = 0,
    ) : WiiuFolderPrep

    data object NotTitle : WiiuFolderPrep
    data object SeveralTitles : WiiuFolderPrep
    data object Failed : WiiuFolderPrep
}

internal sealed interface TreeFileRead {
    data class Ok(val bytes: ByteArray) : TreeFileRead
    data object TooLarge : TreeFileRead
    data object Unreadable : TreeFileRead
}

internal fun readTreeFileCapped(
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

private fun readTreeFile(
    ctx: Context,
    treeUri: Uri,
    docId: String,
    capBytes: Int,
): ByteArray? = (readTreeFileCapped(ctx, treeUri, docId, capBytes)
    as? TreeFileRead.Ok)?.bytes

private const val WIIU_FOLDER_TMD_CAP = 1024 * 1024
private const val WIIU_FOLDER_TICKET_CAP = 1024 * 1024

private suspend fun buildWiiuFolderTitleFromListing(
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
            val ticket = byLowerName["title.tik"]?.let {
                readTreeFile(ctx, treeUri, it.id, WIIU_FOLDER_TICKET_CAP)
            } ?: byLowerName["cetk"]?.let {
                readTreeFile(ctx, treeUri, it.id, WIIU_FOLDER_TICKET_CAP)
            }
            val appFiles = root.filter {
                !it.isDir && it.name.lowercase(Locale.ROOT).endsWith(".app")
            }
            val size = if (appFiles.any { it.size < 0 }) -1L
            else appFiles.sumOf { it.size }
            WiiuFolderPrep.Title(WiiuFolderTitle.nus(access, tmd, ticket), kind, size)
        }
        WiiuFolderKind.Installed -> {
            val title = WiiuFolderTitle.plain(access, dirs = access.dirs())
            var size = 0L
            var files = 0
            var sizeUnknown = false
            val count = access.fileCount()
            if (count < 0) return WiiuFolderPrep.Failed
            for (i in 0 until count) {
                currentCoroutineContext().ensureActive()
                files++
                val fileSize = access.fileSize(i)
                if (fileSize > 0) {
                    size += fileSize
                } else if (fileSize < 0) {
                    sizeUnknown = true
                }
            }
            WiiuFolderPrep.Title(title, kind, if (sizeUnknown) -1L else size, files)
        }
    }
}

private const val WIIU_FOLDER_PARENT_SCAN_CAP = 16

private sealed interface WiiuFolderDetect {
    data class TitleShape(
        val kind: WiiuFolderKind,
        val root: List<SafChild>,
    ) : WiiuFolderDetect

    data object NotTitle : WiiuFolderDetect
    data object SeveralTitles : WiiuFolderDetect
    data object Failed : WiiuFolderDetect
}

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
            val subListings = mutableMapOf<String, List<WiiuFolderChild>>()
            for (child in root.filter { it.isDir }.take(WIIU_FOLDER_PARENT_SCAN_CAP)) {
                val listing = listSafChildren(appCtx, treeUri, child.id)
                    ?: return WiiuFolderDetect.Failed
                subListings[child.name] =
                    listing.map { WiiuFolderChild(it.name, it.isDir) }
                if (wiiuFolderShape(subListings.getValue(child.name)) != null) break
            }
            when (detectWiiuFolder(children, subListings)) {
                WiiuFolderDetection.SeveralTitles -> WiiuFolderDetect.SeveralTitles
                else -> WiiuFolderDetect.NotTitle
            }
        }
    }
}

suspend fun prepareWiiuFolder(ctx: Context, treeUri: Uri): WiiuFolderPrep {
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

suspend fun buildWiiuFolderTitlePrep(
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

internal const val WIIU_INSTALLED_META_CAP = 256 * 1024
internal const val WIIU_INSTALLED_ICON_CAP = 4 * 1024 * 1024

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

internal fun wiiuMetaFieldValue(metaXml: String?, tag: String): String {
    val xml = metaXml ?: return ""
    return wiiuXmlTagValue(xml, tag)
        ?.map { if (it == '\r' || it == '\n' || it == '\t') ' ' else it }
        ?.joinToString("") ?: ""
}

internal sealed interface WiiuInstalledProbe {
    data class Settled(val info: WiiuInfo) : WiiuInstalledProbe
    data object Failed : WiiuInstalledProbe
}

private fun wiiuInstalledCorruptInfo(): WiiuInfo = WiiuInfo(
    container = WiiuContainer.Folder,
    state = WiiuProbeState.Corrupt,
)

internal fun wiiuInstalledProbeFromReads(
    appXmlRead: TreeFileRead?,
    metaXmlRead: TreeFileRead?,
    iconRead: TreeFileRead?,
): WiiuInstalledProbe {
    val appXml = when (appXmlRead) {
        null -> null
        TreeFileRead.TooLarge ->
            return WiiuInstalledProbe.Settled(wiiuInstalledCorruptInfo())
        TreeFileRead.Unreadable -> return WiiuInstalledProbe.Failed
        is TreeFileRead.Ok -> appXmlRead.bytes.toString(Charsets.UTF_8)
    }
    val metaXml = when (metaXmlRead) {
        null -> null
        TreeFileRead.TooLarge ->
            return WiiuInstalledProbe.Settled(wiiuInstalledCorruptInfo())
        TreeFileRead.Unreadable -> return WiiuInstalledProbe.Failed
        is TreeFileRead.Ok -> metaXmlRead.bytes.toString(Charsets.UTF_8)
    }

    val identity = wiiuInstalledIdentity(appXml, metaXml)
        ?: return WiiuInstalledProbe.Settled(wiiuInstalledCorruptInfo())

    val icon = when (iconRead) {
        null -> null
        TreeFileRead.TooLarge ->
            return WiiuInstalledProbe.Settled(wiiuInstalledCorruptInfo())
        TreeFileRead.Unreadable -> return WiiuInstalledProbe.Failed
        is TreeFileRead.Ok -> iconRead.bytes
    }

    val shortName = wiiuMetaFieldValue(metaXml, "shortname_en")
    val name = wiiuMetaFieldValue(metaXml, "longname_en").ifEmpty { shortName }
    val (titleId, version) = identity
    return WiiuInstalledProbe.Settled(
        WiiuInfo(
            container = WiiuContainer.Folder,
            state = WiiuProbeState.Ready,
            titles = listOf(
                WiiuTitle(
                    titleId = titleId.toString(16).padStart(16, '0'),
                    version = version,
                    name = name,
                    shortName = shortName,
                ),
            ),
            iconBytes = icon,
        ),
    )
}

internal sealed interface WiiuFolderProbePrep {
    data class Nus(val title: WiiuFolderTitle, val sizeBytes: Long) : WiiuFolderProbePrep
    data class Installed(val info: WiiuInfo, val sizeBytes: Long) : WiiuFolderProbePrep

    data object NotTitle : WiiuFolderProbePrep
    data object SeveralTitles : WiiuFolderProbePrep
    data object Failed : WiiuFolderProbePrep
}

internal suspend fun prepareWiiuFolderForProbe(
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
                val built = buildWiiuFolderTitleFromListing(
                    appCtx, treeUri, WiiuFolderKind.Installed, detect.root,
                )
            ) {
                is WiiuFolderPrep.Title -> when (
                    val probe = (built.title.access as WiiuTreeFolderAccess)
                        .probeInstalledShallow()
                ) {
                    is WiiuInstalledProbe.Settled -> WiiuFolderProbePrep.Installed(
                        if (built.sizeBytes > 0L && probe.info.dataBytes == 0L) {
                            probe.info.copy(
                                dataBytes = built.sizeBytes,
                                titles = probe.info.titles.map {
                                    it.copy(
                                        dataBytes = built.sizeBytes,
                                        fileCount = built.fileCount,
                                    )
                                },
                            )
                        } else {
                            probe.info
                        },
                        built.sizeBytes,
                    )
                    WiiuInstalledProbe.Failed -> WiiuFolderProbePrep.Failed
                }
                WiiuFolderPrep.NotTitle -> WiiuFolderProbePrep.NotTitle
                else -> WiiuFolderProbePrep.Failed
            }
        }
        WiiuFolderDetect.NotTitle -> WiiuFolderProbePrep.NotTitle
        WiiuFolderDetect.SeveralTitles -> WiiuFolderProbePrep.SeveralTitles
        WiiuFolderDetect.Failed -> WiiuFolderProbePrep.Failed
    }
}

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

data class BatchFolderTitleChild(val child: SafChild, val kind: WiiuFolderKind)

sealed interface WiiuBatchFolderScan {
    data class RootTitle(val kind: WiiuFolderKind) : WiiuBatchFolderScan

    data class Entries(
        val files: List<SafChild>,
        val titles: List<BatchFolderTitleChild>,
    ) : WiiuBatchFolderScan

    data object Empty : WiiuBatchFolderScan
    data object Failed : WiiuBatchFolderScan
}

internal fun scanBatchFolderListings(
    rootId: String,
    listing: (String) -> List<SafChild>?,
): WiiuBatchFolderScan {
    val files = mutableListOf<SafChild>()
    val titles = mutableListOf<BatchFolderTitleChild>()
    val visited = mutableSetOf<String>()
    val stack = ArrayDeque<SafChild>()
    stack.addLast(SafChild("", rootId, true, -1L))
    var isRoot = true
    while (stack.isNotEmpty()) {
        val dir = stack.removeLast()
        if (!visited.add(dir.id)) continue
        val children = listing(dir.id)
        if (children == null) {
            if (isRoot) return WiiuBatchFolderScan.Failed
            continue
        }
        val rootNow = isRoot
        isRoot = false
        val shape = wiiuFolderShape(
            children.map { WiiuFolderChild(it.name, it.isDir) },
        )
        if (shape != null) {
            val kind = if (shape == WiiuFolderDetection.Nus) {
                WiiuFolderKind.Nus
            } else {
                WiiuFolderKind.Installed
            }
            if (rootNow) return WiiuBatchFolderScan.RootTitle(kind)
            titles += BatchFolderTitleChild(dir, kind)
            continue
        }
        val subdirs = mutableListOf<SafChild>()
        for (child in children) {
            if (child.isDir) {
                subdirs += child
            } else if (child.name.isSupportedInputName()) {
                files += child
            }
        }
        for (subdir in subdirs.asReversed()) {
            stack.addLast(subdir)
        }
    }
    return if (files.isEmpty() && titles.isEmpty()) {
        WiiuBatchFolderScan.Empty
    } else {
        WiiuBatchFolderScan.Entries(files, titles)
    }
}

fun scanWiiuBatchFolder(ctx: Context, treeUri: Uri): WiiuBatchFolderScan {
    val appCtx = ctx.applicationContext
    val rootId = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return WiiuBatchFolderScan.Failed
    }
    return scanBatchFolderListings(rootId) {
        listSafChildren(appCtx, treeUri, it)
    }
}
