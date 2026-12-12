package io.github.cia3ds.service

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.util.ZipEntryInfo
import io.github.cia3ds.util.listSafChildren
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.settleZipEntryVerdict
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// One supported file from a multi-pick: its uri and name, its size
// for the space charges, and the verdict the pick-time settle stamped
// on it (Unknown until that settle lands, or when its sniff failed --
// batch prep retries those, as it does unsettled zip entries).
data class MultiPickEntryInfo(
    val uri: Uri,
    val name: String,
    val size: Long,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
)

// The output name for one item: the templated candidate, uniquified
// (" (2)", " (3)", ...) until it is neither already assigned in this
// batch (usedOutNames, lowercased) nor present in the output folder
// (existingOutNames, lowercased, listed once per prep). The folder
// check is what refuses an output that would be a picked input
// sitting in that folder (a multi-picked source, with a template
// like "{name}") or a previous run's good output: the name is
// skipped, never deleted. The chosen name is recorded in
// usedOutNames. Pure, so the clash rules are unit-testable.
internal fun resolveBatchOutputName(
    candidate: String,
    usedOutNames: MutableSet<String>,
    existingOutNames: Set<String>,
): String {
    var outName = candidate
    if (outName.lowercase(Locale.ROOT) in usedOutNames ||
        outName.lowercase(Locale.ROOT) in existingOutNames
    ) {
        val stem = outName.substringBeforeLast('.', outName)
        val ext = outName.substringAfterLast('.', "")
        var n = 2
        while (true) {
            val next = if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext"
            val lowered = next.lowercase(Locale.ROOT)
            if (lowered !in usedOutNames && lowered !in existingOutNames) {
                outName = next
                break
            }
            n += 1
        }
    }
    usedOutNames.add(outName.lowercase(Locale.ROOT))
    return outName
}

// One child of a folder listing: its display name, its document id
// (for rebuilding a child document uri without a second query) and
// whether it is a directory.
private data class ListedChild(
    val name: String,
    val documentId: String,
    val isDirectory: Boolean,
)

// The tree uri behind a tree (or tree-child document) uri, and the
// document id a child-documents uri needs for it: the segment after
// "document" when there is one, else the tree root's own id (a tree
// uri carries no "document" segment, and its root id is its document
// id). Null when the uri is not a tree uri at all.
private fun treePartsOf(uri: Uri): Pair<Uri, String>? {
    val authority = uri.authority ?: return null
    val segments = uri.pathSegments
    val treePos = segments.indexOf("tree")
    if (treePos < 0) return null
    val treeId = segments.getOrNull(treePos + 1) ?: return null
    val docPos = segments.lastIndexOf("document")
    val documentId = if (docPos >= 0) {
        segments.getOrNull(docPos + 1) ?: return null
    } else {
        treeId
    }
    return DocumentsContract.buildTreeDocumentUri(authority, treeId) to documentId
}

// The children of targetDir in ONE DocumentsContract query on its
// child-documents uri (util/listSafChildren -- never
// DocumentFile.listFiles(), which queries per child). Null when
// targetDir is not a tree document (or the query fails); callers
// fall back to DocumentFile then.
private fun listChildren(ctx: Context, targetDir: DocumentFile): List<ListedChild>? {
    val (treeUri, parentId) = treePartsOf(targetDir.uri) ?: return null
    val children = listSafChildren(ctx, treeUri, parentId)
    if (children == null) {
        Log.w("cia3ds-batch", "child listing query failed; falling back")
        return null
    }
    return children.map { ListedChild(it.name, it.id, it.isDir) }
}

// The names already in the output folder (lowercased), listed once
// per prep and reused for every item. A listing failure reads as an
// empty folder; createFile's own uniquifying is the backstop then.
private fun listedOutNames(ctx: Context, targetDir: DocumentFile): Set<String> =
    listChildren(ctx, targetDir)?.mapNotNull { child ->
        child.name.lowercase(Locale.ROOT)
    }?.toSet() ?: targetDir.listFiles()
        .mapNotNull { it.name?.lowercase(Locale.ROOT) }
        .toSet()

