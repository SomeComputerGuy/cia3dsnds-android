package io.github.cia3ds.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.cia3ds.R
import io.github.cia3ds.jni.ActualFormat
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.CiaProfile
import io.github.cia3ds.jni.CiaProfileAttempt
import io.github.cia3ds.jni.DecryptMetadata
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.GamePreview
import io.github.cia3ds.jni.NdsInfo
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.PreviewSniffResult
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.jni.WiiuContainer
import io.github.cia3ds.jni.WiiuInfo
import io.github.cia3ds.jni.WiiuKeySource
import io.github.cia3ds.jni.WiiuOp
import io.github.cia3ds.jni.WiiuProbe
import io.github.cia3ds.jni.WiiuProbeState
import io.github.cia3ds.wiiu.KeyCandidates
import io.github.cia3ds.wiiu.KeyMatch
import io.github.cia3ds.wiiu.KeyRole
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.jni.alreadyDecryptedNoOp
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.service.BatchItem
import io.github.cia3ds.service.BatchLog
import io.github.cia3ds.service.BatchResult
import io.github.cia3ds.service.BatchStart
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.CancelReason
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.service.MultiPickEntryInfo
import io.github.cia3ds.service.PackJobMode
import io.github.cia3ds.service.PackState
import io.github.cia3ds.service.buildBatchItemsForDirect
import io.github.cia3ds.service.buildBatchItemsForArchive
import io.github.cia3ds.service.deleteBatchOutputs
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.PickFileKind
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.ArchiveEntryInfo
import io.github.cia3ds.util.ArchiveEntryTile
import io.github.cia3ds.util.buildArchiveEntryTile
import io.github.cia3ds.util.ArchiveIconKind
import io.github.cia3ds.util.ArchiveRefusal
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.sweepArchiveTmpDir
import io.github.cia3ds.util.ArchiveScan
import io.github.cia3ds.util.archiveIconKindOf
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.classifyPickedName
import io.github.cia3ds.util.detectArchiveKind
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.inputNeedsStaging
import io.github.cia3ds.util.isBundleName
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.isWiiuImageName
import io.github.cia3ds.util.isWiiuProbeInput
import io.github.cia3ds.util.multiPickSplit
import io.github.cia3ds.util.readArchiveHeadBytes
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.scanSettledArchive
import io.github.cia3ds.util.settleArchiveEntryVerdictDetailed
import io.github.cia3ds.util.spaceFlagsForVerdict
import io.github.cia3ds.util.spaceChargeBytes
import io.github.cia3ds.util.wiiuChargedDestBytes
import io.github.cia3ds.util.wiiuSpaceDestBytes
import io.github.cia3ds.util.WiiuFolderKind
import io.github.cia3ds.util.WiiuFolderProbePrep
import io.github.cia3ds.util.WiiuBatchFolderScan
import io.github.cia3ds.util.prepareWiiuFolderForProbe
import io.github.cia3ds.util.scanWiiuBatchFolder
import io.github.cia3ds.util.wiiuTreeDisplayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale

enum class InputMode { None, SingleFile, Archive, MultiPick, WiiuFolder }

enum class WiiuProbeFailure { Engine, Corrupt, NotDisc }

internal fun wiiuOutputBaseNameOf(folderName: String?, fileName: String?): String {
    val folder = folderName?.trim()?.ifBlank { null }
    if (folder != null) return folder
    val stem = fileName?.substringBeforeLast('.')?.trim()?.ifBlank { null }
    return stem ?: "decrypted"
}

internal fun wiiuProbeFailureFor(info: WiiuInfo): WiiuProbeFailure? = when {
    !info.isWiiu -> WiiuProbeFailure.NotDisc
    info.state == WiiuProbeState.Corrupt -> WiiuProbeFailure.Corrupt
    else -> null
}

enum class WiiuFailureKind { Disc, Folder }

internal fun wiiuFailureKindOf(
    inputMode: InputMode,
    singleFileName: String?,
    info: WiiuInfo?,
    failure: WiiuProbeFailure?,
    folderError: String?,
): WiiuFailureKind? = when {
    inputMode == InputMode.SingleFile &&
        singleFileName?.isWiiuImageName() == true &&
        failure != null && info == null -> WiiuFailureKind.Disc
    inputMode == InputMode.WiiuFolder && info == null &&
        (failure != null || folderError != null) -> WiiuFailureKind.Folder
    else -> null
}

internal fun wiiuUnsupportedMarkOf(
    inputMode: InputMode,
    info: WiiuInfo?,
    failure: WiiuProbeFailure?,
    folderError: String?,
): Boolean = info == null &&
    (failure == WiiuProbeFailure.NotDisc ||
        (inputMode == InputMode.WiiuFolder && folderError != null))

enum class WiiuFailureText {
    NotSupported, DiscCorrupt, FolderCorrupt, DiscProbeFailed,
    FolderProbeFailed, FolderMessage,
}

internal fun wiiuFailureTextOf(
    kind: WiiuFailureKind?,
    failure: WiiuProbeFailure?,
    folderError: String?,
): WiiuFailureText? = when {
    kind == null -> null
    folderError != null -> WiiuFailureText.FolderMessage
    failure == WiiuProbeFailure.NotDisc -> WiiuFailureText.NotSupported
    failure == WiiuProbeFailure.Corrupt ->
        if (kind == WiiuFailureKind.Folder) {
            WiiuFailureText.FolderCorrupt
        } else {
            WiiuFailureText.DiscCorrupt
        }
    kind == WiiuFailureKind.Folder -> WiiuFailureText.FolderProbeFailed
    else -> WiiuFailureText.DiscProbeFailed
}

internal fun wiiuSettleKeyIndependent(
    inputMode: InputMode,
    info: WiiuInfo?,
    failure: WiiuProbeFailure?,
    folderError: String?,
    folderKind: WiiuFolderKind?,
): Boolean = when {
    info?.container == WiiuContainer.Folder -> true
    failure == WiiuProbeFailure.NotDisc ||
        failure == WiiuProbeFailure.Corrupt -> true
    inputMode == InputMode.WiiuFolder && info == null &&
        folderError != null -> true
    inputMode == InputMode.WiiuFolder && info == null &&
        folderKind == WiiuFolderKind.Installed -> true
    else -> false
}

internal fun wiiuCandidatesFingerprint(dbKeys: List<String>, titleIds: LongArray): Long {
    var hash = 1469598103934665603L
    fun mix(value: Long) {
        hash = hash xor value
        hash *= 1099511628211L
    }
    mix(dbKeys.size.toLong())
    dbKeys.forEach { key ->
        key.forEach { mix(it.code.toLong()) }
        mix(0L)
    }
    titleIds.forEach { mix(it) }
    return hash
}

private data class BatchSpaceCandidate(
    val name: String,
    val size: Long,
    val verdict: NdsVerdict,
    val uri: Uri?,
)

data class MultiPickSkippedInfo(
    val uri: Uri,
    val name: String,
    val size: Long,
    val isArchive: Boolean,
    val isWiiu: Boolean = false,
)

class DecryptUiState(application: Application) : AndroidViewModel(application) {
    private val appContext: Context
        get() = getApplication<Application>()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var inputMode by mutableStateOf(InputMode.None)
    private var incomingGrantRelease: (() -> Unit)? = null
    private var incomingGrantUri: Uri? = null
    var singleFileUri by mutableStateOf<Uri?>(null)
    var singleFileName by mutableStateOf<String?>(null)
    var singleFileSize by mutableStateOf(-1L)
    var pickedArchiveUri by mutableStateOf<Uri?>(null)
    var pickedArchiveName by mutableStateOf<String?>(null)
    var archiveEntries by mutableStateOf<List<ArchiveEntryInfo>>(emptyList())
    var archiveSkippedEntryCount by mutableStateOf(0)
    var archiveScanning by mutableStateOf(false)
    var archiveScanRefusal by mutableStateOf<ArchiveScan.Refused?>(null)
    var archiveEntryRefusalText by mutableStateOf<String?>(null)
    var archiveStagedBytes by mutableStateOf(0L)
    private var archiveSession: StagedArchiveSession? = null
    internal fun archiveSessionOrCreate(): StagedArchiveSession =
        archiveSession ?: StagedArchiveSession().also { archiveSession = it }

    internal fun dropArchiveSession(session: StagedArchiveSession?) {
        if (session != null) archiveSession = null
    }

    private fun pendingArchiveStageBytes(): Long {
        val uri = pickedArchiveUri ?: return 0L
        return if ((archiveSession?.stagedBytesFor(uri) ?: 0L) > 0L) {
            0L
        } else {
            archiveStagedBytes
        }
    }
    var multiPickEntries by mutableStateOf<List<MultiPickEntryInfo>>(emptyList())
    var multiPickSkipped by mutableStateOf<List<MultiPickSkippedInfo>>(emptyList())
    var multiPickScanning by mutableStateOf(false)
    var multiPickScanFailed by mutableStateOf(false)
    var additionalAccepting by mutableStateOf(false)
    var singleAccepting by mutableStateOf(false)
    private var multiPickScanJob: Job? = null
    private var additionalAcceptJob: Job? = null
    private var acceptJob: Job? = null
    val multiPickPreviews = mutableStateMapOf<Uri, GamePreview?>()
    val multiPickWiiuInfos = mutableStateMapOf<Uri, WiiuInfo>()
    val multiPickWiiuIcons = mutableStateMapOf<Uri, Bitmap?>()
    val multiPickPreviewLoading = mutableStateMapOf<Uri, Boolean>()
    val multiPickPreviewFailed = mutableStateMapOf<Uri, Boolean>()
    private val multiPickPreviewSemaphore = Semaphore(3)
    private val multiPickPreviewJobs = mutableMapOf<Uri, Job>()
    var format by mutableStateOf(OutputFormat.Cia)
    var ndsFormat by mutableStateOf(NdsOutputFormat.Nds)
    var wiiuFormat by mutableStateOf(WiiuOp.Wua)
    var wiiuInfo by mutableStateOf<WiiuInfo?>(null)
    var wiiuProbeFailure by mutableStateOf<WiiuProbeFailure?>(null)
    var wiiuIcon by mutableStateOf<Bitmap?>(null)
    var wiiuKeyFeedback by mutableStateOf<String?>(null)
    var skippedWiiuNames by mutableStateOf<List<String>>(emptyList())
    var wiiuFolderUri by mutableStateOf<Uri?>(null)
    var wiiuFolderName by mutableStateOf<String?>(null)
    var wiiuFolderKind by mutableStateOf<WiiuFolderKind?>(null)
    var wiiuFolderSize by mutableStateOf(0L)
    var wiiuFolderError by mutableStateOf<String?>(null)
    private var wiiuRevisionJob: Job? = null
    private var wiiuWatchGeneration = -1
    private var wiiuProbeJob: Job? = null
    private var wiiuProbePending = false
    private var wiiuSettledCallback: ((WiiuInfo?) -> Unit)? = null
    private var probedCandidatesHash: Long? = null
    var requestedFormat by mutableStateOf(OutputFormat.Cia)
    var ndsVerdict by mutableStateOf<NdsVerdict>(NdsVerdict.Unknown)
    var singlePreviewFetched by mutableStateOf(false)
    private var singleSniffJob: Job? = null
    private var archiveScanJob: Job? = null
    var archiveGrouped by mutableStateOf(false)
    var isRunning by mutableStateOf(false)
    var runningJob by mutableStateOf<Job?>(null)
    var singleJob by mutableStateOf(false)
    var batchJob by mutableStateOf(false)
    var jobRunning by mutableStateOf(false)
    var packRunning by mutableStateOf(false)
    var packStopping by mutableStateOf(false)
    var runningPackMode by mutableStateOf<PackJobMode?>(null)
    var packPercent by mutableStateOf(0)
    var packStatus by mutableStateOf("")
    var runningBatch by mutableStateOf<BatchState.Running?>(null)
    var finishedBatchResults by mutableStateOf<List<BatchResult>?>(null)
    var batchCancelled by mutableStateOf(false)
    var cancelReason by mutableStateOf<CancelReason?>(null)
    var checkingSpace by mutableStateOf(false)
    var serviceMirrorSettled by mutableStateOf(false)
    var percent by mutableStateOf(0)
    var lastResult by mutableStateOf<DecryptResult?>(null)
    var metadata by mutableStateOf(DecryptMetadata())
    var gamePreview by mutableStateOf<GamePreview?>(null)
    var previewLoading by mutableStateOf(false)
    var inputGeneration by mutableStateOf(0)
    var inputChangeGeneration = 0
    var preparingBatch by mutableStateOf(false)
    val inputLocked: Boolean
        get() = isRunning || jobRunning || preparingBatch || checkingSpace ||
            additionalAccepting || singleAccepting || packRunning
    val preStartBusy: Boolean
        get() = preparingBatch || checkingSpace || pendingStart != null
    var pendingLowSpace by mutableStateOf<PendingSpaceWarning?>(null)
    var pendingStart by mutableStateOf<PendingStart?>(null)
    var singleFileError by mutableStateOf<String?>(null)
    val logLines = mutableStateListOf<String>().apply { addAll(SessionInfo.header()) }
    var mirroredLogSize = 0
    var mirroredSingleLog: BatchLog? = null
    var singleLogSeen = 0
    var singleOutcomeLoggedFor: Any? = null
    val batchLogLines = mutableStateListOf<String>()
    var mirroredBatchLog: BatchLog? = null
    var batchLogSeen = 0
    val logListState = LazyListState()
    val logFollowing = mutableStateOf(true)
    val controlsScrollState = ScrollState(0)
    var showThreeDsFormatHelp by mutableStateOf(false)
    var showNdsFormatHelp by mutableStateOf(false)
    var showWiiuFormatHelp by mutableStateOf(false)
    var showAcceptedFormatsHelp by mutableStateOf(false)
    var showClearFilesDialog by mutableStateOf(false)

    fun resetLog() {
        logLines.clear()
        logLines.addAll(SessionInfo.header())
        mirroredLogSize = 0
        mirroredSingleLog = null
        singleLogSeen = 0
        singleOutcomeLoggedFor = null
        logFollowing.value = true
    }

    fun clearBatchMirror() {
        batchLogLines.clear()
        mirroredBatchLog = null
        batchLogSeen = 0
        finishedBatchResults = null
        batchCancelled = false
        cancelReason = null
    }

    fun replaceLogBody(lines: List<String>) {
        val headerSize = logLines.size - mirroredLogSize
        val shrank = headerSize + lines.size < logLines.size
        while (logLines.size > headerSize) logLines.removeAt(logLines.lastIndex)
        logLines.addAll(lines)
        mirroredLogSize = lines.size
        if (shrank) logFollowing.value = true
    }

    fun catchUpBatchLog(log: BatchLog) {
        val sizeBefore = batchLogLines.size
        if (mirroredBatchLog !== log) {
            mirroredBatchLog = log
            batchLogLines.clear()
            batchLogSeen = 0
            finishedBatchResults = null
            batchCancelled = false
        }
        val read = log.readFrom(batchLogSeen)
        if (read.lines.isNotEmpty()) batchLogLines.addAll(read.lines)
        batchLogSeen = read.cursor
        if (batchLogLines.size < sizeBefore) logFollowing.value = true
    }

    fun catchUpSingleLog(log: BatchLog) {
        if (mirroredSingleLog !== log) {
            mirroredSingleLog = log
            singleLogSeen = 0
        }
        val read = log.bodyFrom(0, singleLogSeen)
        if (!read.found) return
        if (read.lines.isNotEmpty()) {
            logLines.addAll(read.lines)
            mirroredLogSize += read.lines.size
        }
        singleLogSeen = read.offset
    }

    fun appendLogLine(line: String, scrollToEnd: Boolean = false) {
        val inBatchView = (batchJob || runningBatch?.isBatch == true) &&
            batchLogLines.isNotEmpty()
        if (inBatchView) {
            batchLogLines += line
        } else {
            logLines += line
            mirroredLogSize += 1
        }
        LogStream.appendUiLine(appContext, line)
        if (scrollToEnd) {
            logFollowing.value = true
        }
    }

    val hasFilesAdded: Boolean
        get() = singleFileUri != null || pickedArchiveUri != null ||
            wiiuFolderUri != null ||
            multiPickEntries.isNotEmpty() || multiPickSkipped.isNotEmpty() ||
            (inputMode == InputMode.MultiPick && multiPickScanFailed &&
                !multiPickScanning)

    val inputControlsEnabled: Boolean
        get() = !inputLocked && !multiPickScanning && !archiveScanning &&
            !((inputMode == InputMode.SingleFile ||
                inputMode == InputMode.WiiuFolder) && previewLoading)

    val canClearFiles: Boolean
        get() = hasFilesAdded && inputControlsEnabled

    fun clearAllFiles() {
        if (!canClearFiles) return
        val batchView = (batchJob || runningBatch?.isBatch == true) &&
            batchLogLines.isNotEmpty()
        val keptLines = if (batchView) batchLogLines.toList() else logLines.toList()
        val headerSize = (logLines.size - mirroredLogSize).coerceIn(0, keptLines.size)
        val keptFollowing = logFollowing.value
        resetForNewInput()
        inputMode = InputMode.None
        logLines.clear()
        logLines.addAll(keptLines)
        mirroredLogSize = keptLines.size - headerSize
        logFollowing.value = keptFollowing
    }

    fun resetRuntime() {
        isRunning = false
        singleJob = false
        batchJob = false
        jobRunning = false
        runningBatch = null
        clearBatchMirror()
        requestedFormat = OutputFormat.Cia
        preparingBatch = false
        runningJob?.cancel()
        runningJob = null
        percent = 0
        lastResult = null
        metadata = DecryptMetadata()
        resetLog()
    }

    fun resetForNewInput(keepIncomingGrant: Boolean = false) {
        inputChangeGeneration++
        if (!keepIncomingGrant) {
            incomingGrantRelease?.invoke()
            incomingGrantRelease = null
            incomingGrantUri = null
        }
        inputGeneration++
        singleSniffJob?.cancel()
        singleSniffJob = null
        wiiuRevisionJob?.cancel()
        wiiuRevisionJob = null
        wiiuProbeJob?.cancel()
        wiiuProbeJob = null
        wiiuProbePending = false
        wiiuSettledCallback = null
        probedCandidatesHash = null
        clearWiiuProbe()
        wiiuFormat = WiiuOp.Wua
        skippedWiiuNames = emptyList()
        wiiuFolderUri = null
        wiiuFolderName = null
        wiiuFolderKind = null
        wiiuFolderSize = 0L
        val cancelledScanJob = archiveScanJob
        archiveScanJob?.cancel()
        archiveScanJob = null
        val closingSession = archiveSession
        archiveSession = null
        if (closingSession != null) {
            cleanupScope.launch {
                withContext(NonCancellable + Dispatchers.IO) {
                    cancelledScanJob?.join()
                    closingSession.close()
                }
            }
        }
        multiPickScanJob?.cancel()
        multiPickScanJob = null
        additionalAcceptJob?.cancel()
        additionalAcceptJob = null
        acceptJob?.cancel()
        acceptJob = null
        multiPickPreviewJobs.values.forEach { it.cancel() }
        multiPickPreviewJobs.clear()
        singleFileUri = null
        singleFileName = null
        singleFileSize = -1L
        singlePreviewFetched = false
        pickedArchiveUri = null
        pickedArchiveName = null
        archiveEntries = emptyList()
        archiveSkippedEntryCount = 0
        archiveScanning = false
        archiveScanRefusal = null
        archiveEntryRefusalText = null
        archiveStagedBytes = 0L
        multiPickEntries = emptyList()
        multiPickSkipped = emptyList()
        multiPickScanning = false
        multiPickScanFailed = false
        additionalAccepting = false
        singleAccepting = false
        multiPickPreviews.clear()
        multiPickWiiuInfos.clear()
        multiPickWiiuIcons.clear()
        multiPickPreviewLoading.clear()
        multiPickPreviewFailed.clear()
        gamePreview = null
        ndsVerdict = NdsVerdict.Unknown
        previewLoading = false
        (pendingLowSpace as? PendingSpaceWarning.Single)?.let { deleteOutputAsync(it.output) }
        pendingLowSpace = null
        when (val pending = pendingStart) {
            is PendingStart.Single -> deleteOutputAsync(pending.output)
            is PendingStart.PreparedBatch -> deleteOutputsAsync(pending.items)
            is PendingStart.BatchTree, null -> {}
        }
        pendingStart = null
        checkingSpace = false
        singleFileError = null
        showThreeDsFormatHelp = false
        showNdsFormatHelp = false
        showWiiuFormatHelp = false
        showAcceptedFormatsHelp = false
        showClearFilesDialog = false
        resetRuntime()
    }

