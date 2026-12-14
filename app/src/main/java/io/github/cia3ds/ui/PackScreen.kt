// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.cia3ds.BuildConfig
import io.github.cia3ds.R
import io.github.cia3ds.jni.BUNDLE_LIST_NOT_REGULAR_ERROR
import io.github.cia3ds.jni.BundleEntry
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.GamePreview
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.PreviewSniffResult
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.service.BatchLog
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchStart
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.CancelReason
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.service.LivePackPickTemps
import io.github.cia3ds.service.PackJobMode
import io.github.cia3ds.service.PackJobRequest
import io.github.cia3ds.service.PackPlatform
import io.github.cia3ds.service.PackPartRequest
import io.github.cia3ds.service.PackState
import io.github.cia3ds.service.UnpackEntryRequest
import io.github.cia3ds.jni.WiiuProbe
import io.github.cia3ds.jni.WiiuProbeState
import io.github.cia3ds.jni.WiiuFileFolderAccess
import io.github.cia3ds.jni.WiiuFolderTitle
import io.github.cia3ds.jni.WuaTitleInfo
import io.github.cia3ds.jni.WiiuOp
import io.github.cia3ds.service.WiiuPackPart
import io.github.cia3ds.service.WiiuPackSourceKind
import io.github.cia3ds.service.WiiuUnpackTitleRequest
import io.github.cia3ds.service.packSpaceCharges
import io.github.cia3ds.service.refreshedArchiveSession
import io.github.cia3ds.service.saturatingAdd
import io.github.cia3ds.service.stageUriToTemp
import io.github.cia3ds.service.wiiuPackSpaceCharges
import io.github.cia3ds.service.unpackSpaceCharges
import io.github.cia3ds.util.BundleVerdict
import io.github.cia3ds.util.ChooseKind
import io.github.cia3ds.util.MatchOutcome
import io.github.cia3ds.util.MatchPart
import io.github.cia3ds.util.PartSlot
import io.github.cia3ds.util.Refusal
import io.github.cia3ds.util.RefusalKind
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.buildBundleMetadata
import io.github.cia3ds.util.bundleEntryName
import io.github.cia3ds.util.bundleVerdict
import io.github.cia3ds.util.chooseKinds
import io.github.cia3ds.util.chooseOriginSlot
import io.github.cia3ds.util.ArchiveExtract
import io.github.cia3ds.util.ArchiveRefusal
import io.github.cia3ds.util.ArchiveScan
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.classifyPartSlot
import io.github.cia3ds.util.extractArchiveEntryToTemp
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.inputNeedsStaging
import io.github.cia3ds.util.openInputStreamCancellable
import io.github.cia3ds.util.isArchiveName
import io.github.cia3ds.util.isBundleName
import io.github.cia3ds.util.isDsiWareTitleId
import io.github.cia3ds.util.isNdsRomName
import io.github.cia3ds.util.isNoSpaceError
import io.github.cia3ds.util.isPackRomName
import io.github.cia3ds.util.WiiuFolderKind
import io.github.cia3ds.util.WiiuFolderPrep
import io.github.cia3ds.util.classifyWiiuPartSlot
import io.github.cia3ds.util.isWiiuImageName
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.matchParts
import io.github.cia3ds.util.matchWiiuParts
import io.github.cia3ds.util.prepareWiiuFolder
import io.github.cia3ds.util.wiiuTitleKind
import io.github.cia3ds.util.ARCHIVE_TMP_DIR_NAME
import io.github.cia3ds.util.WiiuArchiveTitle
import io.github.cia3ds.util.derivedPlatformIsWiiu
import io.github.cia3ds.util.wiiuArchiveRelPath
import io.github.cia3ds.util.WiiuArchiveStageFailure
import io.github.cia3ds.util.stageWiiuArchiveTitle
import io.github.cia3ds.util.wiiuArchiveProbeRel
import io.github.cia3ds.util.wiiuArchiveStageFailure
import io.github.cia3ds.util.wiiuTmdContentIds
import io.github.cia3ds.util.wiiuWuaIdentityMismatch
import io.github.cia3ds.util.wiiuArchiveTitle
import io.github.cia3ds.util.TreeFileRead
import io.github.cia3ds.util.WIIU_INSTALLED_ICON_CAP
import io.github.cia3ds.util.WIIU_INSTALLED_META_CAP
import io.github.cia3ds.util.WiiuInstalledProbe
import io.github.cia3ds.util.wiiuInstalledProbeFromReads
import io.github.cia3ds.util.readWiiuArchiveRootBytes
import io.github.cia3ds.util.WiiuZipFolderAccess
import io.github.cia3ds.util.wiiuZipOffsetsFor
import io.github.cia3ds.util.wiiuSpaceDestBytes
import io.github.cia3ds.util.WiiuPickStaging
import io.github.cia3ds.util.wiiuPickStaging
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.scanArchive
import io.github.cia3ds.util.suggestedBundleFileName
import io.github.cia3ds.util.sweepArchiveTmpDir
import io.github.cia3ds.util.upperTitleId
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PackPartInfo(
    val source: BatchSource,
    val displayName: String,
    val sizeBytes: Long,
    val titleId: String,
    val kind: TitleKind,
    val version: String,
    val alreadyDecrypted: Boolean,
    val container: String,
    val ncchVersion: Int,
    val contentSize: Long,
    val gameName: String?,
    val icon: Bitmap?,
    val wiiuKind: WiiuPackSourceKind? = null,
    val wiiuUri: Uri? = null,
    val wiiuTreeUri: Uri? = null,
    val wiiuFolderKind: WiiuFolderKind? = null,
    val wiiuArchivePrefix: String = "",
    val wiiuStagedBytes: Long = 0L,
    val wiiuDataBytes: Long = 0L,
    val wiiuFileCount: Int = 0,
    val wiiuInputSizeBytes: Long = 0L,
    val wiiuSession: StagedArchiveSession? = null,
    val wiiuStagedFile: File? = null,
) {
    fun toMatchPart(): MatchPart = MatchPart(
        titleId = titleId,
        kind = kind,
        container = container,
        isTwl = kind == TitleKind.TWL || isDsiWareTitleId(titleId),
        alreadyDecrypted = alreadyDecrypted,
    )
}

class PackSlotState(val id: Int, val labelRes: Int) {
    var part by mutableStateOf<PackPartInfo?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

data class BundlePickState(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val entries: List<BundleEntry>,
    val hasMoreThan50: Boolean,
    val selected: SnapshotStateMap<Int, Boolean>,
) {
    val selectedCount: Int get() = selected.values.count { it }

    val allSelected: Boolean get() = entries.isNotEmpty() &&
        selectedCount == entries.size
}

data class WuaPickState(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val titles: List<WuaTitleInfo>,
    val selected: SnapshotStateMap<Int, Boolean>,
    val stagedFile: File? = null,
) {
    var selectedCount by mutableStateOf(selected.values.count { it })
        private set

    val allSelected: Boolean get() = titles.isNotEmpty() &&
        selectedCount == titles.size

    fun setSelected(index: Int, checked: Boolean) {
        val was = selected[index] == true
        selected[index] = checked
        if (was != checked) {
            selectedCount += if (checked) 1 else -1
        }
    }
}

data class PackPendingSpace(
    val request: PackJobRequest,
    val available: Long,
    val needed: Long,
)

sealed interface PackPendingStart {
    val request: PackJobRequest
    data class Pack(override val request: PackJobRequest) : PackPendingStart
    data class Unpack(override val request: PackJobRequest) : PackPendingStart
}

private sealed interface PickOutcome {
    data class Part(val info: PackPartInfo) : PickOutcome
    data class Bundle(val bundle: BundlePickState) : PickOutcome
    data class WuaBundle(val bundle: WuaPickState) : PickOutcome
    data class Refused(val message: String) : PickOutcome
}

private sealed interface PickStage {
    data class Ready(
        val uri: Uri,
        val stagedFile: File?,
        val size: Long,
    ) : PickStage

    data class RefusedStage(val outcome: PickOutcome.Refused) : PickStage
}

class PackUiState(application: Application) : AndroidViewModel(application) {
    private val appContext: Context
        get() = getApplication<Application>()

    var platform by mutableStateOf<PackPlatform?>(null)

    val baseSlot = PackSlotState(0, R.string.pack_base_label)
    val updateSlot = PackSlotState(1, R.string.pack_update_label)
    val dlcSlots = mutableStateListOf<PackSlotState>()
    private var nextSlotId = 2

    var bundle by mutableStateOf<BundlePickState?>(null)

    var wuaBundle by mutableStateOf<WuaPickState?>(null)

    private var incomingGrantRelease: (() -> Unit)? = null

    private fun releaseIncomingGrant() {
        val release = incomingGrantRelease
        incomingGrantRelease = null
        release?.invoke()
    }

    var selectionGeneration by mutableStateOf(0)
        private set
    var pendingPickSlotId by mutableStateOf<Int?>(null)

    private val slotJobs = mutableMapOf<Int, Job>()

    private var slotJobsVersion by mutableStateOf(0)

    val anyLoading: Boolean
        get() {
            slotJobsVersion
            return baseSlot.loading || updateSlot.loading ||
                dlcSlots.any { it.loading } ||
                slotJobs.values.any { it.isActive }
        }

    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var serviceMirrorSettled by mutableStateOf(false)

    var packRunning by mutableStateOf(false)
    var packStopping by mutableStateOf(false)
    var decryptRunning by mutableStateOf(false)
    var packPercent by mutableStateOf(0)
    var packStatus by mutableStateOf("")
    var packLaunched by mutableStateOf(false)
    var runningPackMode by mutableStateOf<PackJobMode?>(null)
    var lastPackResult by mutableStateOf<DecryptResult?>(null)
    var packCancelReason by mutableStateOf<CancelReason?>(null)
    var lastPackMode by mutableStateOf<PackJobMode?>(null)
    var lastUnpackedCount by mutableStateOf(0)

    val packLogLines = mutableStateListOf<String>().apply { addAll(SessionInfo.header()) }
    var mirroredPackLog: BatchLog? = null
    var packLogSeen = 0
    val packListState = LazyListState()
    val packLogFollowing = mutableStateOf(true)

    val packControlsScrollState = ScrollState(0)
    var loggedRefusalText: String? = null

    var showStopDialog by mutableStateOf(false)
    var pendingLowSpace by mutableStateOf<PackPendingSpace?>(null)
    var checkingSpace by mutableStateOf(false)
    var pendingStart by mutableStateOf<PackPendingStart?>(null)
    val preStartBusy: Boolean
        get() = checkingSpace || pendingStart != null

    private fun refreshPlatformFromParts() {
        val isWiiu = derivedPlatformIsWiiu(
            baseSlot.part?.let { it.wiiuKind != null },
            updateSlot.part?.let { it.wiiuKind != null },
            dlcSlots.firstOrNull { it.part != null }?.part
                ?.let { it.wiiuKind != null },
        )
        platform = when {
            isWiiu != null -> if (isWiiu) {
                PackPlatform.WiiU
            } else {
                PackPlatform.ThreeDs
            }
            wuaBundle != null -> PackPlatform.WiiU
            bundle != null -> PackPlatform.ThreeDs
            else -> null
        }
    }

    fun matchOutcome(): MatchOutcome =
        if (platform == PackPlatform.WiiU) {
            val dlcs = dlcSlots.mapNotNull { it.part }
            if (dlcs.size > 1) {
                MatchOutcome.Refused(
                    io.github.cia3ds.util.Refusal(
                        RefusalKind.WiiuSecondDlc, dlcs[1].titleId,
                    ),
                )
            } else {
                matchWiiuParts(
                    baseSlot.part?.titleId,
                    updateSlot.part?.titleId,
                    dlcs.firstOrNull()?.titleId,
                )
            }
        } else {
            matchParts(
                baseSlot.part?.toMatchPart(),
                updateSlot.part?.toMatchPart(),
                dlcSlots.mapNotNull { it.part?.toMatchPart() },
            )
        }

    private fun slotById(id: Int): PackSlotState? =
        listOf(baseSlot, updateSlot).plus(dlcSlots).firstOrNull { it.id == id }

    private fun refusalErrorSlot(slot: PackSlotState): PackSlotState {
        if (bundle != null) return baseSlot
        if (slot === baseSlot || slot === updateSlot || slot in dlcSlots) {
            return slot
        }
        return dlcSlots.lastOrNull() ?: baseSlot
    }

    private fun bumpSelectionGeneration() {
        selectionGeneration += 1
        checkingSpace = false
    }

    private fun clearTerminalMirror() {
        lastPackResult = null
        packCancelReason = null
        lastPackMode = null
        lastUnpackedCount = 0
        packPercent = 0
        packStatus = ""
    }

    private fun resetPackLog() {
        packLogLines.clear()
        packLogLines.addAll(SessionInfo.header())
        mirroredPackLog = null
        packLogSeen = 0
        packLogFollowing.value = true
    }

    fun catchUpPackLog(log: BatchLog) {
        val sizeBefore = packLogLines.size
        if (mirroredPackLog !== log) {
            mirroredPackLog = log
            packLogLines.clear()
            packLogSeen = 0
            clearTerminalMirror()
        }
        val read = log.readFrom(packLogSeen)
        if (read.lines.isNotEmpty()) packLogLines.addAll(read.lines)
        packLogSeen = read.cursor
        if (packLogLines.size < sizeBefore) packLogFollowing.value = true
    }

    fun appendPackLogLine(line: String) {
        packLogLines += line
        LogStream.appendUiLine(appContext, line)
    }

    fun logRefusalOnce(refusalText: String?) {
        if (refusalText == loggedRefusalText) return
        loggedRefusalText = refusalText
        if (refusalText != null) appendPackLogLine(refusalText)
    }

