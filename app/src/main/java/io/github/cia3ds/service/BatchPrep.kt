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
import io.github.cia3ds.util.ArchiveExtract
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.archiveGroupedBaseName
import io.github.cia3ds.util.settleArchiveEntryVerdictDetailed
import io.github.cia3ds.util.takeUtf8Bytes
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
// skipped, never deleted. A uniquified name re-caps its stem so
// stem + " (n)" + extension still fits the 255 UTF-8 byte name
// cap. The chosen name is recorded in
// usedOutNames. Reserving a name creates nothing: the service
// creates the file at the item's start, so no assigned name exists
// in the folder while prep runs. Pure, so the clash rules are
// unit-testable.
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
            // Re-cap the stem beside the "(n)" suffix and the
            // extension: the candidate from applyTemplate already
            // fits the 255-byte name cap, but the appended suffix
            // would push a full-length candidate past it and
            // createFile would fail on FAT/ext4. The suffix
            // (its digits included) and the extension keep their
            // bytes; the stem gives way, whole characters only.
            val suffix = if (ext.isEmpty()) " ($n)" else " ($n).$ext"
            val cappedStem = stem.takeUtf8Bytes(
                (255 - suffix.toByteArray(Charsets.UTF_8).size)
                    .coerceAtLeast(0),
            )
            val next = cappedStem + suffix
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
// document id a child-documents uri needs for it: a tree-child
// document uri's own document id, else (a plain tree uri carries
// only its root) the tree root's id. Null when the uri is not a
// tree uri at all.
private fun treePartsOf(ctx: Context, uri: Uri): Pair<Uri, String>? {
    if (!DocumentsContract.isTreeUri(uri)) return null
    val authority = uri.authority ?: return null
    val treeId = DocumentsContract.getTreeDocumentId(uri)
    val documentId =
        if (DocumentsContract.isDocumentUri(ctx, uri)) {
            DocumentsContract.getDocumentId(uri)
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
    val (treeUri, parentId) = treePartsOf(ctx, targetDir.uri) ?: return null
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
// empty folder; the service's createFile at the item's start (its
// own uniquifying) is the backstop then.
// Internal for the Pack unpack job, which uniquifies its entry
// names against the same one-query listing.
internal fun listedOutNames(ctx: Context, targetDir: DocumentFile): Set<String> =
    listChildren(ctx, targetDir)?.mapNotNull { child ->
        child.name.lowercase(Locale.ROOT)
    }?.toSet() ?: targetDir.listFiles()
        .mapNotNull { it.name?.lowercase(Locale.ROOT) }
        .toSet()

// Whether targetDir already holds displayName (case-insensitive,
// the listedOutNames rule), answered with one child-documents
// query that stops at the first match instead of materialising
// every name in the folder: the ".part" rename recheck asks this
// once per renamed item, where listedOutNames would re-list the
// whole folder per item on top of prep's already-paid listing. The
// fallback (a folder the one-query listing cannot query) keeps
// the old whole-listing answer for that case only. A listing
// failure propagates like listChildren's fallback does -- the
// rename caller reads a throw as taken (it fails the item
// without renaming), prep's own rule; a CancellationException
// rethrows through both.
internal fun listedChildNameTaken(
    ctx: Context,
    targetDir: DocumentFile,
    displayName: String,
): Boolean {
    val parts = treePartsOf(ctx, targetDir.uri)
    if (parts != null) {
        val (treeUri, parentId) = parts
        val childrenUri =
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val wanted = displayName.lowercase(Locale.ROOT)
        try {
            val result = ctx.contentResolver.query(
                childrenUri, projection, null, null, null,
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndexOrThrow(projection[0])
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    if (name.lowercase(Locale.ROOT) == wanted) {
                        return@use true
                    }
                }
                false
            }
            if (result != null) return result
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w("cia3ds-batch", "child name check query failed; falling back", t)
        }
    }
    return targetDir.listFiles().any { child ->
        child.name?.lowercase(Locale.ROOT) == displayName.lowercase(Locale.ROOT)
    }
}

// The existing grouped folder for an archive in outDir, found in
// the same one-query listing of outDir listChildren makes (a
// findFile would list outDir again with a resolver query per
// child), rebuilt as a writable tree document: a single-uri
// document reports isDirectory but its createFile throws
// UnsupportedOperationException, so the reused folder could never
// take an output. The findFile fallback covers a folder
// listChildren cannot query, on the same case-insensitive match
// (findFile would miss "games" for "Games" on a
// case-insensitive provider), rebuilt as a tree document exactly
// as the primary path. Both provider calls are guarded: a dead
// provider listing throws out of prep today instead of recording
// per-entry prep failures like every other prep failure, so a
// throw here (CancellationException rethrown, as listChildren
// does) reads as no folder found and the caller falls through to
// creating one, whose own guarded failure lands on the
// grouped-folder-failure items. A folder whose guarded delete
// is in flight (marked deleting -- see groupedFolderDeleting)
// reads as no folder found on both paths: the caller falls
// through to creating one, which the provider uniquifies beside
// the dying folder, instead of adopting a folder about to be
// unlinked (a claim rechecks the mark under the lock as well,
// for a delete marked after this listing). No re-ask of isDirectory on a
// rebuilt document: the listing already proved this child a
// directory (its MIME column, in findGroupedFolderChild), and a
// fresh query that transiently returns nothing would discard the
// proven folder and fall through to createDirectory for a name
// that exists -- splitting this run's outputs into a uniquified
// sibling folder.
private fun findExistingGroupedFolder(
    ctx: Context,
    outDir: DocumentFile,
    archiveBaseName: String,
): DocumentFile? {
    val children = listChildren(ctx, outDir)
    val existingDir = children
        ?.let { findGroupedFolderChild(it, archiveBaseName) }
        ?.let { child ->
            val (treeUri, _) = treePartsOf(ctx, outDir.uri) ?: return@let null
            val childUri =
                DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId)
            if (groupedFolderIsDeleting(childUri)) {
                null
            } else {
                DocumentFile.fromTreeUri(ctx, childUri)
            }
        }
    if (existingDir != null || children != null) return existingDir
    // listChildren could not query: the same match on the
    // fallback listing.
    val listed = try {
        outDir.listFiles()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        Log.w("cia3ds-batch", "grouped folder fallback listing failed", t)
        null
    } ?: return null
    return try {
        listed.firstOrNull {
            it.isDirectory &&
                it.name?.equals(archiveBaseName, ignoreCase = true) == true
        }?.let { folder ->
            val (treeUri, _) = treePartsOf(ctx, outDir.uri) ?: return@let null
            val childUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri, DocumentsContract.getDocumentId(folder.uri),
            )
            if (groupedFolderIsDeleting(childUri)) {
                null
            } else {
                DocumentFile.fromTreeUri(ctx, childUri)
            }
        }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        Log.w("cia3ds-batch", "grouped folder fallback rebuild failed", t)
        null
    }
}