    override fun onCleared() {
        val release = incomingGrantRelease
        incomingGrantRelease = null
        incomingGrantUri = null
        if (release != null) DecryptionService.releaseTransferredGrant(release)
        super.onCleared()
    }

    fun storeNdsSniff(generation: Int, result: NdsSniffResult) {
        ndsVerdict = when (result) {
            is NdsSniffResult.Nds -> NdsVerdict.Nds(result.info)
            NdsSniffResult.NotNds -> NdsVerdict.NotNds
            is NdsSniffResult.Failed -> ndsVerdict
        }
    }

    fun effectiveNdsVerdict(): NdsVerdict = when (val v = ndsVerdict) {
        NdsVerdict.Unknown -> archiveEntries.singleOrNull()?.verdict ?: NdsVerdict.Unknown
        else -> v
    }

    fun isNds(): Boolean = effectiveNdsVerdict() is NdsVerdict.Nds

    fun isWiiuSingle(): Boolean =
        (inputMode == InputMode.SingleFile &&
            singleFileName?.isWiiuImageName() == true && wiiuInfo != null) ||
            (inputMode == InputMode.WiiuFolder &&
                wiiuFolderUri != null && wiiuInfo != null)

    fun wiiuFailureKind(): WiiuFailureKind? = wiiuFailureKindOf(
        inputMode, singleFileName, wiiuInfo, wiiuProbeFailure, wiiuFolderError,
    )

    fun wiiuFailureText(): WiiuFailureText? = wiiuFailureTextOf(
        wiiuFailureKind(), wiiuProbeFailure, wiiuFolderError,
    )

    fun wiiuShowUnsupportedMark(): Boolean =
        wiiuUnsupportedMarkOf(inputMode, wiiuInfo, wiiuProbeFailure, wiiuFolderError)

    fun wiiuOutputBytesEstimate(): Long {
        val info = wiiuInfo ?: return 0L
        val estimate = wiiuSpaceDestBytes(
            wiiuFormat, info.dataBytes, info.imageSize,
            info.titles.sumOf { it.fileCount.coerceAtLeast(0) },
        )
        val fallbackSize = if (inputMode == InputMode.WiiuFolder) {
            wiiuFolderSize
        } else {
            singleFileSize
        }
        val charged = wiiuChargedDestBytes(estimate, fallbackSize)
        return if (charged == 0L && fallbackSize < 0L) -1L else charged
    }

    fun wiiuOutputBaseName(): String = wiiuOutputBaseNameOf(
        if (inputMode == InputMode.WiiuFolder) wiiuFolderName else null,
        singleFileName,
    )

    private fun GamePreview.toCiaProfile(): CiaProfile = CiaProfile(
        kind = kind,
        alreadyDecrypted = alreadyDecrypted,
        isNcsd = isNcsd,
        container = container,
    )

    fun singleAlreadyDecryptedNoOp(): Boolean {
        val name = when (inputMode) {
            InputMode.Archive -> archiveEntries.singleOrNull()?.name
            else -> singleFileName
        } ?: return false
        val profile = if (inputMode == InputMode.SingleFile) {
            gamePreview?.toCiaProfile()
        } else {
            null
        }
        return alreadyDecryptedNoOp(
            effectiveNdsVerdict(), name, format, ndsFormat, profile,
        )
    }

    fun showAlreadyDecryptedSkip() {
        resetLog()
        appendLogLine(appContext.getString(R.string.error_already_decrypted))
        isRunning = false
        lastResult = DecryptResult.AlreadyDecrypted
        metadata = DecryptMetadata()
    }

    fun startSingleAfterOutputPicked(
        service: DecryptionService?,
        outUri: Uri,
        inputBytes: Long,
        format: OutputFormat,
        ndsFormat: NdsOutputFormat,
        wiiuOp: WiiuOp?,
        wiiuOutputBytes: Long,
        ignoreLowSpace: Boolean = false,
    ) {
        if (singleAlreadyDecryptedNoOp()) {
            showAlreadyDecryptedSkip()
            deleteOutputAsync(outUri)
            return
        }
        val boundService = service ?: run {
            Log.e(TAG, "ERR: decrypt service unavailable")
            val msg = appContext.getString(R.string.error_service_unavailable)
            lastResult = null
            appendLogLine(
                "ERR: " + appContext.getString(R.string.error_could_not_start, msg),
                scrollToEnd = true,
            )
            deleteOutputAsync(outUri)
            return
        }
        val item = when (inputMode) {
            InputMode.SingleFile -> {
                val inUri = singleFileUri ?: run {
                    deleteOutputAsync(outUri)
                    return
                }
                val name = singleFileName
                    ?: appContext.getString(R.string.fallback_input_name)
                BatchItem(
                    source = BatchSource.Direct(inUri),
                    output = outUri,
                    displayName = name,
                    inputSizeBytes = inputBytes,
                    verdict = ndsVerdict,
                    isCia = name.isCiaName(),
                    wiiuOp = wiiuOp.takeIf { isWiiuSingle() },
                    wiiuOutputBytes = if (isWiiuSingle()) wiiuOutputBytes else 0L,
                    ciaProfile = gamePreview?.let {
                        CiaProfileAttempt.Settled(it.toCiaProfile())
                    } ?: CiaProfileAttempt.NotTried,
                )
            }
            InputMode.Archive -> {
                val archiveUri = pickedArchiveUri ?: run {
                    deleteOutputAsync(outUri)
                    return
                }
                val entry = archiveEntries.firstOrNull() ?: run {
                    deleteOutputAsync(outUri)
                    return
                }
                val entryBase = entry.name.substringAfterLast('/').ifBlank { "entry.bin" }
                val archiveDisplayName = pickedArchiveName
                    ?: appContext.getString(R.string.fallback_archive_name)
                BatchItem(
                    source = BatchSource.ArchiveEntry(
                        archiveUri, archiveDisplayName, entry.name, entry.index,
                        entry.kind, session = archiveSessionOrCreate(),
                    ),
                    output = outUri,
                    displayName = "$archiveDisplayName / $entryBase",
                    inputSizeBytes = entry.size,
                    verdict = entry.verdict,
                    isCia = entry.name.isCiaName(),
                    stagedArchiveBytes = archiveStagedBytes,
                )
            }
            InputMode.WiiuFolder -> {
                val treeUri = wiiuFolderUri ?: return
                BatchItem(
                    source = BatchSource.Folder(treeUri, wiiuFolderKind),
                    output = outUri,
                    displayName = wiiuFolderName ?: "folder",
                    inputSizeBytes = inputBytes,
                    verdict = ndsVerdict,
                    wiiuOutputBytes = wiiuOutputBytes,
                )
            }
            InputMode.MultiPick -> {
                deleteOutputAsync(outUri)
                return
            }
            InputMode.None -> {
                deleteOutputAsync(outUri)
                return
            }
        }
        if (!DecryptionService.launch(appContext)) {
            val msg = appContext.getString(R.string.error_service_start_failed)
            lastResult = null
            appendLogLine(
                "ERR: " + appContext.getString(R.string.error_could_not_start, msg),
                scrollToEnd = true,
            )
            deleteOutputAsync(outUri)
            return
        }
        when (val startResult = boundService.startBatch(
            listOf(item), format, ndsFormat,
            isBatch = false,
            ignoreLowSpace = ignoreLowSpace,
        )) {
            BatchStart.Started -> {
                dropArchiveSession(
                    (item.source as? BatchSource.ArchiveEntry)?.session,
                )
                singleJob = true
                isRunning = true
                percent = 0
                lastResult = null
                metadata = DecryptMetadata()
                resetLog()
                requestedFormat = format
            }
            BatchStart.Busy, BatchStart.StartFailed -> {
                val msg = appContext.getString(
                    if (startResult == BatchStart.Busy) {
                        R.string.error_service_busy
                    } else {
                        R.string.error_service_start_failed
                    },
                )
                lastResult = null
                appendLogLine(
                    "ERR: " + appContext.getString(R.string.error_could_not_start, msg),
                    scrollToEnd = true,
                )
                deleteOutputAsync(outUri)
            }
        }
    }

    private fun deleteOutputAsync(uri: Uri) {
        cleanupScope.launch { deleteOutputNow(uri) }
    }

