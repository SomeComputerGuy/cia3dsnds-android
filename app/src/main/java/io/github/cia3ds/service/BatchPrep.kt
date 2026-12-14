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
import io.github.cia3ds.jni.WiiuOp
import io.github.cia3ds.jni.alreadyDecryptedNoOp
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.util.ArchiveEntryInfo
import io.github.cia3ds.util.ArchiveExtract
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.listSafChildren
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.archiveGroupedBaseName
import io.github.cia3ds.util.settleArchiveEntryVerdictDetailed
import io.github.cia3ds.util.WiiuFolderKind
import io.github.cia3ds.util.takeUtf8Bytes
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class MultiPickEntryInfo(
    val uri: Uri,
    val name: String,
    val size: Long,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
    val ciaProfile: CiaProfileAttempt = CiaProfileAttempt.NotTried,
    val wiiuKind: WiiuFolderKind? = null,
    val isWiiuDisc: Boolean = false,
) {
    val isWiiuEntry: Boolean
        get() = wiiuKind != null || isWiiuDisc
}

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
    val children = listSafChildren(ctx, treeUri, parentId)
    if (children == null) {
        Log.w("cia3ds-batch", "child listing query failed; falling back")
        return null
    }
    return children.map { ListedChild(it.name, it.id, it.isDir) }
}