// The adoption registry key for one grouped folder: the
// provider authority and document id, not the handed-in Uri.
// The same folder reaches the registry in two Uri forms -- the
// single document createDirectory returns and the rebuilt tree
// document a later prep reuses -- and on providers whose
// createDocument form is not the canonical
// buildDocumentUriUsingTree string those differ as Uris while
// naming the one folder; keying on the Uri then misses the
// earlier claim and a superseded prep's guarded delete unlinks
// the folder a live prep adopted. Document ids are unique per
// provider, so authority + id names the folder in either form.
// A uri with no document id (not a document uri at all) keeps
// its own string form.
private fun groupedFolderKey(uri: Uri): String {
    val documentId = try {
        DocumentsContract.getDocumentId(uri)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    } ?: return uri.toString()
    return "${uri.authority}\u0000$documentId"
}

// The one output-naming step of batch prep, shared by the archive and
// multi-pick builders: name from the settled verdict's family,
// de-duplicated within the batch and against the folder's existing
// names (lowercased) so a later item never reuses an earlier item's
// reserved name and prep never takes a name already in the folder,
// then reserve the name and hand it back. Nothing is created here:
// a reserved name exists only in usedOutNames until the service
// creates the file at the item's start, so prep stopping early
// (cancel, process death) leaves no output behind at all. The
// folder check refuses a name a picked input sitting in that
// folder (a multi-picked source, with a template like "{name}")
// or a previous run's good output already holds: the reserved
// name skips it instead. The provider may still uniquify the
// file the service eventually creates; the created file's uri is
// the authoritative output then.
private fun reserveBatchOutputName(
    baseName: String,
    fallbackStem: String,
    verdictIsNds: Boolean,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    template: String,
    usedOutNames: MutableSet<String>,
    existingOutNames: Set<String>,
): String {
    val candidate = if (verdictIsNds) {
        applyTemplate(template, baseName, fallbackStem, ndsFormat)
    } else {
        applyTemplate(template, baseName, fallbackStem, format)
    }
    return resolveBatchOutputName(candidate, usedOutNames, existingOutNames)
}