// The one output-naming step of batch prep, shared by the zip and
// multi-pick builders: name from the settled verdict's family,
// de-duplicated within the batch and against the folder's existing
// names (lowercased) so a later item never reuses an earlier item's
// output and prep never takes a name already in the folder, then
// create the file and hand it back. Existing files are never
// deleted at prep: a same-named file may be a picked source (the
// service still has to read it) or a good output from an earlier
// run. The provider may still uniquify the created file's name;
// the returned file's uri is the authoritative output. Null when
// the file cannot be created.
private fun createBatchOutputFile(
    targetDir: DocumentFile,
    baseName: String,
    verdictIsNds: Boolean,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    template: String,
    usedOutNames: MutableSet<String>,
    existingOutNames: Set<String>,
): DocumentFile? {
    val candidate = if (verdictIsNds) {
        applyTemplate(template, baseName, ndsFormat)
    } else {
        applyTemplate(template, baseName, format)
    }
    val outName = resolveBatchOutputName(candidate, usedOutNames, existingOutNames)
    val outFile = targetDir.createFile("application/octet-stream", outName) ?: return null
    // The provider may have uniquified the name past our candidate;
    // record the name it actually took so a later item cannot reuse it.
    outFile.name?.lowercase(Locale.ROOT)?.let { usedOutNames.add(it) }
    return outFile
}

// Batch prep for a picked zip or a multi-pick of direct files:
// creates the (still empty) output file per entry in the chosen
// folder, named from the entry's settled verdict, and hands the
// service one BatchItem per created file. The service later
// extracts each zip entry (extractZipEntryToTemp, the same
// extraction the settling sniff uses) and dispatches on the
// carried info when the verdict has one, sniffing its own temp
// authoritatively only for a prefix-settled verdict.
//
// Created outputs are tracked and deleted again when prep stops
// early (cancel at the loop's ensureActive, losing the scope, or any
// failure): an empty file under a finished-sounding name must not be
// left in the user's folder looking like a real decrypt. A grouped
// subdirectory created here is deleted too once empty.

suspend fun buildBatchItemsForZip(
    ctx: Context,
    zipUri: Uri,
    zipName: String,
    entries: List<ZipEntryInfo>,
    outDir: DocumentFile,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    zipGrouped: Boolean,
    template: String,
): List<BatchItem> {
    val zipBaseName = zipName.substringBeforeLast('.').ifBlank { "archive" }
    val createdFiles = mutableListOf<DocumentFile>()
    var createdDir: DocumentFile? = null
    try {
        val targetDir: DocumentFile = if (zipGrouped) {
            // Reuse an existing grouped folder found in the same
            // one-query listing of outDir: findFile would list outDir
            // again with a resolver query per child. The findFile
            // fallback covers a folder listChildren cannot query.
            val children = listChildren(ctx, outDir)
            val existingDir = children
                ?.firstOrNull { it.name == zipBaseName && it.isDirectory }
                ?.let { child ->
                    val (treeUri, _) = treePartsOf(outDir.uri) ?: return@let null
                    val childUri =
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId)
                    DocumentFile.fromSingleUri(ctx, childUri)
                }
                ?.takeIf { it.isDirectory }
            val foundDir = existingDir
                ?: if (children == null) {
                    outDir.findFile(zipBaseName)?.takeIf { it.isDirectory }
                } else {
                    null
                }
            foundDir
                ?: outDir.createDirectory(zipBaseName)?.also { createdDir = it }
                ?: return emptyList()
        } else {
            outDir
        }
        val out = mutableListOf<BatchItem>()
        // Names assigned in this batch (lowercased): a later entry must not
        // reuse one. The folder's existing names are listed once here
        // and reused for every entry, instead of a listing per item.
        val usedOutNames = mutableSetOf<String>()
        val existingOutNames = listedOutNames(ctx, targetDir)
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val entryName = entry.name
            val entryFileName = entryName.substringAfterLast('/')
            val baseName = entryFileName.substringBeforeLast('.')
            // Prep names the output from the settled verdict only. A
            // settled entry is never extracted at prep (the service
            // extracts it once -- and sniffs its own temp only when
            // the verdict settled by prefix alone, so a batch of
            // large ROMs pays one extraction, not two); an entry still Unknown after the scan-time
            // settle is retried here by sniffing its extracted entry
            // first, so the created file's extension always matches the
            // family the service will dispatch. An entry whose settling
            // sniff fails is skipped: no output is created under a
            // guessed name.
            var verdict = entry.verdict
            if (verdict == NdsVerdict.Unknown) {
                verdict = settleZipEntryVerdict(ctx, zipUri, entry)
                if (verdict == NdsVerdict.Unknown) {
                    Log.e("cia3ds-batch", "batch prep: could not settle ${entry.name}, skipping it")
                    continue
                }
            }
            val outFile = createBatchOutputFile(
                targetDir = targetDir,
                baseName = baseName,
                verdictIsNds = verdict is NdsVerdict.Nds,
                format = format,
                ndsFormat = ndsFormat,
                template = template,
                usedOutNames = usedOutNames,
                existingOutNames = existingOutNames,
            ) ?: continue
            createdFiles += outFile
            out.add(
                BatchItem(
                    source = BatchSource.ZipEntry(zipUri, entryName, entry.index),
                    output = outFile.uri,
                    displayName = "$zipName / $entryFileName",
                    inputSizeBytes = entry.size,
                    verdict = verdict,
                    isCia = entryName.isCiaName(),
                    isThreeDsRom = entryName.isThreeDsRomName(),
                )
            )
        }
        return out
    } catch (t: Throwable) {
        createdFiles.forEach { runCatching { it.delete() } }
        createdDir?.let { runCatching { it.delete() } }
        throw t
    }
}

