// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.R
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.CiaProfileAttempt
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.alreadyDecryptedNoOp
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.util.ArchiveEntryInfo
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.archiveGroupedBaseName
import io.github.cia3ds.util.settleArchiveEntryVerdictDetailed
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// One supported file from a multi-pick: its uri and name, its size
// for the space charges, the verdict the pick-time settle stamped
// on it (Unknown until that settle lands, or when its sniff failed
// -- batch prep retries those, as it does unsettled archive
// entries), and the 3DS header profile its tile preview settled,
// when the preview fetched one (NotTried until then: prep sniffs
// the file itself rather than re-reading what a preview already
// settled).
data class MultiPickEntryInfo(
    val uri: Uri,
    val name: String,
    val size: Long,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
    val ciaProfile: CiaProfileAttempt = CiaProfileAttempt.NotTried,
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
internal data class ListedChild(
    val name: String,
    val documentId: String,
    val isDirectory: Boolean,
)

// The existing grouped folder for an archive in a listing of the output
// folder, if one is there. The match ignores case, like every other
// name comparison in this file (the listings are lowercased): the
// providers this runs against (FAT/SD via ExternalStorageProvider)
// treat "Games" and "games" as the same name, so a case-sensitive
// miss would create a second, uniquified folder and split this
// run's outputs from the grouped folder already there. Pure, so the
// matching rule is unit-testable.
internal fun findGroupedFolderChild(
    children: List<ListedChild>,
    archiveBaseName: String,
): ListedChild? =
    children.firstOrNull {
        it.isDirectory && it.name.equals(archiveBaseName, ignoreCase = true)
    }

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
// child-documents uri, projecting only the columns the listing
// needs. DocumentFile.listFiles() instead issues a separate
// resolver query per child just to read each name -- thousands of
// binder calls on a big folder before the first item starts.
// Null when targetDir is not a tree document (or the query fails);
// callers fall back to DocumentFile then.
private fun listChildren(ctx: Context, targetDir: DocumentFile): List<ListedChild>? {
    val (treeUri, parentId) = treePartsOf(targetDir.uri) ?: return null
    val childrenUri =
        DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
    val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
    )
    return try {
        ctx.contentResolver.query(childrenUri, projection, null, null, null)
            ?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(projection[0])
                val nameCol = cursor.getColumnIndexOrThrow(projection[1])
                val mimeCol = cursor.getColumnIndexOrThrow(projection[2])
                val out = mutableListOf<ListedChild>()
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    val id = cursor.getString(idCol) ?: continue
                    val isDirectory =
                        cursor.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR
                    out += ListedChild(name, id, isDirectory)
                }
                out
            }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        Log.w("cia3ds-batch", "child listing query failed; falling back", t)
        null
    }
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

// The one output-naming step of batch prep, shared by the archive and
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

// Batch prep for a picked archive or a multi-pick of direct files:
// creates the (still empty) output file per entry in the chosen
// folder -- except an entry the settled verdict (and, for a
// direct file, its sniffed 3DS profile) already decides is an
// already-decrypted no-op, which gets no file and a null
// output -- named from the entry's settled verdict, and hands
// the service one BatchItem per entry. The service later
// extracts each archive entry (extractArchiveEntryToTemp, the same
// extraction the settling sniff uses) and dispatches on the
// carried info when the verdict has one, sniffing its own temp
// authoritatively only for a prefix-settled verdict. An entry
// prep cannot hand over -- its type never settled, its output
// file could not be created -- rides along with a null output
// and a prepFailure instead, and the service records it failed
// without running: no entry drops out of the batch unnamed.
//
// Created outputs are tracked and deleted again when prep stops
// early (cancel at the loop's ensureActive, losing the scope, or any
// failure): an empty file under a finished-sounding name must not be
// left in the user's folder looking like a real decrypt. A grouped
// subdirectory created here is deleted too once empty.

