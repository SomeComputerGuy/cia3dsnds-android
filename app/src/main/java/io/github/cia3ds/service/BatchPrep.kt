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

data class MultiPickEntryInfo(
    val uri: Uri,
    val name: String,
    val size: Long,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
    val ciaProfile: CiaProfileAttempt = CiaProfileAttempt.NotTried,
)

internal fun resolveBatchOutputName(
    candidate: String,
    usedOutNames: MutableSet<String>,
    existingOutNames: Set<String>,
): String {
    var outName = candidate
    val loweredCandidate = outName.lowercase(Locale.ROOT)
    if (loweredCandidate in usedOutNames || loweredCandidate in existingOutNames) {
        val stem = outName.substringBeforeLast('.', outName)
        val ext = outName.substringAfterLast('.', "")
        var n = 2
        while (true) {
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

internal data class ListedChild(
    val name: String,
    val documentId: String,
    val isDirectory: Boolean,
)

internal fun findGroupedFolderChild(
    children: List<ListedChild>,
    archiveBaseName: String,
): ListedChild? =
    children.firstOrNull {
        it.isDirectory && it.name.equals(archiveBaseName, ignoreCase = true)
    }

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

internal fun listedOutNames(ctx: Context, targetDir: DocumentFile): Set<String> =
    listChildren(ctx, targetDir)?.map { child ->
        child.name.lowercase(Locale.ROOT)
    }?.toSet() ?: targetDir.listFiles()
        .mapNotNull { it.name?.lowercase(Locale.ROOT) }
        .toSet()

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

private fun groupedFolderKey(uri: Uri): String {
    val documentId = try {
        DocumentsContract.getDocumentId(uri)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
    } ?: return uri.toString()
    return "${uri.authority}\u0000$documentId"
}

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
    stagedArchiveBytes: Long = 0L,
    onEntrySettled: ((ArchiveEntryInfo, NdsVerdict) -> Unit)? = null,
): List<BatchItem> {
    val archiveBaseName = archiveGroupedBaseName(archiveName)
    var createdDir: DocumentFile? = null
    var appCreatedDir: DocumentFile? = null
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
        stagedArchiveBytes = maxOf(
            stagedArchiveBytes, session.stagedBytesFor(archiveUri),
        ),
    )
    var groupedSeq = 0L
    var groupedIntentKey: String? = null
    var groupedIntentSeq = 0L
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
            val intentKey = groupedFolderKey(outDir.uri) + "\u0000" +
                archiveBaseName.lowercase(Locale.ROOT)
            groupedIntentKey = intentKey
            var resolved: DocumentFile? = null
            while (resolved == null) {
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
                if (stillLatest) {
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
                    } else {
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