// Batch prep for a multi-pick: the direct-file twin of
// buildBatchItemsForZip. Outputs go straight into the picked
// folder (there is no zip to group under), each file keeps its own
// name as the display name, and an entry still Unknown after the
// pick-time settle is retried here by sniffing the file itself --
// skipped, with no output created, when that sniff fails, exactly
// as an unsettled zip entry is.
suspend fun buildBatchItemsForDirect(
    ctx: Context,
    entries: List<MultiPickEntryInfo>,
    outDir: DocumentFile,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    template: String,
): List<BatchItem> {
    val createdFiles = mutableListOf<DocumentFile>()
    try {
        val out = mutableListOf<BatchItem>()
        val usedOutNames = mutableSetOf<String>()
        // Listed once for the whole prep: a picked source sitting in
        // this folder is an existing name here, so its name is
        // refused as an output (uniquified) instead of deleted.
        val existingOutNames = listedOutNames(ctx, outDir)
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val baseName = entry.name.substringBeforeLast('.')
            var verdict = entry.verdict
            if (verdict == NdsVerdict.Unknown) {
                verdict = try {
                    when (val sniff = Cia3ds.get(ctx).ndsInfo(entry.uri)) {
                        is NdsSniffResult.Nds -> NdsVerdict.Nds(sniff.info)
                        NdsSniffResult.NotNds -> NdsVerdict.NotNds
                        is NdsSniffResult.Failed -> NdsVerdict.Unknown
                    }
                } catch (t: Throwable) {
                    // ndsInfo already folds its own failures into Failed
                    // and lets CancellationException through; this catch
                    // is the engine load (Cia3ds.get) failing before the
                    // sniff could run.
                    if (t is CancellationException) throw t
                    NdsVerdict.Unknown
                }
                if (verdict == NdsVerdict.Unknown) {
                    Log.e("cia3ds-batch", "batch prep: could not settle ${entry.name}, skipping it")
                    continue
                }
            }
            val outFile = createBatchOutputFile(
                targetDir = outDir,
                baseName = baseName,
                verdictIsNds = verdict is NdsVerdict.Nds,
                format = format,
                ndsFormat = ndsFormat,
                template = template,
                usedOutNames = usedOutNames,
                existingOutNames = existingOutNames,
            ) ?: continue
            createdFiles += outFile
            out.add(
                BatchItem(
                    source = BatchSource.Direct(entry.uri),
                    output = outFile.uri,
                    displayName = entry.name,
                    inputSizeBytes = entry.size,
                    verdict = verdict,
                    isCia = entry.name.isCiaName(),
                    isThreeDsRom = entry.name.isThreeDsRomName(),
                )
            )
        }
        return out
    } catch (t: Throwable) {
        createdFiles.forEach { runCatching { it.delete() } }
        throw t
    }
}

// Deletes the outputs prep created for items that will not be
// dispatched (prep superseded by a newer input, or the foreground
// service refusing to start). Runs on the caller; DocumentFile
// deletes are binder calls, so callers dispatch it on IO.
fun deleteBatchOutputs(ctx: Context, items: List<BatchItem>) {
    items.forEach { item ->
        runCatching { DocumentFile.fromSingleUri(ctx, item.output)?.delete() }
    }
}

// Whether an item's prep-created output must be taken back: every
// result that is not Success wrote nothing usable into it -- either
// the empty file prep created, or the partial data an engine
// Failure ("rwt" open) left behind. AlreadyDecrypted takes its
// empty output back the same way. Pure, so the policy is
// unit-testable.
internal fun shouldDeleteBatchOutput(result: DecryptResult): Boolean =
    result !is DecryptResult.Success

// The items no completed result owns yet: everything from
// completedCount on. On a cancel mid-batch that is the current item
// (its engine may not have written, or wrote only partly) plus
// every item never reached; an item whose result already landed --
// including a Success recorded just before the cancel was seen --
// is past the cut and keeps its output. The count is clamped, so a
// stale count can widen the take-back to all items but never slice
// out of bounds. Pure, so the cancel cleanup is unit-testable.
internal fun <T> unfinishedItems(items: List<T>, completedCount: Int): List<T> =
    items.drop(completedCount.coerceIn(0, items.size))