// Batch prep for a picked archive or a multi-pick of direct files:
// reserves the output name per entry in the chosen folder -- except
// an entry the settled verdict (and, for a direct file, its sniffed
// 3DS profile) already decides is an already-decrypted no-op, which
// reserves no name and gets a null output -- named from the entry's
// settled verdict, and hands the service one BatchItem per entry.
// Prep creates no output file: the service creates each real item's
// output at the item's start (as "<name>.part" where the provider
// supports rename, renamed to the reserved name on success; the
// reserved name itself otherwise), so a process death mid-batch
// leaves at most the one in-progress output -- a ".part" that does
// not look finished -- instead of one empty, finished-sounding
// file per entry, and a re-run still reserves the same names
// instead of landing real outputs as "(2)" copies. The service
// later extracts each archive entry (extractArchiveEntryToTemp, the
// same extraction the settling sniff uses) and dispatches on the
// carried info when the verdict has one, sniffing its own temp
// authoritatively only for a prefix-settled verdict. An entry
// prep cannot hand over -- its type never settled -- rides along
// with a null output and a prepFailure instead, and the service
// records it failed without running: no entry drops out of the
// batch unnamed.
//
// A grouped subdirectory created here is deleted again when prep
// stops early (cancel at the loop's ensureActive, losing the
// scope, or any failure), or when it ends up reserving nothing
// (every entry unsettled or a decided no-op). Reserved items
// carry its uri (BatchItem.createdDirUri) so the caller's
// abandonment cleanup deletes it too when no job ever
// dispatches them (deleteBatchOutputs).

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
    session: StagedArchiveSession,
    // The staged-copy charge the pick-time scan recorded for this
    // archive (ArchiveScan.Entries.stagedArchiveBytes, retained by
    // the caller across runs of the same pick): stamped on the
    // items alongside the live session's own record below. On a
    // re-run of the same pick the session handed in is fresh and
    // empty (the last job took the scan's session), so its record
    // alone reads 0 while the service will stage the whole pipe
    // archive again at extract time -- the scan's snapshot is the
    // charge that survives the re-run.
    stagedArchiveBytes: Long = 0L,
    // Called (on the prep thread) with each entry this prep's
    // retry settled from Unknown, and its settled verdict, so the
    // caller can refresh the entry's display tile from the sniff
    // prep just paid for. Display only: the items built here
    // carry the settled verdict either way.
    onEntrySettled: ((ArchiveEntryInfo, NdsVerdict) -> Unit)? = null,
): List<BatchItem> {
    val archiveBaseName = archiveGroupedBaseName(archiveName)
    var createdDir: DocumentFile? = null
    // The grouped folder when the app created it (by this prep
    // or an earlier, cancelled one -- the registry origin the
    // claim below records): items reserve into it carry its uri
    // as createdDirUri under this prep's sequence, and this
    // prep's own take-backs (reserved nothing, threw) delete it
    // guarded by that sequence. Null for a folder the user
    // already had: never taken back.
    var appCreatedDir: DocumentFile? = null
    // The pick's one staged session, handed in by the caller: it
    // settles this prep's retries off the same stage its scan
    // made, and rides on the created items into the service job,
    // which closes it at job end (its caller hands it to the job
    // at dispatch, dropping its own reference then). Prep never
    // closes it.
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
        outputName: String? = null,
        outputDirUri: Uri? = null,
        createdDirUri: Uri? = null,
        groupedFolderSeq: Long = 0L,
        prepFailure: DecryptResult.Failure? = null,
    ): BatchItem = BatchItem(
        source = BatchSource.ArchiveEntry(
            archiveUri, archiveName, entry.name, entry.index, entry.kind,
            session = session, entryRawName = entry.rawName,
        ),
        output = output,
        outputName = outputName,
        outputDirUri = outputDirUri,
        createdDirUri = createdDirUri,
        groupedFolderSeq = groupedFolderSeq,
        displayName = "$archiveName / ${entry.name.substringAfterLast('/')}",
        inputSizeBytes = entry.size,
        verdict = verdict,
        isCia = entry.name.isCiaName(),
        inputName = entry.name,
        prepFailure = prepFailure,
        // The larger of the scan-time snapshot handed in and the
        // live session's own record: on the first run they agree,
        // on a re-run only the snapshot still carries the stage
        // the service is about to pay again.
        stagedArchiveBytes = maxOf(
            stagedArchiveBytes, session.stagedBytesFor(archiveUri),
        ),
    )
    // This prep's grouped-folder adoption sequence (0 when not
    // grouped): claimed under groupedFolderLock inside the
    // resolution below, so a cancelled earlier prep's late
    // take-back can tell this prep adopted its folder (see
    // deleteGroupedFolderGuarded).
    var groupedSeq = 0L
    // The grouped-folder resolution intent (see the resolution
    // below): key and sequence, held at this outer level so the
    // catch below can drop the intent and take back a folder
    // this prep created but never claimed.
    var groupedIntentKey: String? = null
    var groupedIntentSeq = 0L
    // Settle one Unknown entry the way the loop below does: the
    // outcome the scan already stamped when it tried the entry,
    // else a fresh settle extraction. Returns the verdict and
    // the settling refusal (null when settled, or when the sniff
    // merely failed).
    suspend fun settleUnknownEntry(
        entry: ArchiveEntryInfo,
    ): Pair<NdsVerdict, ArchiveExtract.Refused?> =
        if (entry.settleTried) {
            entry.verdict to entry.settleRefused
        } else {
            val settled = settleArchiveEntryVerdictDetailed(
                ctx, archiveUri, archiveName, entry, session,
            )
            settled.verdict to settled.refused
        }
    // Every entry as a no-grouped-folder prep failure (the
    // resolution's dir == null exit, and its gone-retry cap exit
    // below): an entry the settled verdict already decides is an
    // already-decrypted no-op rides along as the plain no-op item
    // the main loop builds for it, the rest carry this folder's
    // failure. Entries still Unknown settle first, exactly as the
    // main loop settles them (see settleUnknownEntry).
    suspend fun groupedFolderFailureItems(): List<BatchItem> =
        entries.map { entry ->
            var verdict = entry.verdict
            if (verdict == NdsVerdict.Unknown) {
                verdict = settleUnknownEntry(entry).first
                if (verdict != NdsVerdict.Unknown) {
                    onEntrySettled?.invoke(entry, verdict)
                }
            }
            if (alreadyDecryptedNoOp(
                    verdict, entry.name, format, ndsFormat, null,
                )
            ) {
                archiveItem(
                    entry = entry,
                    verdict = verdict,
                    output = null,
                )
            } else {
                archiveItem(
                    entry = entry,
                    verdict = verdict,
                    output = null,
                    prepFailure = DecryptResult.Failure(
                        ctx.getString(
                            R.string.archive_prep_grouped_folder_failed, archiveBaseName,
                        ),
                    ),
                )
            }
        }
    try {
        val targetDir: DocumentFile = if (archiveGrouped) {
            // The resolution+claim atomicity the lock used to
            // give (listing, find, create and the adoption claim
            // under groupedFolderLock against a superseded prep's
            // guarded folder delete) is kept without holding the
            // lock across provider IO -- a hung provider wedged
            // every prep and cleanup behind the monitor -- by
            // recording the adoption intent under the lock BEFORE
            // the IO and rechecking it after: the intent sequence
            // is this prep's claim on the folder name, so a prep
            // superseded while it listed/created takes back its
            // own just-created duplicate (guarded, so a folder a
            // newer prep adopted in the gap stands) and retries
            // onto the winner's folder. The guarded delete honours
            // this intent (the adoption record carries its key):
            // a delete that lands while this prep resolves the
            // folder name skips it, a claim that lands after a
            // delete's final recheck is refused by the delete's
            // tombstone and retries onto a uniquified sibling
            // (the resolution listing skips a marked folder
            // outright -- see findExistingGroupedFolder), and the
            // claimed folder's existence is revalidated before
            // this loop exits -- so claim and check-and-delete
            // still never interleave with no provider IO under
            // the lock.
            val intentKey = groupedFolderKey(outDir.uri) + "\u0000" +
                archiveBaseName.lowercase(Locale.ROOT)
            groupedIntentKey = intentKey
            var resolved: DocumentFile? = null
            var attempts = 0
            var goneAttempts = 0
            while (resolved == null) {
                attempts++
                // A prep cancelled during the wait claims
                // nothing: the check runs before the intent and
                // the claim, and again before the claim after
                // the IO (the catch below takes back a folder
                // created here but never claimed).
                currentCoroutineContext().ensureActive()
                groupedIntentSeq = synchronized(groupedFolderLock) {
                    val seq = ++nextGroupedFolderSeq
                    groupedFolderIntents[intentKey] = seq
                    seq
                }
                var createdHere: DocumentFile? = null
                val foundDir = findExistingGroupedFolder(ctx, outDir, archiveBaseName)
                var dir = foundDir
                    ?: try {
                        outDir.createDirectory(archiveBaseName)
                            ?.also { createdHere = it; createdDir = it }
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        Log.w(
                            "cia3ds-batch",
                            "grouped folder create failed for $archiveBaseName", t,
                        )
                        null
                    }
                if (dir == null) {
                    // No grouped folder and none could be created:
                    // clear the intent, then record every entry
                    // below as a prep failure instead of the whole
                    // batch vanishing here. An entry the settled
                    // verdict already decides is an
                    // already-decrypted no-op needs no folder and
                    // no output, so it rides along as the plain
                    // no-op item the loop below builds for it and
                    // the service records it skipped, not failed
                    // for a folder it never used. Entries still
                    // Unknown settle first, exactly as the loop
                    // below settles them: the raw Unknown verdict
                    // decides nothing, and stamping the folder
                    // failure on an entry that would settle no-op
                    // (or settle at all) fails it with the folder's
                    // reason instead of its own outcome.
                    synchronized(groupedFolderLock) {
                        if (groupedFolderIntents[intentKey] == groupedIntentSeq) {
                            groupedFolderIntents.remove(intentKey)
                        }
                    }
                    return groupedFolderFailureItems()
                }
                currentCoroutineContext().ensureActive()
                val stillLatest = synchronized(groupedFolderLock) {
                    groupedFolderIntents[intentKey] == groupedIntentSeq
                }
                // A folder created here that already carries another
                // prep's adoption record is that prep's folder in
                // everything but how this prep got it (a provider
                // whose createDirectory returned the existing folder
                // instead of uniquifying, or a winner that adopted
                // this prep's just-created exact-name folder in the
                // gap): the forced claim below would mint over that
                // record exactly as on the found folder, so it takes
                // the same split.
                val createdHereAdopted = createdHere != null &&
                    synchronized(groupedFolderLock) {
                        groupedFolderKey(dir.uri) in groupedFolderAdoption
                    }
                if (!stillLatest && attempts >= 3 &&
                    (createdHere == null || createdHereAdopted)
                ) {
                    // The forced third-attempt claim below must not
                    // adopt-claim this found folder while superseded:
                    // the adopting claim mints a new highest sequence
                    // (claimGroupedFolderLocked), overwriting the
                    // newer prep's latestSeq on its exact-name folder
                    // -- this prep would then reserve names in the
                    // winner's folder under the hijacked sequence, and
                    // its abandoned guarded delete (the same sequence)
                    // would pass the delete guard and unlink the
                    // still-empty folder under the live winner. Split
                    // onto a uniquified sibling created here instead
                    // (the claim below then stamps this prep's own
                    // folder, keyed apart from the winner's), which
                    // also keeps the forced attempt bounded: a sibling
                    // that cannot be created falls through to the
                    // folder-failure items like the dir == null exit
                    // above. A sibling resolving to the found folder
                    // itself (a provider returning the existing
                    // document instead of uniquifying) is the
                    // winner's folder, not a split: same exit.
                    val sibling = try {
                        outDir.createDirectory(archiveBaseName)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        Log.w(
                            "cia3ds-batch",
                            "grouped folder create failed for $archiveBaseName", t,
                        )
                        null
                    }
                    if (sibling == null ||
                        groupedFolderKey(sibling.uri) == groupedFolderKey(dir.uri)
                    ) {
                        synchronized(groupedFolderLock) {
                            if (groupedFolderIntents[intentKey] == groupedIntentSeq) {
                                groupedFolderIntents.remove(intentKey)
                            }
                        }
                        return groupedFolderFailureItems()
                    }
                    createdHere = sibling
                    createdDir = sibling
                    dir = sibling
                }
                if (stillLatest || attempts >= 3) {
                    // Claim under the lock the guarded delete
                    // takes its deleting mark under: either this
                    // claim lands first and the delete skips the
                    // adopted folder, or the delete marks first
                    // and this claim is refused the folder (a
                    // null claim -- the retry below then re-lists,
                    // finds no adoptable folder and creates its
                    // own uniquified sibling beside the dying
                    // one); the delete landing outright before
                    // this resolution likewise leaves it finding
                    // no folder and creating its own. The third
                    // attempt claims regardless of supersession (a
                    // found folder is split onto a sibling first,
                    // above): supersession three times over means
                    // contending preps keep trading the intent,
                    // and a split into a uniquified sibling beats
                    // resolving forever.
                    // The adoption revalidation's evidence,
                    // gathered outside the lock like the listing
                    // above: a found folder's contents (an adopted
                    // folder holding anything drops a stale
                    // app-created origin) -- a folder created here
                    // needs neither, its claim stamps its own.
                    val folderNonEmptyAtClaim = if (createdHere == null) {
                        groupedFolderNonEmpty(ctx, dir)
                    } else {
                        null
                    }
                    val folderModifiedMs = groupedFolderLastModified(dir)
                    val folderName = groupedFolderName(dir)
                    val claimed = synchronized(groupedFolderLock) {
                        val claim = claimGroupedFolderLocked(
                            ctx, dir.uri, createdHere = createdHere != null,
                            seq = groupedIntentSeq,
                            folderModifiedMs = folderModifiedMs,
                            folderNonEmpty = if (createdHere != null) {
                                null
                            } else {
                                folderNonEmptyAtClaim
                            },
                            adopt = true,
                            intentKey = if (groupedFolderAdoptableByIntent(
                                    folderName, archiveBaseName,
                                )) {
                                intentKey
                            } else {
                                null
                            },
                        )
                        if (groupedFolderIntents[intentKey] == groupedIntentSeq) {
                            groupedFolderIntents.remove(intentKey)
                        }
                        claim
                    }
                    if (claimed != null) {
                        val (seq, appCreated) = claimed
                        groupedSeq = seq
                        if (appCreated) appCreatedDir = dir
                        resolved = dir
                        // Revalidate the claimed folder still
                        // exists (outside the lock, like every
                        // listing): a guarded delete that passed
                        // its recheck before this claim tombstones
                        // the folder key and refuses the claim
                        // above, but a folder removed outside the
                        // registry (the user, another app) in the
                        // resolution gap would otherwise be
                        // reserved into and fail every item at
                        // output creation. A vanished folder drops
                        // this claim and retries the resolution
                        // onto a fresh one -- bounded like every
                        // other leg: past the attempts budget the
                        // prep falls through to the folder-failure
                        // items instead of minting a folder
                        // per pass on a provider whose exists()
                        // persistently disagrees with its listing;
                        // a failed query reads as still there (the
                        // service's createFile is the backstop, as
                        // at prep's listing).
                        val gone = try {
                            !dir.exists()
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            false
                        }
                        if (gone) {
                            goneAttempts++
                            // Take back a folder this pass owns
                            // before forgetting it (guarded by
                            // this claim's sequence, so a folder a
                            // newer prep adopted in the gap
                            // stands): nulling createdDir without
                            // deleting strands one minted folder
                            // per gone pass. The pass owns the
                            // folder when it created it here, or
                            // when it adopted it with its
                            // app-created origin revalidated at
                            // the claim (appCreated -- the same
                            // folders the catch and no-reserve
                            // cleanups take back through
                            // appCreatedDir): a found folder
                            // without that origin is never taken
                            // back here -- it may be the user's
                            // own, and this pass created nothing
                            // to forget.
                            if (createdHere != null || appCreated) {
                                deleteCreatedGroupedFolder(ctx, dir, seq)
                            }
                            synchronized(groupedFolderLock) {
                                val key = groupedFolderKey(dir.uri)
                                if (groupedFolderAdoption[key]?.latestSeq == seq) {
                                    groupedFolderAdoption.remove(key)
                                }
                            }
                            groupedSeq = 0L
                            appCreatedDir = null
                            if (createdHere != null) createdDir = null
                            resolved = null
                            if (goneAttempts >= 3) {
                                // Past the attempts budget (the
                                // same three the supersession cap
                                // forces a claim on): fall through
                                // to the no-grouped-folder failure
                                // items, like the dir == null exit
                                // above, instead of resolving
                                // forever. The claim above already
                                // dropped this pass's intent when
                                // it matched; clear it again in
                                // case it is still this prep's.
                                synchronized(groupedFolderLock) {
                                    if (groupedFolderIntents[intentKey] == groupedIntentSeq) {
                                        groupedFolderIntents.remove(intentKey)
                                    }
                                }
                                return groupedFolderFailureItems()
                            }
                            // As on the refused leg below: a
                            // short delay keeps this prep
                            // cancellable and gives a lagging
                            // provider a moment to settle instead
                            // of minting per pass at full speed.
                            delay(20)
                        }
                    } else {
                        // Refused (null): a guarded delete of this
                        // folder passed its recheck and marked it
                        // deleting (the folder key is tombstoned)
                        // after the listing above found it, and its
                        // provider delete is running outside the
                        // lock. Retry the resolution: the re-listing
                        // skips the marked folder and
                        // createDirectory uniquifies this prep onto
                        // its own sibling beside the dying one (this
                        // attempt found the folder, so it created
                        // nothing to take back). The attempts cap
                        // does not force this claim: it governs
                        // supersession trading the intent, and the
                        // retry past the cap still claims its
                        // created sibling outright. Polling on
                        // delay keeps the lock free and this prep
                        // cancellable while it waits.
                        delay(20)
                    }
                } else {
                    // Superseded by a newer prep for this folder
                    // while resolving: take back a folder created
                    // here (registered under this prep's sequence
                    // first, so the guarded delete still skips it
                    // if a newer prep adopted it in the gap), then
                    // retry onto the winner's folder. A superseded
                    // prep that found an existing folder created
                    // nothing: the retry simply re-lists.
                    createdHere?.let { created ->
                        val createdModifiedMs = groupedFolderLastModified(created)
                        val createdName = groupedFolderName(created)
                        synchronized(groupedFolderLock) {
                            claimGroupedFolderLocked(
                                ctx, created.uri, createdHere = true,
                                seq = groupedIntentSeq,
                                folderModifiedMs = createdModifiedMs,
                                intentKey = if (groupedFolderAdoptableByIntent(
                                        createdName, archiveBaseName,
                                    )) {
                                    intentKey
                                } else {
                                    null
                                },
                            )
                        }
                        deleteCreatedGroupedFolder(ctx, created, groupedIntentSeq)
                        createdDir = null
                    }
                }
            }
            resolved!!
        } else {
            outDir
        }
        val out = mutableListOf<BatchItem>()
        // Names assigned in this batch (lowercased): a later entry must not
        // reuse one. The folder's existing names are listed once here
        // and reused for every entry, instead of a listing per item.
        val usedOutNames = mutableSetOf<String>()
        val existingOutNames = listedOutNames(ctx, targetDir)
        val decryptedStem = ctx.getString(R.string.fallback_decrypted_stem)
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val entryName = entry.name
            val entryFileName = entryName.substringAfterLast('/')
            val baseName = entryFileName.substringBeforeLast('.')
                .takeIf { it.isNotBlank() } ?: decryptedStem
            // Prep names the output from the settled verdict only. A
            // settled entry is never extracted at prep (the service
            // extracts it once -- and sniffs its own temp only when
            // the verdict settled by prefix alone, so a batch of
            // large ROMs pays one extraction, not two); an entry
            // still Unknown after the scan-time settle is not
            // extracted again either: the scan already paid that
            // extraction and carried its outcome on the entry
            // (settleTried/settleRefused), so prep records the
            // failure from there. Only an entry no settle stamped
            // is settled here first, by sniffing its extracted
            // entry, so the reserved name's extension always matches
            // the family the service will dispatch. An entry whose
            // settling extraction refused (or whose sniff fails) gets no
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
                // The scan's own outcome when it already tried this
                // entry (settleTried): prep records its failure
                // without extracting the entry a second time to
                // rediscover the same Unknown. An entry no settle
                // stamped is settled here instead.
                val (settledVerdict, settledRefused) = settleUnknownEntry(entry)
                verdict = settledVerdict
                if (verdict == NdsVerdict.Unknown) {
                    Log.e("cia3ds-batch", "batch prep: could not settle ${entry.name}, recording it as failed")
                    val failureText = settledRefused?.let { refused ->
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
            val reservedName = reserveBatchOutputName(
                baseName = baseName,
                fallbackStem = decryptedStem,
                verdictIsNds = verdict is NdsVerdict.Nds,
                format = format,
                ndsFormat = ndsFormat,
                template = template,
                usedOutNames = usedOutNames,
                existingOutNames = existingOutNames,
            )
            out.add(
                archiveItem(
                    entry = entry,
                    verdict = verdict,
                    output = null,
                    outputName = reservedName,
                    outputDirUri = targetDir.uri,
                    // The grouped folder when the app created it
                    // (by this prep or an adopted earlier one --
                    // appCreatedDir, from the registry origin):
                    // the caller's abandonment cleanup takes the
                    // still-empty folder back with the
                    // undispatched items (deleteBatchOutputs),
                    // under this prep's adoption sequence.
                    createdDirUri = appCreatedDir?.uri,
                    groupedFolderSeq = groupedSeq,
                ),
            )
        }
        // A grouped folder the app created (by this prep or an
        // adopted earlier one) that reserved no name here (every
        // entry unsettled or a decided no-op) must not be left
        // empty in the destination: nothing was written into it.
        // The guarded delete keys on this prep's sequence, so an
        // adopted folder's take-back lands only while this prep
        // is still its latest adopter.
        if (out.none { it.outputName != null }) {
            appCreatedDir?.let { deleteCreatedGroupedFolder(ctx, it, groupedSeq) }
        }
        return out
    } catch (t: Throwable) {
        appCreatedDir?.let { deleteCreatedGroupedFolder(ctx, it, groupedSeq) }
        // The resolution intent ends with the prep either way,
        // and a folder this prep created during resolution but
        // never claimed (cancelled at the pre-claim check, or a
        // provider throw after creation) is registered under the
        // intent sequence first, so its guarded take-back still
        // skips a folder a newer prep adopted in the gap.
        groupedIntentKey?.let { key ->
            synchronized(groupedFolderLock) {
                if (groupedFolderIntents[key] == groupedIntentSeq) {
                    groupedFolderIntents.remove(key)
                }
            }
        }
        createdDir?.takeIf { it !== appCreatedDir }?.let { dir ->
            val createdModifiedMs = groupedFolderLastModified(dir)
            val dirName = groupedFolderName(dir)
            synchronized(groupedFolderLock) {
                claimGroupedFolderLocked(
                    ctx, dir.uri, createdHere = true, seq = groupedIntentSeq,
                    folderModifiedMs = createdModifiedMs,
                    intentKey = if (groupedFolderAdoptableByIntent(
                            dirName, archiveBaseName,
                        )) {
                        groupedIntentKey
                    } else {
                        null
                    },
                )
            }
            deleteCreatedGroupedFolder(ctx, dir, groupedIntentSeq)
        }
        throw t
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
        outputName: String? = null,
        outputDirUri: Uri? = null,
        ciaProfile: CiaProfileAttempt,
        prepFailure: DecryptResult.Failure? = null,
    ): BatchItem = BatchItem(
        source = BatchSource.Direct(entry.uri),
        output = output,
        outputName = outputName,
        outputDirUri = outputDirUri,
        displayName = entry.name,
        inputSizeBytes = entry.size,
        verdict = verdict,
        isCia = entry.name.isCiaName(),
        inputName = entry.name,
        ciaProfile = ciaProfile,
        prepFailure = prepFailure,
    )
    val out = mutableListOf<BatchItem>()
    val usedOutNames = mutableSetOf<String>()
    // Listed once for the whole prep: a picked source sitting in
    // this folder is an existing name here, so its name is
    // refused as an output (uniquified) instead of deleted.
    val existingOutNames = listedOutNames(ctx, outDir)
    val decryptedStem = ctx.getString(R.string.fallback_decrypted_stem)
    for (entry in entries) {
        currentCoroutineContext().ensureActive()
        val baseName = entry.name.substringBeforeLast('.')
            .takeIf { it.isNotBlank() } ?: decryptedStem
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
        // already-decrypted no-op reserves no output name. An NDS
        // verdict decides from its carried info; a 3DS verdict
        // needs the header-only profile. A profile the tile
        // preview already settled rides on the entry and is
        // used as handed; otherwise it is sniffed here (preads
        // only -- a pipe input settles null and keeps its
        // reserved name). Either way the settled attempt --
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
        val reservedName = reserveBatchOutputName(
            baseName = baseName,
            fallbackStem = decryptedStem,
            verdictIsNds = verdict is NdsVerdict.Nds,
            format = format,
            ndsFormat = ndsFormat,
            template = template,
            usedOutNames = usedOutNames,
            existingOutNames = existingOutNames,
        )
        out.add(
            directItem(
                entry = entry,
                verdict = verdict,
                output = null,
                outputName = reservedName,
                outputDirUri = outDir.uri,
                ciaProfile = profileAttempt,
            ),
        )
    }
    return out
}