suspend fun buildBatchItemsForArchive(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String,
    entries: List<ArchiveEntryInfo>,
    outDir: DocumentFile,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    archiveGrouped: Boolean,
    template: String,
    session: StagedArchiveSession? = null,
    // Called (on the prep thread) with each entry this prep's
    // retry settled from Unknown, and its settled verdict, so the
    // caller can refresh the entry's display tile from the sniff
    // prep just paid for. Display only: the items built here
    // carry the settled verdict either way.
    onEntrySettled: ((ArchiveEntryInfo, NdsVerdict) -> Unit)? = null,
): List<BatchItem> {
    val archiveBaseName = archiveGroupedBaseName(archiveName)
    val createdFiles = mutableListOf<DocumentFile>()
    var createdDir: DocumentFile? = null
    // The pick's one staged copy: the caller's session settles
    // this prep's retries off the same stage its scan made, and
    // rides on the created items into the service job. A
    // caller-supplied session is not closed here: its caller
    // hands it to the service job at dispatch (dropping its own
    // reference then) and the job closes it at job end; a local
    // one serves this prep alone and is closed below -- and is
    // never stamped on an item, or the service would take that
    // closed session as the job's (it takes the first item's) and
    // every stage would refuse; with no caller session the items
    // carry null and the service stages its own.
    val ownedSession = session ?: StagedArchiveSession()
    // The one archive item shape: every archive item carries the
    // job's one staged-copy charge (the stage this prep's settle
    // may have made, or the pick scan made before it): the
    // service charges it on the first archive item that actually
    // reaches extraction and clears it once its session holds the
    // stage -- a positional stamp on the first created item would
    // lose the charge entirely when that item failed its
    // pre-extract space check before extracting.
    fun archiveItem(
        entry: ArchiveEntryInfo,
        verdict: NdsVerdict,
        output: Uri?,
        prepFailure: DecryptResult.Failure? = null,
    ): BatchItem = BatchItem(
        source = BatchSource.ArchiveEntry(
            archiveUri, archiveName, entry.name, entry.index, entry.kind,
            session = session,
        ),
        output = output,
        displayName = "$archiveName / ${entry.name.substringAfterLast('/')}",
        inputSizeBytes = entry.size,
        verdict = verdict,
        isCia = entry.name.isCiaName(),
        prepFailure = prepFailure,
        stagedArchiveBytes = ownedSession.stagedBytesFor(archiveUri),
    )
    try {
        val targetDir: DocumentFile = if (archiveGrouped) {
            // Reuse an existing grouped folder found in the same
            // one-query listing of outDir: findFile would list outDir
            // again with a resolver query per child. The findFile
            // fallback covers a folder listChildren cannot query.
            val children = listChildren(ctx, outDir)
            val existingDir = children
                ?.let { findGroupedFolderChild(it, archiveBaseName) }
                ?.let { child ->
                    val (treeUri, _) = treePartsOf(outDir.uri) ?: return@let null
                    val childUri =
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId)
                    // fromTreeUri, not fromSingleUri: a single-uri
                    // document reports isDirectory but its createFile
                    // throws UnsupportedOperationException, so the
                    // reused folder could never take an output. The
                    // tree document is the writable one.
                    DocumentFile.fromTreeUri(ctx, childUri)
                }
                ?.takeIf { it.isDirectory }
            val foundDir = existingDir
                ?: if (children == null) {
                    // The same case-insensitive match on the fallback
                    // listing (findFile would miss "games" for
                    // "Games" on a case-insensitive provider).
                    outDir.listFiles().firstOrNull {
                        it.isDirectory &&
                            it.name?.equals(archiveBaseName, ignoreCase = true) == true
                    }
                } else {
                    null
                }
            foundDir
                ?: outDir.createDirectory(archiveBaseName)?.also { createdDir = it }
                // No grouped folder and none could be created:
                // every entry is recorded as a prep failure (see
                // the settle/create failures in the loop below)
                // instead of the whole batch vanishing here.
                ?: return entries.map { entry ->
                    archiveItem(
                        entry = entry,
                        verdict = entry.verdict,
                        output = null,
                        prepFailure = DecryptResult.Failure(
                            ctx.getString(
                                R.string.archive_prep_grouped_folder_failed, archiveBaseName,
                            ),
                        ),
                    )
                }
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
            // extraction refused (or whose sniff fails) gets no
            // output under a guessed name: it rides along as a
            // prep-failure item (output null, prepFailure set)
            // the service records failed without running, so the
            // entry is named and counted like any other failed
            // item instead of vanishing from the batch. The
            // failure carries the settling extraction's plain
            // refusal text when it refused, so the recorded
            // reason names the cause.
            var verdict = entry.verdict
            if (verdict == NdsVerdict.Unknown) {
                val settled = settleArchiveEntryVerdictDetailed(ctx, archiveUri, archiveName, entry, ownedSession)
                verdict = settled.verdict
                if (verdict == NdsVerdict.Unknown) {
                    Log.e("cia3ds-batch", "batch prep: could not settle ${entry.name}, recording it as failed")
                    val failureText = settled.refused?.let { refused ->
                        archiveRefusalText(
                            ctx, refused.reason, refused.neededBytes, refused.limitBytes,
                        )
                    } ?: ctx.getString(R.string.archive_prep_file_type_unknown)
                    out.add(
                        archiveItem(
                            entry = entry,
                            verdict = verdict,
                            output = null,
                            prepFailure = DecryptResult.Failure(failureText),
                        ),
                    )
                    continue
                }
                onEntrySettled?.invoke(entry, verdict)
            }
            // An entry the settled verdict already decides is an
            // already-decrypted no-op (same container, and for
            // NDS no trim the input cannot take) gets no output
            // file at all: the item rides along with a null
            // output and the service records it skipped without
            // extracting, charging space or running the engine.
            // An entry the verdict cannot decide (a prefix-only
            // NDS verdict carries no info, a 3DS entry carries no
            // profile) still pays its one extraction in the
            // service, whose sniff decides then.
            if (alreadyDecryptedNoOp(verdict, entry.name, format, ndsFormat, null)) {
                out.add(archiveItem(entry = entry, verdict = verdict, output = null))
                continue
            }
            val createdFile = createBatchOutputFile(
                targetDir = targetDir,
                baseName = baseName,
                verdictIsNds = verdict is NdsVerdict.Nds,
                format = format,
                ndsFormat = ndsFormat,
                template = template,
                usedOutNames = usedOutNames,
                existingOutNames = existingOutNames,
            )
            if (createdFile == null) {
                // No output file could be created: same prep-failure
                // ride-along as an unsettled entry, never a silent
                // drop (see the settle failure above).
                Log.e("cia3ds-batch", "batch prep: could not create output for ${entry.name}, recording it as failed")
                out.add(
                    archiveItem(
                        entry = entry,
                        verdict = verdict,
                        output = null,
                        prepFailure = DecryptResult.Failure(
                            ctx.getString(R.string.archive_prep_output_failed),
                        ),
                    ),
                )
                continue
            }
            val outFile = createdFile
            createdFiles += outFile
            out.add(archiveItem(entry = entry, verdict = verdict, output = outFile.uri))
        }
        // A grouped folder created here that took no file (every
        // entry unsettled or a decided no-op) must not be left
        // empty in the destination: nothing was written into it.
        if (createdFiles.isEmpty()) {
            createdDir?.let { runCatching { it.delete() } }
        }
        return out
    } catch (t: Throwable) {
        createdFiles.forEach { runCatching { it.delete() } }
        createdDir?.let { runCatching { it.delete() } }
        throw t
    } finally {
        if (session == null) {
            ownedSession.close()
        }
    }
}