    private suspend fun deleteOutput(uri: Uri) {
        val result = withContext(NonCancellable + Dispatchers.IO) {
            runCatching { DocumentFile.fromSingleUri(appContext, uri)?.delete() }
        }
        val failure = result.exceptionOrNull()
        if (failure != null) {
            Log.e(TAG, "pack output delete failed", failure)
        } else if (result.getOrNull() != true) {
            Log.e(TAG, "pack output delete refused")
        }
    }

    private fun deleteOutputAsync(uri: Uri) {
        cleanupScope.launch { deleteOutput(uri) }
    }

    private fun dropPendingStart() {
        when (val pending = pendingStart) {
            is PackPendingStart.Pack -> pending.request.output?.let { deleteOutputAsync(it) }
            is PackPendingStart.Unpack, null -> {}
        }
        pendingStart = null
    }

    private fun dropPendingLowSpace() {
        pendingLowSpace?.request?.output?.let { deleteOutputAsync(it) }
        pendingLowSpace = null
    }

    override fun onCleared() {
        val release = incomingGrantRelease
        incomingGrantRelease = null
        if (release != null) DecryptionService.releaseTransferredGrant(release)
        dropPendingStart()
        dropPendingLowSpace()
        baseSlot.part?.let { closePartSession(it) }
        updateSlot.part?.let { closePartSession(it) }
        dlcSlots.forEach { slot -> slot.part?.let { closePartSession(it) } }
        dropWuaBundle()
        super.onCleared()
    }