// Grouped-folder adoption registry: what the latest prep knows
// about each grouped folder uri -- the latest prep sequence to
// have adopted it (created it, or reused it as the target for its
// reserved names) and whether the app created the folder at all
// (and which prep created it). A cancelled prep's take-back runs
// unordered against the next prep (reset clears the preparing
// flag without joining the unwinding prep), and adoption
// reserves names only -- no file exists to prove the folder is
// live -- so emptiness alone cannot tell the delete apart from
// the prep that adopted the still-empty folder: the registry
// can. The origin half is what take-back needs when the creator
// prep is long gone: an adopter's items carry the folder's uri
// as created (appCreated) under the adopter's own sequence, so
// abandoning the adopter's items, or the adopter reserving
// nothing, still takes the app-created empty folder back --
// while a folder the user already had keeps origin false and is
// never taken back. The origin an adopter inherits is
// revalidated at its claim (adoptedFolderKeepsAppCreated): the
// registry lives for the process and keys by path on the
// external-storage provider, so a folder the user deleted and
// recreated empty at the same path would otherwise inherit
// appCreated and lose that folder to a later take-back. Claims
// and guarded deletes take groupedFolderLock only for their
// registry checks -- no provider IO (listing, existence, delete)
// runs under it, so a hung provider cannot wedge every prep and
// cleanup behind the monitor. A prep claims only after
// rechecking its recorded intent under the same lock, an adopting
// claim mints its sequence at claim time (never the intent
// sequence minted before the IO), and a take-back registration
// keeps max(existing, intent) -- latestSeq never regresses, so a
// superseded prep re-claiming late still reads Adopted. A
// guarded delete past its final recheck tombstones the folder
// key until its provider delete lands: claims refuse meanwhile
// (the resolution retries onto a uniquified sibling: its
// listing skips a marked folder outright) and the delete itself
// honours a live resolution intent for the folder name (the key
// the record carries, stamped only on a folder that intent could
// adopt -- see groupedFolderAdoptableByIntent), so claim and
// check-and-delete never interleave: the delete either lands
// before the claim (the resolution then finds no folder and
// creates its own) or after
// it (the delete sees a newer adopter, a live intent, or the
// tombstone -- and skips, or the claim retries). A sequence
// of 0 (an item built
// outside prep, or a non-grouped prep) records no adoption and
// deletes unguarded as before. The registry is keyed by
// groupedFolderKey (provider authority + document id), so the
// single document createDirectory returns and the rebuilt tree
// document a later prep reuses are the one folder here.
private val groupedFolderLock = Any()
private val groupedFolderAdoption = mutableMapOf<String, GroupedFolderOrigin>()
// Grouped folders whose guarded delete is in flight, keyed like
// the adoption registry: marked under groupedFolderLock at the
// delete's recheck (see deleteGroupedFolderGuarded), unmarked
// when the delete lands or refuses. A claim never adopts a
// marked folder (claimGroupedFolderLocked refuses it, and the
// resolution listing skips it, so the would-be adopter resolves
// onto a uniquified sibling instead): that is what lets the
// delete itself run outside the lock -- a provider hanging on
// deleteDocument then wedges only its own take-back, not every
// prep's claim and cleanup behind the monitor -- without the
// delete ever landing under a newer adopter.
private val groupedFolderDeleting = mutableSetOf<String>()