internal fun listedOutNames(ctx: Context, targetDir: DocumentFile): Set<String> =
    listChildren(ctx, targetDir)?.map { child ->
        child.name.lowercase(Locale.ROOT)
    }?.toSet() ?: targetDir.listFiles()
        .mapNotNull { it.name?.lowercase(Locale.ROOT) }
        .toSet()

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
    verdictIsNds: Boolean,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    template: String,
    usedOutNames: MutableSet<String>,
    existingOutNames: Set<String>,
    wiiuOp: WiiuOp? = null,
): String {
    val candidate = when {
        wiiuOp != null -> applyTemplate(template, baseName, wiiuOp)
        verdictIsNds -> applyTemplate(template, baseName, ndsFormat)
        else -> applyTemplate(template, baseName, format)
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
            session = session,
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
                    }
                } else {
                    createdHere?.let { created ->
                        val createdModifiedMs = groupedFolderLastModified(created)
                        synchronized(groupedFolderLock) {
                            claimGroupedFolderLocked(
                                ctx, created.uri, createdHere = true,
                                seq = groupedIntentSeq,
                                folderModifiedMs = createdModifiedMs,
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
        val usedOutNames = mutableSetOf<String>()
        val existingOutNames = listedOutNames(ctx, targetDir)
        val decryptedStem = ctx.getString(R.string.fallback_decrypted_stem)
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val entryName = entry.name
            val entryFileName = entryName.substringAfterLast('/')
            val baseName = entryFileName.substringBeforeLast('.')
                .takeIf { it.isNotBlank() } ?: decryptedStem
            var verdict = entry.verdict
            if (verdict == NdsVerdict.Unknown) {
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
            if (alreadyDecryptedNoOp(verdict, entry.name, format, ndsFormat, null)) {
                out.add(archiveItem(entry = entry, verdict = verdict, output = null))
                continue
            }
            val reservedName = reserveBatchOutputName(
                baseName = baseName,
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
                    createdDirUri = appCreatedDir?.uri,
                    groupedFolderSeq = groupedSeq,
                ),
            )
        }
        if (out.none { it.outputName != null }) {
            appCreatedDir?.let { deleteCreatedGroupedFolder(ctx, it, groupedSeq) }
        }
        return out
    } catch (t: Throwable) {
        appCreatedDir?.let { deleteCreatedGroupedFolder(ctx, it, groupedSeq) }
        groupedIntentKey?.let { key ->
            synchronized(groupedFolderLock) {
                if (groupedFolderIntents[key] == groupedIntentSeq) {
                    groupedFolderIntents.remove(key)
                }
            }
        }
        createdDir?.takeIf { it !== appCreatedDir }?.let { dir ->
            val createdModifiedMs = groupedFolderLastModified(dir)
            synchronized(groupedFolderLock) {
                claimGroupedFolderLocked(
                    ctx, dir.uri, createdHere = true, seq = groupedIntentSeq,
                    folderModifiedMs = createdModifiedMs,
                )
            }
            deleteCreatedGroupedFolder(ctx, dir, groupedIntentSeq)
        }
        throw t
    }
}

suspend fun buildBatchItemsForDirect(
    ctx: Context,
    entries: List<MultiPickEntryInfo>,
    outDir: DocumentFile,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    template: String,
    wiiuOp: WiiuOp = WiiuOp.Wua,
): List<BatchItem> {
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
    val existingOutNames = listedOutNames(ctx, outDir)
    val decryptedStem = ctx.getString(R.string.fallback_decrypted_stem)
    for (entry in entries) {
        currentCoroutineContext().ensureActive()
        val baseName = entry.name.substringBeforeLast('.')
            .takeIf { it.isNotBlank() } ?: decryptedStem
        if (entry.wiiuKind != null) {
            val reservedName = reserveBatchOutputName(
                baseName = entry.name.takeIf { it.isNotBlank() } ?: decryptedStem,
                verdictIsNds = false,
                format = format,
                ndsFormat = ndsFormat,
                template = template,
                usedOutNames = usedOutNames,
                existingOutNames = existingOutNames,
                wiiuOp = WiiuOp.Wua,
            )
            out.add(
                BatchItem(
                    source = BatchSource.Folder(entry.uri, entry.wiiuKind),
                    output = null,
                    outputName = reservedName,
                    outputDirUri = outDir.uri,
                    displayName = entry.name,
                    inputSizeBytes = entry.size,
                    verdict = entry.verdict,
                    isCia = false,
                    inputName = entry.name,
                ),
            )
            continue
        }
        if (entry.isWiiuDisc) {
            val reservedName = reserveBatchOutputName(
                baseName = baseName,
                verdictIsNds = false,
                format = format,
                ndsFormat = ndsFormat,
                template = template,
                usedOutNames = usedOutNames,
                existingOutNames = existingOutNames,
                wiiuOp = wiiuOp,
            )
            out.add(
                BatchItem(
                    source = BatchSource.Direct(entry.uri),
                    output = null,
                    outputName = reservedName,
                    outputDirUri = outDir.uri,
                    displayName = entry.name,
                    inputSizeBytes = entry.size,
                    verdict = entry.verdict,
                    isCia = false,
                    wiiuOp = wiiuOp,
                    inputName = entry.name,
                ),
            )
            continue
        }
        var verdict = entry.verdict
        if (verdict == NdsVerdict.Unknown) {
            verdict = try {
                when (val sniff = Cia3ds.get(ctx).ndsInfo(entry.uri)) {
                    is NdsSniffResult.Nds -> NdsVerdict.Nds(sniff.info)
                    NdsSniffResult.NotNds -> NdsVerdict.NotNds
                    is NdsSniffResult.Failed -> NdsVerdict.Unknown
                }
            } catch (t: Throwable) {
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

private val groupedFolderLock = Any()
private val groupedFolderAdoption = mutableMapOf<String, GroupedFolderOrigin>()
private val groupedFolderIntents = mutableMapOf<String, Long>()
private var nextGroupedFolderSeq = 0L

private data class GroupedFolderOrigin(
    val latestSeq: Long,
    val appCreated: Boolean,
    val createdModifiedMs: Long = 0L,
)

private fun groupedFolderIsDeleting(uri: Uri): Boolean = false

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

private fun claimGroupedFolderLocked(
    ctx: Context,
    uri: Uri,
    createdHere: Boolean,
    seq: Long,
    folderModifiedMs: Long = 0L,
    folderNonEmpty: Boolean? = null,
    adopt: Boolean = false,
): Pair<Long, Boolean>? {
    val key = groupedFolderKey(uri)
    val existing = groupedFolderAdoption[key]
    val effectiveSeq = if (adopt) {
        ++nextGroupedFolderSeq
    } else {
        maxOf(existing?.latestSeq ?: 0L, seq)
    }
    val origin = if (createdHere) {
        if (existing?.appCreated == true) {
            GroupedFolderOrigin(effectiveSeq, true, existing.createdModifiedMs)
        } else {
            GroupedFolderOrigin(effectiveSeq, true, folderModifiedMs)
        }
    } else if (existing != null && adoptedFolderKeepsAppCreated(
            existing.appCreated,
            existing.createdModifiedMs,
            folderModifiedMs,
            folderNonEmpty,
        )
    ) {
        GroupedFolderOrigin(effectiveSeq, true, existing.createdModifiedMs)
    } else {
        GroupedFolderOrigin(effectiveSeq, false)
    }
    groupedFolderAdoption[key] = origin
    return effectiveSeq to origin.appCreated
}

private fun groupedFolderLastModified(dir: DocumentFile): Long =
    try {
        dir.lastModified()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        0L
    }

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

private fun groupedFolderDeleteBlockedLocked(key: String, seq: Long): Boolean {
    if (seq <= 0) return false
    val record = groupedFolderAdoption[key] ?: return true
    return record.latestSeq != seq
}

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
    val blockedAgain = synchronized(groupedFolderLock) {
        groupedFolderDeleteBlockedLocked(key, seq)
    }
    if (blockedAgain) return GroupedFolderDelete.Adopted to null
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
}

private fun deleteCreatedGroupedFolder(
    ctx: Context,
    dir: DocumentFile,
    seq: Long,
) {
    val (outcome, failure) = deleteGroupedFolderGuarded(ctx, dir.uri, seq)
    if (outcome == GroupedFolderDelete.Failed) {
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

fun deleteBatchOutputs(
    ctx: Context,
    items: List<BatchItem>,
) {
    items.forEach { item ->
        item.output?.let { out ->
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

internal fun shouldDeleteBatchOutput(result: DecryptResult): Boolean =
    result !is DecryptResult.Success

internal fun <T> unfinishedItems(items: List<T>, completedCount: Int): List<T> =
    items.drop(completedCount)