    private fun closePartSession(part: PackPartInfo, joinJob: Job? = null) {
        val sessions = listOfNotNull(
            (part.source as? BatchSource.ArchiveEntry)?.session,
            part.wiiuSession,
        )
        val stagedFile = part.wiiuStagedFile
        if (sessions.isEmpty() && stagedFile == null) return
        val deferredSessions = sessions
            .filter { LivePackPickTemps.deferCloseSession(it) }
            .toSet()
        val deferredFile = stagedFile != null &&
            LivePackPickTemps.deferDelete(stagedFile)
        cleanupScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { joinJob?.join() }
                sessions.forEach { session ->
                    if (session !in deferredSessions) {
                        runCatching { session.close() }
                    }
                }
                if (stagedFile != null && !deferredFile) {
                    runCatching { stagedFile.delete() }
                    LivePackPickTemps.unregister(stagedFile)
                }
            }
        }
    }

    private fun dropWuaBundle() {
        val stagedFile = wuaBundle?.stagedFile
        wuaBundle = null
        if (stagedFile != null &&
            !LivePackPickTemps.deferDelete(stagedFile)
        ) {
            cleanupScope.launch {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { stagedFile.delete() }
                    LivePackPickTemps.unregister(stagedFile)
                }
            }
        }
    }

    private fun resetSlot(slot: PackSlotState, exceptJob: Job? = null) {
        var sparedJob = false
        var cancelledJob: Job? = null
        slotJobs.remove(slot.id)?.let { job ->
            if (job !== exceptJob) {
                job.cancel()
                cancelledJob = job
            } else {
                slotJobs[slot.id] = job
                sparedJob = true
            }
        }
        slot.part?.let { closePartSession(it, cancelledJob) }
        slot.part = null
        if (!sparedJob) slot.loading = false
        slot.error = null
    }

    private fun cancelOrphanedSlotJobs(exceptJob: Job? = null) {
        val listedIds = mutableSetOf(baseSlot.id, updateSlot.id)
        dlcSlots.forEach { listedIds += it.id }
        val orphans = slotJobs.entries.filter { (slotId, job) ->
            job !== exceptJob && slotId !in listedIds
        }
        if (orphans.isEmpty()) return
        orphans.forEach { (slotId, job) ->
            slotJobs.remove(slotId)
            job.cancel()
        }
        slotJobsVersion += 1
    }

    private fun refreshEmptyDlcSlot() {
        if (dlcSlots.isEmpty() || dlcSlots.last().part != null) {
            dlcSlots += PackSlotState(nextSlotId++, R.string.pack_dlc_label)
        }
    }

    fun clearAllSlots() {
        releaseIncomingGrant()
        bumpSelectionGeneration()
        resetSlot(baseSlot)
        resetSlot(updateSlot)
        dlcSlots.toList().forEach { resetSlot(it) }
        dlcSlots.clear()
        cancelOrphanedSlotJobs()
        bundle = null
        dropWuaBundle()
        platform = null
        dropPendingStart()
        dropPendingLowSpace()
        clearTerminalMirror()
        packLaunched = false
    }

    fun clearSlot(slot: PackSlotState) {
        if (slot === baseSlot) {
            clearAllSlots()
            return
        }
        bumpSelectionGeneration()
        dropPendingStart()
        dropPendingLowSpace()
        resetSlot(slot)
        cancelOrphanedSlotJobs()
        if (slot !== updateSlot) {
            dlcSlots.remove(slot)
            refreshEmptyDlcSlot()
        }
        refreshPlatformFromParts()
        clearTerminalMirror()
        packLaunched = false
    }

    fun clearWuaBundle() {
        clearBundle()
    }

    fun setWuaSelected(index: Int, checked: Boolean) {
        wuaBundle?.setSelected(index, checked)
        dropPendingStart()
        dropPendingLowSpace()
        bumpSelectionGeneration()
        clearTerminalMirror()
        packLaunched = false
    }

    fun clearBundle() {
        clearAllSlots()
    }

    fun setEntrySelected(index: Int, checked: Boolean) {
        bundle?.let { it.selected[index] = checked }
        dropPendingStart()
        dropPendingLowSpace()
        bumpSelectionGeneration()
        clearTerminalMirror()
        packLaunched = false
    }

    fun resolvePicks(
        uris: List<Uri>,
        slotId: Int,
        knownBundle: Boolean = false,
        grantRelease: (() -> Unit)? = null,
    ) {
        val slot = slotById(slotId) ?: return
        slot.error = null
        slot.loading = true
        clearTerminalMirror()
        packLaunched = false
        slotJobs[slotId]?.cancel()
        var grantTransferred = false
        slotJobs[slotId] = viewModelScope.launch {
            try {
                for (uri in uris) {
                    var capturedOutcome: PickOutcome? = null
                    val outcome = try {
                        withContext(Dispatchers.IO) {
                            resolvePickIo(uri, slot, knownBundle)
                                .also { capturedOutcome = it }
                        }
                    } catch (t: CancellationException) {
                        (capturedOutcome as? PickOutcome.Part)?.let {
                            closePartSession(it.info)
                        }
                        (capturedOutcome as? PickOutcome.WuaBundle)
                            ?.bundle?.stagedFile?.let { staged ->
                                cleanupScope.launch {
                                    withContext(
                                        NonCancellable + Dispatchers.IO,
                                    ) {
                                        runCatching { staged.delete() }
                                        LivePackPickTemps.unregister(staged)
                                    }
                                }
                            }
                        throw t
                    } catch (t: Throwable) {
                        Log.e(TAG, "pack pick resolution failed", t)
                        null
                    }
                    if (slotJobs[slotId] !== coroutineContext[Job]) {
                        (outcome as? PickOutcome.Part)?.let {
                            closePartSession(it.info)
                        }
                        (outcome as? PickOutcome.WuaBundle)
                            ?.bundle?.stagedFile?.let { staged ->
                                cleanupScope.launch {
                                    withContext(
                                        NonCancellable + Dispatchers.IO,
                                    ) {
                                        runCatching { staged.delete() }
                                        LivePackPickTemps.unregister(staged)
                                    }
                                }
                            }
                        return@launch
                    }
                    when (outcome) {
                        null -> {
                            val msg = appContext.getString(
                                R.string.pack_refuse_unreadable,
                            )
                            refusalErrorSlot(slot).error = msg
                            appendPackLogLine(msg)
                        }
                        is PickOutcome.Refused -> {
                            refusalErrorSlot(slot).error = outcome.message
                            appendPackLogLine(outcome.message)
                        }
                        is PickOutcome.Part ->
                            installPart(slot, outcome.info, coroutineContext[Job])
                        is PickOutcome.Bundle -> {
                            installBundle(
                                outcome.bundle, coroutineContext[Job], grantRelease,
                            )
                            grantTransferred = true
                        }
                        is PickOutcome.WuaBundle -> {
                            installWuaBundle(
                                outcome.bundle, coroutineContext[Job], grantRelease,
                            )
                            grantTransferred = true
                        }
                    }
                }
            } finally {
                if (!grantTransferred) grantRelease?.invoke()
                if (slotJobs[slotId] === coroutineContext[Job]) {
                    slot.loading = false
                }
                slotJobsVersion += 1
            }
        }
    }

    private fun installPart(
        slot: PackSlotState,
        info: PackPartInfo,
        exceptJob: Job? = null,
    ) {
        val partIsWiiu = info.wiiuKind != null
        val presentIsWiiu = derivedPlatformIsWiiu(
            baseSlot.part?.let { it.wiiuKind != null },
            updateSlot.part?.let { it.wiiuKind != null },
            dlcSlots.firstOrNull { it.part != null }?.part
                ?.let { it.wiiuKind != null },
        ) ?: (platform == PackPlatform.WiiU)
        val platformClash = presentIsWiiu != partIsWiiu &&
            (baseSlot.part != null || updateSlot.part != null ||
                dlcSlots.any { it.part != null } ||
                platform != null)
        if (platformClash) {
            val msg = appContext.getString(R.string.pack_wiiu_refuse_mixed)
            slot.error = msg
            appendPackLogLine(msg)
            closePartSession(info)
            return
        }
        releaseIncomingGrant()
        dropPendingStart()
        dropPendingLowSpace()
        bumpSelectionGeneration()
        val classifier = if (partIsWiiu) {
            classifyWiiuPartSlot(info.titleId)
        } else {
            classifyPartSlot(info.titleId)
        }
        val target = classifier ?: when (slot) {
            baseSlot -> PartSlot.Base
            updateSlot -> PartSlot.Update
            else -> PartSlot.Dlc
        }
        when (target) {
            PartSlot.Base -> {
                if (baseSlot.part != null || bundle != null) {
                    resetSlot(baseSlot, exceptJob)
                    resetSlot(updateSlot, exceptJob)
                    dlcSlots.toList().forEach { resetSlot(it, exceptJob) }
                    dlcSlots.clear()
                    cancelOrphanedSlotJobs(exceptJob)
                }
                bundle = null
                dropWuaBundle()
                baseSlot.error = null
                baseSlot.part = info
                refreshEmptyDlcSlot()
            }
            PartSlot.Update -> {
                val existing = updateSlot.part
                if (existing != null) {
                    val msg = appContext.getString(
                        R.string.pack_refuse_second_update_not_added,
                        upperTitleId(existing.titleId),
                    )
                    refusalErrorSlot(slot).error = msg
                    appendPackLogLine(msg)
                    closePartSession(info)
                    return
                }
                bundle = null
                dropWuaBundle()
                updateSlot.error = null
                updateSlot.part = info
                refreshEmptyDlcSlot()
            }
            PartSlot.Dlc -> {
                if (partIsWiiu &&
                    dlcSlots.any { it.part != null }) {
                    val existing = dlcSlots.firstNotNullOf { it.part }
                    val msg = appContext.getString(
                        R.string.pack_wiiu_refuse_second_dlc_not_added,
                        upperTitleId(existing.titleId),
                    )
                    slot.error = msg
                    appendPackLogLine(msg)
                    closePartSession(info)
                    return
                }
                val originDlc = slot.takeIf {
                    it !== baseSlot && it !== updateSlot &&
                        it in dlcSlots && it.part == null
                }
                val dlcSlot = originDlc ?: dlcSlots.firstOrNull {
                    it.part == null && !it.loading
                } ?: PackSlotState(nextSlotId++, R.string.pack_dlc_label)
                    .also { dlcSlots += it }
                bundle = null
                dropWuaBundle()
                dlcSlot.error = null
                dlcSlot.part = info
                refreshEmptyDlcSlot()
            }
        }
        refreshPlatformFromParts()
        clearTerminalMirror()
        packLaunched = false
    }

    private fun installBundle(
        picked: BundlePickState,
        exceptJob: Job? = null,
        grantRelease: (() -> Unit)? = null,
    ) {
        releaseIncomingGrant()
        dropPendingStart()
        dropPendingLowSpace()
        bumpSelectionGeneration()
        resetSlot(baseSlot, exceptJob)
        resetSlot(updateSlot, exceptJob)
        dlcSlots.toList().forEach { resetSlot(it, exceptJob) }
        dlcSlots.clear()
        dropWuaBundle()
        platform = PackPlatform.ThreeDs
        cancelOrphanedSlotJobs(exceptJob)
        loggedRefusalText = null
        bundle = picked
        incomingGrantRelease = grantRelease
        clearTerminalMirror()
        packLaunched = false
    }

    private fun installWuaBundle(
        picked: WuaPickState,
        exceptJob: Job? = null,
        grantRelease: (() -> Unit)? = null,
    ) {
        releaseIncomingGrant()
        dropPendingStart()
        dropPendingLowSpace()
        bumpSelectionGeneration()
        val selfSlotId = slotJobs.entries
            .firstOrNull { it.value === exceptJob }?.key
        slotJobs.values.forEach { if (it !== exceptJob) it.cancel() }
        slotJobs.clear()
        if (selfSlotId != null && exceptJob != null) {
            slotJobs[selfSlotId] = exceptJob
        }
        resetSlot(baseSlot, exceptJob)
        resetSlot(updateSlot, exceptJob)
        dlcSlots.toList().forEach { resetSlot(it, exceptJob) }
        dlcSlots.clear()
        bundle = null
        platform = PackPlatform.WiiU
        dropWuaBundle()
        wuaBundle = picked
        incomingGrantRelease = grantRelease
        clearTerminalMirror()
        packLaunched = false
    }

    private fun refused(resId: Int, vararg args: Any): PickOutcome.Refused =
        PickOutcome.Refused(appContext.getString(resId, *args))

    private suspend fun resolvePickIo(
        uri: Uri,
        slot: PackSlotState,
        knownBundle: Boolean,
    ): PickOutcome {
        val engine = Cia3ds.get(appContext)
        val doc = runCatchingCancellable {
            DocumentFile.fromSingleUri(appContext, uri)
        }.getOrNull()
        val name = doc?.name ?: uri.lastPathSegment
            ?: appContext.getString(R.string.fallback_input_name)
        val size = runCatchingCancellable {
            doc?.length()?.takeIf { it > 0 } ?: -1L
        }.getOrDefault(-1L)

        if (name.lowercase(Locale.ROOT).endsWith(".wua")) {
            return resolveWuaIo(uri, name, size)
        }
        if (name.isBundleName() || knownBundle) {
            return resolveBundleIo(uri, name, size)
        }
        val prefix = runCatchingCancellable {
            engine.isBundlePrefix(uri)
        }.getOrNull()
        if (prefix == true) return resolveBundleIo(uri, name, size)
        if (name.isWiiuImageName()) {
            return resolveWiiuDiscIo(uri, name, size)
        }
        if (name.isArchiveName()) {
            val session = StagedArchiveSession()
            sweepArchiveTmpDir(appContext)
            val scan = try {
                scanArchive(appContext, uri, name, session)
            } catch (e: CancellationException) {
                session.close()
                throw e
            } catch (_: Throwable) {
                null
            }
            val wiiuArchive = if (scan == null) {
                null
            } else {
                try {
                    resolveWiiuArchiveIo(uri, name, size, session, scan)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    session.close()
                    return refused(
                        if (isNoSpaceError(t)) {
                            R.string.pack_error_stage_no_space
                        } else {
                            R.string.pack_wiiu_refuse_corrupt
                        },
                        name,
                    )
                }
            }
            if (wiiuArchive != null) return wiiuArchive
            session.close()
            return resolveArchiveIo(uri, name)
        }
        if (prefix == false && name.isNdsRomName()) {
            return refused(R.string.pack_refuse_nds)
        }

        val previewSniff =
            runCatchingCancellable { engine.preview(uri) }.getOrNull()
        previewFailedRefusal(previewSniff)?.let { return it }
        val preview = previewOrNull(previewSniff)
        if (preview == null) {
            val nds = runCatchingCancellable { engine.ndsInfo(uri) }.getOrNull()
            ndsFailedRefusal(nds)?.let { return it }
            if (nds is NdsSniffResult.Nds) return refused(R.string.pack_refuse_nds)
            if (!name.isPackRomName()) {
                return refused(R.string.pack_refuse_unsupported)
            }
            val needsStaging = inputNeedsStaging(appContext, uri)
            if (!needsStaging) {
                return refused(R.string.pack_refuse_unsupported)
            }
            val staged = File(
                appContext.cacheDir.resolve("cia3ds-pack-tmp"),
                "pack-${UUID.randomUUID()}.bin",
            )
            LivePackPickTemps.register(staged)
            try {
                val headResult = runCatchingCancellable {
                    stageHeadToTemp(uri, staged, PACK_ARCHIVE_HEAD_BYTES)
                }
                val headSize = headResult.getOrNull()
                if (headSize == null || headSize < 0L) {
                    val failure = headResult.exceptionOrNull()
                    if (failure != null) {
                        Log.w(TAG, "pack head stage failed", failure)
                        if (isNoSpaceError(failure)) {
                            return refused(
                                R.string.pack_error_stage_no_space,
                                name,
                            )
                        }
                        return refused(R.string.pack_refuse_unreadable)
                    }
                    return couldNotReadRefusal("cannot open input")
                }
                val stagedUri = Uri.fromFile(staged)
                val stagedSniff = runCatchingCancellable {
                    engine.preview(stagedUri)
                }.getOrNull()
                previewFailedRefusal(stagedSniff)?.let { return it }
                val stagedPreview = previewOrNull(stagedSniff)
                if (stagedPreview != null) {
                    return PickOutcome.Part(
                        packInfoFrom(
                            source = BatchSource.Direct(uri),
                            displayName = name,
                            sizeBytes = size,
                            preview = stagedPreview,
                        )
                    )
                }
                val stagedNds = runCatchingCancellable {
                    engine.ndsInfo(stagedUri)
                }.getOrNull()
                ndsFailedRefusal(stagedNds)?.let { return it }
                if (stagedNds is NdsSniffResult.Nds) {
                    return refused(R.string.pack_refuse_nds)
                }
                return refused(R.string.pack_refuse_unsupported)
            } finally {
                staged.delete()
                LivePackPickTemps.unregister(staged)
            }
        }
        return PickOutcome.Part(
            packInfoFrom(
                source = BatchSource.Direct(uri),
                displayName = name,
                sizeBytes = size,
                preview = preview,
            )
        )
    }

    private suspend fun stageHeadToTemp(
        uri: Uri,
        dest: File,
        maxBytes: Long,
    ): Long {
        val input = openInputStreamCancellable(appContext, uri) ?: return -1L
        dest.parentFile?.mkdirs()
        var copied = 0L
        val cancelJob = currentCoroutineContext()[Job]?.let { Job(it) }
        val cancelClose = cancelJob?.invokeOnCompletion {
            runCatching { input.close() }
        }
        try {
            input.use { ins ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (copied < maxBytes) {
                        currentCoroutineContext().ensureActive()
                        val wanted = minOf(
                            buf.size.toLong(),
                            maxBytes - copied,
                        ).toInt()
                        val read = ins.read(buf, 0, wanted)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        copied += read
                    }
                }
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw e
        } finally {
            cancelClose?.dispose()
            cancelJob?.cancel()
        }
        return copied
    }

    private fun previewOrNull(sniff: PreviewSniffResult?): GamePreview? =
        (sniff as? PreviewSniffResult.Preview)?.preview

    private fun couldNotReadRefusal(reason: String): PickOutcome.Refused =
        refused(
            if (reason == "cannot open input") {
                R.string.error_open_input
            } else {
                R.string.pack_refuse_unreadable
            },
        )

    private fun previewFailedRefusal(
        sniff: PreviewSniffResult?,
    ): PickOutcome.Refused? {
        val failed = sniff as? PreviewSniffResult.Failed ?: return null
        Log.e(TAG, "pack preview failed: ${failed.reason}")
        return couldNotReadRefusal(failed.reason)
    }

    private fun ndsFailedRefusal(
        sniff: NdsSniffResult?,
    ): PickOutcome.Refused? {
        val failed = sniff as? NdsSniffResult.Failed ?: return null
        Log.e(TAG, "pack NDS sniff failed: ${failed.reason}")
        return couldNotReadRefusal(failed.reason)
    }

    private fun packInfoFrom(
        source: BatchSource,
        displayName: String,
        sizeBytes: Long,
        preview: GamePreview,
        alreadyDecrypted: Boolean = preview.alreadyDecrypted,
    ): PackPartInfo = PackPartInfo(
        source = source,
        displayName = displayName,
        sizeBytes = sizeBytes,
        titleId = preview.titleId,
        kind = preview.kind,
        version = preview.version,
        alreadyDecrypted = alreadyDecrypted,
        container = preview.container,
        ncchVersion = preview.ncchVersion,
        contentSize = preview.contentSize,
        gameName = preview.name?.takeIf { it.isNotBlank() },
        icon = preview.icon,
    )

    private fun wiiuTicketRefusal(titleId: String): PickOutcome.Refused =
        refused(
            when (classifyWiiuPartSlot(titleId)) {
                PartSlot.Update -> R.string.pack_wiiu_refuse_ticket_update
                PartSlot.Dlc -> R.string.pack_wiiu_refuse_ticket_dlc
                else -> R.string.pack_wiiu_refuse_ticket_base
            },
        )

    private fun wiiuPartInfo(
        source: BatchSource,
        displayName: String,
        sizeBytes: Long,
        titleId: String,
        version: Int,
        container: String,
        alreadyDecrypted: Boolean,
        gameName: String?,
        kind: WiiuPackSourceKind,
        uri: Uri?,
        treeUri: Uri?,
        folderKind: WiiuFolderKind?,
        archivePrefix: String = "",
        stagedBytes: Long = 0L,
        dataBytes: Long = 0L,
        fileCount: Int = 0,
        inputSizeBytes: Long = 0L,
        session: StagedArchiveSession? = null,
        stagedFile: File? = null,
    ): PackPartInfo = PackPartInfo(
        source = source,
        displayName = displayName,
        sizeBytes = sizeBytes,
        titleId = titleId,
        kind = wiiuTitleKind(titleId),
        version = version.toString(),
        alreadyDecrypted = alreadyDecrypted,
        container = container,
        ncchVersion = 0,
        contentSize = sizeBytes,
        gameName = gameName?.takeIf { it.isNotBlank() },
        icon = null,
        wiiuKind = kind,
        wiiuUri = uri,
        wiiuTreeUri = treeUri,
        wiiuFolderKind = folderKind,
        wiiuArchivePrefix = archivePrefix,
        wiiuStagedBytes = stagedBytes,
        wiiuDataBytes = dataBytes,
        wiiuFileCount = fileCount,
        wiiuInputSizeBytes = inputSizeBytes,
        wiiuSession = session,
        wiiuStagedFile = stagedFile,
    )

    private suspend fun stageWiiuPickInput(
        uri: Uri,
        name: String,
        size: Long,
        fallbackRefusalRes: Int,
    ): PickStage {
        val needsStaging = runCatchingCancellable {
            inputNeedsStaging(appContext, uri)
        }.getOrDefault(true)
        if (!needsStaging) return PickStage.Ready(uri, null, size)
        val free = runCatchingCancellable {
            StatFs(appContext.cacheDir.path).availableBytes
        }.getOrNull()
        if (wiiuPickStaging(true, size, free) == WiiuPickStaging.NoSpace) {
            return PickStage.RefusedStage(
                refused(R.string.pack_error_stage_no_space, name),
            )
        }
        val staged = File(
            appContext.cacheDir.resolve("cia3ds-pack-tmp"),
            "pack-wiiu-${UUID.randomUUID()}.bin",
        )
        LivePackPickTemps.register(staged)
        try {
            val copied = stageUriToTemp(appContext, uri, staged)
            if (copied < 0L) {
                runCatching { staged.delete() }
                LivePackPickTemps.unregister(staged)
                return PickStage.RefusedStage(refused(fallbackRefusalRes))
            }
            return PickStage.Ready(Uri.fromFile(staged), staged, copied)
        } catch (e: CancellationException) {
            runCatching { staged.delete() }
            LivePackPickTemps.unregister(staged)
            throw e
        } catch (t: Throwable) {
            runCatching { staged.delete() }
            LivePackPickTemps.unregister(staged)
            return PickStage.RefusedStage(
                if (isNoSpaceError(t)) {
                    refused(R.string.pack_error_stage_no_space, name)
                } else {
                    refused(fallbackRefusalRes)
                },
            )
        }
    }

    private suspend fun resolveWuaIo(
        uri: Uri,
        name: String,
        size: Long,
    ): PickOutcome {
        val stage = stageWiiuPickInput(
            uri, name, size, R.string.pack_wiiu_refuse_not_wua,
        )
        if (stage is PickStage.RefusedStage) return stage.outcome
        stage as PickStage.Ready
        fun refusedStaged(resId: Int, vararg args: Any): PickOutcome.Refused {
            stage.stagedFile?.let {
                runCatching { it.delete() }
                LivePackPickTemps.unregister(it)
            }
            return refused(resId, *args)
        }
        val titles = try {
            Cia3ds.get(appContext).wiiuListWua(stage.uri)
        } catch (t: Throwable) {
            stage.stagedFile?.let {
                runCatching { it.delete() }
                LivePackPickTemps.unregister(it)
            }
            throw t
        } ?: return refusedStaged(R.string.pack_wiiu_refuse_corrupt)
        if (titles.isEmpty()) {
            return refusedStaged(R.string.pack_wiiu_refuse_not_wua)
        }
        if (titles.any { title ->
            wiiuWuaIdentityMismatch(
                rootTitleId = title.titleId,
                appTitleId = title.appTitleId.ifBlank { null },
                rootVersion = title.version,
                appVersion = title.appVersion.takeIf { it >= 0 },
            )
        }) {
            return refusedStaged(R.string.pack_wiiu_refuse_corrupt)
        }
        if (titles.size > 1) {
            val selected = mutableStateMapOf<Int, Boolean>()
            titles.indices.forEach { selected[it] = true }
            return PickOutcome.WuaBundle(
                WuaPickState(
                    stage.uri, name, stage.size, titles, selected,
                    stagedFile = stage.stagedFile,
                ),
            )
        }
        val title = titles.single()
        return PickOutcome.Part(
            wiiuPartInfo(
                source = BatchSource.Direct(stage.uri),
                displayName = name,
                sizeBytes = title.dataBytes,
                titleId = title.titleId,
                version = title.version,
                container = "wua",
                alreadyDecrypted = true,
                gameName = title.name.ifBlank { title.shortName },
                kind = WiiuPackSourceKind.Wua,
                uri = stage.uri,
                treeUri = null,
                folderKind = null,
                dataBytes = title.dataBytes,
                fileCount = title.fileCount,
                inputSizeBytes = if (stage.size >= 0) stage.size else 0L,
                stagedFile = stage.stagedFile,
            ),
        )
    }

    private suspend fun resolveWiiuDiscIo(
        uri: Uri,
        name: String,
        size: Long,
    ): PickOutcome {
        val stage = stageWiiuPickInput(
            uri, name, size, R.string.pack_wiiu_refuse_corrupt,
        )
        if (stage is PickStage.RefusedStage) return stage.outcome
        stage as PickStage.Ready
        fun refusedStaged(resId: Int): PickOutcome.Refused {
            stage.stagedFile?.let {
                runCatching { it.delete() }
                LivePackPickTemps.unregister(it)
            }
            return refused(resId)
        }
        val info = try {
            val engine = Cia3ds.get(appContext)
            val candidates = WiiuKeyStore.get(appContext).candidates()
            when (
                val probe = engine.wiiuProbe(
                    stage.uri, candidates.keys, candidates.titleIds,
                )
            ) {
                is WiiuProbe.Parsed -> probe.info
                is WiiuProbe.Failed ->
                    return refusedStaged(R.string.pack_wiiu_refuse_corrupt)
            }
        } catch (t: Throwable) {
            stage.stagedFile?.let {
                runCatching { it.delete() }
                LivePackPickTemps.unregister(it)
            }
            throw t
        }
        return when {
            info.state == WiiuProbeState.Ready && info.titles.size == 1 -> {
                val title = info.titles.single()
                PickOutcome.Part(
                    wiiuPartInfo(
                        source = BatchSource.Direct(stage.uri),
                        displayName = name,
                        sizeBytes = if (title.dataBytes > 0) {
                            title.dataBytes
                        } else if (stage.size >= 0) {
                            stage.size
                        } else {
                            info.fileSize
                        },
                        titleId = title.titleId,
                        version = title.version,
                        container = info.container.name.lowercase(Locale.ROOT),
                        alreadyDecrypted = false,
                        gameName = title.name.ifBlank { title.shortName },
                        kind = WiiuPackSourceKind.Disc,
                        uri = stage.uri,
                        treeUri = null,
                        folderKind = null,
                        dataBytes = title.dataBytes,
                        fileCount = title.fileCount,
                        inputSizeBytes = if (stage.size >= 0) {
                            stage.size
                        } else {
                            info.fileSize
                        },
                        stagedFile = stage.stagedFile,
                    ),
                )
            }
            info.state == WiiuProbeState.Ready ->
                refusedStaged(R.string.pack_wiiu_refuse_multi_gm)
            info.state == WiiuProbeState.NoDiscKey ->
                refusedStaged(R.string.pack_wiiu_refuse_no_disc_key)
            info.state == WiiuProbeState.NoTitleKey ->
                refusedStaged(R.string.pack_wiiu_refuse_no_title_key)
            else -> refusedStaged(R.string.pack_wiiu_refuse_corrupt)
        }
    }

    fun resolveWiiuFolder(treeUri: Uri, slotId: Int) {
        val slot = slotById(slotId) ?: return
        slot.error = null
        slot.loading = true
        clearTerminalMirror()
        packLaunched = false
        slotJobs[slotId]?.cancel()
        slotJobs[slotId] = viewModelScope.launch {
            try {
                val outcome = try {
                    withContext(Dispatchers.IO) {
                        resolveWiiuFolderIo(treeUri)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "Wii U folder pick resolution failed", t)
                    null
                }
                if (slotJobs[slotId] !== coroutineContext[Job]) return@launch
                when (outcome) {
                    null -> {
                        val msg = appContext.getString(
                            R.string.wiiu_folder_probe_failed,
                        )
                        slot.error = msg
                        appendPackLogLine(msg)
                    }
                    is PickOutcome.Refused -> {
                        slot.error = outcome.message
                        appendPackLogLine(outcome.message)
                    }
                    is PickOutcome.Part ->
                        installPart(slot, outcome.info, coroutineContext[Job])
                    else -> Unit
                }
            } finally {
                if (slotJobs[slotId] === coroutineContext[Job]) {
                    slot.loading = false
                }
            }
        }
    }

    private suspend fun resolveWiiuFolderIo(treeUri: Uri): PickOutcome {
        val engine = Cia3ds.get(appContext)
        val prep = runCatchingCancellable {
            prepareWiiuFolder(appContext, treeUri)
        }.getOrNull() ?: return refused(R.string.wiiu_folder_probe_failed)
        val title = when (prep) {
            is WiiuFolderPrep.Title -> prep
            WiiuFolderPrep.NotTitle ->
                return refused(R.string.wiiu_folder_not_title)
            WiiuFolderPrep.SeveralTitles ->
                return refused(R.string.wiiu_folder_pick_one)
            WiiuFolderPrep.Failed ->
                return refused(R.string.wiiu_folder_probe_failed)
        }
        val candidates = WiiuKeyStore.get(appContext).candidates()
        val info = when (
            val probe = engine.wiiuProbeFolder(
                title.title, candidates.keys, candidates.titleIds,
            )
        ) {
            is WiiuProbe.Parsed -> probe.info
            is WiiuProbe.Failed ->
                return refused(R.string.wiiu_folder_probe_failed)
        }
        if (info.state != WiiuProbeState.Ready || info.titles.isEmpty()) {
            if (info.state == WiiuProbeState.NoTitleKey &&
                title.kind == WiiuFolderKind.Nus) {
                val ticket = title.title.ticket
                if (ticket == null || ticket.isEmpty()) {
                    val tid = info.titles.firstOrNull()?.titleId
                    if (!tid.isNullOrBlank()) return wiiuTicketRefusal(tid)
                }
            }
            return refused(
                if (info.state == WiiuProbeState.NoTitleKey) {
                    R.string.pack_wiiu_refuse_no_title_key
                } else {
                    R.string.pack_wiiu_refuse_corrupt
                },
            )
        }
        val probed = info.titles.first()
        val displayName = io.github.cia3ds.util.wiiuTreeDisplayName(
            appContext, treeUri,
        )
        return PickOutcome.Part(
            wiiuPartInfo(
                source = BatchSource.Folder(treeUri, title.kind),
                displayName = displayName,
                sizeBytes = if (info.dataBytes > 0) {
                    info.dataBytes
                } else {
                    title.sizeBytes
                },
                titleId = probed.titleId,
                version = probed.version,
                container = info.container.name.lowercase(Locale.ROOT),
                alreadyDecrypted = title.kind == WiiuFolderKind.Installed,
                gameName = probed.name.ifBlank { probed.shortName },
                kind = WiiuPackSourceKind.Folder,
                uri = null,
                treeUri = treeUri,
                folderKind = title.kind,
                dataBytes = if (info.dataBytes > 0) {
                    info.dataBytes
                } else if (title.kind == WiiuFolderKind.Installed &&
                    title.sizeBytes > 0L
                ) {
                    title.sizeBytes
                } else {
                    probed.dataBytes
                },
                fileCount = if (probed.fileCount > 0) {
                    probed.fileCount
                } else if (title.kind == WiiuFolderKind.Installed &&
                    title.sizeBytes > 0L
                ) {
                    title.fileCount
                } else {
                    probed.fileCount
                },
                inputSizeBytes = title.sizeBytes,
            ),
        )
    }

    private suspend fun resolveWiiuArchiveIo(
        uri: Uri,
        name: String,
        @Suppress("UNUSED_PARAMETER") size: Long,
        session: StagedArchiveSession,
        scan: ArchiveScan,
    ): PickOutcome? {
        val entries = (scan as? ArchiveScan.Entries)?.entries ?: return null
        val prefix = when (val found = wiiuArchiveTitle(entries.map { it.name })) {
            WiiuArchiveTitle.None -> return null
            WiiuArchiveTitle.MultiTitle -> {
                session.close()
                return refused(R.string.pack_wiiu_refuse_archive_multi)
            }
            WiiuArchiveTitle.DuplicateTmd -> {
                session.close()
                return refused(R.string.pack_wiiu_refuse_corrupt)
            }
            is WiiuArchiveTitle.Title -> found.prefix
            is WiiuArchiveTitle.Installed -> {
                return resolveWiiuInstalledArchiveIo(
                    uri, name, session, entries, found.prefix,
                )
            }
        }
        var handedOff = false
        var stagedDir: File? = null
        try {
            val under = entries.filter {
                wiiuArchiveRelPath(it.name, prefix) != null
            }
            val zipOffsets = wiiuZipOffsetsFor(
                appContext, uri, session, entries, name,
            )
            val storedRels = if (zipOffsets != null) {
                entries.filter { it.stored }.mapNotNullTo(HashSet()) {
                    wiiuArchiveRelPath(it.name, prefix)
                }
            } else {
                emptySet()
            }
            val dir = File(
                appContext.cacheDir,
                "$ARCHIVE_TMP_DIR_NAME/wiiu-${UUID.randomUUID()}",
            ).apply { mkdirs() }
            stagedDir = dir
            session.trackTempFile(dir)
            fun stagedBytes(fileName: String): ByteArray? {
                val file = dir.listFiles()?.firstOrNull {
                    it.isFile &&
                        it.name.lowercase(Locale.ROOT) == fileName
                } ?: return null
                if (file.length() !in 1..1024 * 1024L) return null
                return try {
                    file.readBytes()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
            suspend fun stageProbe(
                include: (rel: String) -> Boolean,
            ): PickOutcome.Refused? {
                val staged = stageWiiuArchiveTitle(
                    appContext, uri, name, session, entries, prefix, dir,
                ) { rel -> include(rel) && rel !in storedRels }
                if (staged is ArchiveExtract.Refused) {
                    return if (wiiuArchiveStageFailure(
                        staged.reason,
                    ) == WiiuArchiveStageFailure.NoSpace
                    ) {
                        refused(R.string.pack_error_stage_no_space, name)
                    } else {
                        refused(R.string.pack_wiiu_refuse_corrupt)
                    }
                }
                return null
            }
            val tmdEntry = entries.firstOrNull { entry ->
                wiiuArchiveRelPath(entry.name, prefix)
                    ?.equals("title.tmd", ignoreCase = true) == true
            }
            val probeIds: Set<Int> = if (tmdEntry == null) {
                emptySet()
            } else {
                when (val head = extractArchiveEntryToTemp(
                    appContext, uri, name, tmdEntry.index, tmdEntry.name,
                    entrySize = tmdEntry.size, kind = tmdEntry.kind,
                    session = session, maxBytes = WIIU_TMD_HEAD_BYTES,
                )) {
                    is ArchiveExtract.Extracted -> {
                        try {
                            if (head.file.length() in 1..WIIU_TMD_HEAD_BYTES) {
                                wiiuTmdContentIds(head.file.readBytes())
                                    ?.let { byIndex ->
                                        setOfNotNull(byIndex[0], byIndex[1])
                                    } ?: emptySet()
                            } else {
                                emptySet()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            emptySet()
                        } finally {
                            runCatching { head.file.delete() }
                        }
                    }
                    is ArchiveExtract.Refused -> {
                        return if (wiiuArchiveStageFailure(
                            head.reason,
                        ) == WiiuArchiveStageFailure.NoSpace
                        ) {
                            refused(R.string.pack_error_stage_no_space, name)
                        } else {
                            refused(R.string.pack_wiiu_refuse_corrupt)
                        }
                    }
                }
            }
            stageProbe { rel -> wiiuArchiveProbeRel(rel, probeIds) }
                ?.let { return it }
            val candidates = WiiuKeyStore.get(appContext).candidates()
            var probedInfo: io.github.cia3ds.jni.WiiuInfo? = null
            var probedTicket: ByteArray? = null
            suspend fun probeStaged(): Boolean {
                val tmdBytes = stagedBytes("title.tmd")
                    ?: if (zipOffsets != null) {
                        readWiiuArchiveRootBytes(
                            appContext, uri, name, session, entries, prefix,
                            "title.tmd", 1024 * 1024,
                        )
                    } else {
                        null
                    }
                if (tmdBytes == null) {
                    probedInfo = null
                    return false
                }
                val ticketBytes = stagedBytes("title.tik")
                    ?: stagedBytes("cetk")
                    ?: if (zipOffsets != null) {
                        readWiiuArchiveRootBytes(
                            appContext, uri, name, session, entries, prefix,
                            "title.tik", 1024 * 1024,
                        ) ?: readWiiuArchiveRootBytes(
                            appContext, uri, name, session, entries, prefix,
                            "cetk", 1024 * 1024,
                        )
                    } else {
                        null
                    }
                probedTicket = ticketBytes
                val access = if (zipOffsets != null) {
                    WiiuZipFolderAccess(
                        appContext, uri, session, entries, prefix, dir,
                        zipOffsets,
                    )
                } else {
                    WiiuFileFolderAccess(dir)
                }
                return when (
                    val probe = Cia3ds.get(appContext).wiiuProbeFolder(
                        WiiuFolderTitle.nus(access, tmdBytes, ticketBytes),
                        candidates.keys, candidates.titleIds,
                    )
                ) {
                    is WiiuProbe.Parsed -> {
                        probedInfo = probe.info
                        false
                    }
                    is WiiuProbe.Failed -> true
                }
            }
            if (probeStaged()) {
                return refused(R.string.wiiu_folder_probe_failed)
            }
            var info = probedInfo
                ?: return refused(R.string.pack_wiiu_refuse_corrupt)
            if (info.state == WiiuProbeState.Corrupt) {
                stageProbe { true }?.let { return it }
                if (probeStaged()) {
                    return refused(R.string.wiiu_folder_probe_failed)
                }
                info = probedInfo
                    ?: return refused(R.string.pack_wiiu_refuse_corrupt)
            }
            if (info.state != WiiuProbeState.Ready || info.titles.isEmpty()) {
                if (info.state == WiiuProbeState.NoTitleKey &&
                    (probedTicket == null || probedTicket!!.isEmpty())
                ) {
                    val tid = info.titles.firstOrNull()?.titleId
                    if (!tid.isNullOrBlank()) return wiiuTicketRefusal(tid)
                }
                return refused(
                    if (info.state == WiiuProbeState.NoTitleKey) {
                        R.string.pack_wiiu_refuse_no_title_key
                    } else {
                        R.string.pack_wiiu_refuse_corrupt
                    },
                )
            }
            val probed = info.titles.first()
            val staged = under.sumOf { it.size.coerceAtLeast(0L) }
            val dataBytes = if (info.dataBytes > 0) {
                info.dataBytes
            } else {
                probed.dataBytes
            }
            val part = PickOutcome.Part(
                wiiuPartInfo(
                    source = BatchSource.Direct(uri),
                    displayName = name,
                    sizeBytes = if (dataBytes > 0) dataBytes else staged,
                    titleId = probed.titleId,
                    version = probed.version,
                    container = "nus",
                    alreadyDecrypted = false,
                    gameName = probed.name.ifBlank { probed.shortName },
                    kind = WiiuPackSourceKind.ArchivedFolder,
                    uri = uri,
                    treeUri = null,
                    folderKind = null,
                    archivePrefix = prefix,
                    stagedBytes = if (zipOffsets != null) {
                        under.filter { !it.stored }
                            .sumOf { it.size.coerceAtLeast(0L) }
                    } else {
                        staged
                    },
                    dataBytes = dataBytes,
                    fileCount = probed.fileCount,
                    inputSizeBytes = staged,
                    session = session,
                ),
            )
            handedOff = true
            return part
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return refused(
                if (isNoSpaceError(t)) {
                    R.string.pack_error_stage_no_space
                } else {
                    R.string.pack_wiiu_refuse_corrupt
                },
                name,
            )
        } finally {
            stagedDir?.let {
                runCatching { it.deleteRecursively() }
                session.untrackTempFile(it)
            }
            if (!handedOff) session.close()
        }
    }

    private suspend fun resolveWiiuInstalledArchiveIo(
        uri: Uri,
        name: String,
        session: StagedArchiveSession,
        entries: List<io.github.cia3ds.util.ArchiveEntryInfo>,
        prefix: String,
    ): PickOutcome {
        var handedOff = false
        try {
            val under = entries.filter {
                wiiuArchiveRelPath(it.name, prefix) != null
            }
            suspend fun readIdentity(
                rel: String,
                capBytes: Int,
            ): TreeFileRead? {
                val entry = under.firstOrNull { entry ->
                    wiiuArchiveRelPath(entry.name, prefix)
                        ?.equals(rel, ignoreCase = true) == true
                } ?: return null
                if (entry.size > capBytes) return TreeFileRead.TooLarge
                return when (val extracted = extractArchiveEntryToTemp(
                    appContext, uri, name, entry.index, entry.name,
                    entrySize = entry.size, kind = entry.kind,
                    session = session,
                )) {
                    is ArchiveExtract.Extracted -> {
                        try {
                            if (extracted.file.length() > capBytes) {
                                TreeFileRead.TooLarge
                            } else {
                                TreeFileRead.Ok(extracted.file.readBytes())
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            TreeFileRead.Unreadable
                        } finally {
                            session.dropTempFile(extracted.file)
                        }
                    }
                    is ArchiveExtract.Refused -> TreeFileRead.Unreadable
                }
            }
            val probe = wiiuInstalledProbeFromReads(
                readIdentity("code/app.xml", WIIU_INSTALLED_META_CAP),
                readIdentity("meta/meta.xml", WIIU_INSTALLED_META_CAP),
                readIdentity("meta/iconTex.tga", WIIU_INSTALLED_ICON_CAP),
            )
            val info = when (probe) {
                WiiuInstalledProbe.Failed ->
                    return refused(R.string.wiiu_folder_probe_failed)
                is WiiuInstalledProbe.Settled -> probe.info
            }
            if (info.state != WiiuProbeState.Ready || info.titles.isEmpty()) {
                return refused(R.string.pack_wiiu_refuse_corrupt)
            }
            val probed = info.titles.first()
            val plainEntries = under.filter { entry ->
                val first = wiiuArchiveRelPath(entry.name, prefix)
                    ?.split('/')?.firstOrNull()?.lowercase(Locale.ROOT)
                first == "code" || first == "content" || first == "meta"
            }
            val staged = under.sumOf { it.size.coerceAtLeast(0L) }
            val dataBytes = plainEntries.sumOf { it.size.coerceAtLeast(0L) }
            handedOff = true
            return PickOutcome.Part(
                wiiuPartInfo(
                    source = BatchSource.Direct(uri),
                    displayName = name,
                    sizeBytes = if (dataBytes > 0) dataBytes else staged,
                    titleId = probed.titleId,
                    version = probed.version,
                    container = info.container.name.lowercase(Locale.ROOT),
                    alreadyDecrypted = true,
                    gameName = probed.name.ifBlank { probed.shortName },
                    kind = WiiuPackSourceKind.ArchivedFolder,
                    uri = uri,
                    treeUri = null,
                    folderKind = WiiuFolderKind.Installed,
                    archivePrefix = prefix,
                    stagedBytes = staged,
                    dataBytes = dataBytes,
                    fileCount = plainEntries.size,
                    inputSizeBytes = staged,
                    session = session,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return refused(
                if (isNoSpaceError(t)) {
                    R.string.pack_error_stage_no_space
                } else {
                    R.string.pack_wiiu_refuse_corrupt
                },
                name,
            )
        } finally {
            if (!handedOff) session.close()
        }
    }

    private suspend fun resolveArchiveIo(uri: Uri, archiveName: String): PickOutcome {
        val engine = Cia3ds.get(appContext)
        val session = StagedArchiveSession()
        sweepArchiveTmpDir(appContext)
        val settledScan = try {
            scanArchive(appContext, uri, archiveName, session)
        } catch (t: CancellationException) {
            session.close()
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "pack archive scan failed", t)
            session.close()
            return PickOutcome.Refused(
                archiveRefusalText(
                    appContext,
                    if (isNoSpaceError(t)) {
                        ArchiveRefusal.NotEnoughSpace
                    } else {
                        ArchiveRefusal.Unreadable
                    },
                ),
            )
        }
        var handedOff = false
        try {
            val entries = when (settledScan) {
                is ArchiveScan.Refused -> {
                    return PickOutcome.Refused(
                        archiveRefusalText(appContext, settledScan.reason, settledScan.neededBytes, settledScan.limitBytes),
                    )
                }
                is ArchiveScan.Entries -> settledScan.entries
            }
            if (entries.any { it.name.isBundleName() }) {
                return refused(R.string.pack_refuse_zip_bundle)
            }
            val candidates = entries.filter { it.name.isPackRomName() }
            if (candidates.isEmpty()) {
                return refused(R.string.pack_refuse_zip_none)
            }
            if (candidates.size > 1) {
                return refused(R.string.pack_refuse_zip_multi, candidates.size)
            }
            val entry = candidates.single()
            fun archiveSource() = BatchSource.ArchiveEntry(
                archiveUri = uri,
                archiveName = archiveName,
                entryName = entry.name,
                entryIndex = entry.index,
                kind = entry.kind,
                session = session,
            )
            fun extractRefused(extract: ArchiveExtract.Refused): PickOutcome.Refused {
                return PickOutcome.Refused(
                    archiveRefusalText(appContext, extract.reason, extract.neededBytes, extract.limitBytes),
                )
            }
            fun extractThrew(failure: Throwable?): PickOutcome.Refused {
                if (failure != null) {
                    Log.w(TAG, "pack archive extract failed", failure)
                    if (isNoSpaceError(failure)) {
                        return PickOutcome.Refused(
                            archiveRefusalText(
                                appContext, ArchiveRefusal.NotEnoughSpace,
                            ),
                        )
                    }
                    return refused(R.string.pack_refuse_unreadable)
                }
                return refused(R.string.pack_refuse_unsupported)
            }
            val headResult = runCatchingCancellable {
                extractArchiveEntryToTemp(
                    appContext, uri, archiveName, entry.index, entry.name,
                    entrySize = entry.size,
                    kind = entry.kind, session = session,
                    maxBytes = PACK_ARCHIVE_HEAD_BYTES,
                )
            }
            val headTmp = when (val head = headResult.getOrNull()) {
                is ArchiveExtract.Extracted -> head.file
                is ArchiveExtract.Refused -> return extractRefused(head)
                null -> return extractThrew(headResult.exceptionOrNull())
            }
            try {
                val headSniff = runCatchingCancellable {
                    engine.preview(Uri.fromFile(headTmp))
                }.getOrNull()
                previewFailedRefusal(headSniff)?.let { return it }
                val headPreview = previewOrNull(headSniff)
                if (headPreview != null) {
                    val truncated = entry.size > PACK_ARCHIVE_HEAD_BYTES &&
                        headPreview.container != "ncch"
                    val partOutcome = PickOutcome.Part(
                        packInfoFrom(
                            source = archiveSource(),
                            displayName = entry.name.substringAfterLast('/'),
                            sizeBytes = entry.size,
                            preview = headPreview,
                            alreadyDecrypted =
                                headPreview.alreadyDecrypted && !truncated,
                        )
                    )
                    handedOff = true
                    return partOutcome
                }
                val headUri = Uri.fromFile(headTmp)
                val headNds = runCatchingCancellable {
                    engine.ndsInfo(headUri)
                }.getOrNull()
                ndsFailedRefusal(headNds)?.let { return it }
                if (headNds is NdsSniffResult.Nds) {
                    return refused(R.string.pack_refuse_nds)
                }
                if (headTmp.length() < PACK_ARCHIVE_HEAD_BYTES ||
                    (entry.size >= 0 && entry.size <= PACK_ARCHIVE_HEAD_BYTES)
                ) {
                    return refused(R.string.pack_refuse_unsupported)
                }
                val wholeResult = runCatchingCancellable {
                    extractArchiveEntryToTemp(
                        appContext, uri, archiveName, entry.index, entry.name,
                        entrySize = entry.size,
                        kind = entry.kind, session = session,
                    )
                }
                val tmp = when (val whole = wholeResult.getOrNull()) {
                    is ArchiveExtract.Extracted -> whole.file
                    is ArchiveExtract.Refused -> return extractRefused(whole)
                    null -> return extractThrew(wholeResult.exceptionOrNull())
                }
                try {
                    val tmpUri = Uri.fromFile(tmp)
                    val sniff = runCatchingCancellable {
                        engine.preview(tmpUri)
                    }.getOrNull()
                    previewFailedRefusal(sniff)?.let { return it }
                    val preview = previewOrNull(sniff)
                    if (preview == null) {
                        val nds = runCatchingCancellable { engine.ndsInfo(tmpUri) }.getOrNull()
                        ndsFailedRefusal(nds)?.let { return it }
                        if (nds is NdsSniffResult.Nds) return refused(R.string.pack_refuse_nds)
                        return refused(R.string.pack_refuse_unsupported)
                    }
                    val partOutcome = PickOutcome.Part(
                        packInfoFrom(
                            source = archiveSource(),
                            displayName = entry.name.substringAfterLast('/'),
                            sizeBytes = entry.size,
                            preview = preview,
                        )
                    )
                    handedOff = true
                    return partOutcome
                } finally {
                    session.dropTempFile(tmp)
                }
            } finally {
                session.dropTempFile(headTmp)
            }
        } finally {
            if (!handedOff) session.close()
        }
    }

    private fun bundleOutcome(
        uri: Uri,
        name: String,
        size: Long,
        listed: io.github.cia3ds.jni.BundleList,
    ): PickOutcome {
        if (listed.entries.isEmpty()) {
            return refused(R.string.pack_refuse_bundle_empty)
        }
        val selected = mutableStateMapOf<Int, Boolean>()
        listed.entries.forEachIndexed { index, entry ->
            selected[index] = entry.name != "metadata" &&
                entry.container != "metadata"
        }
        return PickOutcome.Bundle(
            BundlePickState(
                uri = uri,
                displayName = name,
                sizeBytes = size,
                entries = listed.entries,
                hasMoreThan50 = listed.hasMoreThan50,
                selected = selected,
            )
        )
    }

    private suspend fun resolveBundleIo(uri: Uri, name: String, size: Long): PickOutcome {
        val engine = Cia3ds.get(appContext)
        val listed = engine.listBundle(uri)
            ?: return couldNotReadRefusal("cannot open input")
        if (listed.error == BUNDLE_LIST_NOT_REGULAR_ERROR) {
            return refused(R.string.pack_error_bundle_not_regular)
        }
        if (listed.error == 34) {
            return refused(R.string.pack_refuse_unreadable)
        }
        if (listed.error != 0) {
            return refused(R.string.pack_refuse_bundle_corrupt)
        }
        return bundleOutcome(uri, name, size, listed)
    }

    fun suggestedOutputName(): String? {
        val base = baseSlot.part ?: return null
        val ext = (matchOutcome() as? MatchOutcome.Ok)?.bundleExtension
            ?: return null
        val stem = base.gameName
            ?: base.displayName.substringAfterLast('/')
                .substringBeforeLast('.', base.displayName)
        return suggestedBundleFileName(stem, ext)
    }

    fun buildPackRequest(output: Uri): PackJobRequest? {
        val match = matchOutcome() as? MatchOutcome.Ok ?: return null
        if (platform == PackPlatform.WiiU) {
            val ordered = listOfNotNull(
                baseSlot.part?.let { "base" to it },
                updateSlot.part?.let { "update" to it },
                dlcSlots.firstNotNullOfOrNull { it.part }?.let { "dlc" to it },
            )
            if (ordered.isEmpty() || ordered.first().first != "base") {
                return null
            }
            val wiiuParts = ordered.map { (_, info) ->
                WiiuPackPart(
                    kind = info.wiiuKind ?: return null,
                    uri = info.wiiuUri,
                    treeUri = info.wiiuTreeUri,
                    folderKind = info.wiiuFolderKind,
                    archivePrefix = info.wiiuArchivePrefix,
                    displayName = info.displayName,
                    sizeBytes = info.sizeBytes,
                    stagedBytes = info.wiiuStagedBytes,
                    dataBytes = info.wiiuDataBytes,
                    fileCount = info.wiiuFileCount,
                    inputSizeBytes = info.wiiuInputSizeBytes,
                    archiveSession = info.wiiuSession,
                )
            }
            return PackJobRequest(
                mode = PackJobMode.Pack,
                output = output,
                displayName = suggestedOutputName() ?: ordered.first().second.displayName,
                platform = PackPlatform.WiiU,
                wiiuParts = wiiuParts,
            )
        }
        val ok = match
        val base = baseSlot.part ?: return null
        val taken = mutableSetOf<String>()
        val ordered = mutableListOf<Pair<String, PackPartInfo>>()
        ordered += "base" to base
        updateSlot.part?.let { ordered += "update" to it }
        dlcSlots.mapNotNull { it.part }.forEach { ordered += "dlc" to it }

        val parts = ordered.map { (label, info) ->
            val (needsDecrypt, format, producedExt) = when (label) {
                "base" -> {
                    val produced = if (ok.bundleExtension == "bcxi") "cxi" else "cci"
                    when {
                        info.alreadyDecrypted &&
                            info.container in setOf("ncch", "ncsd") ->
                            Triple(false, null, produced)
                        else -> Triple(true, OutputFormat.Cci, produced)
                    }
                }
                else -> {
                    if (info.alreadyDecrypted) {
                        Triple(false, null, "cia")
                    } else {
                        Triple(true, OutputFormat.Cia, "cia")
                    }
                }
            }
            PackPartRequest(
                label = label,
                source = info.source,
                displayName = info.displayName,
                sizeBytes = info.sizeBytes,
                needsDecrypt = needsDecrypt,
                decryptFormat = format,
                entryName = bundleEntryName(
                    info.titleId, info.gameName, producedExt, taken,
                ),
                producedExtension = producedExt,
            )
        }
        val mainEntryName = parts.first().entryName
        val dateUtc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        val metadata = buildBundleMetadata(
            mainTitleIdHex = base.titleId,
            mainSize = if (base.contentSize > 0L) {
                base.contentSize
            } else {
                base.sizeBytes.coerceAtLeast(0L)
            },
            mainRawVersion = base.ncchVersion,
            mainEntryName = mainEntryName,
            bundler = "CIA/NDS Decryptor ${BuildConfig.VERSION_NAME}",
            dateUtc = dateUtc,
        )
        return PackJobRequest(
            mode = PackJobMode.Pack,
            output = output,
            displayName = suggestedOutputName() ?: base.displayName,
            parts = parts,
            metadata = metadata,
        )
    }

    fun buildUnpackRequest(tree: Uri): PackJobRequest? {
        wuaBundle?.let { picked ->
            return PackJobRequest(
                mode = PackJobMode.Unpack,
                tree = tree,
                displayName = picked.displayName,
                platform = PackPlatform.WiiU,
                bundleUri = picked.uri,
                wiiuUnpackTitles = picked.titles.mapIndexedNotNull { index, title ->
                    if (picked.selected[index] == true) {
                        WiiuUnpackTitleRequest(title.root, title.dataBytes, title.fileCount)
                    } else {
                        null
                    }
                },
            )
        }
        val picked = bundle ?: return null
        return PackJobRequest(
            mode = PackJobMode.Unpack,
            tree = tree,
            displayName = picked.displayName,
            bundleUri = picked.uri,
            unpackEntries = picked.entries.mapIndexedNotNull { index, entry ->
                if (picked.selected[index] == true) {
                    UnpackEntryRequest(entry.name, entry.offset, entry.size)
                } else {
                    null
                }
            },
        )
    }

    private fun landSpaceCheck(
        check: SpaceCheckResult,
        request: PackJobRequest,
        pending: PackPendingStart,
        unknownCharge: Boolean = false,
    ) {
        if (check is SpaceCheckResult.Low || unknownCharge) {
            val low = check as? SpaceCheckResult.Low
            Log.e(
                TAG,
                "space preflight failed: neededBytes=${low?.needed ?: -1L} " +
                    "availableBytes=${low?.available ?: 0L}",
            )
            pendingLowSpace = PackPendingSpace(
                request, low?.available ?: 0L,
                low?.needed ?: -1L,
            )
        } else {
            pendingStart = pending
        }
    }

    fun onPackOutputPicked(outUri: Uri) {
        if (checkingSpace) {
            deleteOutputAsync(outUri)
            return
        }
        val checkGeneration = selectionGeneration
        val request = buildPackRequest(outUri)
        if (request == null) {
            deleteOutputAsync(outUri)
            return
        }
        checkingSpace = true
        viewModelScope.launch {
            var settled = false
            try {
                var packDestBytes = 0L
                val check = withContext(Dispatchers.IO) {
                    val engineStagedParts = mutableSetOf<PackPartRequest>()
                    for (part in request.parts) {
                        if (part.needsDecrypt && part.sizeBytes >= 0L &&
                            (part.source as? BatchSource.Direct)?.let {
                                inputNeedsStaging(appContext, it.uri)
                            } == true
                        ) {
                            engineStagedParts += part
                        }
                    }
                    val (cacheBytes, destBytes) =
                        if (request.platform == PackPlatform.WiiU) {
                            wiiuPackSpaceCharges(request.wiiuParts)
                        } else {
                            packSpaceCharges(
                                request.parts,
                                request.metadata.size,
                            ) { it in engineStagedParts }
                        }
                    packDestBytes = destBytes
                    resolveSpaceVolumes(appContext, outUri)
                        .checkFreeSpace(cacheBytes, destBytes.coerceAtLeast(0L))
                }
                if (selectionGeneration != checkGeneration) {
                    deleteOutput(outUri)
                    settled = true
                    return@launch
                }
                landSpaceCheck(
                    check, request, PackPendingStart.Pack(request),
                    unknownCharge = request.platform == PackPlatform.WiiU &&
                        packDestBytes < 0L,
                )
                settled = true
            } finally {
                if (!settled) {
                    deleteOutput(outUri)
                }
            }
        }.invokeOnCompletion {
            if (selectionGeneration == checkGeneration &&
                pendingStart == null && pendingLowSpace == null
            ) {
                checkingSpace = false
            }
        }
    }

    fun onUnpackTreePicked(treeUri: Uri) {
        if (checkingSpace) return
        val checkGeneration = selectionGeneration
        val request = buildUnpackRequest(treeUri) ?: return
        checkingSpace = true
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                val selectedBytes = if (request.platform == PackPlatform.WiiU) {
                    request.wiiuUnpackTitles.fold(0L) { acc, t ->
                        saturatingAdd(
                            acc,
                            wiiuSpaceDestBytes(WiiuOp.Wua, t.dataBytes, 0L, t.fileCount),
                        )
                    }
                } else {
                    request.unpackEntries.fold(0L) { acc, entry ->
                        acc + entry.size.coerceAtLeast(0L)
                    }
                }
                val (cacheBytes, destBytes) = unpackSpaceCharges(
                    selectedBytes = selectedBytes,
                )
                resolveSpaceVolumes(appContext, treeUri)
                    .checkFreeSpace(cacheBytes, destBytes)
            }
            if (selectionGeneration != checkGeneration) return@launch
            landSpaceCheck(check, request, PackPendingStart.Unpack(request))
        }.invokeOnCompletion {
            if (selectionGeneration == checkGeneration &&
                pendingStart == null && pendingLowSpace == null
            ) {
                checkingSpace = false
            }
        }
    }

    fun dismissLowSpaceWarning() {
        val warning = pendingLowSpace
        pendingLowSpace = null
        checkingSpace = false
        warning?.request?.output?.let { deleteOutputAsync(it) }
    }

    fun continueLowSpace() {
        val warning = pendingLowSpace ?: return
        pendingLowSpace = null
        val request = warning.request.copy(ignoreLowSpace = true)
        pendingStart = if (warning.request.mode == PackJobMode.Pack) {
            PackPendingStart.Pack(request)
        } else {
            PackPendingStart.Unpack(request)
        }
    }

    private fun onStartRefused(request: PackJobRequest, msgRes: Int) {
        val msg = appContext.getString(msgRes)
        lastPackResult = null
        packCancelReason = null
        lastPackMode = request.mode
        appendPackLogLine(appContext.getString(R.string.error_could_not_start, msg))
        request.output?.let { deleteOutputAsync(it) }
    }

    fun startWithService(service: DecryptionService, request: PackJobRequest) {
        when (val startResult = service.startPackJob(request)) {
            BatchStart.Started -> {
                fun freshSource(source: BatchSource): BatchSource =
                    (source as? BatchSource.ArchiveEntry)
                        ?.copy(session = StagedArchiveSession()) ?: source
                listOf(baseSlot, updateSlot).plus(dlcSlots).forEach { slot ->
                    slot.part?.let { part ->
                        val stagedArchiveBytes = part.wiiuUri?.let { uri ->
                            part.wiiuSession?.stagedBytesFor(uri)
                        } ?: 0L
                        slot.part = part.copy(
                            source = freshSource(part.source),
                            wiiuSession = refreshedArchiveSession(
                                part.wiiuSession,
                            ),
                            wiiuStagedBytes = if (stagedArchiveBytes > 0L) {
                                saturatingAdd(
                                    part.wiiuStagedBytes,
                                    stagedArchiveBytes,
                                )
                            } else {
                                part.wiiuStagedBytes
                            },
                        )
                    }
                }
                packLaunched = true
                runningPackMode = request.mode
                lastPackMode = request.mode
                packRunning = true
                packStopping = false
                packPercent = 0
                packStatus = ""
                lastPackResult = null
                packCancelReason = null
                lastUnpackedCount = 0
                resetPackLog()
            }
            BatchStart.Busy, BatchStart.StartFailed -> {
                onStartRefused(
                    request,
                    if (startResult == BatchStart.Busy) {
                        R.string.error_service_busy
                    } else {
                        R.string.error_service_start_failed
                    },
                )
            }
        }
    }

    fun onServiceLaunchFailed(request: PackJobRequest) {
        onStartRefused(request, R.string.error_service_start_failed)
    }

    companion object {
        private const val TAG = "cia3ds-pack"

        private const val PACK_ARCHIVE_HEAD_BYTES: Long = 8L * 1024 * 1024

        private const val WIIU_TMD_HEAD_BYTES: Long = 1024L * 1024
    }
}

@Composable
fun PackScreen(
    state: PackUiState,
    decryptPreStartBusy: Boolean,
    onNonBundleIncoming: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val service = rememberBoundService(ctx)
    val incomingUriState = LocalIncomingUri.current

    PackMirror(service, state)

    val inputSwitchDisabled = state.packRunning || state.decryptRunning ||
        state.preStartBusy || decryptPreStartBusy

    val pickPart = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val slotId = state.pendingPickSlotId
        state.pendingPickSlotId = null
        if (uris.isNotEmpty() && slotId != null) {
            state.resolvePicks(uris, slotId)
        }
    }
    val pickWiiuFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val slotId = state.pendingPickSlotId
        state.pendingPickSlotId = null
        if (uri != null && slotId != null) {
            state.resolveWiiuFolder(uri, slotId)
        }
    }
    fun launchFolderPick(slotId: Int) {
        if (inputSwitchDisabled) return
        state.pendingPickSlotId = slotId
        pickWiiuFolder.launch(null)
    }

    fun launchPick(slotId: Int) {
        if (inputSwitchDisabled) return
        state.pendingPickSlotId = slotId
        pickPart.launch(
            arrayOf(
                "application/octet-stream",
                "application/x-nintendo-ds-rom",
                "application/zip",
                "*/*",
            )
        )
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val pickPackOutput = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) state.onPackOutputPicked(uri)
    }
    val pickUnpackTree = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) state.onUnpackTreePicked(uri)
    }

    LaunchedEffect(state.pendingStart, service) {
        val pending = state.pendingStart ?: return@LaunchedEffect
        val boundService = service ?: return@LaunchedEffect
        state.pendingStart = null
        state.checkingSpace = false
        requestNotificationsIfNeeded()
        if (!DecryptionService.launch(ctx)) {
            state.onServiceLaunchFailed(pending.request)
            return@LaunchedEffect
        }
        state.startWithService(boundService, pending.request)
    }

    LaunchedEffect(
        incomingUriState.value, service, state.serviceMirrorSettled, inputSwitchDisabled,
    ) {
        val incoming = incomingUriState.value ?: return@LaunchedEffect
        val uri = incoming.uri
        if (service == null || !state.serviceMirrorSettled) return@LaunchedEffect
        if (inputSwitchDisabled) return@LaunchedEffect
        when (incoming.isBundle) {
            true -> {
                if (!consumeIncomingIfCurrent(incomingUriState, incoming)) {
                    return@LaunchedEffect
                }
                state.resolvePicks(
                    listOf(uri), state.baseSlot.id, knownBundle = true,
                    grantRelease = incoming.releaseGrant,
                )
                return@LaunchedEffect
            }
            false -> {
                onNonBundleIncoming()
                return@LaunchedEffect
            }
            null -> {}
        }
        val bundle = withContext(Dispatchers.IO) {
            isIncomingBundle(ctx, uri)
        }
        if (!state.serviceMirrorSettled || state.packRunning
            || state.decryptRunning || state.preStartBusy
            || decryptPreStartBusy) {
            return@LaunchedEffect
        }
        if (bundle == null) {
            if (dropIncomingIfCurrent(incomingUriState, incoming)) {
                Toast.makeText(
                    ctx, R.string.incoming_open_failed, Toast.LENGTH_LONG,
                ).show()
            }
            return@LaunchedEffect
        }
        if (!bundle) {
            if (!stampIncomingIfCurrent(
                    incomingUriState, incoming, incoming.copy(isBundle = false),
                )
            ) {
                return@LaunchedEffect
            }
            onNonBundleIncoming()
            return@LaunchedEffect
        }
        if (!consumeIncomingIfCurrent(incomingUriState, incoming)) {
            return@LaunchedEffect
        }
        state.resolvePicks(
            listOf(uri), state.baseSlot.id, knownBundle = true,
            grantRelease = incoming.releaseGrant,
        )
    }

    fun launchPackOutput() {
        val suggested = state.suggestedOutputName() ?: "bundle.bcci"
        pickPackOutput.launch(suggested)
    }
    fun launchUnpackTree() {
        pickUnpackTree.launch(null)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val singleColumn = maxWidth < 600.dp
        val bundleMode = state.bundle != null || state.wuaBundle != null
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (singleColumn) {
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PackControlsCard(
                        Modifier.fillMaxWidth().weight(if (bundleMode) 1.35f else 1f),
                        scrollable = !bundleMode,
                        scrollState = state.packControlsScrollState,
                        footer = { PackCollectVerdict(state) },
                    ) {
                        PackControlsContent(
                            state = state,
                            scrollState = state.packControlsScrollState,
                            inputSwitchDisabled = inputSwitchDisabled,
                            launchPick = ::launchPick,
                            launchFolderPick = ::launchFolderPick,
                        )
                    }
                    PackLogPanel(state, Modifier.fillMaxWidth().weight(1f))
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PackControlsCard(
                        Modifier.weight(1f).fillMaxHeight(),
                        scrollable = !bundleMode,
                        scrollState = state.packControlsScrollState,
                        footer = { PackCollectVerdict(state) },
                    ) {
                        PackControlsContent(
                            state = state,
                            scrollState = state.packControlsScrollState,
                            inputSwitchDisabled = inputSwitchDisabled,
                            launchPick = ::launchPick,
                            launchFolderPick = ::launchFolderPick,
                        )
                    }
                    PackLogPanel(state, Modifier.weight(1.4f).fillMaxHeight())
                }
            }
            PackActionBar(
                state = state,
                inputSwitchDisabled = inputSwitchDisabled,
                serviceBound = service != null,
                onPack = ::launchPackOutput,
                onUnpack = ::launchUnpackTree,
            )
        }
    }

    LaunchedEffect(inputSwitchDisabled) {
        if (!inputSwitchDisabled) state.showStopDialog = false
    }
    if (state.showStopDialog && state.packRunning) {
        val titleRes = if ((state.runningPackMode ?: state.lastPackMode) ==
            PackJobMode.Unpack
        ) {
            R.string.unpack_stop_title
        } else {
            R.string.pack_stop_title
        }
        AlertDialog(
            onDismissRequest = { state.showStopDialog = false },
            title = { Text(stringResource(titleRes)) },
            confirmButton = {
                TextButton(onClick = {
                    state.showStopDialog = false
                    service?.cancel()
                }) { Text(stringResource(R.string.stop_action)) }
            },
            dismissButton = {
                TextButton(onClick = { state.showStopDialog = false }) {
                    Text(stringResource(R.string.keep_going))
                }
            },
        )
    }

    state.pendingLowSpace?.let { warn ->
        AlertDialog(
            onDismissRequest = { state.dismissLowSpaceWarning() },
            title = { Text(stringResource(R.string.pack_space_low_title)) },
            text = {
                Text(
                    if (warn.needed < 0L) {
                        stringResource(R.string.pack_space_unknown_size_message)
                    } else {
                        stringResource(
                            if (warn.request.mode == PackJobMode.Unpack) {
                                R.string.pack_unpack_space_low_message
                            } else {
                                R.string.pack_space_low_message
                            },
                            formatBytes(warn.available),
                            formatBytes(warn.needed),
                        )
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = { state.continueLowSpace() }) {
                    Text(stringResource(R.string.space_low_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { state.dismissLowSpaceWarning() }) {
                    Text(stringResource(R.string.space_low_cancel))
                }
            },
        )
    }
}

@Composable
private fun PackControlsCard(
    modifier: Modifier,
    scrollable: Boolean = true,
    scrollState: ScrollState = rememberScrollState(),
    footer: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = modifier,
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        if (scrollable) {
            Column(
                modifier = Modifier.fillMaxSize().padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth()
                        .clipToBounds()
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    content()
                }
                footer?.invoke()
            }
        } else {
            Box(modifier = Modifier.fillMaxSize().padding(8.dp)) {
                content()
            }
        }
    }
}