// Whether the folder at uri holds a guarded delete in flight
// (see groupedFolderDeleting): the resolution listing reads
// this to skip a dying folder outright, so a creating prep
// falls through to its own uniquified sibling instead of
// adopting a folder about to be unlinked.
private fun groupedFolderIsDeleting(uri: Uri): Boolean =
    synchronized(groupedFolderLock) {
        groupedFolderKey(uri) in groupedFolderDeleting
    }

// Live resolution intents, keyed by output folder + grouped name
// (groupedFolderKey of the output dir, the archive base name
// lowercased): the latest resolving prep's sequence per folder
// name, recorded under groupedFolderLock before its listing /
// creation IO and removed at its claim (or by the prep-catch
// cleanup when the prep dies resolving). A superseded prep
// rechecks its sequence against this map after its IO.
private val groupedFolderIntents = mutableMapOf<String, Long>()
private var nextGroupedFolderSeq = 0L

// One grouped folder's registry record: the latest adopter's
// sequence, and the folder's origin (app-created, by the prep
// sequence that created it; creatorSeq 0 when the folder
// pre-existed this process). createdModifiedMs is the folder's
// lastModified stamped at creation (0 when the provider reports
// none): the identity an adoption revalidates the origin against
// (see claimGroupedFolderLocked). intentKey is the resolution
// intent key (output folder + grouped name) this folder was
// claimed under: the guarded delete reads the live intent for
// that key, so a prep still resolving this folder name blocks a
// take-back even before it claims. Stamped only when the folder
// is one that intent could adopt (groupedFolderAdoptableByIntent:
// its name is the exact grouped base name) -- a uniquified
// sibling's registration carries null instead, so a live intent
// never blocks taking back a folder it can never adopt.
private data class GroupedFolderOrigin(
    val latestSeq: Long,
    val appCreated: Boolean,
    val creatorSeq: Long,
    val createdModifiedMs: Long = 0L,
    val intentKey: String? = null,
)