// Batch prep for a multi-pick: the direct-file twin of
// buildBatchItemsForArchive. Outputs go straight into the picked
// folder (there is no archive to group under), each file keeps its own
// name as the display name, and an entry still Unknown after the
// pick-time settle is retried here by sniffing the file itself --
// recorded as a prep-failure item (no output created) when that
// sniff fails, exactly as an unsettled archive entry is.
suspend fun buildBatchItemsForDirect(
    ctx: Context,
    entries: List<MultiPickEntryInfo>,
    outDir: DocumentFile,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    template: String,
): List<BatchItem> {
    // The one direct item shape, the twin of the archive builder's
    // archiveItem above.
    fun directItem(
        entry: MultiPickEntryInfo,
        verdict: NdsVerdict,
        output: Uri?,
        ciaProfile: CiaProfileAttempt,
        prepFailure: DecryptResult.Failure? = null,
    ): BatchItem = BatchItem(
        source = BatchSource.Direct(entry.uri),
        output = output,
        displayName = entry.name,
        inputSizeBytes = entry.size,
        verdict = verdict,
        isCia = entry.name.isCiaName(),
        ciaProfile = ciaProfile,
        prepFailure = prepFailure,
    )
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
                    Log.e("cia3ds-batch", "batch prep: could not settle ${entry.name}, recording it as failed")
                    out.add(
                        directItem(
                            entry = entry,
                            verdict = verdict,
                            output = null,
                            ciaProfile = entry.ciaProfile,
                            prepFailure = DecryptResult.Failure(
                                ctx.getString(R.string.archive_prep_file_type_unknown),
                            ),
                        ),
                    )
                    continue
                }
            }
            // The direct twin of the archive prep decision: an
            // already-decrypted no-op gets no output file. An NDS
            // verdict decides from its carried info; a 3DS verdict
            // needs the header-only profile. A profile the tile
            // preview already settled rides on the entry and is
            // used as handed; otherwise it is sniffed here (preads
            // only -- a pipe input settles null and keeps its
            // output file). Either way the settled attempt --
            // null included -- rides on the BatchItem, so the
            // service decides from it and never sniffs this uri a
            // second time.
            val profileAttempt = if (verdict == NdsVerdict.NotNds) {
                when (val carried = entry.ciaProfile) {
                    is CiaProfileAttempt.Settled -> carried
                    CiaProfileAttempt.NotTried -> CiaProfileAttempt.Settled(
                        try {
                            Cia3ds.get(ctx).ciaProfile(entry.uri)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            null
                        }
                    )
                }
            } else {
                entry.ciaProfile
            }
            val profile = (profileAttempt as? CiaProfileAttempt.Settled)?.profile
            if (alreadyDecryptedNoOp(verdict, entry.name, format, ndsFormat, profile)) {
                out.add(
                    directItem(
                        entry = entry,
                        verdict = verdict,
                        output = null,
                        ciaProfile = profileAttempt,
                    ),
                )
                continue
            }
            val createdFile = createBatchOutputFile(
                targetDir = outDir,
                baseName = baseName,
                verdictIsNds = verdict is NdsVerdict.Nds,
                format = format,
                ndsFormat = ndsFormat,
                template = template,
                usedOutNames = usedOutNames,
                existingOutNames = existingOutNames,
            )
            if (createdFile == null) {
                // No output file could be created: same prep-failure
                // ride-along as an unsettled entry, never a silent
                // drop (see the settle failure above).
                Log.e("cia3ds-batch", "batch prep: could not create output for ${entry.name}, recording it as failed")
                out.add(
                    directItem(
                        entry = entry,
                        verdict = verdict,
                        output = null,
                        ciaProfile = profileAttempt,
                        prepFailure = DecryptResult.Failure(
                            ctx.getString(R.string.archive_prep_output_failed),
                        ),
                    ),
                )
                continue
            }
            val outFile = createdFile
            createdFiles += outFile
            out.add(
                directItem(
                    entry = entry,
                    verdict = verdict,
                    output = outFile.uri,
                    ciaProfile = profileAttempt,
                ),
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
        // A decided no-op item has no output to take back.
        item.output?.let { out ->
            runCatching { DocumentFile.fromSingleUri(ctx, out)?.delete() }
        }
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