    private suspend fun deleteOutputNow(uri: Uri) {
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { DocumentFile.fromSingleUri(appContext, uri)?.delete() }
        }
    }

    private fun deleteOutputsAsync(items: List<BatchItem>) {
        cleanupScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                deleteBatchOutputs(appContext, items)
            }
        }
    }

    fun dismissLowSpaceWarning() {
        val warning = pendingLowSpace
        pendingLowSpace = null
        checkingSpace = false
        if (warning is PendingSpaceWarning.Single) {
            deleteOutputAsync(warning.output)
        }
    }

    fun acceptPickedUris(
        uris: List<Uri>,
        unsupportedErrorRes: Int,
        fromViewDelivery: Boolean = false,
        grantRelease: (() -> Unit)? = null,
    ) {
        if (uris.isEmpty()) return
        if (uris.size > 1) {
            resetForNewInput()
            inputMode = InputMode.MultiPick
            startMultiPickScan(uris)
            return
        }
        val uri = uris.single()
        singleAccepting = true
        acceptJob = viewModelScope.launch {
            var grantTransferred = false
            try {
            val (name, size) = withContext(Dispatchers.IO) {
                queryPickedNameAndSize(appContext, uri)
            }
            when (classifyPickedName(name)) {
                PickFileKind.Archive -> {
                    resetForNewInput()
                    inputMode = InputMode.Archive
                    pickedArchiveUri = uri
                    pickedArchiveName = name
                    incomingGrantRelease = grantRelease
                    incomingGrantUri = uri
                    grantTransferred = true
                    startArchiveScan(uri, name)
                }
                PickFileKind.Supported, PickFileKind.WiiuImage -> {
                    resetForNewInput()
                    inputMode = InputMode.SingleFile
                    singleFileUri = uri
                    singleFileName = name
                    singleFileSize = size
                    incomingGrantRelease = grantRelease
                    incomingGrantUri = uri
                    grantTransferred = true
                    if (!fromViewDelivery) {
                        previewLoading = true
                        startSingleSniff()
                    }
                }
                PickFileKind.Unsupported -> {
                    val looksArchive = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            detectArchiveKind(readArchiveHeadBytes(appContext, uri), name)
                        }.getOrNull() != null
                    }
                    if (looksArchive) {
                        resetForNewInput()
                        inputMode = InputMode.Archive
                        pickedArchiveUri = uri
                        pickedArchiveName = name
                        incomingGrantRelease = grantRelease
                        incomingGrantUri = uri
                        grantTransferred = true
                        startArchiveScan(uri, name)
                    } else {
                        singleFileError = appContext.getString(unsupportedErrorRes)
                    }
                }
            }
            } finally {
                if (!grantTransferred) grantRelease?.invoke()
                singleAccepting = false
            }
        }
    }

    private fun wiiuEntriesPickLists(
        scan: WiiuBatchFolderScan.Entries,
        treeUri: Uri,
    ): Pair<List<Triple<Uri, String, Long>>, List<MultiPickEntryInfo>> =
        scan.files.map { child ->
            Triple(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, child.id),
                child.name,
                child.size,
            )
        } to scan.titles.map { title ->
            MultiPickEntryInfo(
                uri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri, title.child.id,
                ),
                name = title.child.name,
                size = -1L,
                wiiuKind = title.kind,
            )
        }

    fun acceptWiiuFolder(treeUri: Uri) {
        acceptJob?.cancel()
        acceptJob = null
        val acceptGeneration = inputGeneration
        acceptJob = viewModelScope.launch {
            val name = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    wiiuTreeDisplayName(appContext, treeUri)
                }.getOrNull()
            }
            if (inputGeneration != acceptGeneration) return@launch
            val authority = treeUri.authority
            val scan = if (authority == null) {
                null
            } else {
                withContext(Dispatchers.IO) {
                    runCatchingCancellable {
                        scanWiiuBatchFolder(appContext, treeUri)
                    }.getOrNull()
                }
            }
            if (inputGeneration != acceptGeneration) return@launch
            when (scan) {
                is WiiuBatchFolderScan.Entries -> {
                    resetForNewInput()
                    inputMode = InputMode.MultiPick
                    val (triples, titleEntries) = wiiuEntriesPickLists(
                        scan, treeUri,
                    )
                    startMultiPickScan(
                        preGathered = triples,
                        extraEntries = titleEntries,
                    )
                }
                is WiiuBatchFolderScan.RootTitle -> {
                    resetForNewInput()
                    inputMode = InputMode.WiiuFolder
                    wiiuFolderUri = treeUri
                    wiiuFolderName = name
                    previewLoading = true
                    ensureWiiuRevisionWatch()
                    startWiiuProbe()
                }
                WiiuBatchFolderScan.Empty -> {
                    singleFileError = appContext.getString(R.string.wiiu_folder_not_title)
                }
                WiiuBatchFolderScan.Failed, null -> {
                    singleFileError =
                        appContext.getString(R.string.wiiu_folder_probe_failed)
                }
            }
        }
    }
    fun acceptAdditionalUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (inputMode != InputMode.SingleFile && inputMode != InputMode.WiiuFolder &&
            inputMode != InputMode.MultiPick) return
        inputChangeGeneration++
        additionalAccepting = true
        additionalAcceptJob = viewModelScope.launch {
            val picked = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    currentCoroutineContext().ensureActive()
                    val (name, size) = queryPickedNameAndSize(appContext, uri)
                    Triple(
                        uri,
                        name ?: appContext.getString(R.string.fallback_input_name),
                        size,
                    )
                }
            }
            val existingUris = mutableSetOf<Uri>()
            val existingNameSizes = mutableSetOf<Pair<String, Long>>()
            when (inputMode) {
                InputMode.SingleFile -> {
                    singleFileUri?.let { existingUris += it }
                    val name = singleFileName
                    if (name != null && singleFileSize >= 0L) {
                        existingNameSizes += name to singleFileSize
                    }
                }
                InputMode.WiiuFolder -> {
                    wiiuFolderUri?.let { existingUris += it }
                    val name = wiiuFolderName
                    if (name != null && wiiuFolderSize >= 0L) {
                        existingNameSizes += name to wiiuFolderSize
                    }
                }
                InputMode.MultiPick -> {
                    multiPickEntries.forEach { entry ->
                        existingUris += entry.uri
                        if (entry.size >= 0L) existingNameSizes += entry.name to entry.size
                    }
                    multiPickSkipped.forEach { skipped ->
                        existingUris += skipped.uri
                        if (skipped.size >= 0L) {
                            existingNameSizes += skipped.name to skipped.size
                        }
                    }
                }
                else -> {
                    additionalAccepting = false
                    return@launch
                }
            }
            val fresh = mutableListOf<Triple<Uri, String, Long>>()
            val duplicateNames = mutableListOf<String>()
            for ((uri, name, size) in picked) {
                val duplicate = uri in existingUris ||
                    (size >= 0L && (name to size) in existingNameSizes)
                if (duplicate) {
                    duplicateNames += name
                } else {
                    fresh += Triple(uri, name, size)
                    existingUris += uri
                    if (size >= 0L) existingNameSizes += name to size
                }
            }
            val duplicateNamesText = archiveSkippedNamesText(duplicateNames) { extra ->
                appContext.resources.getQuantityString(
                    R.plurals.archive_skipped_more, extra, extra,
                )
            }
            if (fresh.isEmpty()) {
                appendLogLine(
                    appContext.getString(
                        R.string.already_in_list, duplicateNamesText,
                    ),
                    scrollToEnd = true,
                )
                multiPickScanFailed = false
                additionalAccepting = false
                return@launch
            }
            val converted = when (val conversion = resolveSingleConversion()) {
                is SingleConversion.Converted -> conversion
                is SingleConversion.Failed -> {
                    appendLogLine(
                        appContext.getString(conversion.messageRes),
                        scrollToEnd = true,
                    )
                    additionalAccepting = false
                    return@launch
                }
            }
            resetRuntime()
            singleFileError = null
            if (duplicateNames.isNotEmpty()) {
                appendLogLine(
                    appContext.getString(
                        R.string.already_in_list, duplicateNamesText,
                    ),
                    scrollToEnd = true,
                )
            }
            applySingleConversion(converted)
            additionalAccepting = false
            startMultiPickScan(preGathered = fresh)
        }
    }

    private sealed interface SingleConversion {
        data class Converted(
            val entry: MultiPickEntryInfo?,
            val carryPreview: Boolean = false,
            val preview: GamePreview? = null,
        ) : SingleConversion

        data class Failed(val messageRes: Int) : SingleConversion
    }

    private suspend fun resolveSingleConversion(): SingleConversion {
        return when (inputMode) {
            InputMode.SingleFile -> {
                val uri = singleFileUri
                    ?: return SingleConversion.Failed(R.string.wiiu_folder_probe_failed)
                val name = singleFileName
                    ?: appContext.getString(R.string.fallback_input_name)
                if (singleFileName?.isWiiuImageName() == true) {
                    SingleConversion.Converted(
                        MultiPickEntryInfo(
                            uri, name, singleFileSize, isWiiuDisc = true,
                        ),
                    )
                } else {
                    SingleConversion.Converted(
                        entry = MultiPickEntryInfo(uri, name, singleFileSize, ndsVerdict),
                        carryPreview = singlePreviewFetched,
                        preview = gamePreview,
                    )
                }
            }
            InputMode.WiiuFolder -> {
                val uri = wiiuFolderUri
                    ?: return SingleConversion.Failed(R.string.wiiu_folder_probe_failed)
                var kind = wiiuFolderKind
                var size = wiiuFolderSize
                if (kind == null) {
                    when (val prep = withContext(Dispatchers.IO) {
                        prepareWiiuFolderForProbe(appContext, uri)
                    }) {
                        is WiiuFolderProbePrep.Nus -> {
                            kind = WiiuFolderKind.Nus
                            if (size <= 0L) size = prep.sizeBytes
                        }
                        is WiiuFolderProbePrep.Installed -> {
                            kind = WiiuFolderKind.Installed
                            if (size <= 0L) size = prep.sizeBytes
                        }
                        WiiuFolderProbePrep.NotTitle -> return SingleConversion.Failed(
                            R.string.wiiu_folder_not_title,
                        )
                        WiiuFolderProbePrep.SeveralTitles -> return SingleConversion.Failed(
                            R.string.wiiu_folder_pick_one,
                        )
                        WiiuFolderProbePrep.Failed -> return SingleConversion.Failed(
                            R.string.wiiu_folder_probe_failed,
                        )
                    }
                }
                val settledKind = kind
                    ?: return SingleConversion.Failed(R.string.wiiu_folder_probe_failed)
                SingleConversion.Converted(
                    MultiPickEntryInfo(
                        uri = uri,
                        name = wiiuFolderName
                            ?: appContext.getString(R.string.fallback_input_name),
                        size = size,
                        wiiuKind = settledKind,
                    ),
                )
            }
            InputMode.MultiPick -> SingleConversion.Converted(null)
            else -> SingleConversion.Failed(R.string.wiiu_folder_probe_failed)
        }
    }

    private fun applySingleConversion(conversion: SingleConversion.Converted) {
        when (inputMode) {
            InputMode.SingleFile -> {
                singleSniffJob?.cancel()
                singleSniffJob = null
                val entry = conversion.entry
                if (entry != null) {
                    multiPickEntries = multiPickEntries + entry
                    if (conversion.carryPreview) {
                        multiPickPreviews[entry.uri] = conversion.preview
                    }
                }
                singleFileUri = null
                singleFileName = null
                singleFileSize = -1L
                previewLoading = false
            }
            InputMode.WiiuFolder -> {
                wiiuProbeJob?.cancel()
                wiiuProbeJob = null
                wiiuRevisionJob?.cancel()
                wiiuRevisionJob = null
                val entry = conversion.entry
                if (entry != null) {
                    multiPickEntries = multiPickEntries + entry
                }
                wiiuFolderUri = null
                wiiuFolderName = null
                wiiuFolderKind = null
                wiiuFolderSize = 0L
                clearWiiuProbe()
                previewLoading = false
            }
            InputMode.MultiPick -> {}
            else -> {}
        }
        inputMode = InputMode.MultiPick
    }

    fun acceptAdditionalFolder(treeUri: Uri) {
        if (inputMode != InputMode.SingleFile && inputMode != InputMode.WiiuFolder &&
            inputMode != InputMode.MultiPick) return
        inputChangeGeneration++
        additionalAccepting = true
        val acceptGeneration = inputGeneration
        additionalAcceptJob = viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    runCatchingCancellable {
                        val name = wiiuTreeDisplayName(appContext, treeUri)
                        scanWiiuBatchFolder(appContext, treeUri) to name
                    }.getOrNull()
                }
                if (inputGeneration != acceptGeneration) return@launch
                if (prepared == null) {
                    appendLogLine(
                        appContext.getString(R.string.wiiu_folder_probe_failed),
                        scrollToEnd = true,
                    )
                    return@launch
                }
                val (scan, folderName) = prepared
                val triples = mutableListOf<Triple<Uri, String, Long>>()
                val titleEntries = mutableListOf<MultiPickEntryInfo>()
                when (scan) {
                    is WiiuBatchFolderScan.RootTitle -> {
                        titleEntries += MultiPickEntryInfo(
                            uri = treeUri,
                            name = folderName,
                            size = -1L,
                            wiiuKind = scan.kind,
                        )
                    }
                    is WiiuBatchFolderScan.Entries -> {
                        val (entryTriples, entryTitles) = wiiuEntriesPickLists(
                            scan, treeUri,
                        )
                        triples += entryTriples
                        titleEntries += entryTitles
                    }
                    WiiuBatchFolderScan.Empty -> {
                        appendLogLine(
                            appContext.getString(R.string.multi_pick_no_convertible),
                            scrollToEnd = true,
                        )
                        return@launch
                    }
                    WiiuBatchFolderScan.Failed -> {
                        appendLogLine(
                            appContext.getString(R.string.wiiu_folder_probe_failed),
                            scrollToEnd = true,
                        )
                        return@launch
                    }
                }
                val existingUris = buildSet<Uri> {
                    singleFileUri?.let { add(it) }
                    wiiuFolderUri?.let { add(it) }
                    multiPickEntries.forEach { add(it.uri) }
                    multiPickSkipped.forEach { add(it.uri) }
                }
                val existingNameSizes = buildSet<Pair<String, Long>> {
                    val singleName = singleFileName
                    if (singleName != null && singleFileSize >= 0L) {
                        add(singleName to singleFileSize)
                    }
                    val folderSingleName = wiiuFolderName
                    if (folderSingleName != null && wiiuFolderSize >= 0L) {
                        add(folderSingleName to wiiuFolderSize)
                    }
                    multiPickEntries.forEach {
                        if (it.size >= 0L) add(it.name to it.size)
                    }
                    multiPickSkipped.forEach {
                        if (it.size >= 0L) add(it.name to it.size)
                    }
                }
                val freshTriples = triples.filter { (uri, name, size) ->
                    uri !in existingUris &&
                        !(size >= 0L && (name to size) in existingNameSizes)
                }
                val freshTitles = titleEntries.filter { it.uri !in existingUris }
                if (freshTriples.isEmpty() && freshTitles.isEmpty()) {
                    appendLogLine(
                        appContext.getString(R.string.already_in_list, folderName),
                        scrollToEnd = true,
                    )
                    return@launch
                }
                val converted = when (val conversion = resolveSingleConversion()) {
                    is SingleConversion.Converted -> conversion
                    is SingleConversion.Failed -> {
                        appendLogLine(
                            appContext.getString(conversion.messageRes),
                            scrollToEnd = true,
                        )
                        return@launch
                    }
                }
                resetRuntime()
                singleFileError = null
                applySingleConversion(converted)
                startMultiPickScan(
                    preGathered = freshTriples,
                    extraEntries = freshTitles,
                )
            } finally {
                if (inputGeneration == acceptGeneration) {
                    additionalAccepting = false
                }
            }
        }
    }

    fun startSingleSniff() {
        if (isWiiuProbeInput(singleFileName, inputMode == InputMode.WiiuFolder)) {
            if (singleFileUri == null && wiiuFolderUri == null) return
            ensureWiiuRevisionWatch()
            startWiiuProbe()
            return
        }
        val uri = singleFileUri ?: return
        val sniffGeneration = inputGeneration
        val carriedVerdict = ndsVerdict
        if (carriedVerdict is NdsVerdict.Nds) {
            previewLoading = false
            return
        }
        if (carriedVerdict == NdsVerdict.NotNds && singlePreviewFetched) {
            previewLoading = false
            return
        }
        previewLoading = true
        singleSniffJob?.cancel()
        singleSniffJob = viewModelScope.launch {
            if (carriedVerdict == NdsVerdict.Unknown) {
                val sniff = withContext(Dispatchers.IO) {
                    sniffDirectNds(appContext, uri)
                }
                if (inputGeneration != sniffGeneration) return@launch
                storeNdsSniff(sniffGeneration, sniff)
            }
            if (ndsVerdict is NdsVerdict.Nds) {
                gamePreview = null
                previewLoading = false
                return@launch
            }
            if (!singlePreviewFetched) {
                val result = withContext(Dispatchers.IO) {
                    runCatchingCancellable { Cia3ds.get(appContext).preview(uri) }
                }
                if (inputGeneration != sniffGeneration) return@launch
                result.exceptionOrNull()?.let {
                    Log.e(TAG, "single preview failed", it)
                }
                when (val sniff = result.getOrNull()) {
                    is PreviewSniffResult.Preview -> {
                        gamePreview = sniff.preview
                        singlePreviewFetched = true
                    }
                    PreviewSniffResult.Not3ds -> {
                        gamePreview = null
                        singlePreviewFetched = true
                    }
                    is PreviewSniffResult.Failed -> {
                        Log.e(TAG, "single preview failed: ${sniff.reason}")
                    }
                    null -> Unit
                }
            }
            previewLoading = false
        }
    }

    private fun clearWiiuProbe(failure: WiiuProbeFailure? = null) {
        wiiuInfo = null
        wiiuProbeFailure = failure
        wiiuFolderError = null
        wiiuIcon = null
        wiiuKeyFeedback = null
    }

    private suspend fun probeWiiuAndApply(generation: Int): WiiuInfo? {
        val store = WiiuKeyStore.get(appContext)
        val candidates = store.candidates()
        if (inputGeneration == generation) {
            probedCandidatesHash = wiiuCandidatesFingerprint(
                candidates.dbKeys, candidates.titleIds,
            )
        }
        val probe: WiiuProbe = if (inputMode == InputMode.WiiuFolder) {
            val treeUri = wiiuFolderUri ?: return null
            when (val prep = withContext(Dispatchers.IO) {
                prepareWiiuFolderForProbe(appContext, treeUri)
            }) {
                is WiiuFolderProbePrep.Nus -> {
                    if (inputGeneration != generation) return null
                    wiiuFolderKind = WiiuFolderKind.Nus
                    wiiuFolderSize = prep.sizeBytes
                    wiiuFolderError = null
                    Cia3ds.get(appContext).wiiuProbeFolder(
                        prep.title, candidates.keys, candidates.titleIds,
                    )
                }
                is WiiuFolderProbePrep.Installed -> {
                    if (inputGeneration != generation) return null
                    wiiuFolderKind = WiiuFolderKind.Installed
                    wiiuFolderSize = prep.sizeBytes
                    wiiuFolderError = null
                    WiiuProbe.Parsed(prep.info)
                }
                WiiuFolderProbePrep.NotTitle, WiiuFolderProbePrep.SeveralTitles -> {
                    if (inputGeneration != generation) return null
                    clearWiiuProbe()
                    wiiuFolderError = appContext.getString(
                        if (prep == WiiuFolderProbePrep.NotTitle) {
                            R.string.wiiu_folder_not_title
                        } else {
                            R.string.wiiu_folder_pick_one
                        },
                    )
                    return null
                }
                WiiuFolderProbePrep.Failed -> WiiuProbe.Failed("cannot read this folder")
            }
        } else {
            val uri = singleFileUri ?: return null
            Cia3ds.get(appContext).wiiuProbe(uri, candidates.keys, candidates.titleIds)
        }
        if (inputGeneration != generation) return null
        return when (probe) {
            is WiiuProbe.Failed -> {
                Log.e(TAG, "ERR: WiiU probe failed: ${probe.reason}")
                clearWiiuProbe(WiiuProbeFailure.Engine)
                null
            }
            is WiiuProbe.Parsed -> {
                val info = probe.info
                val failure = wiiuProbeFailureFor(info)
                if (failure != null) {
                    Log.e(TAG, "ERR: WiiU probe did not settle a disc: state=${info.state} failure=$failure")
                    clearWiiuProbe(failure)
                    null
                } else {
                    val icon = info.iconBytes?.let { bytes ->
                        withContext(Dispatchers.IO) { decodeWiiuIcon(bytes) }
                    }
                    if (inputGeneration != generation) return null
                    wiiuInfo = info
                    wiiuProbeFailure = null
                    wiiuIcon = icon
                    if (info.ready) wiiuKeyFeedback = null
                    if (inputGeneration != generation) return null
                    recordWiiuMatches(store, candidates, info)
                    info
                }
            }
        }
    }

    fun startWiiuProbe(onSettled: ((WiiuInfo?) -> Unit)? = null) {
        if (singleFileUri == null && wiiuFolderUri == null) return
        if (onSettled != null) wiiuSettledCallback = onSettled
        if (wiiuProbeJob?.isActive == true) {
            wiiuProbePending = true
            return
        }
        val probeGeneration = inputGeneration
        previewLoading = true
        wiiuProbeJob = viewModelScope.launch {
            var info: WiiuInfo? = null
            try {
                while (true) {
                    info = try {
                        probeWiiuAndApply(probeGeneration)
                    } catch (t: CancellationException) {
                        throw t
                    } catch (t: Throwable) {
                        if (inputGeneration == probeGeneration) {
                            Log.e(TAG, "ERR: WiiU probe failed", t)
                            clearWiiuProbe(WiiuProbeFailure.Engine)
                        }
                        null
                    }
                    if (inputGeneration != probeGeneration) return@launch
                    if (!wiiuProbePending) break
                    wiiuProbePending = false
                }
            } finally {
                if (inputGeneration == probeGeneration) {
                    previewLoading = false
                    wiiuProbeJob = null
                    wiiuProbePending = false
                }
            }
            if (inputGeneration == probeGeneration) {
                val callback = wiiuSettledCallback
                wiiuSettledCallback = null
                callback?.invoke(info)
            }
        }
    }

    private suspend fun recordWiiuMatches(
        store: WiiuKeyStore,
        candidates: KeyCandidates,
        info: WiiuInfo,
    ) {
        val product = info.productCode.ifBlank { null }
        val firstTitleName = info.titles.firstOrNull()
            ?.let { it.name.ifBlank { it.shortName } }
            ?.ifBlank { null }
        val matches = buildList {
            if (info.discKeyIndex >= 0) {
                candidates.dbKeyAt(info.discKeyIndex)?.let { dbKey ->
                    add(KeyMatch(dbKey, KeyRole.Disc, product, firstTitleName))
                }
            }
            info.titles.forEach { title ->
                if (title.keyIndex >= 0 && title.keySource == WiiuKeySource.TitleKey) {
                    candidates.dbKeyAt(title.keyIndex)?.let { dbKey ->
                        add(
                            KeyMatch(
                                dbKey,
                                KeyRole.Title,
                                product,
                                title.name.ifBlank { title.shortName }.ifBlank { null },
                            ),
                        )
                    }
                }
            }
        }
        try {
            store.recordMatches(matches)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "ERR: recording WiiU probe matches failed", e)
        }
    }

    private fun ensureWiiuRevisionWatch() {
        if (wiiuRevisionJob?.isActive == true &&
            wiiuWatchGeneration == inputGeneration
        ) return
        wiiuRevisionJob?.cancel()
        val watchGeneration = inputGeneration
        wiiuWatchGeneration = watchGeneration
        val store = WiiuKeyStore.get(appContext)
        wiiuRevisionJob = viewModelScope.launch {
            var first = true
            store.revision.collect {
                if (first) {
                    first = false
                    return@collect
                }
                if (inputGeneration != watchGeneration) return@collect
                if (wiiuSettleKeyIndependent(
                        inputMode, wiiuInfo, wiiuProbeFailure,
                        wiiuFolderError, wiiuFolderKind,
                    )
                ) {
                    return@collect
                }
                val hash = try {
                    val candidates = store.candidates()
                    wiiuCandidatesFingerprint(candidates.dbKeys, candidates.titleIds)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "ERR: WiiU candidate fingerprint failed", t)
                    null
                }
                if (inputGeneration != watchGeneration) return@collect
                if (hash != null && hash == probedCandidatesHash) return@collect
                if (inputMode == InputMode.MultiPick) {
                    probedCandidatesHash = hash
                    reloadMultiPickWiiuPreviews()
                    return@collect
                }
                startWiiuProbe()
            }
        }
    }

    fun onWiiuBlockedTap(onReady: () -> Unit) {
        if (singleFileUri == null && wiiuFolderUri == null) return
        wiiuKeyFeedback = null
        startWiiuProbe { info ->
            if (info?.ready == true) {
                onReady()
            } else if (info != null) {
                wiiuKeyFeedback = appContext.getString(R.string.wiiu_still_no_key)
            }
        }
    }

    fun onSingleOutputPicked(outUri: Uri) {
        if (checkingSpace) {
            deleteOutputAsync(outUri)
            return
        }
        checkingSpace = true
        val pickGeneration = inputGeneration
        val inputBytes = when (inputMode) {
            InputMode.SingleFile -> singleFileSize
            InputMode.WiiuFolder -> wiiuFolderSize
            else -> archiveEntries.firstOrNull()?.size ?: -1L
        }
        val spaceName = singleFileName ?: wiiuFolderName
            ?: archiveEntries.firstOrNull()?.name
            ?: appContext.getString(R.string.fallback_input_name)
        val (spaceIsNds, spaceIsTwlCia) = spaceFlagsForVerdict(
            effectiveNdsVerdict(),
            spaceName.isCiaName(),
        )
        val fromArchive = inputMode == InputMode.Archive
        val stagedArchiveBytes = if (fromArchive) pendingArchiveStageBytes() else 0L
        val singleUri = singleFileUri
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
        val wiiuDestBytes = wiiuOutputBytesEstimate().takeIf { isWiiuSingle() }
        val capturedWiiuOp = wiiuFormat.takeIf { isWiiuSingle() }
        viewModelScope.launch {
            var produced = false
            try {
                val check = withContext(Dispatchers.IO) {
                    val (spaceCacheBytes, spaceDestBytes) = if (wiiuDestBytes != null) {
                        0L to wiiuDestBytes
                    } else spaceChargeBytes(
                        inputBytes,
                        isNds = spaceIsNds,
                        isTwlCia = spaceIsTwlCia,
                        needsStaging = if (!fromArchive && !spaceIsNds && !spaceIsTwlCia) {
                            singleUri?.let { inputNeedsStaging(appContext, it) } ?: false
                        } else {
                            false
                        },
                        zipTemp = fromArchive,
                        stagedArchiveBytes = stagedArchiveBytes,
                    )
                    resolveSpaceVolumes(appContext, outUri)
                        .checkFreeSpace(spaceCacheBytes, spaceDestBytes)
                }
                if (inputGeneration != pickGeneration) {
                    deleteOutputNow(outUri)
                    produced = true
                    return@launch
                }
                if (check is SpaceCheckResult.Low || (wiiuDestBytes ?: 0L) < 0L) {
                    val low = check as? SpaceCheckResult.Low
                    Log.e(
                        TAG,
                        lowSpaceLogLine(
                            inputBytes,
                            low?.needed ?: wiiuDestBytes ?: 0L,
                            low?.available ?: 0L,
                        ),
                    )
                    pendingLowSpace = PendingSpaceWarning.Single(
                        outUri, inputBytes, low?.available ?: 0L,
                        low?.needed ?: wiiuDestBytes ?: 0L,
                        capturedFormat, capturedNdsFormat,
                        wiiuOp = capturedWiiuOp,
                        wiiuOutputBytes = wiiuDestBytes ?: 0L,
                    )
                } else {
                    pendingStart = PendingStart.Single(
                        outUri, inputBytes, capturedFormat, capturedNdsFormat,
                        wiiuOp = capturedWiiuOp,
                        wiiuOutputBytes = wiiuDestBytes ?: 0L,
                    )
                }
                produced = true
            } finally {
                if (!produced) {
                    deleteOutputNow(outUri)
                }
            }
        }.invokeOnCompletion {
            if (inputGeneration == pickGeneration &&
                pendingStart == null && pendingLowSpace == null
            ) {
                checkingSpace = false
            }
        }
    }

    fun onBatchOutputPicked(
        template: String,
        treeUri: Uri,
    ) {
        if (checkingSpace) return
        checkingSpace = true
        val pickGeneration = inputGeneration
        val spaceCandidates: List<BatchSpaceCandidate> = when (inputMode) {
            InputMode.Archive -> archiveEntries.map {
                BatchSpaceCandidate(it.name, it.size, it.verdict, null)
            }
            InputMode.MultiPick -> multiPickEntries
                .filter { !it.isWiiuEntry }
                .map {
                    BatchSpaceCandidate(it.name, it.size, it.verdict, it.uri)
                }
            else -> emptyList()
        }
        val totalBytes = spaceCandidates.sumOf { it.size }
        val fromArchive = inputMode == InputMode.Archive
        val stagedArchiveBytes = if (fromArchive) pendingArchiveStageBytes() else 0L
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
        val capturedWiiuOp = wiiuFormat
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                var peakCacheBytes = 0L
                var peakDestBytes = 0L
                for (cand in spaceCandidates) {
                    val candProfile = cand.uri?.let { multiPickPreviews[it] }
                        ?.toCiaProfile()
                    if (alreadyDecryptedNoOp(
                            cand.verdict, cand.name,
                            capturedFormat, capturedNdsFormat, candProfile,
                        )
                    ) {
                        continue
                    }
                    val (entryIsNds, entryIsTwlCia) = spaceFlagsForVerdict(
                        cand.verdict,
                        cand.name.isCiaName(),
                    )
                    val (entryCacheBytes, entryDestBytes) = spaceChargeBytes(
                        cand.size,
                        isNds = entryIsNds,
                        isTwlCia = entryIsTwlCia,
                        needsStaging = if (!entryIsNds && !entryIsTwlCia) {
                            cand.uri?.let {
                                inputNeedsStaging(appContext, it)
                            } ?: false
                        } else {
                            false
                        },
                        zipTemp = fromArchive,
                        stagedArchiveBytes = stagedArchiveBytes,
                    )
                    peakCacheBytes = maxOf(peakCacheBytes, entryCacheBytes)
                    peakDestBytes = maxOf(peakDestBytes, entryDestBytes)
                }
                resolveSpaceVolumes(appContext, treeUri)
                    .checkFreeSpace(peakCacheBytes, peakDestBytes)
            }
            if (inputGeneration != pickGeneration) return@launch
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(totalBytes, check.needed, check.available))
                pendingLowSpace = PendingSpaceWarning.Batch(
                    treeUri, check.available, check.needed,
                    capturedFormat, capturedNdsFormat, capturedWiiuOp,
                )
            } else {
                pendingStart = PendingStart.BatchTree(
                    template, treeUri, capturedFormat, capturedNdsFormat,
                    capturedWiiuOp,
                )
            }
        }.invokeOnCompletion {
            if (inputGeneration != pickGeneration) return@invokeOnCompletion
            if (pendingStart == null && pendingLowSpace == null) {
                checkingSpace = false
            }
        }
    }

    fun startArchiveScan(uri: Uri, archiveName: String?) {
        val scanGeneration = inputGeneration
        archiveScanning = true
        val session = archiveSessionOrCreate()
        var scanJob: Job? = null
        scanJob = viewModelScope.launch {
            try {
                val scan = withContext(Dispatchers.IO) {
                    sweepArchiveTmpDir(appContext)
                    scanSettledArchive(appContext, uri, archiveName, session)
                }
                if (inputGeneration == scanGeneration) {
                    when (scan) {
                        is ArchiveScan.Entries -> {
                            archiveEntries = scan.entries
                            skippedWiiuNames = scan.skippedEntryNames
                                .filter { it.isWiiuImageName() }
                            archiveSkippedEntryCount = scan.skippedEntryNames.size
                            archiveStagedBytes = scan.stagedArchiveBytes
                            archiveScanRefusal = null
                            if (scan.skippedEntryNames.isNotEmpty()) {
                                appendLogLine(
                                    appContext.getString(
                                        R.string.archive_skipped_log,
                                        archiveName
                                            ?: appContext.getString(R.string.fallback_archive_name),
                                        archiveSkippedNamesText(scan.skippedEntryNames) { extra ->
                                            appContext.resources.getQuantityString(
                                                R.plurals.archive_skipped_more, extra, extra,
                                            )
                                        },
                                    ),
                                )
                            }
                        }
                        is ArchiveScan.Refused -> {
                            archiveEntries = emptyList()
                            archiveSkippedEntryCount = 0
                            archiveStagedBytes = 0L
                            archiveScanRefusal = scan
                        }
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "archive scan failed", t)
                if (inputGeneration == scanGeneration) {
                    archiveEntries = emptyList()
                    archiveSkippedEntryCount = 0
                    archiveScanRefusal = ArchiveScan.Refused(ArchiveRefusal.Unreadable)
                }
            } finally {
                if (inputGeneration == scanGeneration && archiveScanJob === scanJob) {
                    archiveScanning = false
                }
            }
        }
        archiveScanJob = scanJob
    }

    fun startMultiPickScan(
        uris: List<Uri> = emptyList(),
        preGathered: List<Triple<Uri, String, Long>>? = null,
        extraEntries: List<MultiPickEntryInfo> = emptyList(),
    ) {
        val scanGeneration = inputGeneration
        multiPickScanJob?.cancel()
        multiPickScanning = true
        var scanJob: Job? = null
        scanJob = viewModelScope.launch {
            try {
                val (entries, skipped) = withContext(Dispatchers.IO) {
                    val picked = preGathered ?: uris.map { uri ->
                        val (name, size) = queryPickedNameAndSize(appContext, uri)
                        Triple(
                            uri,
                            name ?: appContext.getString(R.string.fallback_input_name),
                            size,
                        )
                    }
                    val split = multiPickSplit(picked.map { it.second })
                    val supportedSet = split.supportedIndices.toSet()
                    val skippedArchiveSet = split.skippedArchiveIndices.toSet()
                    val supported = split.supportedIndices.map { index ->
                        val (uri, name, size) = picked[index]
                        val verdict = when (val sniff = sniffDirectNds(appContext, uri)) {
                            is NdsSniffResult.Nds -> NdsVerdict.Nds(sniff.info)
                            NdsSniffResult.NotNds -> NdsVerdict.NotNds
                            is NdsSniffResult.Failed -> NdsVerdict.Unknown
                        }
                        MultiPickEntryInfo(uri, name, size, verdict)
                    }
                    val wiiuDiscSet = split.skippedWiiuIndices.toSet()
                    val wiiuDiscs = split.skippedWiiuIndices.map { index ->
                        val (uri, name, size) = picked[index]
                        MultiPickEntryInfo(uri, name, size, isWiiuDisc = true)
                    }
                    val skippedList = picked.indices
                        .filter { it !in supportedSet && it !in wiiuDiscSet }
                        .map { index ->
                            MultiPickSkippedInfo(
                                picked[index].first,
                                picked[index].second,
                                picked[index].third,
                                isArchive = index in skippedArchiveSet,
                                isWiiu = index in wiiuDiscSet,
                            )
                        }
                    (supported + wiiuDiscs) to skippedList
                }
                if (inputGeneration == scanGeneration && multiPickScanJob === scanJob) {
                    multiPickEntries = multiPickEntries + entries + extraEntries
                    multiPickSkipped = multiPickSkipped + skipped
                    multiPickScanFailed = false
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "multi-pick settle scan failed", t)
                if (inputGeneration == scanGeneration && multiPickScanJob === scanJob) {
                    multiPickScanFailed = true
                }
            } finally {
                if (inputGeneration == scanGeneration && multiPickScanJob === scanJob) {
                    multiPickScanning = false
                }
            }
        }
        multiPickScanJob = scanJob
    }

    private suspend fun probeWiiuEntry(entry: MultiPickEntryInfo): Pair<WiiuInfo, Bitmap?>? {
        val store = WiiuKeyStore.get(appContext)
        val candidates = store.candidates()
        val info = if (entry.wiiuKind != null) {
            when (val prep = withContext(Dispatchers.IO) {
                prepareWiiuFolderForProbe(appContext, entry.uri)
            }) {
                is WiiuFolderProbePrep.Nus -> when (
                    val probe = Cia3ds.get(appContext).wiiuProbeFolder(
                        prep.title, candidates.keys, candidates.titleIds,
                    )
                ) {
                    is WiiuProbe.Parsed ->
                        probe.info.takeIf { wiiuProbeFailureFor(it) == null }
                    else -> null
                }
                is WiiuFolderProbePrep.Installed -> prep.info
                else -> null
            }
        } else {
            when (
                val probe = Cia3ds.get(appContext).wiiuProbe(
                    entry.uri, candidates.keys, candidates.titleIds,
                )
            ) {
                is WiiuProbe.Parsed ->
                    probe.info.takeIf { wiiuProbeFailureFor(it) == null }
                else -> null
            }
        } ?: return null
        val icon = info.iconBytes?.let { bytes ->
            withContext(Dispatchers.IO) { decodeWiiuIcon(bytes) }
        }
        recordWiiuMatches(store, candidates, info)
        return info to icon
    }

    fun loadMultiPickPreviews() {
        if (inputMode != InputMode.MultiPick) return
        val loadGeneration = inputGeneration
        val appCtx = appContext
        val pending = multiPickEntries.filter { entry ->
            !entry.isWiiuEntry &&
                entry.verdict == NdsVerdict.NotNds &&
                entry.uri !in multiPickPreviews &&
                entry.uri !in multiPickPreviewFailed &&
                multiPickPreviewLoading[entry.uri] != true
        }
        pending.forEach { entry ->
            multiPickPreviewLoading[entry.uri] = true
            var previewJob: Job? = null
            previewJob = viewModelScope.launch {
                try {
                    val result = multiPickPreviewSemaphore.withPermit {
                        withContext(Dispatchers.IO) {
                            runCatchingCancellable { Cia3ds.get(appCtx).preview(entry.uri) }
                        }
                    }
                    result.exceptionOrNull()?.let {
                        Log.e(TAG, "multi-pick preview failed", it)
                    }
                    val sniff = result.getOrNull()
                    if (sniff is PreviewSniffResult.Failed) {
                        Log.e(TAG, "multi-pick preview failed: ${sniff.reason}")
                    }
                    val settled = sniff is PreviewSniffResult.Preview ||
                        sniff is PreviewSniffResult.Not3ds
                    val current = inputGeneration == loadGeneration &&
                        multiPickPreviewJobs[entry.uri] === previewJob &&
                        entry.uri !in multiPickPreviews
                    if (current) {
                        if (settled) {
                            multiPickPreviews[entry.uri] =
                                (sniff as? PreviewSniffResult.Preview)?.preview
                        } else {
                            multiPickPreviewFailed[entry.uri] = true
                        }
                    }
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    Log.e(TAG, "multi-pick preview failed", t)
                    if (inputGeneration == loadGeneration &&
                        multiPickPreviewJobs[entry.uri] === previewJob &&
                        entry.uri !in multiPickPreviews
                    ) {
                        multiPickPreviewFailed[entry.uri] = true
                    }
                } finally {
                    if (inputGeneration == loadGeneration &&
                        multiPickPreviewJobs[entry.uri] === previewJob
                    ) {
                        multiPickPreviewLoading.remove(entry.uri)
                    }
                    if (multiPickPreviewJobs[entry.uri] === previewJob) {
                        multiPickPreviewJobs.remove(entry.uri)
                    }
                }
            }
            multiPickPreviewJobs[entry.uri] = previewJob
        }
        val wiiuPending = multiPickEntries.filter { entry ->
            entry.isWiiuEntry &&
                entry.uri !in multiPickWiiuInfos &&
                entry.uri !in multiPickPreviewFailed &&
                multiPickPreviewLoading[entry.uri] != true
        }
        if (wiiuPending.isNotEmpty()) {
            ensureWiiuRevisionWatch()
        }
        wiiuPending.forEach { entry ->
            multiPickPreviewLoading[entry.uri] = true
            var previewJob: Job? = null
            previewJob = viewModelScope.launch {
                try {
                    val result = multiPickPreviewSemaphore.withPermit {
                        withContext(Dispatchers.IO) {
                            runCatchingCancellable { probeWiiuEntry(entry) }
                        }
                    }
                    val probed = result.getOrNull()
                    val current = inputGeneration == loadGeneration &&
                        multiPickPreviewJobs[entry.uri] === previewJob &&
                        entry.uri !in multiPickWiiuInfos
                    if (current) {
                        if (probed != null) {
                            multiPickWiiuInfos[entry.uri] = probed.first
                            multiPickWiiuIcons[entry.uri] = probed.second
                        } else {
                            multiPickPreviewFailed[entry.uri] = true
                        }
                    }
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    Log.e(TAG, "multi-pick WiiU probe failed", t)
                    if (inputGeneration == loadGeneration &&
                        multiPickPreviewJobs[entry.uri] === previewJob &&
                        entry.uri !in multiPickWiiuInfos
                    ) {
                        multiPickPreviewFailed[entry.uri] = true
                    }
                } finally {
                    if (inputGeneration == loadGeneration &&
                        multiPickPreviewJobs[entry.uri] === previewJob
                    ) {
                        multiPickPreviewLoading.remove(entry.uri)
                    }
                    if (multiPickPreviewJobs[entry.uri] === previewJob) {
                        multiPickPreviewJobs.remove(entry.uri)
                    }
                }
            }
            multiPickPreviewJobs[entry.uri] = previewJob
        }
    }

    private fun reloadMultiPickWiiuPreviews() {
        multiPickEntries.filter { it.isWiiuEntry }.forEach { entry ->
            multiPickWiiuInfos.remove(entry.uri)
            multiPickWiiuIcons.remove(entry.uri)
            multiPickPreviewFailed.remove(entry.uri)
            multiPickPreviewLoading.remove(entry.uri)
            multiPickPreviewJobs.remove(entry.uri)?.cancel()
        }
        loadMultiPickPreviews()
    }

    fun retryFailedMultiPickPreviews() {
        if (multiPickPreviewFailed.isEmpty()) return
        multiPickPreviewFailed.clear()
        loadMultiPickPreviews()
    }

    fun removeMultiPickEntry(entry: MultiPickEntryInfo) {
        if (inputMode != InputMode.MultiPick) return
        val index = multiPickEntries.indexOf(entry)
        if (index < 0) return
        multiPickEntries = multiPickEntries.filterIndexed { i, _ -> i != index }
        if (multiPickEntries.none { it.uri == entry.uri }) {
            multiPickPreviews.remove(entry.uri)
            multiPickWiiuInfos.remove(entry.uri)
            multiPickWiiuIcons.remove(entry.uri)
            multiPickPreviewLoading.remove(entry.uri)
            multiPickPreviewFailed.remove(entry.uri)
            multiPickPreviewJobs.remove(entry.uri)?.cancel()
        }
        afterMultiPickRemoval()
    }

    fun removeMultiPickSkipped(skipped: MultiPickSkippedInfo) {
        if (inputMode != InputMode.MultiPick) return
        val index = multiPickSkipped.indexOf(skipped)
        if (index < 0) return
        multiPickSkipped = multiPickSkipped.filterIndexed { i, _ -> i != index }
        afterMultiPickRemoval()
    }

    private fun afterMultiPickRemoval() {
        inputChangeGeneration++
        when {
            multiPickEntries.isEmpty() && multiPickSkipped.isEmpty() -> {
                resetForNewInput()
                inputMode = InputMode.None
            }
            multiPickEntries.size == 1 && multiPickSkipped.isEmpty() -> {
                val entry = multiPickEntries.single()
                if (entry.wiiuKind != null) {
                    resetForNewInput(
                        keepIncomingGrant = entry.uri == incomingGrantUri,
                    )
                    inputMode = InputMode.WiiuFolder
                    wiiuFolderUri = entry.uri
                    wiiuFolderName = entry.name
                    previewLoading = true
                    ensureWiiuRevisionWatch()
                    startWiiuProbe()
                    return
                }
                val carriedVerdict = entry.verdict
                val previewFetched = multiPickPreviews.containsKey(entry.uri)
                val cachedPreview = multiPickPreviews[entry.uri]
                resetForNewInput(
                    keepIncomingGrant = entry.uri == incomingGrantUri,
                )
                inputMode = InputMode.SingleFile
                singleFileUri = entry.uri
                singleFileName = entry.name
                singleFileSize = entry.size
                ndsVerdict = carriedVerdict
                if (previewFetched) {
                    gamePreview = cachedPreview
                    singlePreviewFetched = true
                }
                previewLoading = true
                startSingleSniff()
            }
            else -> {}
        }
    }

    fun retrySingleArchiveSniff() {
        val entry = archiveEntries.singleOrNull() ?: return
        val archiveUri = pickedArchiveUri ?: return
        val retryGeneration = inputGeneration
        archiveScanning = true
        archiveEntryRefusalText = null
        val previousJob = archiveScanJob
        archiveScanJob?.cancel()
        val session = archiveSessionOrCreate()
        var retryJob: Job? = null
        retryJob = viewModelScope.launch {
            try {
                if (previousJob != null) {
                    withContext(NonCancellable) { previousJob.join() }
                }
                val settled = withContext(Dispatchers.IO) {
                    settleArchiveEntryVerdictDetailed(appContext, archiveUri, pickedArchiveName, entry, session)
                }
                if (inputGeneration != retryGeneration) return@launch
                val verdict = settled.verdict
                val tile = withContext(Dispatchers.IO) {
                    buildArchiveEntryTile(appContext, entry, verdict)
                }
                archiveEntries = listOf(
                    ArchiveEntryInfo(
                        entry.name,
                        entry.size,
                        entry.index,
                        prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                        tile = tile,
                        verdict = verdict,
                        kind = entry.kind,
                    )
                )
                archiveEntryRefusalText = settled.refused?.let { refused ->
                    archiveRefusalText(
                        appContext, refused.reason, refused.neededBytes, refused.limitBytes,
                    )
                }
                if (verdict != NdsVerdict.Unknown) {
                    ndsVerdict = verdict
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "archive entry re-settle failed", t)
            } finally {
                if (inputGeneration == retryGeneration && archiveScanJob === retryJob) {
                    archiveScanning = false
                }
            }
        }
        archiveScanJob = retryJob
    }

    fun startBatch(
        template: String,
        treeUri: Uri,
        capturedFormatOverride: OutputFormat? = null,
        capturedNdsFormatOverride: NdsOutputFormat? = null,
        ignoreLowSpace: Boolean = false,
        capturedWiiuOpOverride: WiiuOp? = null,
    ) {
        val archiveName = pickedArchiveName
            ?: appContext.getString(R.string.fallback_archive_name)
        val archiveSnapshot = if (inputMode == InputMode.Archive) {
            val archiveUri = pickedArchiveUri ?: return
            archiveUri to archiveEntries.toList()
        } else {
            null
        }
        val multiSnapshot = if (inputMode == InputMode.MultiPick) {
            multiPickEntries.map { entry ->
                val preview = multiPickPreviews[entry.uri]
                if (preview != null) {
                    entry.copy(
                        ciaProfile = CiaProfileAttempt.Settled(preview.toCiaProfile())
                    )
                } else {
                    entry
                }
            }
        } else {
            null
        }
        if (archiveSnapshot == null && multiSnapshot == null) return
        val capturedFormat = capturedFormatOverride ?: format
        val capturedNdsFormat = capturedNdsFormatOverride ?: ndsFormat
        val capturedWiiuOp = capturedWiiuOpOverride ?: wiiuFormat
        val capturedGrouped = archiveGrouped
        val capturedSession = if (archiveSnapshot != null) {
            archiveSessionOrCreate()
        } else {
            archiveSession
        }
        if (preparingBatch) return
        val prepareGeneration = inputGeneration
        preparingBatch = true
        runningJob = viewModelScope.launch {
            val prepSettled = mutableListOf<Pair<ArchiveEntryInfo, NdsVerdict>>()
            var items: List<BatchItem> = emptyList()
            try {
                items = withContext(Dispatchers.IO) {
                    val outDir = DocumentFile.fromTreeUri(appContext, treeUri) ?: return@withContext null
                    if (archiveSnapshot != null) {
                        buildBatchItemsForArchive(
                            ctx = appContext,
                            archiveUri = archiveSnapshot.first,
                            archiveName = archiveName,
                            entries = archiveSnapshot.second,
                            outDir = outDir,
                            format = capturedFormat,
                            ndsFormat = capturedNdsFormat,
                            archiveGrouped = capturedGrouped,
                            template = template,
                            session = requireNotNull(capturedSession),
                            stagedArchiveBytes = archiveStagedBytes,
                            onEntrySettled = { entry, verdict ->
                                prepSettled.add(entry to verdict)
                            },
                        )
                    } else {
                        buildBatchItemsForDirect(
                            ctx = appContext,
                            entries = multiSnapshot!!,
                            outDir = outDir,
                            format = capturedFormat,
                            ndsFormat = capturedNdsFormat,
                            template = template,
                            wiiuOp = capturedWiiuOp,
                        )
                    }
                } ?: emptyList()
                currentCoroutineContext().ensureActive()
                if (prepSettled.isNotEmpty()) {
                    val rebuilt = withContext(Dispatchers.IO) {
                        prepSettled.map { (entry, verdict) ->
                            entry.index to (
                                verdict to buildArchiveEntryTile(appContext, entry, verdict)
                            )
                        }
                    }.toMap()
                    archiveEntries = archiveEntries.map { current ->
                        rebuilt[current.index]?.let { (verdict, tile) ->
                            ArchiveEntryInfo(
                                current.name,
                                current.size,
                                current.index,
                                prefix = if (verdict == NdsVerdict.Unknown) current.prefix else null,
                                tile = tile,
                                verdict = verdict,
                                kind = current.kind,
                            )
                        } ?: current
                    }
                }
                currentCoroutineContext().ensureActive()
                if (items.isEmpty()) {
                    val err = "ERR: no files could be prepared for batch output"
                    Log.e(TAG, err)
                    appendLogLine(
                        "ERR: " + appContext.getString(
                            R.string.error_could_not_start,
                            appContext.getString(R.string.error_batch_no_files_prepared),
                        ),
                        scrollToEnd = true,
                    )
                    return@launch
                }
                pendingStart = PendingStart.PreparedBatch(
                    items, capturedFormat, capturedNdsFormat, ignoreLowSpace,
                )
            } catch (t: CancellationException) {
                if (items.isNotEmpty()) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                }
                if (inputGeneration == prepareGeneration) {
                    appendLogLine(appContext.getString(R.string.single_cancelled), scrollToEnd = true)
                }
                throw t
            } catch (t: Throwable) {
                if (items.isNotEmpty()) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                }
                if (inputGeneration == prepareGeneration) {
                    val err = "ERR: batch preparation failed: ${t.message}"
                    Log.e(TAG, err, t)
                    appendLogLine(
                        "ERR: " + appContext.getString(
                            R.string.error_could_not_start,
                            appContext.getString(R.string.error_batch_prepare_failed),
                        ),
                        scrollToEnd = true,
                    )
                }
            } finally {
                if (inputGeneration == prepareGeneration) {
                    preparingBatch = false
                    runningJob = null
                }
            }
        }
    }

    fun dispatchPreparedBatch(
        service: DecryptionService,
        items: List<BatchItem>,
        format: OutputFormat,
        ndsFormat: NdsOutputFormat,
        ignoreLowSpace: Boolean = false,
    ) {
        if (!DecryptionService.launch(appContext)) {
            appendLogLine(
                "ERR: " + appContext.getString(
                    R.string.error_could_not_start,
                    appContext.getString(R.string.error_service_start_failed),
                ),
                scrollToEnd = true,
            )
            deleteOutputsAsync(items)
            return
        }
        when (val startResult = service.startBatch(
            items, format, ndsFormat, isBatch = true,
            ignoreLowSpace = ignoreLowSpace,
        )) {
            BatchStart.Started -> {
                dropArchiveSession(
                    (items.firstOrNull()?.source as? BatchSource.ArchiveEntry)?.session,
                )
                requestedFormat = format
                batchJob = true
                clearBatchMirror()
                logFollowing.value = true
            }
            BatchStart.Busy -> {
                deleteOutputsAsync(items)
                appendLogLine(
                    "ERR: " + appContext.getString(
                        R.string.error_could_not_start,
                        appContext.getString(R.string.error_service_busy),
                    ),
                    scrollToEnd = true,
                )
            }
            BatchStart.StartFailed -> {
                deleteOutputsAsync(items)
                appendLogLine(
                    "ERR: " + appContext.getString(
                        R.string.error_could_not_start,
                        appContext.getString(R.string.error_service_start_failed),
                    ),
                    scrollToEnd = true,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DecryptScreen(
    state: DecryptUiState,
    packPreStartBusy: Boolean,
    onBundleIncoming: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val service = rememberBoundService(ctx)
    val outputTemplateState = LocalOutputTemplate.current
    val incomingUriState = LocalIncomingUri.current

    var inputMode by state::inputMode
    var singleFileUri by state::singleFileUri
    var singleFileName by state::singleFileName
    var pickedArchiveUri by state::pickedArchiveUri
    var pickedArchiveName by state::pickedArchiveName
    var archiveEntries by state::archiveEntries
    var archiveSkippedEntryCount by state::archiveSkippedEntryCount
    var archiveScanning by state::archiveScanning
    var archiveScanRefusal by state::archiveScanRefusal
    var archiveEntryRefusalText by state::archiveEntryRefusalText
    var multiPickEntries by state::multiPickEntries
    var multiPickSkipped by state::multiPickSkipped
    var multiPickScanning by state::multiPickScanning
    var multiPickScanFailed by state::multiPickScanFailed
    val archiveEntryCount = archiveEntries.size

    var format by state::format
    var ndsFormat by state::ndsFormat
    var showThreeDsFormatHelp by state::showThreeDsFormatHelp
    var showNdsFormatHelp by state::showNdsFormatHelp
    var showWiiuFormatHelp by state::showWiiuFormatHelp
    var showAcceptedFormatsHelp by state::showAcceptedFormatsHelp
    var requestedFormat by state::requestedFormat
    var archiveGrouped by state::archiveGrouped
    var wiiuFormat by state::wiiuFormat
    var skippedWiiuNames by state::skippedWiiuNames
    var wiiuFolderUri by state::wiiuFolderUri
    var wiiuFolderName by state::wiiuFolderName
    var wiiuFolderError by state::wiiuFolderError

    var runningJob by state::runningJob
    var metadata by state::metadata
    var gamePreview by state::gamePreview
    var previewLoading by state::previewLoading
    var preparingBatch by state::preparingBatch

    ServiceMirror(service, state)

    val inputSwitchDisabled = state.inputLocked || packPreStartBusy

    var pendingLowSpace by state::pendingLowSpace

    var showStopDialog by remember { mutableStateOf(false) }

    val isBatch = when (inputMode) {
        InputMode.Archive -> archiveEntryCount > 1
        InputMode.MultiPick -> true
        else -> false
    }

    fun resetForNewInput() = state.resetForNewInput()

    var singleFileError by state::singleFileError

    fun retrySniff() {
        when (inputMode) {
            InputMode.SingleFile -> state.startSingleSniff()
            InputMode.WiiuFolder -> state.startSingleSniff()
            InputMode.Archive -> state.retrySingleArchiveSniff()
            InputMode.MultiPick, InputMode.None -> {}
        }
    }

    val pickFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        state.acceptPickedUris(uris, R.string.single_pick_rejected_other)
    }

    val pickWiiuFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) state.acceptWiiuFolder(uri)
    }
    val pickAdditionalFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        state.acceptAdditionalUris(uris)
    }
    val pickAdditionalFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) state.acceptAdditionalFolder(uri)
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

    fun startSingleAfterOutputPicked(
        outUri: Uri,
        inputBytes: Long,
        format: OutputFormat,
        ndsFormat: NdsOutputFormat,
        wiiuOp: WiiuOp?,
        wiiuOutputBytes: Long,
        ignoreLowSpace: Boolean = false,
    ) {
        requestNotificationsIfNeeded()
        state.startSingleAfterOutputPicked(
            service, outUri, inputBytes, format, ndsFormat,
            wiiuOp, wiiuOutputBytes, ignoreLowSpace,
        )
    }

    val pickOutputFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            state.onSingleOutputPicked(uri)
        }
    }

    fun startBatchAfterTreePicked(
        uri: Uri,
        format: OutputFormat? = null,
        ndsFormat: NdsOutputFormat? = null,
        ignoreLowSpace: Boolean = false,
        wiiuOp: WiiuOp? = null,
    ) {
        requestNotificationsIfNeeded()
        state.startBatch(
            outputTemplateState.value, uri, format, ndsFormat,
            ignoreLowSpace, wiiuOp,
        )
    }

    val pickOutputTree = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            state.onBatchOutputPicked(outputTemplateState.value, uri)
        }
    }

    LaunchedEffect(state.pendingStart, service) {
        val pending = state.pendingStart ?: return@LaunchedEffect
        val boundService = service ?: return@LaunchedEffect
        state.pendingStart = null
        state.checkingSpace = false
        when (pending) {
            is PendingStart.Single -> {
                requestNotificationsIfNeeded()
                state.startSingleAfterOutputPicked(
                    boundService, pending.output, pending.inputBytes,
                    pending.format, pending.ndsFormat,
                    pending.wiiuOp, pending.wiiuOutputBytes,
                    pending.ignoreLowSpace,
                )
            }
            is PendingStart.BatchTree -> {
                requestNotificationsIfNeeded()
                state.startBatch(
                    pending.template, pending.tree,
                    pending.format, pending.ndsFormat, pending.ignoreLowSpace,
                    pending.wiiuOp,
                )
            }
            is PendingStart.PreparedBatch ->
                state.dispatchPreparedBatch(
                    boundService, pending.items, pending.format, pending.ndsFormat,
                    pending.ignoreLowSpace,
                )
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val singleColumn = maxWidth < 600.dp
        val windowHeight = maxHeight
        val pickerTypes = arrayOf("application/octet-stream", "application/x-nintendo-ds-rom", "application/zip", "*/*")
        val launchPicker: () -> Unit = { pickFile.launch(pickerTypes) }
        val launchAdditionalPicker: () -> Unit = { pickAdditionalFiles.launch(pickerTypes) }
        val showInputButton = when (inputMode) {
            InputMode.SingleFile -> singleFileUri != null
            InputMode.MultiPick -> multiPickEntries.isNotEmpty() ||
                multiPickSkipped.isNotEmpty() ||
                (multiPickScanFailed && !multiPickScanning)
            else -> false
        }
        val showTrashRow = showInputButton ||
            (inputMode == InputMode.WiiuFolder && wiiuFolderUri != null)
        val inputButtonEnabled = state.inputControlsEnabled && !packPreStartBusy
        val entryVerdicts = when (inputMode) {
            InputMode.Archive -> archiveEntries.map { it.verdict }
            InputMode.MultiPick -> multiPickEntries
                .filter { !it.isWiiuEntry }
                .map { it.verdict }
            else -> emptyList()
        }
        val batchHasNds = entryVerdicts.any { it is NdsVerdict.Nds }
        val batchHas3ds = entryVerdicts.any { it == NdsVerdict.NotNds }
        val batchHasUnknown = entryVerdicts.any { it == NdsVerdict.Unknown }
        val batchNoSettled =
            isBatch && entryVerdicts.isNotEmpty() && !batchHasNds && !batchHas3ds
        val singleUnsettled = !isBatch && when (inputMode) {
            InputMode.SingleFile -> singleFileUri != null
            InputMode.WiiuFolder -> wiiuFolderUri != null
            InputMode.Archive -> archiveScanning || archiveEntryCount == 1
            InputMode.MultiPick -> false
            InputMode.None -> false
        } && state.effectiveNdsVerdict() == NdsVerdict.Unknown && state.wiiuInfo == null
        val wiiuFailure = state.wiiuFailureKind()
        val singleDetecting = singleUnsettled && (previewLoading || archiveScanning)
        val archiveRefused = inputMode == InputMode.Archive && archiveScanRefusal != null
        val archiveEmpty = inputMode == InputMode.Archive && !archiveScanning &&
            archiveScanRefusal == null && archiveEntryCount == 0
        val showWiiuRow = state.isWiiuSingle()
        val wiiuInfo = state.wiiuInfo
        val showNdsRow = if (archiveRefused || archiveEmpty) false else if (isBatch) batchHasNds else state.isNds()
        val showThreeDsRow =
            if (archiveRefused || archiveEmpty) false else if (isBatch) batchHas3ds else !showNdsRow && !singleUnsettled && !showWiiuRow
        val useNdsForAction = !isBatch && showNdsRow
        val canStart = !packPreStartBusy &&
            !state.inputLocked &&
            !previewLoading &&
            !singleUnsettled &&
            service != null &&
            !archiveScanning &&
            !multiPickScanning &&
            !batchNoSettled &&
            when (inputMode) {
                InputMode.SingleFile -> singleFileUri != null
                InputMode.WiiuFolder -> wiiuFolderUri != null && state.wiiuInfo != null
                InputMode.Archive -> pickedArchiveUri != null && archiveEntryCount > 0
                InputMode.MultiPick -> multiPickEntries.isNotEmpty()
                else -> false
            }
        val decryptedStem = stringResource(R.string.fallback_decrypted_stem)
        val startAction: () -> Unit = {
                if (isBatch) {
                    pickOutputTree.launch(null)
                } else if (state.singleAlreadyDecryptedNoOp()) {
                    state.showAlreadyDecryptedSkip()
                } else {
                    val baseName = when (inputMode) {
                        InputMode.SingleFile -> singleFileName?.substringBeforeLast('.')
                        InputMode.WiiuFolder -> wiiuFolderName
                        InputMode.Archive -> archiveEntries.firstOrNull()?.name?.substringAfterLast('/')?.substringBeforeLast('.')
                        else -> null
                    }?.takeIf { it.isNotBlank() } ?: decryptedStem
                    val suggestedName = when {
                        state.isWiiuSingle() -> applyTemplate(
                            outputTemplateState.value,
                            state.wiiuOutputBaseName(),
                            wiiuFormat,
                        )
                        state.isNds() -> applyTemplate(outputTemplateState.value, baseName, ndsFormat)
                        else -> applyTemplate(outputTemplateState.value, baseName, format)
                    }
                    pickOutputFile.launch(suggestedName)
                }
        }
        val actionLabel = when {
            isBatch && batchHas3ds && batchHasNds && ndsFormat.trimmed -> stringResource(R.string.batch_process_all)
            isBatch && !batchHas3ds && batchHasNds && ndsFormat.trimmed -> stringResource(R.string.batch_trim_all)
            isBatch -> stringResource(R.string.batch_decrypt_all)
            useNdsForAction && ndsFormat.trimmed -> stringResource(R.string.single_trim_save_as)
            else -> stringResource(R.string.single_save_as)
        }

        val pickMessages: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                singleFileError?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (inputMode == InputMode.Archive) {
                    archiveScanRefusal?.let { refused ->
                        Text(
                            archiveRefusalText(
                                ctx, refused.reason, refused.neededBytes, refused.limitBytes,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    archiveEntryRefusalText?.let { msg ->
                        Text(
                            msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (archiveEmpty) {
                        Text(
                            stringResource(R.string.batch_archive_no_files),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (inputMode == InputMode.MultiPick) {
                    if (!multiPickScanning &&
                        (multiPickScanFailed || multiPickEntries.isEmpty())
                    ) {
                        Text(
                            stringResource(
                                if (multiPickScanFailed) {
                                    R.string.multi_pick_scan_failed
                                } else {
                                    R.string.multi_pick_no_convertible
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (state.multiPickPreviewFailed.isNotEmpty()) {
                        Text(
                            stringResource(R.string.multi_pick_preview_unsettled),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(
                            onClick = { state.retryFailedMultiPickPreviews() },
                            enabled = !inputSwitchDisabled,
                        ) { Text(stringResource(R.string.nds_format_retry)) }
                    }
                }
                if (batchNoSettled && !archiveScanning && !multiPickScanning) {
                    Text(
                        stringResource(
                            if (inputMode == InputMode.MultiPick) {
                                R.string.multi_pick_unsettled_all
                            } else {
                                R.string.batch_format_unsettled_all
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (singleUnsettled && !singleDetecting) {
                    if (wiiuFailure == null) {
                        Text(
                            stringResource(R.string.nds_format_unsettled),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(
                        onClick = { retrySniff() },
                        enabled = !inputSwitchDisabled,
                    ) { Text(stringResource(R.string.nds_format_retry)) }
                }
                if (isBatch && batchHasUnknown && (batchHasNds || batchHas3ds)) {
                    Text(
                        stringResource(R.string.batch_format_unsettled_some),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        val controlsContent: @Composable () -> Unit = {
            if (inputMode == InputMode.None) {
                Button(
                    enabled = !inputSwitchDisabled,
                    onClick = launchPicker,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.single_pick))
                }
                OutlinedButton(
                    enabled = !inputSwitchDisabled,
                    onClick = { pickWiiuFolder.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.pick_folder))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.single_pick_hint),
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
                            stringResource(R.string.accepted_formats_3ds),
                            stringResource(R.string.accepted_formats_nds),
                            stringResource(R.string.accepted_formats_wiiu),
                            stringResource(R.string.accepted_formats_folders),
                            stringResource(R.string.accepted_formats_archives),
                            stringResource(R.string.accepted_formats_compressed_archives),
                            stringResource(R.string.accepted_formats_compressed),
                        ),
                        onDismiss = { showAcceptedFormatsHelp = false },
                        hangingIndent = true,
                    )
                }
            }

            val info = (state.ndsVerdict as? NdsVerdict.Nds)?.info
                ?: (archiveEntries.singleOrNull()?.verdict as? NdsVerdict.Nds)?.info
                ?: (archiveEntries.singleOrNull()?.tile as? ArchiveEntryTile.Nds)
                    ?.info?.takeIf { it.bannerTitle.isNotBlank() || it.icon != null }
            val clear = ClearAction(
                onClick = {
                    resetForNewInput()
                    state.inputMode = InputMode.None
                },
                enabled = !inputSwitchDisabled,
            )
            if ((inputMode == InputMode.SingleFile &&
                    singleFileName?.isWiiuImageName() == true) ||
                inputMode == InputMode.WiiuFolder
            ) {
                WiiuPreviewCard(
                    info = state.wiiuInfo,
                    failure = state.wiiuProbeFailure,
                    showUnsupportedMark = state.wiiuShowUnsupportedMark(),
                    icon = state.wiiuIcon,
                    fileName = if (inputMode == InputMode.WiiuFolder) {
                        wiiuFolderName ?: "?"
                    } else {
                        singleFileName ?: "?"
                    },
                    clear = clear,
                    selectedOp = wiiuFormat,
                    loading = previewLoading,
                    failedMessage = state.wiiuFailureText()?.let {
                        wiiuFailureTextString(it, wiiuFolderError)
                    },
                    keyFeedback = state.wiiuKeyFeedback,
                )
            } else if (inputMode == InputMode.SingleFile) {
                if (info != null) {
                    NdsPreviewCard(info, clear)
                } else {
                    GamePreviewCard(
                        gamePreview, previewLoading,
                        singleFileName ?: stringResource(R.string.fallback_input_name),
                        clear,
                    )
                }
            } else if (inputMode == InputMode.Archive && !isBatch && info != null) {
                NdsPreviewCard(
                    info,
                    clear,
                    archiveIcon = archiveIconKindOf(pickedArchiveName),
                )
            } else if (inputMode == InputMode.Archive) {
                PreviewCard(
                    title = pickedArchiveName
                        ?: stringResource(R.string.fallback_archive_name),
                    subtitle = when {
                        archiveScanning -> stringResource(R.string.archive_scanning)
                        archiveRefused || archiveEmpty -> ""
                        archiveSkippedEntryCount > 0 ->
                            pluralStringResource(R.plurals.archive_entries_inside, archiveEntryCount, archiveEntryCount) +
                                ", " +
                                pluralStringResource(
                                    R.plurals.archive_skipped_entries,
                                    archiveSkippedEntryCount,
                                    archiveSkippedEntryCount,
                                )
                        else -> pluralStringResource(R.plurals.archive_entries_inside, archiveEntryCount, archiveEntryCount)
                    },
                    icon = null,
                    subtitleMaxLines = 2,
                    scanning = archiveScanning,
                    reserveIconSlot = false,
                    archiveIcon = archiveIconKindOf(pickedArchiveName),
                    clear = clear,
                )
                MetadataLine(metadata)
                if (!archiveScanning && archiveScanRefusal == null) {
                    val archiveKind = archiveIconKindOf(pickedArchiveName)
                    val tileEntries = archiveEntries.filter {
                        it.verdict == NdsVerdict.NotNds
                    } + archiveEntries.filter {
                        it.verdict is NdsVerdict.Nds
                    } + archiveEntries.filter {
                        it.verdict == NdsVerdict.Unknown
                    }
                    if (tileEntries.isNotEmpty()) {
                        TileGroupList(
                            entries = tileEntries,
                            key = { it.index },
                            viewportHeight = tileGroupHeight(
                                tileEntries.size, windowHeight * 0.6f,
                            ),
                        ) { entry ->
                            ArchiveEntryTileCard(entry, pickedArchiveName, archiveKind)
                        }
                    }
                }
            } else if (inputMode == InputMode.MultiPick) {
                val tileClearEnabled = !inputSwitchDisabled && !multiPickScanning
                val threeDsEntries = multiPickEntries.filter {
                    !it.isWiiuEntry && it.verdict == NdsVerdict.NotNds
                }
                val ndsEntries = multiPickEntries.filter {
                    it.verdict is NdsVerdict.Nds
                }
                val unknownEntries = multiPickEntries.filter {
                    !it.isWiiuEntry && it.verdict == NdsVerdict.Unknown
                }
                val wiiuEntries = multiPickEntries.filter { it.isWiiuEntry }
                if (threeDsEntries.isNotEmpty()) {
                    TileGroupList(
                        entries = threeDsEntries,
                        key = { it.uri },
                        viewportHeight = tileGroupHeight(
                            threeDsEntries.size, windowHeight * 0.6f,
                        ),
                    ) { entry ->
                        MultiPickGameTile(state, entry, tileClearEnabled)
                    }
                }
                if (threeDsEntries.isNotEmpty()) {
                    ThreeDsFormatRow(
                        stackedLabel = stringResource(R.string.format_label_3ds),
                        inlineLabel = stringResource(R.string.format_label_3ds_inline),
                        format = format,
                        onFormatChange = { format = it },
                        enabled = !inputSwitchDisabled,
                        showHelp = showThreeDsFormatHelp,
                        onShowHelpChange = { showThreeDsFormatHelp = it },
                    )
                    if (format != OutputFormat.Cia) {
                        Text(
                            stringResource(R.string.batch_format_fallback_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (ndsEntries.isNotEmpty()) {
                    TileGroupList(
                        entries = ndsEntries,
                        key = { it.uri },
                        viewportHeight = tileGroupHeight(
                            ndsEntries.size, windowHeight * 0.6f,
                        ),
                    ) { entry ->
                        val entryClear = ClearAction(
                            onClick = { state.removeMultiPickEntry(entry) },
                            enabled = tileClearEnabled,
                        )
                        val entryInfo = requireNotNull((entry.verdict as NdsVerdict.Nds).info)
                        NdsPreviewCard(entryInfo, entryClear)
                    }
                }
                if (ndsEntries.isNotEmpty()) {
                    NdsFormatRow(
                        stackedLabel = stringResource(R.string.format_label_nds),
                        inlineLabel = stringResource(R.string.format_label_nds_inline),
                        ndsFormat = ndsFormat,
                        onFormatChange = { ndsFormat = it },
                        enabled = !inputSwitchDisabled,
                        showHelp = showNdsFormatHelp,
                        onShowHelpChange = { showNdsFormatHelp = it },
                    )
                }
                if (unknownEntries.isNotEmpty()) {
                    TileGroupList(
                        entries = unknownEntries,
                        key = { it.uri },
                        viewportHeight = tileGroupHeight(
                            unknownEntries.size, windowHeight * 0.6f,
                        ),
                    ) { entry ->
                        PreviewCard(
                            title = entry.name,
                            subtitle = stringResource(R.string.multi_pick_verdict_unsettled),
                            icon = null,
                            unsupported = true,
                            clear = ClearAction(
                                onClick = { state.removeMultiPickEntry(entry) },
                                enabled = tileClearEnabled,
                            ),
                        )
                    }
                }
                if (wiiuEntries.isNotEmpty()) {
                    TileGroupList(
                        entries = wiiuEntries,
                        key = { it.uri },
                        viewportHeight = tileGroupHeight(
                            wiiuEntries.size, windowHeight * 0.6f, wiiuTiles = true,
                        ),
                    ) { entry ->
                        val entryClear = ClearAction(
                            onClick = { state.removeMultiPickEntry(entry) },
                            enabled = tileClearEnabled,
                        )
                        val entryWiiuInfo = state.multiPickWiiuInfos[entry.uri]
                        if (entryWiiuInfo != null) {
                            WiiuPreviewCard(
                                info = entryWiiuInfo,
                                failure = null,
                                showUnsupportedMark = false,
                                icon = state.multiPickWiiuIcons[entry.uri],
                                fileName = entry.name,
                                clear = entryClear,
                                selectedOp = wiiuFormat,
                            )
                        } else {
                            PreviewCard(
                                title = entry.name,
                                subtitle = stringResource(
                                    when (entry.wiiuKind) {
                                        WiiuFolderKind.Nus ->
                                            R.string.wiiu_folder_kind_nus
                                        WiiuFolderKind.Installed ->
                                            R.string.wiiu_folder_kind_installed
                                        null -> R.string.wiiu_disc_image
                                    }
                                ),
                                icon = null,
                                reserveIconSlot = false,
                                subtitleMaxLines = if (entry.wiiuKind != null) 2 else 1,
                                formatIconRes = if (entry.wiiuKind != null) {
                                    null
                                } else {
                                    R.drawable.ic_wiiu_disc
                                },
                                clear = entryClear,
                            )
                        }
                    }
                }
                if (multiPickSkipped.isNotEmpty()) {
                    TileGroupList(
                        entries = multiPickSkipped,
                        key = { it.uri },
                        viewportHeight = tileGroupHeight(
                            multiPickSkipped.size, windowHeight * 0.6f,
                        ),
                    ) { skipped ->
                        PreviewCard(
                            title = skipped.name,
                            subtitle = stringResource(
                                when {
                                    skipped.isWiiu -> R.string.wiiu_skipped_reason
                                    skipped.isArchive ->
                                        R.string.multi_pick_skipped_archive_reason
                                    else ->
                                        R.string.multi_pick_skipped_unsupported_reason
                                }
                            ),
                            subtitleMaxLines = 2,
                            icon = null,
                            reserveIconSlot = false,
                            unsupported = !skipped.isArchive && !skipped.isWiiu,
                            archiveIcon = if (skipped.isArchive) {
                                archiveIconKindOf(skipped.name)
                            } else {
                                null
                            },
                            formatIconRes = if (skipped.isWiiu) {
                                R.drawable.ic_wiiu_disc
                            } else {
                                null
                            },
                            clear = ClearAction(
                                onClick = { state.removeMultiPickSkipped(skipped) },
                                enabled = tileClearEnabled,
                            ),
                        )
                    }
                }
            } else {
                MetadataLine(metadata)
            }

            if (inputMode == InputMode.Archive) {
                skippedWiiuNames.forEach { skippedName ->
                    PreviewCard(
                        title = skippedName,
                        subtitle = stringResource(R.string.wiiu_skipped_reason),
                        icon = null,
                        reserveIconSlot = false,
                        formatIconRes = R.drawable.ic_wiiu_disc,
                    )
                }
            }

            if (inputMode != InputMode.None) {
                if (showThreeDsRow && inputMode != InputMode.MultiPick) {
                    ThreeDsFormatRow(
                        stackedLabel = stringResource(R.string.format_label_3ds),
                        inlineLabel = stringResource(R.string.format_label_3ds_inline),
                        format = format,
                        onFormatChange = { format = it },
                        enabled = !inputSwitchDisabled,
                        showHelp = showThreeDsFormatHelp,
                        onShowHelpChange = { showThreeDsFormatHelp = it },
                    )
                }
                if (showNdsRow && inputMode != InputMode.MultiPick) {
                    NdsFormatRow(
                        stackedLabel = stringResource(R.string.format_label_nds),
                        inlineLabel = stringResource(R.string.format_label_nds_inline),
                        ndsFormat = ndsFormat,
                        onFormatChange = { ndsFormat = it },
                        enabled = !inputSwitchDisabled,
                        showHelp = showNdsFormatHelp,
                        onShowHelpChange = { showNdsFormatHelp = it },
                    )
                }

                if (showWiiuRow && wiiuInfo != null) {
                    WiiuFormatRow(
                        stackedLabel = stringResource(R.string.format_label_wiiu),
                        inlineLabel = stringResource(R.string.format_label_wiiu_inline),
                        showHelp = showWiiuFormatHelp,
                        onShowHelpChange = { showWiiuFormatHelp = it },
                        op = wiiuFormat,
                        otherOp = if (inputMode == InputMode.WiiuFolder) {
                            null
                        } else if (wiiuInfo.container == WiiuContainer.Wux) {
                            WiiuOp.Wud
                        } else {
                            WiiuOp.Wux
                        },
                        onOpChange = {
                            wiiuFormat = it
                            state.wiiuKeyFeedback = null
                        },
                        enabled = !inputSwitchDisabled,
                    )
                }

                if (isBatch && inputMode != InputMode.MultiPick && batchHas3ds && format != OutputFormat.Cia) {
                    Text(
                        stringResource(R.string.batch_format_fallback_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (isBatch && inputMode == InputMode.Archive) {
                    Text(stringResource(R.string.batch_archive_output_label))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = !archiveGrouped,
                            onClick = { archiveGrouped = false },
                            enabled = !inputSwitchDisabled,
                            label = { Text(stringResource(R.string.batch_archive_flat)) },
                        )
                        FilterChip(
                            selected = archiveGrouped,
                            onClick = { archiveGrouped = true },
                            enabled = !inputSwitchDisabled,
                            label = { Text(stringResource(R.string.batch_archive_grouped)) },
                        )
                    }
                    Text(
                        text = if (archiveGrouped)
                            stringResource(R.string.batch_archive_grouped_help)
                        else stringResource(R.string.batch_archive_flat_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                FormatFallbackWarning(requested = requestedFormat, metadata = metadata)

            }

            Box(modifier = Modifier.fillMaxWidth())
        }

        val controlsCard: @Composable (Modifier) -> Unit = { modifier ->
            Card(
                modifier = modifier,
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Column(
                    modifier = Modifier
                        .then(if (singleColumn) Modifier.fillMaxWidth() else Modifier.fillMaxSize())
                        .padding(8.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = !singleColumn)
                            .verticalScroll(state.controlsScrollState),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        controlsContent()
                    }
                    if (singleColumn && showTrashRow) {
                        Spacer(Modifier.height(4.dp))
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    ) {
                        pickMessages()
                    }
                    if (showTrashRow) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (singleColumn) {
                                IconButton(
                                    enabled = inputButtonEnabled,
                                    onClick = launchAdditionalPicker,
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Outlined.InsertDriveFile,
                                        contentDescription =
                                            stringResource(R.string.add_files),
                                    )
                                }
                                IconButton(
                                    enabled = inputButtonEnabled,
                                    onClick = { pickAdditionalFolder.launch(null) },
                                ) {
                                    Icon(
                                        Icons.Outlined.FolderOpen,
                                        contentDescription =
                                            stringResource(R.string.add_folder),
                                    )
                                }
                            } else {
                                OutlinedButton(
                                    enabled = inputButtonEnabled,
                                    onClick = launchAdditionalPicker,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(stringResource(R.string.add_files))
                                }
                                OutlinedButton(
                                    enabled = inputButtonEnabled,
                                    onClick = { pickAdditionalFolder.launch(null) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(stringResource(R.string.add_folder))
                                }
                            }
                            IconButton(
                                enabled = inputButtonEnabled,
                                onClick = { state.showClearFilesDialog = true },
                            ) {
                                Icon(
                                    Icons.Outlined.Delete,
                                    contentDescription = stringResource(R.string.clear_files),
                                )
                            }
                        }
                    }
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
        if (singleColumn) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                controlsCard(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = windowHeight * 0.6f),
                )
                JobLogPanel(
                    state,
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                controlsCard(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                JobLogPanel(
                    state,
                    Modifier
                        .weight(1.4f)
                        .fillMaxHeight(),
                )
            }
        }
        JobActionBar(
            state = state,
            actionLabel = actionLabel,
            singleDetecting = singleDetecting,
            singleUnsettled = singleUnsettled,
            canStart = canStart,
            inputSwitchDisabled = inputSwitchDisabled,
            launchPicker = launchPicker,
            startAction = startAction,
            onStopTap = { showStopDialog = true },
        )
        }
    }

    LaunchedEffect(inputSwitchDisabled) {
        if (!inputSwitchDisabled) showStopDialog = false
    }

    if (showStopDialog && inputSwitchDisabled) {
        val stopTitleRes = if (state.packRunning) {
            if (state.runningPackMode == PackJobMode.Unpack) {
                R.string.unpack_stop_title
            } else {
                R.string.pack_stop_title
            }
        } else {
            R.string.stop_decrypting_title
        }
        AlertDialog(
            onDismissRequest = { showStopDialog = false },
            title = { Text(stringResource(stopTitleRes)) },
            confirmButton = {
                TextButton(onClick = {
                    showStopDialog = false
                    if (preparingBatch) runningJob?.cancel() else service?.cancel()
                }) { Text(stringResource(R.string.stop_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showStopDialog = false }) {
                    Text(stringResource(R.string.keep_going))
                }
            },
        )
    }

    if (state.showClearFilesDialog && state.canClearFiles && !packPreStartBusy) {
        AlertDialog(
            onDismissRequest = { state.showClearFilesDialog = false },
            title = { Text(stringResource(R.string.clear_files_title)) },
            text = { Text(stringResource(R.string.clear_files_message)) },
            confirmButton = {
                TextButton(onClick = {
                    state.showClearFilesDialog = false
                    state.clearAllFiles()
                }) { Text(stringResource(R.string.action_clear)) }
            },
            dismissButton = {
                TextButton(onClick = { state.showClearFilesDialog = false }) {
                    Text(stringResource(R.string.clear_files_cancel))
                }
            },
        )
    }

    pendingLowSpace?.let { warn ->
        AlertDialog(
            onDismissRequest = { state.dismissLowSpaceWarning() },
            title = { Text(stringResource(R.string.space_low_title)) },
            text = {
                Text(
                    if (warn.needed < 0L) {
                        stringResource(R.string.space_unknown_size_message)
                    } else {
                        stringResource(
                            R.string.space_low_message,
                            formatBytes(warn.available),
                            formatBytes(warn.needed),
                        )
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingLowSpace = null
                    state.checkingSpace = false
                    when (warn) {
                        is PendingSpaceWarning.Single ->
                            startSingleAfterOutputPicked(
                                warn.output, warn.inputBytes, warn.format, warn.ndsFormat,
                                warn.wiiuOp, warn.wiiuOutputBytes,
                                ignoreLowSpace = true,
                            )
                        is PendingSpaceWarning.Batch ->
                            startBatchAfterTreePicked(
                                warn.tree, warn.format, warn.ndsFormat,
                                ignoreLowSpace = true, wiiuOp = warn.wiiuOp,
                            )
                    }
                }) { Text(stringResource(R.string.space_low_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { state.dismissLowSpaceWarning() }) {
                    Text(stringResource(R.string.space_low_cancel))
                }
            },
        )
    }

    LaunchedEffect(multiPickEntries, state.inputGeneration) {
        if (inputMode == InputMode.MultiPick) {
            state.loadMultiPickPreviews()
        }
    }

    LaunchedEffect(
        incomingUriState.value, service, state.serviceMirrorSettled, inputSwitchDisabled,
    ) {
        val incoming = incomingUriState.value ?: return@LaunchedEffect
        val uri = incoming.uri
        if (service == null || !state.serviceMirrorSettled) return@LaunchedEffect
        if (state.inputLocked) {
            return@LaunchedEffect
        }
        when (incoming.isBundle) {
            true -> {
                onBundleIncoming()
                return@LaunchedEffect
            }
            false -> {
                incomingUriState.value = null
                state.acceptPickedUris(
                    listOf(uri), R.string.single_pick_rejected_other,
                    fromViewDelivery = true,
                    grantRelease = incoming.releaseGrant,
                )
                return@LaunchedEffect
            }
            null -> {}
        }
        val bundle = withContext(Dispatchers.IO) {
            isIncomingBundle(ctx, uri)
        }
        if (state.inputLocked) {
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
        if (bundle) {
            if (!stampIncomingIfCurrent(
                    incomingUriState, incoming, incoming.copy(isBundle = true),
                )
            ) {
                return@LaunchedEffect
            }
            onBundleIncoming()
            return@LaunchedEffect
        }
        if (!consumeIncomingIfCurrent(incomingUriState, incoming)) {
            return@LaunchedEffect
        }
        state.acceptPickedUris(
            listOf(uri), R.string.single_pick_rejected_other,
            fromViewDelivery = true,
            grantRelease = incoming.releaseGrant,
        )
    }
}

@Composable
private fun ServiceMirror(service: DecryptionService?, state: DecryptUiState) {
    val ctx = LocalContext.current
    val bs = service?.state?.collectAsState()?.value
    val ps = service?.packState?.collectAsState()?.value
    LaunchedEffect(ps) {
        val running = ps as? PackState.Running
        state.packRunning = running != null
        state.packStopping = running?.stopping == true
        state.runningPackMode = running?.mode
        state.packPercent = running?.percent ?: 0
        if (running == null) {
            state.packStatus = ""
        } else if (running.status.isNotEmpty()) {
            state.packStatus = running.status
        }
    }
    val jobLog = service?.batchLog?.collectAsState()?.value
    val logVersion = jobLog?.version?.collectAsState()?.value ?: 0
    LaunchedEffect(bs, jobLog, logVersion) {
        state.jobRunning = bs is BatchState.Running
        state.runningBatch = bs as? BatchState.Running
        state.isRunning = bs is BatchState.Running && !bs.isBatch
        state.serviceMirrorSettled = bs != null
        val bs = bs ?: return@LaunchedEffect
        val isBatchJob = when (bs) {
            is BatchState.Running -> bs.isBatch
            is BatchState.Done -> bs.isBatch
            is BatchState.Cancelled -> bs.isBatch
            BatchState.Idle -> false
        }
        if (bs is BatchState.Running && isBatchJob) state.batchJob = true
        if (jobLog != null && !jobLog.isPackJob) {
            val ownLog = when {
                bs is BatchState.Running -> true
                isBatchJob -> jobLog === state.mirroredBatchLog || state.batchJob
                else -> jobLog === state.mirroredSingleLog || state.singleJob
            }
            if (ownLog) {
                if (isBatchJob) {
                    state.catchUpBatchLog(jobLog)
                } else {
                    state.catchUpSingleLog(jobLog)
                }
            }
        }
        when (bs) {
            is BatchState.Running -> {
                if (isBatchJob) return@LaunchedEffect
                state.singleJob = true
                state.isRunning = true
                state.requestedFormat = bs.requestedFormat
                state.percent = bs.currentPercent
                state.metadata = bs.currentMetadata
            }
            is BatchState.Done -> {
                if (isBatchJob) {
                    if (!state.batchJob) return@LaunchedEffect
                    state.finishedBatchResults = bs.results
                    state.batchCancelled = false
                    state.cancelReason = null
                    state.isRunning = false
                    return@LaunchedEffect
                }
                if (!state.singleJob) return@LaunchedEffect
                state.cancelReason = null
                val r = bs.results.singleOrNull() ?: return@LaunchedEffect
                state.requestedFormat = bs.requestedFormat
                state.isRunning = false
                state.lastResult = r.result
                state.metadata = r.metadata
                val outcomeKey: Any = bs
                if (state.singleOutcomeLoggedFor !== outcomeKey) {
                    if (jobLog != null && jobLog === state.mirroredSingleLog) {
                        val body = jobLog.bodyFrom(0, 0)
                        if (body.found) {
                            state.replaceLogBody(body.lines)
                            state.mirroredSingleLog = jobLog
                            state.singleLogSeen = body.offset
                        }
                    }
                    val outcomeLine = when (val result = r.result) {
                        is DecryptResult.Success ->
                            if (r.metadata.alreadyDecrypted) {
                                null
                            } else {
                                ctx.getString(
                                    if (bs.requestedNdsFormat.trimmed && !r.metadata.trimFallback &&
                                        r.metadata.ndsFamily != null
                                    ) {
                                        R.string.single_done_trimmed
                                    } else {
                                        R.string.single_done
                                    }
                                )
                            }
                        is DecryptResult.AlreadyDecrypted -> null
                        is DecryptResult.Cancelled ->
                            ctx.getString(R.string.single_cancelled)
                        is DecryptResult.Failure ->
                            "ERR: " + ctx.getString(R.string.error_generic, result.message)
                    }
                    if (outcomeLine != null) {
                        state.appendLogLine(outcomeLine)
                    }
                    state.singleOutcomeLoggedFor = outcomeKey
                }
            }
            is BatchState.Cancelled -> {
                if (bs.isBatch) {
                    if (!state.batchJob) return@LaunchedEffect
                    state.batchCancelled = true
                    state.finishedBatchResults = bs.results
                    state.cancelReason = bs.reason
                    state.isRunning = false
                    return@LaunchedEffect
                }
                if (!state.singleJob) return@LaunchedEffect
                state.isRunning = false
                state.lastResult = DecryptResult.Cancelled
                state.cancelReason = bs.reason
                val timeLimit = bs.reason == CancelReason.ForegroundTimeLimit
                val outcomeKey: Any = bs
                if (state.singleOutcomeLoggedFor !== outcomeKey) {
                    if (!timeLimit) {
                        state.appendLogLine(ctx.getString(R.string.log_cancelled_by_user))
                    }
                    state.singleOutcomeLoggedFor = outcomeKey
                }
            }
            BatchState.Idle -> {
                state.singleJob = false
            }
        }
    }
}

@Composable
private fun JobLogPanel(state: DecryptUiState, modifier: Modifier = Modifier) {
    val batchJobView = state.batchJob || state.runningBatch?.isBatch == true
    val lines = if (batchJobView) state.batchLogLines.ifEmpty { state.logLines }
        else state.logLines
    LogPanel(
        lines = lines,
        listState = state.logListState,
        following = state.logFollowing,
        modifier = modifier,
    )
}

@Composable
private fun JobActionBar(
    state: DecryptUiState,
    actionLabel: String,
    singleDetecting: Boolean,
    singleUnsettled: Boolean,
    canStart: Boolean,
    inputSwitchDisabled: Boolean,
    launchPicker: () -> Unit,
    startAction: () -> Unit,
    onStopTap: () -> Unit,
) {
    val bs = state.runningBatch
    val scheme = MaterialTheme.colorScheme
    val stopLabel = stringResource(
        if (state.packRunning) R.string.stop_action else R.string.stop_decrypting,
    )
    val tapToStop = stringResource(R.string.tap_to_stop)
    val wiiuBlocked = state.isWiiuSingle() && state.wiiuFormat == WiiuOp.Wua &&
        state.wiiuInfo?.ready != true
    val wiiuFailureText = state.wiiuFailureText()
    val pill: ProgressPillState = when {
        bs != null && bs.stopping -> ProgressPillState(
            fill = if (bs.isBatch) {
                ((bs.index + bs.currentPercent.coerceIn(0, 100) / 100f) / bs.total.coerceAtLeast(1))
            } else {
                bs.currentPercent.coerceIn(0, 100) / 100f
            },
            fillColor = scheme.primary,
            label = stringResource(R.string.progress_stopping),
        )
        bs != null && bs.isBatch -> ProgressPillState(
            fill = ((bs.index + bs.currentPercent.coerceIn(0, 100) / 100f) / bs.total.coerceAtLeast(1)),
            fillColor = scheme.primary,
            label = stringResource(
                R.string.batch_running,
                bs.index + 1, bs.total, bs.currentPercent, bs.currentName,
            ),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        state.preparingBatch -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.batch_preparing),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        state.packRunning && state.packStopping -> ProgressPillState(
            fill = state.packPercent / 100f,
            fillColor = scheme.primary,
            label = stringResource(R.string.progress_stopping),
        )
        state.packRunning -> ProgressPillState(
            fill = state.packPercent / 100f,
            fillColor = scheme.primary,
            label = state.packStatus.takeIf { it.isNotEmpty() }
                ?.let {
                    stringResource(
                        R.string.progress_percent_status,
                        state.packPercent,
                        it,
                    )
                }
                ?: stringResource(R.string.progress_percent, state.packPercent),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        state.isRunning -> ProgressPillState(
            fill = state.percent.coerceIn(0, 100) / 100f,
            fillColor = scheme.primary,
            label = bs?.statusMessage?.takeIf { it.isNotEmpty() }
                ?.let {
                    stringResource(
                        R.string.progress_percent_status,
                        state.percent,
                        it,
                    )
                }
                ?: stringResource(R.string.progress_percent, state.percent),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        state.batchCancelled -> ProgressPillState(
            1f,
            if (state.cancelReason == CancelReason.ForegroundTimeLimit) {
                scheme.error
            } else {
                scheme.onSurfaceVariant
            },
            stringResource(
                if (state.cancelReason == CancelReason.ForegroundTimeLimit) {
                    R.string.error_fg_limit
                } else {
                    R.string.progress_cancelled
                },
            ),
        )
        state.finishedBatchResults != null -> {
            val results = state.finishedBatchResults!!
            val ok = results.count { it.result is DecryptResult.Success }
            val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
            val failed = results.count { it.result is DecryptResult.Failure }
            ProgressPillState(
                fill = 1f,
                fillColor = if (failed > 0) scheme.error else scheme.primary,
                label = stringResource(R.string.batch_done_summary, ok, skipped, failed),
            )
        }
        !state.batchJob && state.lastResult is DecryptResult.Success ->
            ProgressPillState(1f, scheme.primary, stringResource(R.string.progress_done))
        !state.batchJob && state.lastResult is DecryptResult.AlreadyDecrypted ->
            ProgressPillState(1f, scheme.tertiary, stringResource(R.string.already_decrypted))
        !state.batchJob && state.lastResult is DecryptResult.Cancelled -> ProgressPillState(
            1f,
            if (state.cancelReason == CancelReason.ForegroundTimeLimit) {
                scheme.error
            } else {
                scheme.onSurfaceVariant
            },
            stringResource(
                if (state.cancelReason == CancelReason.ForegroundTimeLimit) {
                    R.string.error_fg_limit
                } else {
                    R.string.progress_cancelled
                },
            ),
        )
        !state.batchJob && state.lastResult is DecryptResult.Failure ->
            ProgressPillState(1f, scheme.error, stringResource(R.string.progress_failed))
        state.inputMode == InputMode.None -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.progress_pick_file),
            onClick = launchPicker.takeIf { !inputSwitchDisabled },
            isButton = true,
        )
        else -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = when {
                wiiuBlocked -> stringResource(R.string.wiiu_cant_decrypt)
                wiiuFailureText != null -> stringResource(R.string.progress_failed)
                state.checkingSpace -> stringResource(R.string.space_checking)
                singleDetecting -> stringResource(R.string.nds_format_detecting)
                singleUnsettled -> stringResource(R.string.nds_format_unsettled)
                state.multiPickScanning -> stringResource(R.string.archive_scanning)
                else -> actionLabel
            },
            onClick = if (wiiuBlocked) {
                ({ state.onWiiuBlockedTap { startAction() } }).takeIf { canStart }
            } else {
                startAction.takeIf { canStart }
            },
            isButton = true,
            dimmed = wiiuBlocked,
        )
    }
    ProgressPill(pill, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun MultiPickGameTile(
    state: DecryptUiState,
    entry: MultiPickEntryInfo,
    clearEnabled: Boolean,
) {
    val onClear = remember(entry.uri) { { state.removeMultiPickEntry(entry) } }
    GamePreviewCard(
        preview = state.multiPickPreviews[entry.uri],
        loading = state.multiPickPreviewLoading[entry.uri] == true,
        fileName = entry.name,
        clear = ClearAction(onClick = onClear, enabled = clearEnabled),
    )
}

@Composable
private fun MetadataLine(metadata: DecryptMetadata) {
    val subtitle = metadata.subtitleText(stringResource(R.string.already_decrypted))
    if (subtitle.isEmpty()) return
    Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun PreviewCard(
    title: String,
    subtitle: String,
    icon: Bitmap?,
    badge: String? = null,
    subtitleMaxLines: Int = 1,
    loading: Boolean = false,
    reserveIconSlot: Boolean = true,
    filterQuality: FilterQuality = FilterQuality.Low,
    scanning: Boolean = false,
    clear: ClearAction? = null,
    archiveIcon: ArchiveIconKind? = null,
    archiveBadge: Boolean = false,
    unsupported: Boolean = false,
    formatIconRes: Int? = null,
    placeholderIsThreeDs: Boolean? = null,
    unsupportedContentDescription: String? = null,
    extra: @Composable () -> Unit = {},
) {
    val imageBitmap = remember(icon) { icon?.asImageBitmap() }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Box(modifier = Modifier.clip(MaterialTheme.shapes.medium)) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (icon != null || reserveIconSlot || archiveIcon != null || unsupported ||
                    formatIconRes != null || placeholderIsThreeDs != null) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (imageBitmap != null) {
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                filterQuality = filterQuality,
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (archiveBadge && archiveIcon != null) {
                                ArchiveFormatIcon(
                                    archiveIcon,
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .size(22.dp),
                                )
                            }
                        } else if (unsupported) {
                            Icon(
                                imageVector = Icons.Filled.Cancel,
                                contentDescription = unsupportedContentDescription,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else if (placeholderIsThreeDs != null) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                PlaceholderGameIcon(
                                    threeDs = placeholderIsThreeDs,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                if (archiveBadge && archiveIcon != null) {
                                    ArchiveFormatIcon(
                                        archiveIcon,
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .size(22.dp),
                                    )
                                }
                            }
                        } else if (archiveIcon != null) {
                            ArchiveFormatIcon(
                                archiveIcon,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else if (formatIconRes != null) {
                            Icon(
                                painter = painterResource(formatIconRes),
                                contentDescription = null,
                                tint = Color.Unspecified,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else if (loading) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle.isNotEmpty()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = subtitleMaxLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (badge != null) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    extra()
                }
                if (clear != null) {
                    IconButton(onClick = clear.onClick, enabled = clear.enabled) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.action_clear),
                        )
                    }
                }
            }
            if (scanning) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                )

            }
        }
    }
}

@Composable
private fun ArchiveFormatIcon(kind: ArchiveIconKind, modifier: Modifier = Modifier) {
    val textMeasurer = rememberTextMeasurer()
    val (drawable, label) = when (kind) {
        ArchiveIconKind.Zip -> R.drawable.file_icon_zip to null
        ArchiveIconKind.SevenZ -> R.drawable.file_icon_7z to null
        ArchiveIconKind.Rar -> R.drawable.file_icon_rar to null
        ArchiveIconKind.Tar -> R.drawable.file_icon_tar to null
        ArchiveIconKind.Tgz -> R.drawable.file_icon_tgz to null
        ArchiveIconKind.Bz2 -> R.drawable.file_icon_bz2 to null
        ArchiveIconKind.Xz -> R.drawable.file_icon_xz to null
        ArchiveIconKind.Gz -> R.drawable.file_icon_gz to null
        ArchiveIconKind.Zst -> R.drawable.file_icon_zip_no_label to "ZST"
        ArchiveIconKind.Lzma -> R.drawable.file_icon_zip_no_label to "LZMA"
        ArchiveIconKind.Unknown -> R.drawable.file_icon_zip_no_label to null
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        BoxWithConstraints(Modifier.aspectRatio(72f / 96f).fillMaxHeight()) {
            Image(
                painter = painterResource(drawable),
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
            if (label != null) {
                val density = LocalDensity.current
                val baseFontSize = with(density) { (maxHeight * 0.21f).toSp() }
                val labelStyle = TextStyle(
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = baseFontSize,
                )
                val bandWidthPx = with(density) { (maxWidth * (32f / 72f)).toPx() }
                val measuredWidthPx = textMeasurer.measure(AnnotatedString(label), labelStyle).size.width
                val fittedStyle = if (measuredWidthPx > bandWidthPx) {
                    labelStyle.copy(fontSize = baseFontSize * (bandWidthPx / measuredWidthPx))
                } else {
                    labelStyle
                }
                Text(
                    text = label,
                    style = fittedStyle,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = maxWidth * 0.083f, top = maxHeight * 0.055f),
                )
            }
        }
    }
}

@Composable
private fun PlaceholderGameIcon(threeDs: Boolean, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        BoxWithConstraints(Modifier.aspectRatio(1f).fillMaxHeight()) {
            Image(
                painter = painterResource(
                    if (threeDs) R.drawable.placeholder_3ds else R.drawable.placeholder_ds,
                ),
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
            Text(
                text = if (threeDs) "3DS" else "DS",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = with(LocalDensity.current) { (maxHeight * 0.22f).toSp() },
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(top = maxHeight * 0.18f),
            )
        }
    }
}

@Composable
private fun <T> TileGroupList(
    entries: List<T>,
    key: (T) -> Any,
    viewportHeight: Dp,
    itemContent: @Composable (T) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxWidth().height(viewportHeight),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(entries.size, key = { key(entries[it]) }) { index ->
            itemContent(entries[index])
        }
    }
}

@Composable
private fun tileGroupHeight(count: Int, cap: Dp, wiiuTiles: Boolean = false): Dp {
    if (count <= 0) return 0.dp
    val textHeight = (if (wiiuTiles) 88.dp else 72.dp) * LocalDensity.current.fontScale
    val perTile = 16.dp + maxOf(textHeight, 48.dp)
    val estimated = perTile * count + 4.dp * (count - 1)
    return if (estimated.value < cap.value) estimated else cap
}

@Composable
private fun ArchiveEntryTileCard(
    entry: ArchiveEntryInfo,
    archiveName: String?,
    archiveKind: ArchiveIconKind,
) {
    val fileName = entry.name.substringAfterLast('/')
        .substringAfterLast('\\')
    when (val tile = entry.tile) {
        is ArchiveEntryTile.Nds -> {
            val info = tile.info
            if (info.bannerTitle.isNotBlank() || info.icon != null) {
                NdsPreviewCard(info, clear = null, archiveIcon = archiveKind)
            } else {
                PreviewCard(
                    title = info.title.takeIf { it.isNotBlank() } ?: fileName,
                    subtitle = buildList {
                        info.gamecode.takeIf { it.isNotBlank() }?.let { add(it) }
                        info.maker.takeIf { it.isNotBlank() }?.let { add(it) }
                    }.joinToString("  ·  "),
                    icon = null,
                    archiveIcon = archiveKind,
                    archiveBadge = true,
                    placeholderIsThreeDs = false,
                    clear = null,
                )
            }
        }
        is ArchiveEntryTile.ThreeDs -> {
            val preview = tile.preview
            PreviewCard(
                title = fileName,
                subtitle = titleSubtitleParts(
                    preview.kind,
                    preview.version,
                    preview.titleId.takeIf { it.isNotBlank() },
                ).joinToString("  ·  "),
                icon = null,
                archiveIcon = archiveKind,
                archiveBadge = true,
                placeholderIsThreeDs = true,
                clear = null,
            )
        }
        else -> {
            val threeDs = when (entry.verdict) {
                is NdsVerdict.Nds -> false
                NdsVerdict.NotNds -> true
                NdsVerdict.Unknown ->
                    entry.name.isCiaName() || entry.name.isThreeDsRomName()
            }
            PreviewCard(
                title = fileName,
                subtitle = stringResource(
                    R.string.archive_tile_not_checked,
                    archiveName ?: stringResource(R.string.fallback_archive_name),
                ),
                icon = null,
                archiveIcon = archiveKind,
                archiveBadge = true,
                placeholderIsThreeDs = threeDs,
                clear = null,
            )
        }
    }
}

@Composable
private fun GamePreviewCard(
    preview: GamePreview?,
    loading: Boolean,
    fileName: String,
    clear: ClearAction,
) {
    val title = preview?.name
        ?: preview?.titleId?.takeIf { it.isNotBlank() }
        ?: fileName
    PreviewCard(
        title = title,
        subtitle = titleSubtitleParts(
            preview?.kind,
            preview?.version,
            preview?.titleId?.takeIf { it.isNotBlank() && it != title },
        ).joinToString("  ·  "),
        icon = preview?.icon,
        badge = if (preview?.alreadyDecrypted == true) {
            stringResource(R.string.already_decrypted)
        } else {
            null
        },
        loading = loading,
        clear = clear,
    )
}

@Composable
private fun NdsPreviewCard(
    info: NdsInfo,
    clear: ClearAction?,
    archiveIcon: ArchiveIconKind? = null,
) {
    val title = info.bannerTitle.takeIf { it.isNotBlank() }
        ?: info.title.takeIf { it.isNotBlank() }
        ?: info.gamecode.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.nds_preview_unknown_title)
    PreviewCard(
        title = title,
        subtitle = buildList {
            if (info.gamecode != title) {
                info.gamecode.takeIf { it.isNotBlank() }?.let { add(it) }
            }
            info.maker.takeIf { it.isNotBlank() }?.let { add(it) }
        }.joinToString("  ·  "),
        icon = info.icon,
        badge = buildList {
            add(info.family.display)
            if (info.alreadyDecrypted) add(stringResource(R.string.already_decrypted))
        }.joinToString("  ·  "),
        reserveIconSlot = false,
        filterQuality = FilterQuality.None,
        archiveIcon = archiveIcon,
        archiveBadge = archiveIcon != null,
        clear = clear,
    )
}

@Composable
private fun wiiuFailureTextString(text: WiiuFailureText, folderError: String?): String =
    when (text) {
        WiiuFailureText.NotSupported -> stringResource(R.string.wiiu_not_supported)
        WiiuFailureText.DiscCorrupt -> stringResource(R.string.wiiu_disc_corrupt)
        WiiuFailureText.FolderCorrupt -> stringResource(R.string.wiiu_folder_corrupt)
        WiiuFailureText.DiscProbeFailed -> stringResource(R.string.wiiu_probe_failed)
        WiiuFailureText.FolderProbeFailed ->
            stringResource(R.string.wiiu_folder_probe_failed)
        WiiuFailureText.FolderMessage -> folderError ?: ""
    }

@Composable
private fun wiiuBlockReason(info: WiiuInfo): String = when {
    info.container == WiiuContainer.Folder -> stringResource(R.string.wiiu_folder_no_keys_needed)
    info.ready -> stringResource(
        if (info.container == WiiuContainer.Nus) {
            R.string.wiiu_folder_key_ready
        } else {
            R.string.wiiu_key_status_ready
        },
    )
    info.container == WiiuContainer.Nus -> stringResource(R.string.wiiu_no_title_key)
    info.discKeyIndex < 0 -> stringResource(R.string.wiiu_no_disc_key)
    else -> stringResource(R.string.wiiu_no_title_key)
}

@Composable
private fun wiiuBlockDetail(info: WiiuInfo): List<String> = when {
    info.container == WiiuContainer.Folder -> listOf(
        stringResource(R.string.wiiu_folder_no_keys_needed),
    )
    info.container == WiiuContainer.Nus && info.ready -> listOf(
        stringResource(R.string.wiiu_folder_key_ready),
    )
    info.container == WiiuContainer.Nus -> listOf(
        stringResource(
            R.string.wiiu_no_title_key_detail,
            info.titles.firstOrNull { it.keySource == WiiuKeySource.None }?.titleId
                ?.ifBlank { null }
                ?: info.titles.firstOrNull()?.titleId?.ifBlank { null }
                ?: "?",
        ),
        stringResource(R.string.wiiu_folder_help_corrupt),
        stringResource(R.string.wiiu_help_add_title_keys),
    )
    info.ready -> listOf(stringResource(R.string.wiiu_key_status_ready))
    info.discKeyIndex < 0 -> listOf(
        stringResource(
            R.string.wiiu_no_disc_key_detail,
            info.productCode.ifBlank { "?" },
        ),
        stringResource(R.string.wiiu_help_add_disc_keys),
    )
    else -> listOf(
        stringResource(
            R.string.wiiu_no_title_key_detail,
            info.titles.firstOrNull { it.keySource == WiiuKeySource.None }?.titleId
                ?.ifBlank { null }
                ?: info.productCode.ifBlank { "?" },
        ),
        stringResource(R.string.wiiu_help_corrupt),
        stringResource(R.string.wiiu_help_add_title_keys),
    )
}

@Composable
private fun WiiuPreviewCard(
    info: WiiuInfo?,
    failure: WiiuProbeFailure?,
    showUnsupportedMark: Boolean,
    icon: Bitmap?,
    fileName: String,
    clear: ClearAction,
    selectedOp: WiiuOp,
    loading: Boolean = false,
    failedMessage: String? = null,
    keyFeedback: String? = null,
) {
    var showKeysHelp by remember { mutableStateOf(false) }
    val heading = info?.titles?.firstOrNull()
        ?.let { it.name.ifBlank { it.shortName } }
        ?.ifBlank { null }
        ?: info?.productCode?.ifBlank { null }
        ?: fileName
    val formatPart = if (info == null) {
        ""
    } else {
        when (info.container) {
            WiiuContainer.Wux -> {
                val pct = if (info.imageSize > 0) {
                    info.fileSize * 1000 / info.imageSize
                } else {
                    0L
                }
                stringResource(
                    R.string.wiiu_format_wux,
                    String.format(Locale.ROOT, "%d.%d%%", pct / 10, pct % 10),
                )
            }
            WiiuContainer.Wud -> "WUD"
            WiiuContainer.Nus -> stringResource(R.string.wiiu_folder_kind_nus)
            WiiuContainer.Folder -> stringResource(R.string.wiiu_folder_kind_installed)
            WiiuContainer.Unknown -> ""
        }
    }
    val productLine = if (info == null) {
        ""
    } else {
        buildList {
            if (!heading.equals(info.productCode, ignoreCase = true)) {
                info.productCode.ifBlank { null }?.let { add(it) }
            }
            info.regionHint.ifBlank { null }?.let { add(it) }
        }.joinToString("  ·  ")
    }
    val factLine = if (info == null) {
        ""
    } else {
        buildList {
            if (formatPart.isNotEmpty() && productLine.isNotEmpty()) {
                add(formatPart)
            }
            if (info.container == WiiuContainer.Wud && info.imageSize > 0) {
                add(formatBytes(info.imageSize))
            }
            info.titles.forEach { title ->
                if (title.titleId.isNotBlank()) {
                    add("${title.titleId} · v${title.version}")
                }
            }
            if ((info.container == WiiuContainer.Nus ||
                    info.container == WiiuContainer.Folder) &&
                info.dataBytes > 0
            ) {
                add(formatBytes(info.dataBytes))
            }
        }.joinToString("  ·  ")
    }
    val blockReason = info?.let { wiiuBlockReason(it) }
    val blockReasonIsError = info != null && !info.ready && selectedOp == WiiuOp.Wua
    PreviewCard(
        title = heading,
        subtitle = if (info == null) {
            failedMessage ?: ""
        } else {
            productLine.ifEmpty { formatPart }
        },
        icon = icon,
        subtitleMaxLines = if (info == null) 2 else 1,
        loading = loading && info == null && failure == null,
        unsupported = showUnsupportedMark,
        unsupportedContentDescription = stringResource(R.string.unsupported_file),
        formatIconRes = if (info == null && failure == null) {
            null
        } else {
            R.drawable.ic_wiiu_disc
        },
        filterQuality = FilterQuality.None,
        clear = clear,
        extra = {
            if (fileName.isNotBlank() && fileName != "?" && fileName != heading &&
                fileName != info?.productCode
            ) {
                Text(
                    text = fileName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (factLine.isNotEmpty()) {
                Text(
                    text = factLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (blockReason != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = blockReason,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (blockReasonIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (info?.ready == false) {
                        HelpButton(
                            contentDescription = stringResource(R.string.wiiu_keys_screen_title),
                            onClick = { showKeysHelp = true },
                        )
                    }
                }
                keyFeedback?.let { feedback ->
                    Text(
                        text = feedback,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
        },
    )
    if (showKeysHelp && info != null) {
        HelpDialog(
            title = stringResource(R.string.wiiu_keys_screen_title),
            help = wiiuBlockDetail(info),
            onDismiss = { showKeysHelp = false },
        )
    }
}

private fun decodeWiiuIcon(bytes: ByteArray): Bitmap? {
    if (bytes.size < 18) return null
    fun u16le(off: Int) =
        (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
    val idLength = bytes[0].toInt() and 0xFF
    val colorMapType = bytes[1].toInt() and 0xFF
    val imageType = bytes[2].toInt() and 0xFF
    val width = u16le(12)
    val height = u16le(14)
    val depth = bytes[16].toInt() and 0xFF
    val descriptor = bytes[17].toInt() and 0xFF
    if (colorMapType != 0 || imageType != 2) return null
    if (width <= 0 || height <= 0 ||
        width > WIIU_ICON_MAX_EDGE || height > WIIU_ICON_MAX_EDGE
    ) {
        return null
    }
    if (depth != 24 && depth != 32) return null
    val bytesPerPixel = depth / 8
    val pixelBytes = width * height * bytesPerPixel
    if (bytes.size < 18 + idLength + pixelBytes) return null
    val topOrigin = descriptor and 0x20 != 0
    val pixels = IntArray(width * height)
    var src = 18 + idLength
    for (row in 0 until height) {
        val destRow = if (topOrigin) row else height - 1 - row
        for (col in 0 until width) {
            val blue = bytes[src].toInt() and 0xFF
            val green = bytes[src + 1].toInt() and 0xFF
            val red = bytes[src + 2].toInt() and 0xFF
            val alpha = if (bytesPerPixel == 4) {
                bytes[src + 3].toInt() and 0xFF
            } else {
                0xFF
            }
            pixels[destRow * width + col] =
                (alpha shl 24) or (red shl 16) or (green shl 8) or blue
            src += bytesPerPixel
        }
    }
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        .also { bitmap -> bitmap.setPixels(pixels, 0, width, 0, 0, width, height) }
}

internal data class ClearAction(val onClick: () -> Unit, val enabled: Boolean)

private const val WIIU_ICON_MAX_EDGE = 128

@Composable
private fun FormatFallbackWarning(requested: OutputFormat, metadata: DecryptMetadata) {
    val actual = metadata.actualFormat
    val mismatch = actual != null && requested.useNcsdRebuild && actual == ActualFormat.Cia
    if (mismatch) {
        Text(
            text = stringResource(R.string.single_format_fallback, requested.extension),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    }
    if (metadata.trimFallback) {
        Text(
            text = stringResource(R.string.single_trim_fallback),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    }
}

@Composable
internal fun rememberBoundService(ctx: Context): DecryptionService? {
    var service by remember { mutableStateOf<DecryptionService?>(null) }
    DisposableEffect(ctx) {
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = (binder as? DecryptionService.LocalBinder)?.service
            }
            override fun onServiceDisconnected(name: ComponentName?) { service = null }
        }
        ctx.bindService(
            Intent(ctx, DecryptionService::class.java),
            conn, Context.BIND_AUTO_CREATE,
        )
        onDispose { runCatching { ctx.unbindService(conn) } }
    }
    return service
}

internal fun titleSubtitleParts(
    kind: TitleKind?,
    version: String?,
    titleId: String?,
): List<String> = buildList {
    kind?.takeIf { it != TitleKind.Unknown }?.let { add(it.display) }
    version?.takeIf { it.isNotBlank() && it != "0" }?.let { add("v$it") }
    titleId?.takeIf { it.isNotBlank() }?.let { add(it) }
}

private fun DecryptMetadata.subtitleText(alreadyDecryptedLabel: String): String =
    buildList {
        if (alreadyDecrypted) add(alreadyDecryptedLabel)
        ndsFamily?.let { add(it.display) }
        addAll(titleSubtitleParts(kind, version, titleId))
    }.joinToString("  ·  ")

internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        Result.failure(t)
    }

private fun queryPickedNameAndSize(ctx: Context, uri: Uri): Pair<String?, Long> {
    val queried = runCatchingCancellable {
        ctx.contentResolver.query(
            uri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
            ),
            null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                )
                val sizeIndex = cursor.getColumnIndex(
                    DocumentsContract.Document.COLUMN_SIZE,
                )
                val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    cursor.getLong(sizeIndex)
                } else {
                    -1L
                }
                name to (size.takeIf { it > 0 } ?: -1L)
            } else {
                null to -1L
            }
        }
    }.getOrNull()
    val (name, size) = queried ?: (null to -1L)
    return (name ?: uri.lastPathSegment) to size
}

private suspend fun sniffDirectNds(ctx: Context, uri: Uri): NdsSniffResult =
    runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(uri) }
        .getOrElse { NdsSniffResult.Failed(it.message ?: "NDS sniff failed") }

internal suspend fun isIncomingBundle(ctx: Context, uri: Uri): Boolean? {
    val name = runCatchingCancellable {
        DocumentFile.fromSingleUri(ctx, uri)?.name
    }.getOrNull() ?: uri.lastPathSegment
    if (name != null && name.isBundleName()) return true
    if (name != null && name.lowercase(Locale.ROOT).endsWith(".wua")) return true
    return runCatchingCancellable { Cia3ds.get(ctx).isBundlePrefix(uri) }
        .getOrElse { t ->
            Log.e(TAG, "incoming bundle probe failed", t)
            null
        }
}

sealed interface PendingSpaceWarning {
    val available: Long
    val needed: Long

    data class Single(
        val output: Uri,
        val inputBytes: Long,
        override val available: Long,
        override val needed: Long,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
        val wiiuOp: WiiuOp? = null,
        val wiiuOutputBytes: Long = 0L,
    ) : PendingSpaceWarning
    data class Batch(
        val tree: Uri,
        override val available: Long,
        override val needed: Long,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
        val wiiuOp: WiiuOp? = null,
    ) : PendingSpaceWarning
}

sealed interface PendingStart {
    data class Single(
        val output: Uri,
        val inputBytes: Long,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
        val wiiuOp: WiiuOp? = null,
        val wiiuOutputBytes: Long = 0L,
        val ignoreLowSpace: Boolean = false,
    ) : PendingStart
    data class BatchTree(
        val template: String,
        val tree: Uri,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
        val wiiuOp: WiiuOp? = null,
        val ignoreLowSpace: Boolean = false,
    ) : PendingStart
    data class PreparedBatch(
        val items: List<BatchItem>,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
        val ignoreLowSpace: Boolean = false,
    ) : PendingStart
}

private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

internal fun archiveSkippedNamesText(
    names: List<String>,
    moreText: (extra: Int) -> String,
): String {
    val shown = names.take(ARCHIVE_SKIPPED_LOG_CAP)
    val extra = names.size - shown.size
    return if (extra > 0) {
        shown.joinToString(", ") + " " + moreText(extra)
    } else {
        shown.joinToString(", ")
    }
}

private const val ARCHIVE_SKIPPED_LOG_CAP = 20

private const val TAG = "cia3ds-ui"

@Composable
internal fun HelpButton(contentDescription: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
            contentDescription = contentDescription,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
internal fun HelpDialog(
    title: String,
    help: List<String>,
    onDismiss: () -> Unit,
    hangingIndent: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
        },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                help.forEach { line ->
                    if (hangingIndent && line.startsWith("• ")) {
                        Row {
                            Text("•", style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                line.substring(2),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        Text(line, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
    )
}

@Composable
private fun FormatSection(
    inlineLabel: String,
    stackedLabel: String,
    help: List<String>,
    showHelp: Boolean,
    onShowHelpChange: (Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    val helpButton: @Composable () -> Unit = {
        HelpButton(
            contentDescription = stringResource(R.string.format_help),
            onClick = { onShowHelpChange(true) },
        )
    }
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelLarge
    SubcomposeLayout(modifier = Modifier.fillMaxWidth()) { constraints ->
        val maxWidth = constraints.maxWidth
        val selector = subcompose("selector") { content() }.single()
            .measure(Constraints(maxWidth = maxWidth))
        val helpButtonPlaceable = subcompose("help") { helpButton() }.single()
            .measure(Constraints(maxWidth = maxWidth))
        val labelWidthPx = textMeasurer.measure(
            AnnotatedString(inlineLabel),
            labelStyle,
        ).size.width
        val fitsInline = labelWidthPx + 12.dp.roundToPx() + selector.width +
            8.dp.roundToPx() + helpButtonPlaceable.width <= maxWidth
        if (fitsInline) {
            val label = subcompose("label") {
                Text(inlineLabel, style = labelStyle)
            }.single().measure(Constraints(maxWidth = maxWidth))
            val height = maxOf(label.height, selector.height, helpButtonPlaceable.height)
            layout(maxWidth, height) {
                label.placeRelative(0, (height - label.height) / 2)
                selector.placeRelative(
                    label.width + 12.dp.roundToPx(),
                    (height - selector.height) / 2,
                )
                helpButtonPlaceable.placeRelative(
                    maxWidth - helpButtonPlaceable.width,
                    (height - helpButtonPlaceable.height) / 2,
                )
            }
        } else {
            val label = subcompose("label") {
                Text(stackedLabel, style = labelStyle)
            }.single().measure(
                Constraints(maxWidth = (maxWidth - helpButtonPlaceable.width).coerceAtLeast(0)),
            )
            val headingHeight = maxOf(label.height, helpButtonPlaceable.height)
            val selectorY = headingHeight + 4.dp.roundToPx()
            layout(maxWidth, selectorY + selector.height) {
                label.placeRelative(0, (headingHeight - label.height) / 2)
                helpButtonPlaceable.placeRelative(
                    maxWidth - helpButtonPlaceable.width,
                    (headingHeight - helpButtonPlaceable.height) / 2,
                )
                selector.placeRelative((maxWidth - selector.width) / 2, selectorY)
            }
        }
    }
    if (showHelp) {
        HelpDialog(
            title = stackedLabel,
            help = help,
            onDismiss = { onShowHelpChange(false) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThreeDsFormatRow(
    stackedLabel: String,
    inlineLabel: String,
    format: OutputFormat,
    onFormatChange: (OutputFormat) -> Unit,
    enabled: Boolean,
    showHelp: Boolean,
    onShowHelpChange: (Boolean) -> Unit,
) {
    FormatSection(
        inlineLabel = inlineLabel,
        stackedLabel = stackedLabel,
        help = listOf(
            stringResource(R.string.format_desc_cia),
            stringResource(R.string.format_desc_cci),
            stringResource(R.string.format_desc_3ds),
        ),
        showHelp = showHelp,
        onShowHelpChange = onShowHelpChange,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutputFormat.entries.forEach { f ->
                FilterChip(
                    selected = format == f,
                    onClick = { onFormatChange(f) },
                    enabled = enabled,
                    label = { Text(".${f.extension}") },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NdsFormatRow(
    stackedLabel: String,
    inlineLabel: String,
    ndsFormat: NdsOutputFormat,
    onFormatChange: (NdsOutputFormat) -> Unit,
    enabled: Boolean,
    showHelp: Boolean,
    onShowHelpChange: (Boolean) -> Unit,
) {
    FormatSection(
        inlineLabel = inlineLabel,
        stackedLabel = stackedLabel,
        help = listOf(
            stringResource(R.string.format_desc_nds),
            stringResource(R.string.format_desc_nds_trim_help),
        ),
        showHelp = showHelp,
        onShowHelpChange = onShowHelpChange,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NdsOutputFormat.entries.filter { !it.trimmed }.forEach { f ->
                FilterChip(
                    selected = ndsFormat.extension == f.extension,
                    onClick = { onFormatChange(ndsFormat.withExtension(f.extension)) },
                    enabled = enabled,
                    label = { Text(".${f.extension}") },
                )
            }
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .semantics(mergeDescendants = true) {}
                    .toggleable(
                        value = ndsFormat.trimmed,
                        enabled = enabled,
                        role = Role.Checkbox,
                        onValueChange = { onFormatChange(ndsFormat.withTrimmed(it)) },
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(
                    checked = ndsFormat.trimmed,
                    onCheckedChange = null,
                    enabled = enabled,
                )
                Text(
                    stringResource(R.string.nds_trim),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WiiuFormatRow(
    stackedLabel: String,
    inlineLabel: String,
    showHelp: Boolean,
    onShowHelpChange: (Boolean) -> Unit,
    op: WiiuOp,
    otherOp: WiiuOp?,
    onOpChange: (WiiuOp) -> Unit,
    enabled: Boolean,
) {
    FormatSection(
        inlineLabel = inlineLabel,
        stackedLabel = stackedLabel,
        help = listOfNotNull(
            stringResource(R.string.format_desc_wua),
            otherOp?.let { other ->
                stringResource(
                    if (other == WiiuOp.Wux) {
                        R.string.format_desc_wux
                    } else {
                        R.string.format_desc_wud
                    },
                )
            },
        ),
        showHelp = showHelp,
        onShowHelpChange = onShowHelpChange,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOfNotNull(WiiuOp.Wua, otherOp).forEach { option ->
                FilterChip(
                    selected = op == option,
                    onClick = { onOpChange(option) },
                    enabled = enabled,
                    label = { Text(".${option.extension}") },
                )
            }
        }
    }
}