// Whether an adopted folder (found, not created by this claim)
// may keep an earlier claim's app-created origin. The registry
// is keyed by path on the external-storage provider, so a folder
// the user deleted and recreated at the same path inherits the
// entry: keeping the origin then would let a later take-back
// delete the user's own (still empty) folder, the delete the
// origin exists to prevent. The folder proves it is still the
// app's only when it holds nothing and its modification time is
// still the creation one the creator recorded -- contents
// written or removed since, a recreation, or a provider that
// reports no time all read as not proven, and the origin drops
// (the folder then simply is never taken back by an adopter; a
// created-here folder keeps its own claim's origin regardless).
internal fun adoptedFolderKeepsAppCreated(
    existingAppCreated: Boolean,
    existingCreatedModifiedMs: Long,
    folderModifiedMs: Long,
    folderNonEmpty: Boolean?,
): Boolean =
    existingAppCreated &&
        folderNonEmpty == false &&
        existingCreatedModifiedMs != 0L &&
        folderModifiedMs == existingCreatedModifiedMs

// Whether a folder claimed under a resolution intent may still be
// adopted by a prep resolving that intent: the resolution listing
// matches the exact grouped base name only (findGroupedFolderChild),
// so a provider-uniquified sibling ("Games (1)") can never be adopted
// by it -- a live intent for the base name must not block taking that
// sibling back, or one empty folder strands per both-preps-created
// race. A folder whose name the provider did not report reads
// adoptable: blocking its delete is the safe side (the take-back
// strands at worst; deleting under a resolver strands its reserved
// names). Pure, so the stamping rule is unit-testable.
internal fun groupedFolderAdoptableByIntent(
    folderName: String?,
    archiveBaseName: String,
): Boolean =
    folderName == null || folderName.equals(archiveBaseName, ignoreCase = true)