@Composable
private fun PackSlotError(slot: PackSlotState) {
    slot.error?.let { msg ->
        Text(
            text = msg,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun PackCollectVerdict(state: PackUiState) {
    val anyPart = state.baseSlot.part != null ||
        state.updateSlot.part != null ||
        state.dlcSlots.any { it.part != null }
    val anyLoading = state.anyLoading
    val match = state.matchOutcome()
    val refusal = (match as? MatchOutcome.Refused)?.refusal
    val hasOptional = state.updateSlot.part != null ||
        state.dlcSlots.any { it.part != null }
    val hasSlotError = state.baseSlot.error != null ||
        state.updateSlot.error != null ||
        state.dlcSlots.any { it.error != null }
    val verdict =
        bundleVerdict(match, hasOptional, hasSlotError, anyPart, anyLoading)
    val refusalText =
        if (verdict != BundleVerdict.Invalid) {
            null
        } else {
            refusal?.let { refusalMessage(it) }
        }
    LaunchedEffect(refusalText, anyLoading) {
        if (!anyLoading) {
            state.logRefusalOnce(refusalText)
        }
    }
    if (!anyPart && !anyLoading) return
    when (verdict) {
        BundleVerdict.Valid -> Text(
            text = stringResource(R.string.pack_match_ok),
            style = MaterialTheme.typography.bodyMedium,
            color = LocalSuccessColor.current,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        BundleVerdict.Invalid -> Text(
            text = stringResource(R.string.pack_match_invalid),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        BundleVerdict.None -> Unit
    }
}

@Composable
private fun PackControlsContent(
    state: PackUiState,
    scrollState: ScrollState,
    inputSwitchDisabled: Boolean,
    launchPick: (Int) -> Unit,
    launchFolderPick: (Int) -> Unit,
) {
    var showAcceptedFormatsHelp by remember { mutableStateOf(false) }
    val wuaBundle = state.wuaBundle
    if (wuaBundle != null) {
        val loadingWua = state.baseSlot.loading
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item {
                Text(
                    stringResource(R.string.pack_wiiu_unpack_label),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            item {
                PreviewCard(
                    title = wuaBundle.displayName,
                    subtitle = listOf(
                        pluralStringResource(
                            R.plurals.pack_wiiu_titles_count,
                            wuaBundle.titles.size,
                            wuaBundle.titles.size,
                        ),
                        wuaBundle.sizeBytes.takeIf { it >= 0 }?.let { formatBytes(it) },
                    ).filterNotNull().joinToString("  ·  "),
                    icon = null,
                    scanning = loadingWua,
                    reserveIconSlot = false,
                    clear = ClearAction(
                        onClick = { state.clearWuaBundle() },
                        enabled = !inputSwitchDisabled,
                    ),
                )
            }
            if (state.baseSlot.error != null) {
                item { PackSlotError(state.baseSlot) }
            }
            if (!loadingWua) {
                itemsIndexed(wuaBundle.titles) { index, title ->
                    WuaTitleRow(
                        title = title,
                        checked = wuaBundle.selected[index] == true,
                        enabled = !inputSwitchDisabled,
                        onCheckedChange = { state.setWuaSelected(index, it) },
                    )
                }
            }
            if (!loadingWua && wuaBundle.selectedCount == 0) {
                item {
                    Text(
                        stringResource(R.string.pack_select_none_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        return
    }
    val bundle = state.bundle
    if (bundle != null) {
        val loadingBundle = state.baseSlot.loading
        val mainIndex = azaharMainIndex(bundle.entries)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item {
                Text(
                    stringResource(R.string.pack_bundle_label),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            item {
                PreviewCard(
                    title = bundle.displayName,
                    subtitle = listOf(
                        pluralStringResource(
                            R.plurals.pack_bundle_entries_count,
                            bundle.entries.size,
                            bundle.entries.size,
                        ),
                        bundle.sizeBytes.takeIf { it >= 0 }?.let { formatBytes(it) },
                    ).filterNotNull().joinToString("  ·  "),
                    icon = null,
                    scanning = loadingBundle,
                    reserveIconSlot = false,
                    clear = ClearAction(
                        onClick = { state.clearBundle() },
                        enabled = !inputSwitchDisabled,
                    ),
                )
            }
            if (state.baseSlot.error != null) {
                item { PackSlotError(state.baseSlot) }
            }
            if (!loadingBundle && bundle.hasMoreThan50) {
                item {
                    Text(
                        stringResource(R.string.pack_more_than_50_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!loadingBundle) {
                itemsIndexed(bundle.entries) { index, entry ->
                    PackEntryRow(
                        entry = entry,
                        checked = bundle.selected[index] == true,
                        isMain = mainIndex == index,
                        enabled = !inputSwitchDisabled,
                        onCheckedChange = { state.setEntrySelected(index, it) },
                    )
                }
            }
            if (!loadingBundle && bundle.selectedCount == 0) {
                item {
                    Text(
                        stringResource(R.string.pack_select_none_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else if (!loadingBundle && bundle.allSelected) {
                item {
                    Text(
                        stringResource(R.string.pack_uncheck_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        return
    }

    val basePart = state.baseSlot.part
    val anyPart = basePart != null || state.updateSlot.part != null ||
        state.dlcSlots.any { it.part != null }
    val anyLoading = state.anyLoading
    if (!anyPart && !anyLoading) {
        Button(
            enabled = !inputSwitchDisabled,
            onClick = { launchPick(state.baseSlot.id) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.pack_choose_game_or_bundle))
        }
        Button(
            enabled = !inputSwitchDisabled,
            onClick = { launchFolderPick(state.baseSlot.id) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.pack_choose_wiiu_folder))
        }
        PackSlotError(state.baseSlot)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.pack_pick_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            HelpButton(
                contentDescription = stringResource(R.string.accepted_formats_help),
                onClick = { showAcceptedFormatsHelp = true },
            )
        }
        if (showAcceptedFormatsHelp) {
            HelpDialog(
                title = stringResource(R.string.accepted_formats_title),
                help = listOf(
                    stringResource(R.string.pack_accepted_formats_game),
                    stringResource(R.string.pack_accepted_formats_zip),
                    stringResource(R.string.pack_accepted_formats_bundle),
                    stringResource(R.string.pack_accepted_formats_wiiu),
                ),
                onDismiss = { showAcceptedFormatsHelp = false },
                hangingIndent = true,
            )
        }
        return
    }

    val landedParts = buildList {
        if (basePart != null) add("base")
        if (state.updateSlot.part != null) add("update")
        state.dlcSlots.filter { it.part != null }.forEach { add("dlc${it.id}") }
    }
    val landedSignature = landedParts.joinToString(",")
    var previousLandedCount by remember { mutableStateOf(0) }
    LaunchedEffect(landedSignature) {
        val previousCount = previousLandedCount
        previousLandedCount = landedParts.size
        if (previousCount > 0 && landedParts.size > previousCount) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }
    Text(
        stringResource(R.string.pack_base_label),
        style = MaterialTheme.typography.labelLarge,
    )
    if (state.baseSlot.loading) {
        PreviewCard(
            title = stringResource(R.string.pack_base_label),
            subtitle = "",
            icon = null,
            loading = true,
            scanning = true,
        )
    } else if (basePart != null) {
        PackPartTile(
            part = basePart,
            clearEnabled = !inputSwitchDisabled,
            onClear = { state.clearSlot(state.baseSlot) },
        )
    }
    PackSlotError(state.baseSlot)
    Text(
        stringResource(R.string.pack_update_label),
        style = MaterialTheme.typography.labelLarge,
    )
    val updatePart = state.updateSlot.part
    if (state.updateSlot.loading) {
        PreviewCard(
            title = stringResource(R.string.pack_update_label),
            subtitle = "",
            icon = null,
            loading = true,
            scanning = true,
        )
    } else if (updatePart != null) {
        PackPartTile(
            part = updatePart,
            clearEnabled = !inputSwitchDisabled,
            onClear = { state.clearSlot(state.updateSlot) },
        )
    }
    PackSlotError(state.updateSlot)
    Text(
        stringResource(R.string.pack_dlc_label),
        style = MaterialTheme.typography.labelLarge,
    )
    state.dlcSlots.forEach { slot ->
        if (slot.loading) {
            PreviewCard(
                title = stringResource(R.string.pack_dlc_label),
                subtitle = "",
                icon = null,
                loading = true,
                scanning = true,
            )
        } else if (slot.part != null) {
            PackPartTile(
                part = slot.part!!,
                clearEnabled = !inputSwitchDisabled,
                onClear = { state.clearSlot(slot) },
            )
        }
        PackSlotError(slot)
    }
    val chooseSlot = when (
        chooseOriginSlot(basePart != null, updatePart != null)
    ) {
        PartSlot.Base -> state.baseSlot
        PartSlot.Update -> state.updateSlot
        PartSlot.Dlc -> state.dlcSlots.lastOrNull() ?: state.baseSlot
    }
    Button(
        enabled = !inputSwitchDisabled && !anyLoading,
        onClick = { launchPick(chooseSlot.id) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            stringResource(
                when (chooseKinds(basePart != null, updatePart != null)) {
                    listOf(ChooseKind.Game, ChooseKind.Update, ChooseKind.Dlc) ->
                        R.string.pack_choose_game_update_or_dlc
                    listOf(ChooseKind.Game, ChooseKind.Dlc) ->
                        R.string.pack_choose_game_or_dlc
                    listOf(ChooseKind.Update, ChooseKind.Dlc) ->
                        R.string.pack_choose_update_or_dlc
                    else -> if (state.platform == PackPlatform.WiiU) {
                        R.string.pack_choose_dlc_wiiu
                    } else {
                        R.string.pack_choose_dlc
                    }
                },
            ),
        )
    }
    Button(
        enabled = !inputSwitchDisabled && !anyLoading &&
            state.platform != PackPlatform.ThreeDs,
        onClick = { launchFolderPick(chooseSlot.id) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.pack_choose_wiiu_folder))
    }
}

@Composable
private fun PackPartTile(
    part: PackPartInfo,
    clearEnabled: Boolean,
    onClear: () -> Unit,
) {
    val title = part.gameName
        ?: part.titleId.takeIf { it.isNotBlank() }?.let { upperTitleId(it) }
        ?: part.displayName
    PreviewCard(
        title = title,
        subtitle = titleSubtitleParts(
            part.kind,
            part.version,
            part.titleId.takeIf {
                it.isNotBlank() && !it.equals(title, ignoreCase = true)
            }?.let { upperTitleId(it) },
        ).joinToString("  ·  "),
        icon = part.icon,
        badge = if (part.alreadyDecrypted) {
            stringResource(R.string.already_decrypted)
        } else {
            stringResource(R.string.pack_encrypted_badge)
        },
        clear = ClearAction(onClick = onClear, enabled = clearEnabled),
    )
}

internal fun azaharMainIndex(entries: List<BundleEntry>): Int {
    val extensions = listOf(".3ds", ".app", ".cci", ".cxi", ".zcci", ".zcxi")
    return entries.take(50).indexOfFirst { entry ->
        extensions.any { entry.name.endsWith(it) }
    }
}

internal fun packEntrySubtitleParts(entry: BundleEntry): List<String> = buildList {
    if (entry.kind != TitleKind.Unknown) add(entry.kind.display)
    entry.version.takeIf { it.isNotBlank() && it != "0" }
        ?.let { add("v$it") }
    entry.titleId.takeIf { it.isNotBlank() }?.let { tid ->
        val upper = upperTitleId(tid)
        if (!entry.name.contains(upper, ignoreCase = true)) add(upper)
    }
    add(formatBytes(entry.size))
}

@Composable
private fun WuaTitleRow(
    title: WuaTitleInfo,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
        Column(modifier = Modifier.weight(1f)) {
            val heading = title.name.ifBlank { title.shortName }
                .ifBlank { title.root }
            Text(
                text = heading,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitle = buildList {
                add(wiiuTitleKind(title.titleId).display)
                if (title.version != 0) add("v${title.version}")
                add(upperTitleId(title.titleId))
                if (title.dataBytes >= 0) add(formatBytes(title.dataBytes))
            }.joinToString("  ·  ")
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PackEntryRow(
    entry: BundleEntry,
    checked: Boolean,
    isMain: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Top) {
                val dot = entry.name.lastIndexOf('.')
                val hasExt = dot > 0 && dot > entry.name.lastIndexOf('/')
                Text(
                    text = if (hasExt) entry.name.substring(0, dot) else entry.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hasExt) {
                    Text(
                        text = entry.name.substring(dot),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
            val subtitle = packEntrySubtitleParts(entry).joinToString("  ·  ")
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isMain) {
                Text(
                    text = stringResource(R.string.pack_main_badge),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun refusalMessage(refusal: Refusal): String {
    val tid = upperTitleId(refusal.titleId)
    val other = upperTitleId(refusal.otherTitleId)
    return when (refusal.kind) {
        RefusalKind.BaseMissingId, RefusalKind.PartMissingId ->
            stringResource(R.string.pack_refuse_missing_id)
        RefusalKind.BaseIsDsiWare, RefusalKind.PartIsDsiWare ->
            stringResource(R.string.pack_refuse_dsiware, tid)
        RefusalKind.BaseIsDemo ->
            stringResource(R.string.pack_refuse_base_demo, tid)
        RefusalKind.BaseIsSystem ->
            stringResource(R.string.pack_refuse_base_system, tid)
        RefusalKind.BaseNotGame ->
            stringResource(
                R.string.pack_refuse_base_not_game,
                refusal.partKind.display,
                tid,
            )
        RefusalKind.UpdateNotCia ->
            stringResource(R.string.pack_refuse_update_not_cia)
        RefusalKind.DlcNotCia ->
            stringResource(R.string.pack_refuse_dlc_not_cia)
        RefusalKind.UpdateWrongKind ->
            stringResource(
                R.string.pack_refuse_update_kind,
                refusal.partKind.display,
                tid,
            )
        RefusalKind.UpdateMismatch ->
            stringResource(R.string.pack_refuse_update_mismatch, tid, other)
        RefusalKind.DlcWrongKind ->
            stringResource(
                R.string.pack_refuse_dlc_kind,
                refusal.partKind.display,
                tid,
            )
        RefusalKind.DlcMismatch ->
            stringResource(R.string.pack_refuse_dlc_mismatch, tid, other)
        RefusalKind.DuplicateTitle ->
            stringResource(R.string.pack_refuse_duplicate, tid)
        RefusalKind.TooManyEntries ->
            stringResource(R.string.pack_refuse_too_many)
        RefusalKind.BaseEncryptedNcch ->
            stringResource(R.string.pack_refuse_encrypted_cxi)
        RefusalKind.WiiuBaseNotGame ->
            stringResource(
                R.string.pack_refuse_wiiu_base_not_game,
                refusal.partKind.display,
                tid,
            )
        RefusalKind.WiiuUpdateWrongKind ->
            stringResource(
                R.string.pack_refuse_wiiu_update_kind,
                refusal.partKind.display,
                tid,
            )
        RefusalKind.WiiuDlcWrongKind ->
            stringResource(
                R.string.pack_refuse_wiiu_dlc_kind,
                refusal.partKind.display,
                tid,
            )
        RefusalKind.WiiuSecondDlc ->
            stringResource(R.string.pack_wiiu_refuse_second_dlc, tid)
    }
}

@Composable
private fun PackLogPanel(state: PackUiState, modifier: Modifier = Modifier) {
    LogPanel(
        lines = state.packLogLines,
        listState = state.packListState,
        following = state.packLogFollowing,
        modifier = modifier,
    )
}

internal enum class PackPillKind {
    LoadingBundle,
    Unpack,
    NeedBase,
    PickBase,
    Pack,
}

internal fun packPillKind(
    hasBundle: Boolean,
    hasWuaBundle: Boolean,
    baseLoading: Boolean,
    basePresent: Boolean,
    hasOptionalPart: Boolean,
): PackPillKind = when {
    (hasBundle || hasWuaBundle) && baseLoading -> PackPillKind.LoadingBundle
    hasBundle || hasWuaBundle -> PackPillKind.Unpack
    !basePresent && !baseLoading && hasOptionalPart -> PackPillKind.NeedBase
    !basePresent && !baseLoading -> PackPillKind.PickBase
    else -> PackPillKind.Pack
}

@Composable
private fun PackActionBar(
    state: PackUiState,
    inputSwitchDisabled: Boolean,
    serviceBound: Boolean,
    onPack: () -> Unit,
    onUnpack: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val bundle = state.bundle
    val anyLoading = state.anyLoading
    val match = state.matchOutcome()
    val canPack = !inputSwitchDisabled && serviceBound && !anyLoading &&
        match is MatchOutcome.Ok && state.baseSlot.part != null
    val wuaBundle = state.wuaBundle
    val canUnpack = !inputSwitchDisabled && serviceBound && !anyLoading &&
        !state.checkingSpace &&
        ((bundle != null && bundle.selectedCount > 0) ||
            (wuaBundle != null && wuaBundle.selectedCount > 0))
    val pillKind = packPillKind(
        hasBundle = bundle != null,
        hasWuaBundle = wuaBundle != null,
        baseLoading = state.baseSlot.loading,
        basePresent = state.baseSlot.part != null,
        hasOptionalPart = state.updateSlot.part != null ||
            state.dlcSlots.any { it.part != null },
    )

    val pill: ProgressPillState = when {
        state.packRunning && state.packStopping -> ProgressPillState(
            fill = state.packPercent / 100f,
            fillColor = scheme.primary,
            label = stringResource(R.string.progress_stopping),
        )
        state.packRunning -> ProgressPillState(
            fill = state.packPercent / 100f,
            fillColor = scheme.primary,
            label = stringResource(
                R.string.progress_percent_status,
                state.packPercent,
                state.packStatus,
            ),
            trailingHint = stringResource(R.string.tap_to_stop),
            onClick = { state.showStopDialog = true },
            onClickLabel = stringResource(R.string.stop_action),
        )
        state.lastPackResult != null -> {
            val result = state.lastPackResult!!
            when (result) {
                is DecryptResult.Success -> ProgressPillState(
                    fill = 1f,
                    fillColor = scheme.primary,
                    label = if (state.lastPackMode == PackJobMode.Unpack) {
                        pluralStringResource(
                            R.plurals.pack_unpack_done,
                            state.lastUnpackedCount,
                            state.lastUnpackedCount,
                        )
                    } else {
                        stringResource(R.string.pack_done)
                    },
                )
                is DecryptResult.Cancelled -> {
                    val timeLimit =
                        state.packCancelReason == CancelReason.ForegroundTimeLimit
                    ProgressPillState(
                        fill = 1f,
                        fillColor = if (timeLimit) scheme.error else scheme.onSurfaceVariant,
                        label = if (timeLimit) {
                            stringResource(R.string.error_fg_limit)
                        } else if (state.lastPackMode == PackJobMode.Unpack &&
                            state.lastUnpackedCount > 0
                        ) {
                            pluralStringResource(
                                R.plurals.pack_unpack_cancelled_kept,
                                state.lastUnpackedCount,
                                state.lastUnpackedCount,
                            )
                        } else {
                            stringResource(R.string.progress_cancelled)
                        },
                    )
                }
                is DecryptResult.AlreadyDecrypted -> ProgressPillState(
                    fill = 1f,
                    fillColor = scheme.tertiary,
                    label = stringResource(R.string.error_already_decrypted),
                )
                is DecryptResult.Failure -> ProgressPillState(
                    fill = 1f,
                    fillColor = scheme.error,
                    label = stringResource(R.string.progress_failed),
                )
            }
        }
        pillKind == PackPillKind.LoadingBundle -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.pack_loading_bundle),
            isButton = true,
            onClick = null,
        )
        pillKind == PackPillKind.Unpack -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.pack_action_unpack),
            isButton = true,
            onClick = if (canUnpack) onUnpack else null,
        )
        pillKind == PackPillKind.NeedBase ->
            ProgressPillState(
                fill = 0f,
                fillColor = scheme.primary,
                label = stringResource(
                    if (state.updateSlot.part != null ||
                        state.dlcSlots.any { it.part != null }
                    ) {
                        R.string.pack_need_base_hint
                    } else {
                        R.string.pack_pick_base
                    },
                ),
                isButton = true,
                onClick = null,
            )
        pillKind == PackPillKind.PickBase -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.pack_pick_base),
            isButton = true,
            onClick = null,
        )
        else -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.pack_action_pack),
            isButton = true,
            onClick = if (canPack) onPack else null,
        )
    }
    ProgressPill(pill)
}

internal fun mayCatchUpPackLog(
    ps: PackState?,
    jobLog: BatchLog?,
    mirroredPackLog: BatchLog?,
    ownsPackJob: Boolean,
): Boolean {
    if (jobLog == null || !jobLog.isPackJob) return false
    return ps is PackState.Running ||
        jobLog === mirroredPackLog || ownsPackJob
}
@Composable
private fun PackMirror(service: DecryptionService?, state: PackUiState) {
    val ps = service?.packState?.collectAsState()?.value
    val bs = service?.state?.collectAsState()?.value
    val jobLog = service?.batchLog?.collectAsState()?.value
    val logVersion = jobLog?.version?.collectAsState()?.value ?: 0
    LaunchedEffect(bs) {
        state.decryptRunning = bs is BatchState.Running
    }
    LaunchedEffect(ps, jobLog, logVersion) {
        state.serviceMirrorSettled = ps != null
        if (mayCatchUpPackLog(ps, jobLog, state.mirroredPackLog, state.packLaunched)) {
            state.catchUpPackLog(jobLog!!)
        }
        when (ps) {
            is PackState.Running -> {
                state.packLaunched = true
                state.packRunning = true
                state.packStopping = ps.stopping
                state.runningPackMode = ps.mode
                state.lastPackMode = ps.mode
                state.packPercent = ps.percent
                if (ps.status.isNotEmpty()) state.packStatus = ps.status
            }
            is PackState.Done -> {
                if (!state.packLaunched) return@LaunchedEffect
                state.packRunning = false
                state.packStopping = false
                state.packCancelReason = null
                state.lastPackResult = ps.result
                state.lastPackMode = ps.mode
                state.lastUnpackedCount = ps.unpackedCount
                state.packStatus = ""
            }
            is PackState.Cancelled -> {
                if (!state.packLaunched) return@LaunchedEffect
                state.packRunning = false
                state.packStopping = false
                state.packCancelReason = ps.reason
                state.lastPackResult = DecryptResult.Cancelled
                state.lastPackMode = ps.mode
                state.lastUnpackedCount =
                    if (ps.mode == PackJobMode.Unpack) ps.unpackedCount else 0
                state.packStatus = ""
            }
            PackState.Idle -> {
                state.packRunning = false
                state.packStopping = false
                state.packLaunched = false
            }
            null -> {
                state.packRunning = false
                state.packStopping = false
            }
        }
    }
}