// Caller holds groupedFolderLock and passes the prep's intent
// sequence (minted when the intent was recorded, before the
// resolution IO). An adopting claim (adopt) mints its adopter
// sequence here, at claim time, so latestSeq orders by claim
// rather than by intent minting and never regresses when a
// forced (attempts>=3) claim carries a stale intent sequence; a
// take-back registration (adopt false: a superseded or failed
// prep recording the folder it created so its guarded delete
// can tell an adopter apart) keeps max(existing, intent), so a
// late re-claim never lowers the adopter a newer prep recorded
// and that prep's delete still reads Adopted. createdHere stamps
// the app-created origin only when no app-created origin already
// stands (a late claim never overwrites the creator identity);
// an adopted folder keeps the origin an earlier claim recorded
// only when adoptedFolderKeepsAppCreated revalidates it against
// the folder this claim found (folderModifiedMs / folderNonEmpty,
// gathered outside the lock by the caller -- a folder a user
// deleted and recreated at the same path, or one holding
// contents, drops the stale origin instead of inheriting it);
// with no earlier claim recorded it reads
// never-created-by-the-app (the folder pre-existed). A folder
// key tombstoned by a guarded delete in flight refuses (null):
// the adopting caller retries its resolution onto a
// uniquified sibling, a take-back caller finds a live
// tombstone in its own delete check. (A folder this claim
// created is a fresh document and never carries the mark,
// so the refusal is the found-folder case in practice.)
// Returns the effective adopter sequence and the folder's
// app-created origin, or null when the folder is being deleted.
// The caller stamps intentKey only when the folder is one that
// intent could adopt (groupedFolderAdoptableByIntent -- a
// uniquified sibling's registration carries null, so its guarded
// take-back is never blocked by that live intent); a carried-over
// record takes the caller's stamp as-is, so a null stamp clears a
// previous claim's key instead of resurrecting it.
private fun claimGroupedFolderLocked(
    ctx: Context,
    uri: Uri,
    createdHere: Boolean,
    seq: Long,
    folderModifiedMs: Long = 0L,
    folderNonEmpty: Boolean? = null,
    adopt: Boolean = false,
    intentKey: String? = null,
): Pair<Long, Boolean>? {
    val key = groupedFolderKey(uri)
    if (key in groupedFolderDeleting) return null
    val existing = groupedFolderAdoption[key]
    val effectiveSeq = if (adopt) {
        ++nextGroupedFolderSeq
    } else {
        maxOf(existing?.latestSeq ?: 0L, seq)
    }
    val origin = if (createdHere) {
        if (existing?.appCreated == true) {
            existing.copy(
                latestSeq = effectiveSeq,
                intentKey = intentKey,
            )
        } else {
            GroupedFolderOrigin(
                effectiveSeq, true, if (adopt) effectiveSeq else seq,
                createdModifiedMs = folderModifiedMs,
                intentKey = intentKey,
            )
        }
    } else {
        if (existing != null && adoptedFolderKeepsAppCreated(
                existing.appCreated,
                existing.createdModifiedMs,
                folderModifiedMs,
                folderNonEmpty,
            )
        ) {
            existing.copy(
                latestSeq = effectiveSeq,
                intentKey = intentKey,
            )
        } else {
            GroupedFolderOrigin(effectiveSeq, false, 0L, intentKey = intentKey)
        }
    }
    groupedFolderAdoption[key] = origin
    return effectiveSeq to origin.appCreated
}

// The modification time a grouped-folder claim records (at
// creation) or revalidates against (at adoption): the folder's
// own lastModified, 0 when the provider reports none or the
// query fails (an adoption then never revalidates -- see
// adoptedFolderKeepsAppCreated). A CancellationException
// rethrows, as the file's other listing catches do.
private fun groupedFolderLastModified(dir: DocumentFile): Long =
    try {
        dir.lastModified()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        0L
    }

// The display name a grouped-folder claim stamps adoptability from
// (groupedFolderAdoptableByIntent): the folder's own name, null when
// the provider reports none or the query fails (an unknown name reads
// adoptable there). A CancellationException rethrows, as
// groupedFolderLastModified does.
private fun groupedFolderName(dir: DocumentFile): String? =
    try {
        dir.name
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    }

// Whether the grouped folder holds anything at claim time, in
// the guarded delete's own shape (the one-query listing, its
// fallback on a listing that cannot query): null when neither
// listing answers, which the adoption revalidation reads as not
// proven. Runs outside groupedFolderLock like every listing.
private fun groupedFolderNonEmpty(ctx: Context, dir: DocumentFile): Boolean? {
    val children = listChildren(ctx, dir)
    if (children != null) return children.isNotEmpty()
    return try {
        dir.listFiles().isNotEmpty()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    }
}

private enum class GroupedFolderDelete { Deleted, Adopted, NotEmpty, Failed }

// Whether a guarded delete of the folder at key on behalf of
// seq must leave the folder standing, under groupedFolderLock:
// a delete of this folder is already in flight (tombstoned), a
// newer prep has adopted it (latestSeq moved past seq -- a
// folder with no record at all reads adopted for a sequenced
// caller, as before), or a prep is still resolving this folder
// name (the live intent the adoption record carries is another
// prep's: it may claim this very folder once its IO lands, so
// unlinking under it would strand its reserved names). The
// deleter's own live intent (seq itself) never blocks. The
// record carries that key only for a folder the intent could
// adopt (groupedFolderAdoptableByIntent), so taking back a
// uniquified sibling the deleter created is never blocked by a
// live intent it can never be adopted under.
private fun groupedFolderDeleteBlockedLocked(key: String, seq: Long): Boolean {
    if (key in groupedFolderDeleting) return true
    if (seq <= 0) return false
    val record = groupedFolderAdoption[key] ?: return true
    if (record.latestSeq != seq) return true
    val liveIntentSeq = record.intentKey?.let { groupedFolderIntents[it] }
    return liveIntentSeq != null && liveIntentSeq != seq
}

// Deletes the grouped folder at dirUri on behalf of the prep
// sequence seq: skipped (Adopted) when a newer prep has since
// adopted the folder, when a prep is still resolving the folder
// name, or when another guarded delete of it is in flight
// (groupedFolderDeleteBlockedLocked), skipped (NotEmpty, listing
// failure included) when it now holds anything -- a live job's
// outputs or the user's own files are never taken back -- and
// otherwise deleted, its adoption entry dropped with it so a
// later prep's fresh folder never inherits a stale claim. No
// provider IO runs under groupedFolderLock: the lock is held
// only for the registry checks and for tombstoning the folder
// key after the final recheck, so a hung provider listing or
// delete cannot wedge every prep and cleanup behind the
// monitor; the tombstone refuses claims while the delete runs
// outside it, closing the adoption race the unlocked listing
// and delete would otherwise open, and a concurrent take-back
// of the same folder leaves the delete to this call. A
// CancellationException from the listing rethrows instead of
// reading as NotEmpty (the file's other catches do the same):
// a cancelled caller must not have its folder take-back
// silently dropped.
private fun deleteGroupedFolderGuarded(
    ctx: Context,
    dirUri: Uri,
    seq: Long,
): Pair<GroupedFolderDelete, Throwable?> {
    val key = groupedFolderKey(dirUri)
    val blocked = synchronized(groupedFolderLock) {
        groupedFolderDeleteBlockedLocked(key, seq)
    }
    if (blocked) return GroupedFolderDelete.Adopted to null
    val dir = runCatching { DocumentFile.fromTreeUri(ctx, dirUri) }
        .getOrNull()
        ?: runCatching { DocumentFile.fromSingleUri(ctx, dirUri) }
            .getOrNull()
        ?: return GroupedFolderDelete.Failed to null
    val empty = try {
        val children = listChildren(ctx, dir)
        if (children != null) children.isEmpty() else dir.listFiles().isEmpty()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    }
    if (empty != true) return GroupedFolderDelete.NotEmpty to null
    // Final recheck and tombstone in one lock hold: past it, no
    // claim can adopt this folder until the provider delete
    // below lands and the tombstone lifts; a concurrent
    // take-back likewise leaves the delete to this call.
    val taking = synchronized(groupedFolderLock) {
        if (groupedFolderDeleteBlockedLocked(key, seq)) {
            false
        } else {
            groupedFolderDeleting.add(key)
            true
        }
    }
    if (!taking) return GroupedFolderDelete.Adopted to null
    try {
        val result = runCatching { dir.delete() }
        return if (result.getOrNull() == true) {
            synchronized(groupedFolderLock) {
                if (seq == 0L || groupedFolderAdoption[key]?.latestSeq == seq) {
                    groupedFolderAdoption.remove(key)
                }
            }
            GroupedFolderDelete.Deleted to null
        } else {
            GroupedFolderDelete.Failed to result.exceptionOrNull()
        }
    } finally {
        synchronized(groupedFolderLock) {
            groupedFolderDeleting.remove(key)
        }
    }
}

// Deletes the grouped folder prep created for an archive that
// reserved no output name, so it is not left empty in the
// destination. A delete() that refuses (returns false without
// throwing) leaks the empty folder just as a throwing one does:
// check the result and log the failure instead of discarding it
// silently, as deleteBatchOutputs below does for outputs. The
// delete itself is the guarded one above (seq is this prep's own
// adoption): a folder a newer prep has adopted, or that gained
// contents meanwhile, is left standing without an error line --
// it is no longer this prep's to take back.
private fun deleteCreatedGroupedFolder(
    ctx: Context,
    dir: DocumentFile,
    seq: Long,
) {
    val (outcome, failure) = deleteGroupedFolderGuarded(ctx, dir.uri, seq)
    if (outcome == GroupedFolderDelete.Failed) {
        // The name query rides the same dead provider that refused
        // the delete: resolve it guarded (uri fallback) so the
        // logging itself cannot throw and mask the prep failure
        // (or a CancellationException rethrown by the caller).
        val name = runCatching { dir.name }.getOrNull()
            ?: dir.uri.toString()
        Log.e(
            "cia3ds-batch",
            "could not delete empty grouped folder for $name: " +
                (failure?.message ?: "delete refused"),
            failure,
        )
        LogStream.appendUiLine(
            ctx,
            "ERR: could not delete empty grouped folder for $name",
        )
    }
}

// Deletes the pre-created outputs of items that will not be
// dispatched (prep superseded by a newer input, or the foreground
// service refusing to start), and the grouped folder prep
// created for them (BatchItem.createdDirUri) when it is still
// empty here -- an abandoned prep reserved names in it but no
// job ever wrote into it, so leaving it strands an empty folder
// in the user's output folder. The folder delete is
// adoption-guarded (deleteGroupedFolderGuarded below): it runs
// only while these items' prep is still the folder's latest
// adopter, so a take-back unordered against the next prep --
// which finds and reuses that still-empty folder and reserves
// names live items point into -- leaves the folder standing for
// the live prep instead of deleting it under them. That guard
// is what makes this safe for every caller, the async supersede
// cleanup included: the next prep's adoption claim, taken under
// the same lock, either lands first (this delete skips), or
// finds the folder already marked deleting by this delete
// (the claim is refused and its resolution retries onto a
// uniquified sibling), or lands after the delete outright
// (its resolution finds no folder here and creates its own).
// A deferred batch item
// created nothing yet -- prep reserves names only, and the
// service creates each output at its item's start -- so for
// batch items this takes no file back; a single-file item's
// picker-created output is the file still taken back here. Runs
// on the caller; DocumentFile deletes are binder calls, so
// callers dispatch it on IO.
fun deleteBatchOutputs(
    ctx: Context,
    items: List<BatchItem>,
) {
    items.forEach { item ->
        // A decided no-op item has no output to take back.
        item.output?.let { out ->
            // A delete() that refuses (returns false without
            // throwing) leaks the file just as a throwing one
            // does: check the result and log the failure instead
            // of discarding it silently.
            val result = runCatching {
                DocumentFile.fromSingleUri(ctx, out)?.delete()
            }
            if (result.getOrNull() != true) {
                val failure = result.exceptionOrNull()
                Log.e(
                    "cia3ds-batch",
                    "could not delete output for ${item.displayName}: " +
                        (failure?.message ?: "delete refused"),
                    failure,
                )
                LogStream.appendUiLine(
                    ctx,
                    "ERR: could not delete output for ${item.displayName}",
                )
            }
        }
    }
    // The app-created grouped folders these items were reserved
    // into, once each (folder uri with its items' prep's adoption
    // sequence -- an adopter's items carry an earlier prep's
    // folder under the adopter's sequence, from the registry
    // origin): reserved items of one archive share the one folder
    // they were named into. Checked and logged like the output
    // deletes above (deleteCreatedGroupedFolder's twin): a
    // refused delete leaks the empty folder just as a throwing
    // one does. Only undispatched items reach this cleanup, so
    // the folder holds nothing a job wrote -- and the delete is
    // the guarded one (deleteGroupedFolderGuarded): a folder a
    // newer prep has adopted since these items were reserved, or
    // that gained contents meanwhile, is left standing for its
    // live owner instead of being unlinked under it (see the
    // function comment).
    items.mapNotNull { item ->
        item.createdDirUri?.let { it to item.groupedFolderSeq }
    }.distinct().forEach { (dirUri, seq) ->
        val (outcome, failure) = deleteGroupedFolderGuarded(ctx, dirUri, seq)
        if (outcome == GroupedFolderDelete.Failed) {
            Log.e(
                "cia3ds-batch",
                "could not delete empty grouped folder $dirUri: " +
                    (failure?.message ?: "delete refused"),
                failure,
            )
            LogStream.appendUiLine(
                ctx,
                "ERR: could not delete empty grouped folder $dirUri",
            )
        }
    }
}

// Whether an item's output must be taken back: every result that
// is not Success wrote nothing usable into it -- either an
// unfinished ".part" (or, on a provider without rename, the
// truncated final-name file created directly), or the partial
// data an engine Failure ("rwt" open) left behind.
// AlreadyDecrypted takes its output back the same way. Pure, so
// the policy is unit-testable.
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
