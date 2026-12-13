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
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.service.BatchLog
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchStart
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.service.PackJobMode
import io.github.cia3ds.service.PackJobRequest
import io.github.cia3ds.service.PackPartRequest
import io.github.cia3ds.service.PackPlatform
import io.github.cia3ds.service.PackState
import io.github.cia3ds.service.UnpackEntryRequest
import io.github.cia3ds.jni.WiiuProbe
import io.github.cia3ds.jni.WiiuProbeState
import io.github.cia3ds.jni.WiiuFileFolderAccess
import io.github.cia3ds.jni.WiiuFolderTitle
import io.github.cia3ds.jni.WuaTitleInfo
import io.github.cia3ds.service.WiiuPackPart
import io.github.cia3ds.service.WiiuPackSourceKind
import io.github.cia3ds.service.WiiuUnpackTitleRequest
import io.github.cia3ds.service.packSpaceCharges
import io.github.cia3ds.service.refreshedArchiveSession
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
import io.github.cia3ds.util.WiiuPickStaging
import io.github.cia3ds.util.wiiuPickStaging
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.scanArchive
import io.github.cia3ds.util.suggestedBundleFileName
import io.github.cia3ds.util.sweepArchiveTmpDir
import io.github.cia3ds.util.upperTitleId
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The Pack tab's state: a base slot, one update slot, any number
// of DLC slots, or a picked bundle to unpack -- never the Decrypt
// tab's input model, so it lives in its own ViewModel beside
// DecryptUiState and survives tab switches and rotation the same
// way. The platform follows the parts present (base, else
// update, else first DLC -- see derivedPlatformIsWiiu in
// PackMatch), re-derived at every landing and clear; a picked
// bundle sets it for its unpack list. Slot and unpack-row models
// stay platform-neutral (name, kind, title ID, version, size,
// checked).

// One slot's picked part, sniffed at pick time: everything the
// tile shows and the matcher/job build need, and nothing
// platform-specific in shape.
data class PackPartInfo(
    val source: BatchSource,
    val displayName: String,
    val sizeBytes: Long,
    val titleId: String,
    val kind: TitleKind,
    val version: String,
    val alreadyDecrypted: Boolean,
    val container: String,
    // The raw NCCH header version (+0x12) the metadata blob
    // carries; never displayed as a title version.
    val ncchVersion: Int,
    val contentSize: Long,
    val gameName: String?,
    val icon: Bitmap?,
    // A pipe-backed Direct input (measured at pick time): the
    // pack request carries it so the space charges price the
    // copy the native engine stages. False for archive parts
    // and regular-file parts.
    val inputNeedsStaging: Boolean = false,
    // The Wii U source this part rebuilds its title from at run
    // time (null on every 3DS part): its kind, the document or
    // tree behind it, and for an archived title folder the entry
    // prefix and staged byte charge the job's preflight uses.
    val wiiuKind: WiiuPackSourceKind? = null,
    val wiiuUri: Uri? = null,
    val wiiuTreeUri: Uri? = null,
    val wiiuFolderKind: WiiuFolderKind? = null,
    val wiiuArchivePrefix: String = "",
    val wiiuStagedBytes: Long = 0L,
    // The probe's plaintext charge behind sizeBytes (0 when the
    // probe reported none): the destination space charge bounds
    // this at the WUA layout, with wiiuInputSizeBytes as the
    // unknown fallback -- exactly the Decrypt tab's charge.
    val wiiuDataBytes: Long = 0L,
    val wiiuFileCount: Int = 0,
    val wiiuInputSizeBytes: Long = 0L,
    // An archived title folder's pick session, handed to the job
    // so its staging reuses this pick's one staged copy.
    val wiiuSession: StagedArchiveSession? = null,
    // A pipe-backed (non-seekable) disc/.wua input staged whole
    // to this cache copy at pick time: wiiuUri names the copy
    // (the probe and the job read it, never the pipe), and the
    // copy stands while the part does -- deleted with the part
    // (closePartSession), never by the job, so a re-run reads
    // the same copy. Its bytes were preflighted at the pick
    // (wiiuPickStaging) and are already out of the free-space
    // total, so the job's charges never count them again. Null
    // on every seekable-input part.
    val wiiuStagedFile: File? = null,
) {
    fun toMatchPart(): MatchPart = MatchPart(
        titleId = titleId,
        kind = kind,
        container = container,
        // The one bit-47 test lives in PackMatch
        // (isDsiWareTitleId); the matcher applies it again
        // itself, so a sniff that missed the flag still
        // refuses DSiWare parts.
        isTwl = kind == TitleKind.TWL || isDsiWareTitleId(titleId),
        alreadyDecrypted = alreadyDecrypted,
    )
}

// One pick slot (base, update, or one DLC): its part once a pick
// landed, the loading flag while that pick resolves, and the
// pick's refusal wording rendered in the VM.
class PackSlotState(val id: Int, val labelRes: Int) {
    var part by mutableStateOf<PackPartInfo?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    // This slot's own pick generation (the Decrypt
    // inputGeneration pattern, per slot): bumped when this
    // slot's pick is superseded (resetSlot, the one path every
    // clear funnels through), and snapshot by resolvePicks so a
    // stale result for this slot drops without touching a
    // parallel pick resolving for another slot.
    var generation = 0
}

// A picked bundle (unpack mode): the listed entries (Azahar's
// lister rules widened to every entry -- see BundleList) and the
// checked map over them. The metadata entry IS listed, unchecked
// by default; every other entry starts checked.
data class BundlePickState(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val entries: List<BundleEntry>,
    val hasMoreThan50: Boolean,
    val selected: SnapshotStateMap<Int, Boolean>,
) {
    // The checked count, maintained by setSelected (initialised
    // from the map bundleOutcome built) instead of re-walking the
    // whole selection map on every read: reads happen per
    // recomposition and per pack-percent tick, and a foreign
    // bundle can list 10^5+ entries.
    var selectedCount by mutableStateOf(selected.values.count { it })
        private set

    val allSelected: Boolean get() = entries.isNotEmpty() &&
        selectedCount == entries.size

    fun setSelected(index: Int, checked: Boolean) {
        val was = selected[index] == true
        selected[index] = checked
        if (was != checked) {
            selectedCount += if (checked) 1 else -1
        }
    }
}

// A picked .wua (unpack mode): its listed titles (one row per
// title root) and the checked map over them, all checked at
// first. Each checked title unpacks into its own single-title
// .wua (the 3DS bundle unpack's per-entry shape, per title).
data class WuaPickState(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val titles: List<WuaTitleInfo>,
    val selected: SnapshotStateMap<Int, Boolean>,
    // A pipe-backed .wua staged whole to this cache copy at pick
    // time (uri names the copy): deleted when this pick is
    // superseded or cleared (dropWuaBundle), the wiiuStagedFile
    // rule. Null on every seekable-input pick.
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

// A low-space warning's charge snapshot: the built request is
// kept whole, so Continue starts exactly what was charged --
// with its ignoreLowSpace set (continueLowSpace), so the service
// does not refuse the identical Low again.
data class PackPendingSpace(
    val request: PackJobRequest,
    val available: Long,
    val needed: Long,
)

// A start the space preflight cleared while this ViewModel could
// not call the composition's notification launcher or the bound
// service: the composable consumes it with its current pair,
// exactly like Decrypt's PendingStart.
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

// The outcome of stageWiiuPickInput: the uri a Wii U disc/.wua
// probe reads (the picked uri itself, or its pick-staged cache
// copy stands in for it -- Ready.stagedFile, kept with the
// landed part/bundle), or the pick's own refusal.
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

    // The platform the present parts target, re-derived from the
    // slots at every landing and clear
    // (refreshPlatformFromParts); a picked bundle sets it for its
    // unpack list. Null with no parts and no bundle.
    var platform by mutableStateOf<PackPlatform?>(null)

    val baseSlot = PackSlotState(0, R.string.pack_base_label)
    val updateSlot = PackSlotState(1, R.string.pack_update_label)
    // DLC slots in pick order; the last one may be the trailing
    // empty selector (part == null), which choosing fills and a
    // fresh trailing slot then follows it.
    val dlcSlots = mutableStateListOf<PackSlotState>()
    private var nextSlotId = 2

    // Non-null in unpack mode (a bundle pick replaces collect).
    var bundle by mutableStateOf<BundlePickState?>(null)

    // Non-null in Wii U unpack mode (a multi-title .wua pick
    // replaces collect the same way).
    var wuaBundle by mutableStateOf<WuaPickState?>(null)

    // The selection generation: bumped on every change to what
    // a start would pack or unpack (a part landing in any slot,
    // a slot or bundle clearing, a bundle entry unticked). The
    // output-picked space checks snapshot it and drop their
    // result when it moves, so an in-flight check cannot start
    // the previous selection. Kept separate from each slot's own
    // pick generation (PackSlotState.generation), whose
    // parallel-pick semantics the update/DLC (and first base)
    // landing must preserve.
    var selectionGeneration by mutableStateOf(0)
        private set
    var pendingPickSlotId by mutableStateOf<Int?>(null)

    private val slotJobs = mutableMapOf<Int, Job>()

    // True once PackMirror has replayed a bound service's pack
    // state at least once (the Decrypt twin's settled rule): the
    // incoming-delivery effect waits for it before consuming
    // against this state, so a still-running job is mirrored
    // (and its input lock read) before a delivery lands over it.
    var serviceMirrorSettled by mutableStateOf(false)

    // Job mirror, written only by PackMirror (and by a launch
    // refusal here): the running job's progress, the finished
    // job's terminal result until the next slot change, and the
    // ownership flag that keeps a held terminal state from
    // resurrecting onto a fresh pick.
    var packRunning by mutableStateOf(false)
    // The running job's stopping mark (PackState.Running.stopping),
    // mirrored beside packRunning: while true the pill shows
    // "Stopping…" with no tap, exactly as the Decrypt twin's does.
    var packStopping by mutableStateOf(false)
    var decryptRunning by mutableStateOf(false)
    var packPercent by mutableStateOf(0)
    var packStatus by mutableStateOf("")
    var packLaunched by mutableStateOf(false)
    var runningPackMode by mutableStateOf<PackJobMode?>(null)
    var lastPackResult by mutableStateOf<DecryptResult?>(null)
    var lastPackMode by mutableStateOf<PackJobMode?>(null)
    var lastUnpackedCount by mutableStateOf(0)

    // The pack log mirror: session header, then the current/last
    // pack job's BatchLog pulled by cursor (catchUpPackLog).
    val packLogLines = mutableStateListOf<String>().apply { addAll(SessionInfo.header()) }
    var mirroredPackLog: BatchLog? = null
    var packLogSeen = 0
    val packListState = LazyListState()
    val packLogFollowing = mutableStateOf(true)

    // The collect card's scroll position, held here like the
    // log's list state so a part landing can scroll its tile
    // into view (PackControlsContent's landed effect).
    val packControlsScrollState = ScrollState(0)

    var showStopDialog by mutableStateOf(false)
    var pendingLowSpace by mutableStateOf<PackPendingSpace?>(null)
    // True while an output-picked space preflight
    // (onPackOutputPicked/onUnpackTreePicked) is running and
    // until the pending start/warning it produced is consumed
    // or dismissed: Pack/Unpack stay disabled meanwhile so a
    // second tap cannot launch a second picker whose check
    // races (and overwrites) the first, orphaning the first
    // picker's created output (the Decrypt checkingSpace rule).
    // Cleared on consumption/dismissal, and by any selection
    // change (bumpSelectionGeneration), which supersedes the
    // in-flight check.
    var checkingSpace by mutableStateOf(false)
    var pendingStart by mutableStateOf<PackPendingStart?>(null)
    // True while a start this tab produced is still unlaunched:
    // its space preflight in flight (an unconsumed pending
    // start/warning keeps checkingSpace set) or the pending
    // start waiting for the composable effect that consumes
    // it -- which does not run while this tab is off-screen.
    // The Decrypt tab's gate reads this (via MainActivity) so
    // its own start is not offered -- and then refused Busy
    // and dropped -- while this start waits; the Decrypt twin
    // (DecryptUiState.preStartBusy) gates this tab the same way.
    val preStartBusy: Boolean
        get() = checkingSpace || pendingStart != null

    // The platform from the parts actually present (base, else
    // update, else first DLC), re-derived after every landing
    // and clear: a refused pick lands nothing and so changes
    // nothing, and clearing the last part returns to null, so
    // the next pick of either platform starts clean. With no
    // parts the picked bundle's platform stands.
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

    private fun bumpSelectionGeneration() {
        selectionGeneration += 1
        // A selection change supersedes any in-flight space
        // check (its result lands stale and is dropped): clear
        // its busy flag here, at the supersede, so a later
        // check's invokeOnCompletion guard (generation still
        // current) is the only thing that can clear a newer
        // check's flag -- never the stale check landing.
        checkingSpace = false
    }

    // A slot change clears the finished job's terminal mirror:
    // the bottom bar re-arms for the new pick, never the old job.
    private fun clearTerminalMirror() {
        lastPackResult = null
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
        // One synchronized cursor read (the batch mirror's
        // protocol): the slice plus the new cursor come back
        // from the same moment, and a resync replaces the
        // mirror whole. The BatchLog's own header rides the
        // read, so the cleared mirror regains it here.
        val read = log.readFrom(packLogSeen)
        if (read.resynced) packLogLines.clear()
        if (read.lines.isNotEmpty()) packLogLines.addAll(read.lines)
        packLogSeen = read.cursor
        if (packLogLines.size < sizeBefore) packLogFollowing.value = true
    }

    // Append one user-facing outcome line to the pack log the
    // user is looking at, at the moment it happens: a refusal no
    // service log line covers (the service could not start this
    // job). There is no separate status line over the panel: this
    // log is the one place such a message shows, and a job
    // outcome additionally stays in the bottom bar as before.
    // A repeat of the line already last is not appended twice.
    fun appendPackLogLine(line: String) {
        if (packLogLines.lastOrNull() == line) return
        packLogLines += line
    }

    // The picker already created this output; a superseded or
    // refused start takes it back on IO (a provider delete is a
    // binder call, never main-thread work in a picker callback),
    // under NonCancellable so clearing this ViewModel in the
    // queued window cannot strand it, with the outcome logged
    // rather than discarded (a refused delete strands the empty
    // output the same way a thrown one does).
    private fun deleteOutputAsync(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(NonCancellable + Dispatchers.IO) {
                runCatching { DocumentFile.fromSingleUri(appContext, uri)?.delete() }
            }
            result.exceptionOrNull()?.let {
                Log.e(TAG, "pack output delete failed", it)
            }
            if (result.getOrNull() == false) {
                Log.e(TAG, "pack output delete refused")
            }
        }
    }

    private fun dropPendingStart() {
        when (val pending = pendingStart) {
            is PackPendingStart.Pack -> pending.request.output?.let { deleteOutputAsync(it) }
            is PackPendingStart.Unpack, null -> {}
        }
        pendingStart = null
    }

    // A pending low-space warning names the output and numbers of
    // the selection it was built from; a new input (an incoming
    // VIEW delivery can land while the dialog is up, Decrypt's
    // resetForNewInput rule) must not inherit it, and the output
    // the picker created for it goes back unused.
    private fun dropPendingLowSpace() {
        pendingLowSpace?.request?.output?.let { deleteOutputAsync(it) }
        pendingLowSpace = null
    }

    // An archive part's staged-copy session ends with the part:
    // a started job took the session on the request it was handed
    // (and refreshed the part's source with a fresh one -- see
    // startWithService), so closing here only ever closes a
    // session this state still owns; close is idempotent. Every
    // caller here is on the main thread (slot clears, landings,
    // dropped outcomes), and close() deletes staged files and
    // closes held ZipFiles, so it runs on IO like the Decrypt
    // twin's reset close; the session stays registered (sparing
    // its temps from a pick-time sweep) until the IO close runs.
    private fun closePartSession(part: PackPartInfo) {
        val sessions = listOfNotNull(
            (part.source as? BatchSource.ArchiveEntry)?.session,
            part.wiiuSession,
        )
        val stagedFile = part.wiiuStagedFile
        if (sessions.isEmpty() && stagedFile == null) return
        viewModelScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                sessions.forEach { runCatching { it.close() } }
                // The part's pick-staged disc/.wua cache copy ends
                // with the part the same way (app-private cache
                // temp, never a user-folder file).
                if (stagedFile != null) {
                    runCatching { stagedFile.delete() }
                }
            }
        }
    }

    // Clears the picked .wua (unpack mode) and takes back its
    // pick-staged cache copy with it (the closePartSession rule
    // for a bundle pick): every supersede/clear of wuaBundle
    // funnels here so no assignment can strand the copy.
    private fun dropWuaBundle() {
        val stagedFile = wuaBundle?.stagedFile
        wuaBundle = null // dropWuaBundle's own assignment
        if (stagedFile != null) {
            viewModelScope.launch {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { stagedFile.delete() }
                }
            }
        }
    }

    // Every supersede of a slot funnels through here, so this is
    // where the slot's pick generation bumps: a still-resolving
    // pick for this slot then drops its result, and no other
    // slot's parallel pick is touched. exceptJob is the
    // resolving job itself when it lands the supersede
    // (installBundle): its own loop must survive to adopt the
    // bump and continue its batch.
    private fun resetSlot(slot: PackSlotState, exceptJob: Job? = null) {
        slot.generation += 1
        // A spared job is still resolving this slot's pick (the
        // resolving job landing a supersede mid-batch): its
        // loading flag must stay set until its own loop's finally
        // clears it, or every gate that reads loading (the Unpack
        // pill, the choose button, the loading tiles) opens while
        // the next file in the batch is still resolving.
        var sparedJob = false
        slotJobs.remove(slot.id)?.let { job ->
            if (job !== exceptJob) job.cancel() else {
                slotJobs[slot.id] = job
                sparedJob = true
            }
        }
        slot.part?.let { closePartSession(it) }
        slot.part = null
        if (!sparedJob) slot.loading = false
        slot.error = null
    }

    // The trailing empty DLC selector exists exactly while the
    // last DLC slot is filled (or there is none yet): parts may be
    // picked in any order, so a DLC selector is offered even
    // before a base game lands.
    private fun refreshEmptyDlcSlot() {
        if (dlcSlots.isEmpty() || dlcSlots.last().part != null) {
            dlcSlots += PackSlotState(nextSlotId++, R.string.pack_dlc_label)
        }
    }

    fun clearAllSlots() {
        bumpSelectionGeneration()
        slotJobs.values.forEach { it.cancel() }
        slotJobs.clear()
        resetSlot(baseSlot)
        resetSlot(updateSlot)
        dlcSlots.toList().forEach { resetSlot(it) }
        dlcSlots.clear()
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
        // No pick-generation bump of any wider scope: resetSlot
        // bumps this slot's own generation and cancels only this
        // slot's job, so a parallel pick resolving for another
        // slot keeps its snapshot and still lands. The landed
        // pendings go too, as clearAllSlots drops them: a start
        // checked against the pre-clear selection must not fire
        // over the cleared slot when the binding lands.
        bumpSelectionGeneration()
        dropPendingStart()
        dropPendingLowSpace()
        resetSlot(slot)
        if (slot !== updateSlot) {
            // A cleared DLC leaves no gap: later DLCs keep their
            // pick order, and the trailing selector follows if
            // the cleared slot was the last filled one.
            dlcSlots.remove(slot)
            refreshEmptyDlcSlot()
        }
        // Clearing the last part clears the platform with it:
        // the next pick starts from null, never a refused
        // pick's leftover latch.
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
        bumpSelectionGeneration()
        slotJobs.values.forEach { it.cancel() }
        slotJobs.clear()
        // Reset every slot as clearAllSlots does: a cancelled
        // re-pick never reaches the generation-mismatch clear
        // in resolvePick (the CancellationException rethrows
        // first), so without this the base slot's loading flag
        // sticks true and the collect-mode Choose button (which
        // requires !loading) never comes back.
        resetSlot(baseSlot)
        resetSlot(updateSlot)
        dlcSlots.toList().forEach { resetSlot(it) }
        bundle = null
        dropWuaBundle()
        platform = null
        dropPendingStart()
        dropPendingLowSpace()
        clearTerminalMirror()
        packLaunched = false
    }

    fun setEntrySelected(index: Int, checked: Boolean) {
        bundle?.setSelected(index, checked)
        // The unpack-mode slot change for starts too: an
        // in-flight space check built its request from the
        // previous tick set, so it must not land -- and a start
        // the check already landed pending (service unbound)
        // is built from that same tick set, so it goes too,
        // with its low-space warning, exactly as every other
        // selection change drops both.
        dropPendingStart()
        dropPendingLowSpace()
        bumpSelectionGeneration()
        // Changing the selection is the unpack-mode slot change:
        // clear the finished job's terminal mirror (as every
        // slot change does) so the bottom bar re-arms to the
        // Unpack button for the new selection instead of staying
        // on the old job's terminal pill.
        clearTerminalMirror()
        packLaunched = false
    }

    // Resolves one pick for one slot on IO (name/size gather, zip
    // scan, sniff, bundle list -- the Decrypt acceptPickedUris
    // gather's shape), generation-guarded so a slot change while
    // it runs drops the stale result.
    // knownBundle carries an incoming probe's settled verdict
    // (IncomingFile.isBundle): the pick then routes straight to
    // the one list instead of re-probing, previewing and sniffing
    // the same file first.
    fun resolvePick(uri: Uri, slotId: Int, knownBundle: Boolean = false) {
        resolvePicks(listOf(uri), slotId, knownBundle)
    }

    // Resolves a picker's files one at a time, in pick order,
    // each sorted into its own slot as it lands (installPart):
    // a multi-pick of update + DLC + base lands all three,
    // whatever order they were chosen in. Sequential, under the
    // one origin slot's job, so the landings cannot race.
    fun resolvePicks(uris: List<Uri>, slotId: Int, knownBundle: Boolean = false) {
        val slot = slotById(slotId) ?: return
        var pickGeneration = slot.generation
        slot.error = null
        slot.loading = true
        clearTerminalMirror()
        // A fresh pick disowns the finished job's terminal pill
        // for good: PackMirror re-applies a held Done/Cancelled
        // only while packLaunched, and a refused pick after a
        // finished job must not resurrect it over this one.
        packLaunched = false
        slotJobs[slotId]?.cancel()
        slotJobs[slotId] = viewModelScope.launch {
            // The finally always clears this slot's loading flag
            // for its own job (the Decrypt archive-scan rule): a
            // CancellationException rethrown out of the loop --
            // this job cancelled, or a native error 13 from
            // another job's stop surfacing through listBundle as
            // a cancellation (listBundle converts it without
            // asking whose stop it was) -- must not strand the
            // spinner and the anyLoading gate forever. Guarded
            // by job identity: a newer job for this slot owns
            // the flag now and keeps it.
            try {
                for (uri in uris) {
                    val outcome = try {
                        withContext(Dispatchers.IO) {
                            resolvePickIo(uri, slot, knownBundle)
                        }
                    } catch (t: CancellationException) {
                        throw t
                    } catch (t: Throwable) {
                        Log.e(TAG, "pack pick resolution failed", t)
                        null
                    }
                    if (slot.generation != pickGeneration) {
                        // Superseded while resolving (this slot
                        // was reset): drop the result and stop
                        // the batch. The dropped part's
                        // staged-copy session was handed to this
                        // state by resolveArchiveIo and is never
                        // installed, so it ends here.
                        (outcome as? PickOutcome.Part)?.let {
                            closePartSession(it.info)
                        }
                        // A dropped .wua bundle's pick-staged copy
                        // ends here the same way (dropWuaBundle's
                        // rule): it was never installed.
                        (outcome as? PickOutcome.WuaBundle)
                            ?.bundle?.stagedFile?.let { staged ->
                                viewModelScope.launch {
                                    withContext(
                                        NonCancellable + Dispatchers.IO,
                                    ) {
                                        runCatching { staged.delete() }
                                    }
                                }
                            }
                        slot.loading = false
                        return@launch
                    }
                    when (outcome) {
                        // A refused pick's reason goes to the log
                        // once, here where it happens; the slot error
                        // keeps the state the verdict reads.
                        null -> {
                            val msg = appContext.getString(
                                R.string.pack_refuse_unsupported,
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
                        is PickOutcome.Bundle ->
                            installBundle(outcome.bundle, coroutineContext[Job])
                        is PickOutcome.WuaBundle ->
                            installWuaBundle(outcome.bundle, coroutineContext[Job])
                    }
                    // Adopt this job's own landing bumps (a fresh
                    // base or bundle superseding): the next file in
                    // the batch is still this pick, not a stale one.
                    // An outside change during the resolve above was
                    // already dropped by the check before installPart.
                    pickGeneration = slot.generation
                }
            } finally {
                if (slotJobs[slotId] === coroutineContext[Job]) {
                    slot.loading = false
                }
            }
        }
    }

    // exceptJob is the resolving job landing this part (a
    // multi-pick batch continues after it): the base-replacement
    // resets below spare it, or they would cancel the very loop
    // that is landing this part and silently drop the rest of
    // the batch -- the twin of installBundle's sparing.
    private fun installPart(
        slot: PackSlotState,
        info: PackPartInfo,
        exceptJob: Job? = null,
    ) {
        // A landed pick supersedes any pending start/warning built
        // from the previous selection (resetForNewInput's rule):
        // starting the stale snapshot over this selection is the
        // bug the incoming path (a delivery while the low-space
        // dialog is up) made reachable. The selection bump does
        // the same for a check still in flight (it has set
        // neither pending yet, so the drops above are no-ops for
        // it): every branch bumps, the update/DLC ones included,
        // because a landed part changes what a start would pack
        // even though an update/DLC landing must not bump any
        // slot's pick generation.
        // One platform per selection: a Wii U part over a 3DS
        // selection (or the reverse) refuses on its origin slot
        // instead of landing beside titles it can never bundle
        // with. The platform is what the present parts imply
        // (derivedPlatformIsWiiu; the stored bundle platform
        // only when no part is present), never a latch a refused
        // pick flipped on its way to refusing: this landing
        // re-derives it below only once a part actually lands.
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
        dropPendingStart()
        dropPendingLowSpace()
        bumpSelectionGeneration()
        // Sort the landed part into its own slot by title-ID type
        // (classifyPartSlot), whatever chooser it came from, so
        // update and DLC can be picked before the base game. A
        // part whose high classifies to nothing (a demo, a
        // missing ID, ...) stays in the slot it was picked for,
        // where the matcher's refusal already reads for it.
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
                // A base landing over an existing base (or a
                // bundle) supersedes it and any update/DLC picked
                // under the old one, as a fresh base always has.
                // The first base landing is different: update/DLC
                // picked ahead of it belong to it by title ID and
                // stay, which is what makes picking in any order
                // work -- and it does not bump any pick
                // generation, so a parallel pick still resolving
                // for another slot keeps its snapshot. The
                // replacing branch below bumps the base slot's
                // own generation (and resets update/DLC, bumping
                // theirs): a parallel pick for a superseded slot
                // then drops its now-stale result.
                if (baseSlot.part != null || bundle != null) {
                    baseSlot.generation += 1
                    // The displaced base's staged-copy session
                    // ends with it (its update/DLC resets below
                    // close theirs the same way).
                    baseSlot.part?.let { closePartSession(it) }
                    resetSlot(updateSlot, exceptJob)
                    dlcSlots.toList().forEach { resetSlot(it, exceptJob) }
                    dlcSlots.clear()
                }
                bundle = null
                dropWuaBundle()
                // A landed part supersedes a refusal the origin
                // slot is still showing from earlier in this
                // batch: without this the valid selection reads
                // Invalid (hasSlotError) with the reason nowhere
                // on screen in collect mode.
                baseSlot.error = null
                baseSlot.part = info
                refreshEmptyDlcSlot()
            }
            PartSlot.Update -> {
                // The one-update rule the pure matcher also
                // refuses (SecondUpdate): a second update sorted
                // here while the slot is filled is not added and
                // reads as the duplicate it is, with its own
                // keep-the-newest wording on the slot it was
                // picked from, instead of landing as a tile the
                // verdict then refuses. Reaching here from the
                // update chooser itself needs a parallel or
                // multi-pick landing (the filled slot shows no
                // chooser), and refuses the same way.
                val existing = updateSlot.part
                if (existing != null) {
                    val msg = appContext.getString(
                        R.string.pack_refuse_second_update_not_added,
                        upperTitleId(existing.titleId),
                    )
                    slot.error = msg
                    appendPackLogLine(msg)
                    // Not landed: its staged-copy session is
                    // this state's to close, not the job's.
                    closePartSession(info)
                    return
                }
                // A landed part supersedes a bundle picked
                // earlier in this batch, as a base landing does:
                // left set, this part would sit in a slot the
                // bundle-mode screen never renders, and clearing
                // the bundle later would discard it unseen.
                bundle = null
                dropWuaBundle()
                updateSlot.error = null
                updateSlot.part = info
                refreshEmptyDlcSlot()
            }
            PartSlot.Dlc -> {
                // Wii U carries one DLC title (Cemu mounts only
                // the first AOC title): a second DLC landing
                // beside a filled one refuses on its origin slot
                // instead of landing as a tile nothing reads.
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
                // Several DLC selectors stay: a landed DLC fills
                // the trailing empty selector (the one it was
                // picked from when that is where it lands; its
                // loading flag is still this pick's until the
                // batch ends), else the next empty selector, and
                // a fresh trailing selector follows it. A
                // repeated DLC title lands the same way and the
                // matcher refuses it as a duplicate, as before.
                // The origin slot must still be listed: a base
                // replacement earlier in this batch cleared
                // dlcSlots while sparing this job, and landing in
                // that orphaned slot would vanish off-screen --
                // an unlisted origin falls through to the
                // first-empty/new-slot path below.
                val originDlc = slot.takeIf {
                    it !== baseSlot && it !== updateSlot &&
                        it in dlcSlots && it.part == null
                }
                val dlcSlot = originDlc ?: dlcSlots.firstOrNull {
                    it.part == null && !it.loading
                } ?: PackSlotState(nextSlotId++, R.string.pack_dlc_label)
                    .also { dlcSlots += it }
                // The bundle supersede the Update branch states:
                // a landed DLC is visible in collect mode, never
                // trapped under a bundle picked earlier.
                bundle = null
                dropWuaBundle()
                dlcSlot.error = null
                dlcSlot.part = info
                refreshEmptyDlcSlot()
            }
        }
        // The part landed: the platform is now whatever the
        // present parts imply (the refusal returns above land
        // nothing and never reach here).
        refreshPlatformFromParts()
        clearTerminalMirror()
        packLaunched = false
    }

    // exceptJob is the resolving job landing this bundle (a
    // multi-pick batch continues after it): the cancel sweep
    // and the slot resets spare it, or its loop would land on
    // the cancelled job at the next file and silently drop the
    // rest of the batch. Its slot entry survives for the same
    // reason (resolvePicks' loading finally keys on it).
    private fun installBundle(picked: BundlePickState, exceptJob: Job? = null) {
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
        // A landed bundle supersedes a picked .wua (and its
        // pick-staged copy) exactly as a landed part does.
        dropWuaBundle()
        platform = PackPlatform.ThreeDs
        bundle = picked
        clearTerminalMirror()
        packLaunched = false
    }

    // A multi-title .wua pick replaces collect with its unpack
    // list, the bundle twin: slots reset, platform Wii U.
    private fun installWuaBundle(picked: WuaPickState, exceptJob: Job? = null) {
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
        // The displaced .wua pick's staged copy ends here.
        dropWuaBundle()
        wuaBundle = picked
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
        val name = doc?.name ?: uri.lastPathSegment ?: "input"
        val size = runCatchingCancellable {
            doc?.length()?.takeIf { it > 0 } ?: -1L
        }.getOrDefault(-1L)

        // A .wua before the bundle-name route below: an incoming
        // delivery forwards here with knownBundle set, and a .wua
        // must still reach its own lister, never the 3DS one.
        if (name.lowercase(Locale.ROOT).endsWith(".wua")) {
            return resolveWuaIo(uri, name, size)
        }
        // A bundle opens the unpack list whatever chooser picked
        // it: every chooser accepts every part type (installPart
        // sorts parts into their slots; a bundle has no slot).
        if (name.isBundleName() || knownBundle) {
            return resolveBundleIo(uri, name, size)
        }
        // A renamed bundle (tar content under any name -- an
        // archive name included, an .nds name included, as the
        // VIEW-intent door already accepts by content) is
        // accepted from any chooser by content, settled by the
        // bounded 512-byte prefix probe (never stages) before
        // the archive-name route, any preview or any name
        // refusal: a probed bundle pays one probe + its one
        // list, not a scan by the suffix's reader over tar
        // bytes. A false verdict here has already settled
        // bundle-ness, so nothing below lists again, and a real
        // NDS ROM probes false and gets the name refusal just
        // below. (Archive picks pay the same 512-byte read ROM
        // picks already paid.)
        val prefix = runCatchingCancellable {
            engine.isBundlePrefix(uri)
        }.getOrDefault(false)
        if (prefix) return resolveBundleIo(uri, name, size)
        // Wii U picks by name before the 3DS routes: a .wua lists
        // (or lands as a one-title part), a disc image probes as a
        // disc, and an archive holding one NUS title folder lands
        // as that title (staged whole by the job). None of them
        // reaches the 3DS preview/sniff below.
        if (name.isWiiuImageName()) {
            return resolveWiiuDiscIo(uri, name, size)
        }
        if (name.isArchiveName()) {
            // One scan and one staged-archive session decide the
            // whole pick: the Wii U route reads the entries this
            // scan settled, and only a pick with no NUS title
            // falls through to the 3DS route over the same scan
            // and session. (Two scans staged a pipe-backed
            // archive whole twice and re-read a native archive
            // start to finish per route.)
            val session = StagedArchiveSession()
            // Orphaned archive temps from a process death
            // mid-pick, swept before this scan stages afresh;
            // live sessions' temps are spared by the sweep's own
            // registry (see StagedArchiveSession).
            sweepArchiveTmpDir(appContext)
            val scan = try {
                scanArchive(appContext, uri, name, session)
            } catch (e: CancellationException) {
                session.close()
                throw e
            } catch (_: Throwable) {
                null
            }
            // A null verdict means no NUS title in this archive
            // (the 3DS route's business). Once the Wii U route has
            // settled a title, its failures refuse as themselves
            // from inside resolveWiiuArchiveIo; a throw escaping it
            // here refuses the same way rather than falling through
            // to the 3DS route over a settled Wii U archive.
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
            return resolveArchiveIo(uri, name, session, scan)
        }
        if (name.isNdsRomName()) return refused(R.string.pack_refuse_nds)

        // One preview sniff settles the part: its native side runs
        // the container sniff and carries container/ncchVersion/
        // contentSize back with the name/icon, so the pick never
        // sniffs the same file twice.
        val preview = runCatchingCancellable { engine.preview(uri) }.getOrNull()
        if (preview == null) {
            val nds = runCatchingCancellable { engine.ndsInfo(uri) }.getOrNull()
            if (nds is NdsSniffResult.Nds) return refused(R.string.pack_refuse_nds)
            if (!name.isPackRomName()) {
                return refused(R.string.pack_refuse_unsupported)
            }
            // Preview-null has two causes, told apart by the
            // fd kind (inputNeedsStaging: the same regular +
            // seekable test the native side stages by), never by
            // assumption: a regular seekable fd already had its
            // fair preview and NDS sniff above, so its null is
            // settled unsupported -- staging a whole regular
            // copy to re-ask the same question would pay an
            // uncharged multi-gigabyte cache copy at pick time
            // (and fold its ENOSPC into "unsupported"). A
            // pipe-backed fd could not be pread at all
            // (nativePreview and the NDS sniff both return null
            // for pipes), so only a bounded head of it is staged
            // here -- the same 8 MiB head an archive pick
            // previews -- and the part lands on the original uri
            // with its known size (or -1): the job's own staging
            // then owns the one whole copy, charged.
            val needsStaging = runCatchingCancellable {
                inputNeedsStaging(appContext, uri)
            }.getOrDefault(true)
            if (!needsStaging) {
                return refused(R.string.pack_refuse_unsupported)
            }
            val staged = File(
                appContext.cacheDir.resolve("cia3ds-pack-tmp"),
                "pack-${UUID.randomUUID()}.bin",
            )
            try {
                val headResult = runCatchingCancellable {
                    stageHeadToTemp(uri, staged, PACK_ARCHIVE_HEAD_BYTES)
                }
                val headSize = headResult.getOrNull()
                if (headSize == null || headSize < 0L) {
                    val failure = headResult.exceptionOrNull()
                    if (failure != null && isNoSpaceError(failure)) {
                        return refused(
                            R.string.pack_error_stage_no_space,
                            name,
                        )
                    }
                    return refused(R.string.pack_refuse_unsupported)
                }
                val stagedUri = Uri.fromFile(staged)
                val stagedPreview = runCatchingCancellable {
                    engine.preview(stagedUri)
                }.getOrNull()
                if (stagedPreview != null) {
                    return PickOutcome.Part(
                        packInfoFrom(
                            source = BatchSource.Direct(uri),
                            displayName = name,
                            sizeBytes = size,
                            preview = stagedPreview,
                            inputNeedsStaging = true,
                        )
                    )
                }
                val stagedNds = runCatchingCancellable {
                    engine.ndsInfo(stagedUri)
                }.getOrNull()
                if (stagedNds is NdsSniffResult.Nds) {
                    return refused(R.string.pack_refuse_nds)
                }
                return refused(R.string.pack_refuse_unsupported)
            } finally {
                runCatching { staged.delete() }
            }
        }
        return PickOutcome.Part(
            packInfoFrom(
                source = BatchSource.Direct(uri),
                displayName = name,
                sizeBytes = size,
                preview = preview,
                inputNeedsStaging = runCatchingCancellable {
                    inputNeedsStaging(appContext, uri)
                }.getOrDefault(false),
            )
        )
    }

    // Stages at most maxBytes of uri into dest (a fresh cache
    // temp the caller owns and deletes): the bounded twin of
    // stageUriToTemp for a pick-time preview head, with the same
    // contract (returns the bytes copied, or -1 when the input
    // cannot be opened; a copy failure throws for the caller to
    // settle -- isNoSpaceError tells ENOSPC apart -- and a
    // cancellation propagates). A read of 0 or less is EOF, like
    // every other copy loop here.
    private suspend fun stageHeadToTemp(
        uri: Uri,
        dest: File,
        maxBytes: Long,
    ): Long {
        val input = appContext.contentResolver.openInputStream(uri) ?: return -1L
        dest.parentFile?.mkdirs()
        var copied = 0L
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
        return copied
    }

    private fun packInfoFrom(
        source: BatchSource,
        displayName: String,
        sizeBytes: Long,
        preview: GamePreview,
        alreadyDecrypted: Boolean = preview.alreadyDecrypted,
        inputNeedsStaging: Boolean = false,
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
        inputNeedsStaging = inputNeedsStaging,
    )

    // The no-ticket refusal for one Wii U slot kind (the brief's
    // wording): a NUS title with neither its ticket nor a
    // TID-matched title key in the store can never decrypt.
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

    // The pipe-backed (non-seekable) twin of the 3DS direct
    // pick's staging rule, for the Wii U probes that pread their
    // input: a seekable disc/.wua reads in place; a pipe-backed
    // one (the delivery a VIEW intent forwards here) stages
    // whole to a charged cache copy first -- preflighted at its
    // known size against the cache's free space (wiiuPickStaging:
    // a known oversize refuses as the stage-no-space wording,
    // its own refusal, never as corrupt/"not a .wua" for a file
    // no probe ever fairly read; an unknown size stages and the
    // copy itself settles an ENOSPC the same way). The copy is
    // the caller's to keep with the landed part/bundle
    // (wiiuStagedFile) or delete on every refusal past this
    // point -- a fair probe of the staged copy that still fails
    // refuses as the caller's own fallback wording.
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
        try {
            val copied = stageUriToTemp(appContext, uri, staged)
            if (copied < 0L) {
                runCatching { staged.delete() }
                return PickStage.RefusedStage(refused(fallbackRefusalRes))
            }
            return PickStage.Ready(Uri.fromFile(staged), staged, copied)
        } catch (e: CancellationException) {
            runCatching { staged.delete() }
            throw e
        } catch (t: Throwable) {
            runCatching { staged.delete() }
            return PickStage.RefusedStage(
                if (isNoSpaceError(t)) {
                    refused(R.string.pack_error_stage_no_space, name)
                } else {
                    refused(fallbackRefusalRes)
                },
            )
        }
    }

    // A .wua pick: more than one title opens the unpack list; a
    // single title lands as a part the slots sort by its ID. A
    // pipe-backed .wua stages whole first (stageWiiuPickInput):
    // the lister preads, so the pipe itself listed nothing and
    // refused as "not a .wua" for a valid archive.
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
        // Every refusal past here takes the staged copy back:
        // it only stands beside a landed part/bundle.
        fun refusedStaged(resId: Int, vararg args: Any): PickOutcome.Refused {
            stage.stagedFile?.let { runCatching { it.delete() } }
            return refused(resId, *args)
        }
        val titles = try {
            Cia3ds.get(appContext).wiiuListWua(stage.uri)
        } catch (t: Throwable) {
            // A throw past the staging takes the copy back (a
            // landed outcome below keeps it): never stranded.
            stage.stagedFile?.let { runCatching { it.delete() } }
            throw t
        } ?: return refusedStaged(R.string.pack_wiiu_refuse_not_wua)
        if (titles.isEmpty()) {
            return refusedStaged(R.string.pack_wiiu_refuse_not_wua)
        }
        // Root folder vs code/app.xml: Cemu (and the engine's
        // prepare) pack the title under the app.xml identity, so a
        // title whose root names a different title/version is
        // corrupt or mislabelled -- refused here, once, for the
        // single-title slot and every unpack row alike.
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

    // A disc image pick: probe with the key store's candidates
    // (the Decrypt tab's matching); a ready one-GM disc lands as
    // the base part, every other settled state refuses with its
    // reason instead of landing a tile the job would fail. A
    // pipe-backed disc stages whole first (stageWiiuPickInput),
    // as the .wua pick: the probe preads, so the pipe itself
    // refused as corrupt for a valid image.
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
        // Every refusal past here takes the staged copy back:
        // it only stands beside a landed part.
        fun refusedStaged(resId: Int): PickOutcome.Refused {
            stage.stagedFile?.let { runCatching { it.delete() } }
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
            // A throw past the staging takes the copy back (a
            // landed part below keeps it): never stranded.
            stage.stagedFile?.let { runCatching { it.delete() } }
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

    // A picked title folder (the folder chooser's twin of
    // resolvePickIo): detect, probe with the store's candidates,
    // land the same part shape. Installed folders need no keys;
    // a NUS folder without ticket or TID-matched key refuses
    // with the ticket wording for its slot.
    fun resolveWiiuFolder(treeUri: Uri, slotId: Int) {
        val slot = slotById(slotId) ?: return
        val pickGeneration = slot.generation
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
                if (slot.generation != pickGeneration) return@launch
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
                } else {
                    probed.dataBytes
                },
                fileCount = probed.fileCount,
                inputSizeBytes = title.sizeBytes,
            ),
        )
    }

    // An archive holding one NUS title folder, over the scan
    // resolvePickIo already settled (entries null here means the
    // scan itself refused or failed: the 3DS route reports that
    // refusal over the same scan). A title.tmd under one prefix
    // makes this a Wii U title archive first -- its .app contents
    // are NUS contents, never 3DS ROM candidates (there is
    // exactly that fall-through bug to not repeat); no title.tmd
    // anywhere returns null to the 3DS route. Identity is the
    // engine's, once: only what the probe reads is staged into
    // app cache for it (deleted when this probe ends; the job
    // stages the whole title over the handed-off session) -- the
    // TMD read with one bounded single-entry extract (it settles
    // which contents index 0 and 1 are: the FST container and
    // the first file cluster, where the meta files the probe
    // extracts live), then the probe set (TMD, ticket, contents
    // 0 and 1) staged in one pass; a title whose meta cluster
    // sits later probes corrupt on that staging and is retried
    // over the whole title staged -- through stageWiiuArchiveTitle,
    // the job's own staging (already-staged entries skipped,
    // only the missing bytes preflighted), preflighted against
    // the cache's free space. Its title.tmd and the ticket
    // at the staged root (title.tik, else cetk) are read, and
    // wiiuProbeFolder settles title ID, version, key state and
    // charges -- the same probe a picked folder gets, so Kotlin
    // and native cannot drift on caps, ticket depth or identity.
    // Content completeness past the probe (a missing .app, a bad
    // hash) is the engine's job-time verification, as for folder
    // picks. Once a title is settled here every staging failure
    // refuses as itself (no space as the stage_no_space wording),
    // never falling through to the 3DS route. The no-title.tmd
    // exits (the scan-not-Entries return and the None arm below,
    // both before this function's try) hand the session back
    // unclosed: resolveArchiveIo's finally owns it there, exactly
    // as its handedOff contract already works for a landed part.
    // Once a title is settled here the session is handed off on
    // the landed part (handedOff); every other exit closes it
    // here.
    private suspend fun resolveWiiuArchiveIo(
        uri: Uri,
        name: String,
        @Suppress("UNUSED_PARAMETER") size: Long,
        session: StagedArchiveSession,
        scan: ArchiveScan,
    ): PickOutcome? {
        val entries = (scan as? ArchiveScan.Entries)?.entries ?: return null
        // Before the try below (whose finally closes the
        // session): None hands the session back unclosed to
        // resolveArchiveIo, which owns it from here; the two
        // settled refusals close it themselves, since no caller
        // touches it after a non-null outcome.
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
        }
        var handedOff = false
        var stagedDir: File? = null
        try {
            val under = entries.filter {
                wiiuArchiveRelPath(it.name, prefix) != null
            }
            val dir = File(
                appContext.cacheDir,
                "$ARCHIVE_TMP_DIR_NAME/wiiu-${UUID.randomUUID()}",
            ).apply { mkdirs() }
            stagedDir = dir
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
            // Probe staging over the one shared staging: the
            // probe set (the TMD, the ticket, and contents 0/1's
            // .app/.h3) in one pass. A refusal here is this
            // pick's own verdict -- no space as itself, anything
            // else as the corrupt-title refusal -- never a
            // fall-through.
            suspend fun stageProbe(
                include: (rel: String) -> Boolean,
            ): PickOutcome.Refused? {
                val staged = stageWiiuArchiveTitle(
                    appContext, uri, name, session, entries, prefix, dir,
                    include,
                )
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
            // The TMD's contents 0 and 1, settled by one bounded
            // single-entry extract of the title.tmd alone (its
            // head temp deleted at once): the probe set then
            // stages in one pass, with no pass re-extracting the
            // TMD/ticket the old two-pass staging repeated. An
            // unreadable or oversize TMD head settles no ids
            // (the probe stages TMD+ticket only, and the engine
            // settles the title -- corrupt there, or on the
            // whole-title retry below). One TMD entry exists
            // under the prefix (wiiuArchiveTitle settled it), so
            // the null arm is unreachable; it stays the empty
            // set, never a fall-through.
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
            // One probe over the current staging (the TMD and
            // ticket re-read each time, so the whole-title retry
            // below probes the completed title). True means the
            // engine probe itself failed; a null probedInfo with
            // false means the staged TMD is unreadable here.
            var probedInfo: io.github.cia3ds.jni.WiiuInfo? = null
            var probedTicket: ByteArray? = null
            suspend fun probeStaged(): Boolean {
                val tmdBytes = stagedBytes("title.tmd")
                if (tmdBytes == null) {
                    probedInfo = null
                    return false
                }
                val ticketBytes = stagedBytes("title.tik")
                    ?: stagedBytes("cetk")
                probedTicket = ticketBytes
                return when (
                    val probe = Cia3ds.get(appContext).wiiuProbeFolder(
                        WiiuFolderTitle.nus(
                            WiiuFileFolderAccess(dir), tmdBytes, ticketBytes,
                        ),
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
                // The meta cluster may sit past content 1: stage
                // the rest of the whole title (incremental: the
                // probe set above is kept, only the missing
                // entries extract, preflighted on those bytes
                // alone) and let the engine settle it on the
                // complete title, as for folder picks.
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
                    stagedBytes = staged,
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
            // A staging failure past the settled title refuses as
            // itself -- no space by name, anything else corrupt --
            // never a fall-through to the 3DS route.
            return refused(
                if (isNoSpaceError(t)) {
                    R.string.pack_error_stage_no_space
                } else {
                    R.string.pack_wiiu_refuse_corrupt
                },
                name,
            )
        } finally {
            // The probe's staging is pick-time cache only: the
            // job stages the whole title over the handed-off
            // session beside its own work, so the staged folder
            // goes here on every exit.
            stagedDir?.let { runCatching { it.deleteRecursively() } }
            if (!handedOff) session.close()
        }
    }

    // One pick's staged-archive session: owned here from the scan
    // through the head/whole extracts, handed to the job on the
    // landed part's source (the job closes it at job end), and
    // closed here on every other path -- the post-scan section's
    // finally (handedOff set only on a landed Part return) covers
    // refusals and the CancellationException the extracts/previews
    // rethrow, which a by-hand close on each return used to miss.
    // A session still owned by a landed part is closed when the
    // part is replaced or cleared (closePartSession), or here when
    // its pick lands stale and is dropped (resolvePicks). The
    // caller (resolvePickIo) owns the session and its one scan
    // for the whole pick and passes both in: a null scan (the
    // scan threw) scans here, over the same session.
    private suspend fun resolveArchiveIo(
        uri: Uri,
        archiveName: String,
        session: StagedArchiveSession,
        scan: ArchiveScan?,
    ): PickOutcome {
        val engine = Cia3ds.get(appContext)
        val settledScan = scan ?: try {
            scanArchive(appContext, uri, archiveName, session)
        } catch (t: CancellationException) {
            session.close()
            throw t
        } catch (_: Throwable) {
            session.close()
            return PickOutcome.Refused(
                archiveRefusalText(appContext, ArchiveRefusal.Unreadable),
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
            // Bounded head first: the headers (and ordinarily the
            // ExeFS icon) live in the entry's first bytes, so the
            // preview settles most picks without inflating a
            // multi-gigabyte entry to a cache temp the job then
            // re-extracts -- and without an extract failure on a
            // nearly-full device standing in for the space flow
            // before it ever runs. A head preview that settles
            // nothing (ExeFS past the head, or not a 3DS container
            // at all) falls back to the whole-entry extract below.
            val headTmp = when (
                val head = runCatchingCancellable {
                    extractArchiveEntryToTemp(
                        appContext, uri, archiveName, entry.index, entry.name,
                        entrySize = entry.size,
                        kind = entry.kind, session = session,
                        maxBytes = PACK_ARCHIVE_HEAD_BYTES,
                    )
                }.getOrNull()
            ) {
                is ArchiveExtract.Extracted -> head.file
                is ArchiveExtract.Refused -> return extractRefused(head)
                null -> {
                    return refused(R.string.pack_refuse_unsupported)
                }
            }
            try {
                val headPreview = runCatchingCancellable {
                    engine.preview(Uri.fromFile(headTmp))
                }.getOrNull()
                if (headPreview != null) {
                    // A truncated head cannot vouch that every later
                    // content/partition is decrypted, so it never
                    // claims decrypted: the service's decrypt attempt
                    // detects AlreadyDecrypted natively and streams
                    // the input instead. (An entry within the head
                    // made the temp the whole entry; verdict exact.
                    // A bare NCCH is the exception: single partition,
                    // its decrypted flag inside the head, so its
                    // head verdict is complete however long the
                    // entry is -- downgrading it would send a
                    // decrypted CXI to the pipeline that refuses
                    // bare NCCHs instead of the passthrough append.)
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
                // The head preview settled nothing, and the head
                // temp in hand may already settle the pick: an
                // NDS entry renamed .cia/.cci in-archive (the
                // only way NDS reaches this branch) is refused
                // from the head's own sniff, and a head temp
                // short of the cap IS the whole entry, whose
                // preview verdict (null, just taken) already
                // reads unsupported. Re-extracting either whole
                // would only repeat both answers at full size.
                // Only a truncated head settling neither falls
                // through to the whole-entry extract below.
                val headUri = Uri.fromFile(headTmp)
                val headNds = runCatchingCancellable {
                    engine.ndsInfo(headUri)
                }.getOrNull()
                if (headNds is NdsSniffResult.Nds) {
                    return refused(R.string.pack_refuse_nds)
                }
                if (headTmp.length() < PACK_ARCHIVE_HEAD_BYTES) {
                    return refused(R.string.pack_refuse_unsupported)
                }
                val tmp = when (
                    val whole = runCatchingCancellable {
                        extractArchiveEntryToTemp(
                            appContext, uri, archiveName, entry.index, entry.name,
                            entrySize = entry.size,
                            kind = entry.kind, session = session,
                        )
                    }.getOrNull()
                ) {
                    is ArchiveExtract.Extracted -> whole.file
                    is ArchiveExtract.Refused -> return extractRefused(whole)
                    null -> {
                        return refused(R.string.pack_refuse_unsupported)
                    }
                }
                try {
                    val tmpUri = Uri.fromFile(tmp)
                    val preview = runCatchingCancellable { engine.preview(tmpUri) }.getOrNull()
                    if (preview == null) {
                        val nds = runCatchingCancellable { engine.ndsInfo(tmpUri) }.getOrNull()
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
                    runCatching { tmp.delete() }
                }
            } finally {
                runCatching { headTmp.delete() }
            }
        } finally {
            // A handed-off session stays registered (and
            // sparing its files) until the landed part that now
            // owns it is replaced or cleared and closes it; a
            // refused or cancelled one closes here.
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
            // Q1: the metadata entry is listed like every other
            // entry, but unchecked by default.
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
            ?: return refused(R.string.pack_refuse_bundle_corrupt)
        if (listed.error == BUNDLE_LIST_NOT_REGULAR_ERROR) {
            return refused(R.string.pack_error_bundle_not_regular)
        }
        if (listed.error == 36) {
            // BUNDLE_TOO_MANY: past the lister's retained-entry cap.
            return refused(R.string.pack_refuse_bundle_too_many)
        }
        if (listed.error != 0) {
            return refused(R.string.pack_refuse_bundle_corrupt)
        }
        return bundleOutcome(uri, name, size, listed)
    }

    // The CreateDocument suggestion for the bundle: named after
    // the base game (game name when the preview has one, else the
    // file stem), evidence the template does not apply here.
    fun suggestedOutputName(): String? {
        val base = baseSlot.part ?: return null
        val ext = (matchOutcome() as? MatchOutcome.Ok)?.bundleExtension
            ?: return null
        val stem = base.gameName
            ?: base.displayName.substringAfterLast('/')
                .substringBeforeLast('.', base.displayName)
        return suggestedBundleFileName(stem, ext)
    }

    // Builds the pack request from the current slots (entry names
    // in tar order over one taken set, the metadata blob from the
    // pick-time base sniff), or null when the match no longer
    // passes. Pure + fast: safe to build at output-pick time.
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
            val wiiuParts = ordered.map { (label, info) ->
                WiiuPackPart(
                    label = label,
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
                        info.container == "ncch" && info.alreadyDecrypted ->
                            Triple(false, null, produced)
                        info.container == "ncsd" && info.alreadyDecrypted ->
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
                inputNeedsStaging = info.inputNeedsStaging,
            )
        }
        val mainEntryName = parts.firstOrNull()?.entryName ?: return null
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
            platform = platform ?: PackPlatform.ThreeDs,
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
                        WiiuUnpackTitleRequest(title.root, title.dataBytes)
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
            platform = platform ?: PackPlatform.ThreeDs,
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

    fun onPackOutputPicked(outUri: Uri) {
        // One check at a time: a second picker result while the
        // first check runs would race it (see checkingSpace).
        if (checkingSpace) {
            // Unreachable through the disabled button; take the
            // just-created output back if it ever happens anyway.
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
            // The picker already created this output: whichever way
            // this check ends without producing a pending start or
            // warning to own it (superseded, or this ViewModel
            // cleared during the IO check, which cancels this
            // coroutine before the stale branch below can run), the
            // finally takes the empty output back.
            var produced = false
            var tookBack = false
            try {
                val check = withContext(Dispatchers.IO) {
                    // Known-size pipe-backed direct decrypt parts
                    // charge the copy the native engine stages beside
                    // its decrypt work (needsEngineStaging), as the
                    // service's own preflight and rechecks do.
                    val (cacheBytes, destBytes) =
                        if (request.platform == PackPlatform.WiiU) {
                            wiiuPackSpaceCharges(request.wiiuParts)
                        } else {
                            packSpaceCharges(
                                request.parts,
                                request.metadata.size,
                            ) { part ->
                                part.needsDecrypt && part.sizeBytes >= 0L &&
                                    (part.source as? BatchSource.Direct)?.let {
                                        inputNeedsStaging(appContext, it.uri)
                                    } == true
                            }
                        }
                    resolveSpaceVolumes(appContext, outUri)
                        .checkFreeSpace(cacheBytes, destBytes)
                }
                if (selectionGeneration != checkGeneration) {
                    deleteOutputAsync(outUri)
                    tookBack = true
                    return@launch
                }
                if (check is SpaceCheckResult.Low) {
                    Log.e(
                        TAG,
                        "space preflight failed: neededBytes=${check.needed} " +
                            "availableBytes=${check.available}",
                    )
                    pendingLowSpace = PackPendingSpace(
                        request, check.available, check.needed,
                    )
                } else {
                    pendingStart = PackPendingStart.Pack(request)
                }
                produced = true
            } finally {
                if (!produced && !tookBack) {
                    deleteOutputAsync(outUri)
                }
            }
        }.invokeOnCompletion {
            // Stays set while a pending start/warning from this
            // check is unconsumed (consumption/dismissal clears
            // it); cleared here only when the check produced
            // neither. A stale check's supersede already cleared
            // it (bumpSelectionGeneration), and this guard keeps
            // it from clearing a later check's flag.
            if (selectionGeneration == checkGeneration &&
                pendingStart == null && pendingLowSpace == null
            ) {
                checkingSpace = false
            }
        }
    }

    fun onUnpackTreePicked(treeUri: Uri) {
        // One check at a time, as onPackOutputPicked (see
        // checkingSpace); a tree pick creates no output to
        // take back when refused.
        if (checkingSpace) return
        val checkGeneration = selectionGeneration
        val request = buildUnpackRequest(treeUri) ?: return
        checkingSpace = true
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                val selectedBytes = if (request.platform == PackPlatform.WiiU) {
                    request.wiiuUnpackTitles.sumOf { it.dataBytes }
                } else {
                    request.unpackEntries.sumOf { it.size }
                }
                val (cacheBytes, destBytes) = unpackSpaceCharges(
                    selectedBytes = selectedBytes,
                )
                resolveSpaceVolumes(appContext, treeUri)
                    .checkFreeSpace(cacheBytes, destBytes)
            }
            if (selectionGeneration != checkGeneration) return@launch
            if (check is SpaceCheckResult.Low) {
                Log.e(
                    TAG,
                    "space preflight failed: neededBytes=${check.needed} " +
                        "availableBytes=${check.available}",
                )
                pendingLowSpace = PackPendingSpace(
                    request, check.available, check.needed,
                )
            } else {
                pendingStart = PackPendingStart.Unpack(request)
            }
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
        // The user's Continue rides on the request (the Decrypt
        // tab's PendingStart.Single rule): the service skips its
        // Low refusals for this job instead of re-refusing the
        // charge this dialog just showed.
        val request = warning.request.copy(ignoreLowSpace = true)
        pendingStart = if (warning.request.mode == PackJobMode.Pack) {
            PackPendingStart.Pack(request)
        } else {
            PackPendingStart.Unpack(request)
        }
    }

    // Starts the pending request through the bound service (the
    // composable has already foregrounded it). A refusal sets the
    // terminal failure mirror here and takes back the pack
    // output the picker created; Started sets only the optimistic
    // mirror, exactly like a decrypt start.
    fun startWithService(service: DecryptionService, request: PackJobRequest) {
        when (val startResult = service.startPackJob(request)) {
            BatchStart.Started -> {
                // The job took each archive part's staged-copy
                // session on the request it was handed and owns
                // it from here (closing it at job end): refresh
                // every landed part's source and archived-title
                // session with fresh ones, so the next run of
                // this selection stages again instead of handing
                // over the closed session (every stage of which
                // refuses as unreadable) -- the Decrypt tab's
                // dropArchiveSession rule, per part here. A
                // refused dispatch never reaches this branch, so
                // the request's sessions stay the parts' own for
                // the retry.
                fun freshSource(source: BatchSource): BatchSource =
                    (source as? BatchSource.ArchiveEntry)
                        ?.copy(session = StagedArchiveSession()) ?: source
                listOf(baseSlot, updateSlot).plus(dlcSlots).forEach { slot ->
                    slot.part?.let { part ->
                        slot.part = part.copy(
                            source = freshSource(part.source),
                            wiiuSession = refreshedArchiveSession(
                                part.wiiuSession,
                            ),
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
                lastUnpackedCount = 0
                resetPackLog()
            }
            BatchStart.Busy -> {
                // As on the Decrypt tab: another job already
                // owns the service (this tab's own still
                // stopping, or a decrypt job the cross-tab gate
                // let start while a start here waited off-tab),
                // so say so in this panel and mirror the failure
                // exactly as a failed start does -- the service's
                // still-stopping line lands in the running job's
                // log, not this one.
                val msg = appContext.getString(R.string.error_service_busy)
                lastPackResult = DecryptResult.Failure(msg)
                lastPackMode = request.mode
                appendPackLogLine(
                    appContext.getString(R.string.error_generic, msg),
                )
                request.output?.let { deleteOutputAsync(it) }
            }
            BatchStart.StartFailed -> {
                val msg = appContext.getString(R.string.error_service_start_failed)
                lastPackResult = DecryptResult.Failure(msg)
                lastPackMode = request.mode
                // No service log line covers a refusal to start:
                // the wording goes into the log itself (once),
                // never over it.
                appendPackLogLine(
                    appContext.getString(R.string.error_generic, msg),
                )
                request.output?.let { deleteOutputAsync(it) }
            }
        }
    }

    fun onServiceLaunchFailed(request: PackJobRequest) {
        val msg = appContext.getString(R.string.error_service_start_failed)
        lastPackResult = DecryptResult.Failure(msg)
        lastPackMode = request.mode
        appendPackLogLine(appContext.getString(R.string.error_generic, msg))
        request.output?.let { deleteOutputAsync(it) }
    }

    companion object {
        private const val TAG = "cia3ds-pack"

        // Leading bytes a pick stages to preview (an archive
        // entry's bounded head extract; a pipe-backed direct
        // pick's head stage): headers plus the ExeFS icon live
        // early in every container; anything unsettled falls
        // back to the whole-entry extract (archive) or the
        // unsupported refusal (direct).
        private const val PACK_ARCHIVE_HEAD_BYTES: Long = 8L * 1024 * 1024

        // The bounded title.tmd head the archived-NUS pick
        // extracts alone to settle contents 0 and 1 (the staged
        // probe-set pass then extracts the whole TMD entry):
        // a genuine TMD (0xB04 plus 0x30 per content) sits far
        // under it, and an oversize head settles no ids, leaving
        // the engine probe to settle the title.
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

    // One engine job at a time across both tabs: while either
    // runs (or the Decrypt tab still has a start unlaunched --
    // prep running, a space check in flight, or a cleared start
    // waiting unconsumed off-tab), this tab's pickers and clears
    // are disabled (the service's Busy refusal is the backstop,
    // and its branches here and on the Decrypt tab log it).
    val inputSwitchDisabled = state.packRunning || state.decryptRunning ||
        decryptPreStartBusy

    // Several files at once, like the Decrypt tab's picker: each
    // is resolved in pick order and sorted into its slot.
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

    // The job notification is the only progress display in the
    // background, so ask at start time (Android 13+), exactly as
    // the Decrypt tab does; its own launcher lives here.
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

    // Consume a cleared start with the live composition's bound
    // service + launcher (the Decrypt pendingStart rule): while
    // unbound the event stays pending until the bind lands.
    LaunchedEffect(state.pendingStart, service) {
        val pending = state.pendingStart ?: return@LaunchedEffect
        val boundService = service ?: return@LaunchedEffect
        state.pendingStart = null
        // The check that produced this event is consumed now:
        // its busy flag clears whatever the dispatch does (the
        // Decrypt consumption rule).
        state.checkingSpace = false
        requestNotificationsIfNeeded()
        if (!DecryptionService.launch(ctx)) {
            state.onServiceLaunchFailed(pending.request)
            return@LaunchedEffect
        }
        state.startWithService(boundService, pending.request)
    }

    // An incoming delivery lands here in two shapes: a bundle
    // (DecryptScreen switched this tab forward and left the uri
    // pending -- see its incoming effect), consumed as a
    // base-slot pick; or anything else, which belongs to the
    // Decrypt tab -- switch to it (the exact inverse of the
    // bundle forwarding) and leave the uri pending for
    // DecryptScreen's own incoming effect to consume there.
    // Bundle-ness is the bounded first-block probe DecryptScreen
    // factored out (isIncomingBundle, by name when the provider
    // gives one), never a full list: the pick below lists a
    // bundle exactly once. A verdict either tab already settled
    // travels with the uri (IncomingFile.isBundle), so forwarding
    // never re-opens the file for the same answer. While a job
    // runs the delivery waits pending, re-running when the job
    // ends, exactly like the Decrypt tab's gate.
    LaunchedEffect(
        incomingUriState.value, service, state.serviceMirrorSettled, inputSwitchDisabled,
    ) {
        val incoming = incomingUriState.value ?: return@LaunchedEffect
        val uri = incoming.uri
        // Do not consume against a fresh state before the bound
        // service's first pack state has been mirrored (the
        // Decrypt twin's gate): packRunning reads false in a
        // fresh ViewModel until PackMirror adopts a still-running
        // job, and consuming first would resolve this pick over
        // that job. The effect re-runs when the service binds
        // and the mirror settles (the keys above).
        if (service == null || !state.serviceMirrorSettled) return@LaunchedEffect
        if (inputSwitchDisabled) return@LaunchedEffect
        when (incoming.isBundle) {
            true -> {
                incomingUriState.value = null
                state.resolvePick(uri, state.baseSlot.id, knownBundle = true)
                return@LaunchedEffect
            }
            false -> {
                onNonBundleIncoming()
                return@LaunchedEffect
            }
            null -> {}
        }
        val bundle = withContext(Dispatchers.IO) {
            runCatchingCancellable { isIncomingBundle(ctx, uri) }.getOrDefault(false)
        }
        // The probe suspended: a job (either tab's) may have
        // started meanwhile. Re-read the mirror live and leave
        // the delivery pending -- this effect re-runs when the
        // job ends -- instead of resolving the pick over it.
        if (!state.serviceMirrorSettled || state.packRunning
            || state.decryptRunning) {
            return@LaunchedEffect
        }
        if (!bundle) {
            incomingUriState.value = incoming.copy(isBundle = false)
            onNonBundleIncoming()
            return@LaunchedEffect
        }
        incomingUriState.value = null
        state.resolvePick(uri, state.baseSlot.id, knownBundle = true)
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
                    stringResource(
                        if (warn.request.mode == PackJobMode.Unpack) {
                            R.string.pack_unpack_space_low_message
                        } else {
                            R.string.pack_space_low_message
                        },
                        formatBytes(warn.available),
                        formatBytes(warn.needed),
                    )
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
    // Bundle mode's entry list is a LazyColumn (unbounded entry
    // count), which owns the card's scroll itself; collect mode
    // keeps the plain verticalScroll column.
    scrollable: Boolean = true,
    // Collect mode's scroll state (PackUiState's), so a part
    // landing can scroll the new tile into view.
    scrollState: ScrollState = rememberScrollState(),
    // Pinned at the card's bottom, below the scrollable stack
    // (collect mode's match verdict), so it stays in one place
    // under every slot and never scrolls away.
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

// The collect-mode verdict, pinned below the slot stack at the
// bottom of the controls card (PackControlsCard's footer): one
// centred line, Bundle Valid in the theme's green when the
// picked files belong together, Bundle Invalid in the theme's
// error colour when they do not (a matcher refusal or a pick
// still showing its error on a slot), and nothing at all in
// between -- no part picked, a base-only pick, or parts that
// agree but no base has landed yet (the bottom bar already
// says that one). The detailed refusal reason is not this
// spot's text: it goes to the log once, when it happens (the
// pick-time reasons at their assignment in resolvePicks /
// installPart, the matcher refusal here the moment the verdict
// first reads Invalid with it), never as a loose line here.
// The empty state (no part in any slot, nothing loading) keeps
// its own error + help rendering, and bundle mode renders its
// base-slot error in the entry list, so neither shows here.
@Composable
private fun PackCollectVerdict(state: PackUiState) {
    if (state.bundle != null) return
    val anyPart = state.baseSlot.part != null ||
        state.updateSlot.part != null ||
        state.dlcSlots.any { it.part != null }
    val anyLoading = state.baseSlot.loading || state.updateSlot.loading ||
        state.dlcSlots.any { it.loading }
    if (!anyPart && !anyLoading) return
    val match = state.matchOutcome()
    val refusal = (match as? MatchOutcome.Refused)?.refusal
    val hasOptional = state.updateSlot.part != null ||
        state.dlcSlots.any { it.part != null }
    val hasSlotError = state.baseSlot.error != null ||
        state.updateSlot.error != null ||
        state.dlcSlots.any { it.error != null }
    // The refusal's one-line reason, logged the moment this
    // refusal first reads (the effect's key is the wording, so
    // recompositions and unrelated state ticks do not repeat
    // it; appendPackLogLine drops a repeat of the last line).
    val refusalText = refusal?.let { refusalMessage(it) }
    LaunchedEffect(refusalText) {
        if (refusalText != null) state.appendPackLogLine(refusalText)
    }
    when (
        bundleVerdict(match, hasOptional, hasSlotError, anyPart, anyLoading)
    ) {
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
        // The .wua unpack list: one row per title (name from
        // meta.xml, kind, title ID, version, size), all checked;
        // each checked title unpacks into its own .wua.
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
        // Lazy rows: a foreign bundle can hold thousands of
        // entries (Q9 lists them all), so only the visible rows
        // compose. Header rows are ordinary items and the card's
        // scroll is this list's (PackControlsCard, scrollable =
        // false in bundle mode). A re-pick landing here writes
        // loading/error on the base slot while the old bundle
        // stays up: the bundle tile itself carries the loading
        // bar (no second tile), and the old entries stay hidden
        // until the new list is ready, so a stale list never
        // reads as the loading bundle's contents.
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
                    // No icon for a bundle: don't reserve the
                    // empty 48dp slot (the name would wrap
                    // indented beside a blank gap).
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

    // Nothing picked anywhere yet: the one chooser and the help,
    // as before. It accepts a base game, an update, a DLC or a
    // bundle (installPart sorts the part), so any part can be
    // picked first; from the first landing on, the three slot
    // sections below render in Base game / Update / DLC order.
    val basePart = state.baseSlot.part
    val anyPart = basePart != null || state.updateSlot.part != null ||
        state.dlcSlots.any { it.part != null }
    val anyLoading = state.baseSlot.loading || state.updateSlot.loading ||
        state.dlcSlots.any { it.loading }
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
                // The accepted-formats lines are bullets: hanging
                // indent, as on the Decrypt tab's pop-up.
                hangingIndent = true,
            )
        }
        return
    }

    // Collect: base tile, update, DLCs, always in that order,
    // whatever order the parts were picked in, with the one
    // choose button below the tiles naming what can still be
    // added (chooseKinds: the missing kinds, DLC always). Its
    // origin slot is the first missing kind (the trailing DLC
    // selector once base and update are in), and every pick
    // sorts into its own slot from there (installPart). The
    // match verdict renders in the controls card's footer
    // (PackCollectVerdict), pinned at the bottom of the block
    // below the button.
    // A part landing scrolls the stack to its end, so the tile
    // just picked (and the choose buttons under it) is in view
    // instead of below the card's fold; the signature changes
    // only when a part appears, so reading back up the stack
    // afterwards is never fought.
    val landedSignature = buildList {
        if (basePart != null) add("base")
        if (state.updateSlot.part != null) add("update")
        state.dlcSlots.filter { it.part != null }.forEach { add("dlc${it.id}") }
    }.joinToString(",")
    LaunchedEffect(landedSignature) {
        if (landedSignature.isNotEmpty()) {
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
    // A slot error suppresses the collect verdict (hasSlotError),
    // so it renders where it suppresses it -- collect mode has no
    // other place a slot error is shown.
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
                    // The DLC-only label names the file kind:
                    // .cia for a 3DS selection, unadorned in Wii U
                    // mode, where the slot takes Wii U parts and
                    // the folder button below says how else to add.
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
        enabled = !inputSwitchDisabled && !anyLoading,
        onClick = { launchFolderPick(chooseSlot.id) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.pack_choose_wiiu_folder))
    }
}

// The picked part's tile: the shared PreviewCard with the title
// rules GamePreviewCard uses (never the TID repeated under
// itself), the encrypted badge, and the already-decrypted badge.
@Composable
private fun PackPartTile(
    part: PackPartInfo,
    clearEnabled: Boolean,
    onClear: () -> Unit,
) {
    // No remember: the call sites pass a fresh clear lambda on
    // every recomposition, so a remembered ClearAction keyed on
    // it could never hit (and would freeze clearEnabled).
    val clear = ClearAction(onClick = onClear, enabled = clearEnabled)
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
        clear = clear,
    )
}

// Azahar's main-ROM selection, mirrored exactly for display:
// GetFileList stops at its first 50 listed entries
// (tar_file.cpp MAX_FILES) and NCCHContainer::Load picks the
// first of those whose name -- case-sensitively -- ends in a
// main-ROM extension, then stops trying (ncch_container.cpp).
// Our lister lists the same entries widened past 50, so the
// first 50 here are Azahar's list in the same order.
internal fun azaharMainIndex(entries: List<BundleEntry>): Int {
    val extensions = listOf(".3ds", ".app", ".cci", ".cxi", ".zcci", ".zcxi")
    return entries.take(50).indexOfFirst { entry ->
        extensions.any { entry.name.endsWith(it) }
    }
}

// One entry row's subtitle parts: kind, version, title ID and
// size. The title ID is dropped when the entry name already
// carries it (the writer names entries "<TID> - <game>.<ext>"):
// repeating it pushed the row's other text -- badge included --
// off the edge.
internal fun packEntrySubtitleParts(entry: BundleEntry): List<String> = buildList {
    if (entry.kind != TitleKind.Unknown) add(entry.kind.display)
    entry.version.takeIf { it.isNotBlank() && it != "0" }
        ?.let { add("v$it") }
    entry.titleId.takeIf { it.isNotBlank() }?.let { tid ->
        val upper = upperTitleId(tid)
        if (!entry.name.contains(upper, ignoreCase = true)) add(upper)
    }
    if (entry.size >= 0) add(formatBytes(entry.size))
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
            // The stem wraps to two lines in its weighted share
            // while the extension stays pinned beside it, so the
            // name's distinguishing tail (the part after the game
            // name) stays readable and the extension is always
            // visible however long the game name runs.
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
            // The main-game badge gets its own short line, so it
            // is always fully visible instead of truncating at
            // the tail of the subtitle.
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

// The match verdict line for a refusal: the DESIGN §4.5 wording,
// title IDs uppercased, kind names from the refused part's
// sniffed TitleKind carried in the Refusal.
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
        RefusalKind.SecondUpdate ->
            stringResource(R.string.pack_refuse_second_update, tid)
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

// The pack job's log panel, reading only the mirrored pack log
// lines: a leaf, so log ticks recompose it without touching the
// controls beside it. Outcome lines for anything no service log
// line covers are appended to this log itself (see
// appendPackLogLine), never shown over it -- there is no status
// line above the panel, so its top edge sits in the same place
// in every state (running, done, cancelled, failed).
@Composable
private fun PackLogPanel(state: PackUiState, modifier: Modifier = Modifier) {
    LogPanel(
        lines = state.packLogLines,
        listState = state.packListState,
        following = state.packLogFollowing,
        modifier = modifier,
    )
}

// The bottom bar's start label for the current selection,
// before any job runs or finishes: a bundle still listing, a
// bundle (3DS .bcci or Wii U .wua alike) ready to unpack, parts
// picked but no base yet, nothing picked, or a collect ready
// to pack. Factored out of PackActionBar so the .wua unpack
// branch -- twin of the 3DS bundle branch -- is unit-tested.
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

// The Pack bottom bar: the running pill, the finished job's
// terminal pill (until the next slot change), else the start
// button for the current mode -- PackActionBar modelled on
// JobActionBar, with Pack never starting from a refused match.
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
    val anyLoading = state.baseSlot.loading || state.updateSlot.loading ||
        state.dlcSlots.any { it.loading }
    val match = state.matchOutcome()
    val canPack = !inputSwitchDisabled && serviceBound && !anyLoading &&
        !state.checkingSpace &&
        match is MatchOutcome.Ok && state.baseSlot.part != null
    // Unpack gates on loading like Pack: while a replacement
    // bundle lists, its Unpack must not start a job the landing
    // bundle would then mirror over (the bundle tile carries the
    // loading bar and the bar below says so; the old entries are
    // hidden until the new list is ready).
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
                is DecryptResult.Cancelled -> ProgressPillState(
                    fill = 1f,
                    fillColor = scheme.onSurfaceVariant,
                    // A cancelled unpack keeps its finished files
                    // (Q7): the pill says so with the count the
                    // mirror took from the log's kept lines.
                    label = if (state.lastPackMode == PackJobMode.Unpack &&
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
        // A bundle still listing: the tile carries the bar, the
        // bottom bar carries the wording (no extra row anywhere).
        // A picked .wua bundle reads the same branches as a 3DS
        // bundle (packPillKind): its titles checked, the Unpack
        // pill starts the Wii U unpack job (canUnpack above);
        // none checked leaves the pill disabled, with the
        // select-at-least-one line in the list saying so.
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
        // Parts picked but no base game yet: the verdict spot
        // stays empty, this bar says what is missing.
        pillKind == PackPillKind.NeedBase ->
            ProgressPillState(
                fill = 0f,
                fillColor = scheme.primary,
                label = stringResource(R.string.pack_need_base_hint),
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

// Mirror a pack job into PackUiState (the ServiceMirror twin):
// collect packState + the shared BatchLog by cursor, adopt a
// Running job always, and mirror a held Done/Cancelled only for
// a job this state launched or adopted while running -- a
// finished job must not resurrect onto a fresh pick. The log
// catch-up is gated tighter still (mayCatchUpPackLog): only a
// log seen under this tab's Running state, or that very instance
// again for the final Done catch-up, so a held pack terminal
// never adopts a Decrypt job's log (the service's one BatchLog
// is replaced per job). Also mirrors the Decrypt job's running
// flag, disabling this tab's inputs while a decrypt runs.
internal fun mayCatchUpPackLog(
    ps: PackState?,
    jobLog: BatchLog?,
    mirroredPackLog: BatchLog?,
): Boolean {
    if (jobLog == null) return false
    return ps is PackState.Running || jobLog === mirroredPackLog
}
@Composable
private fun PackMirror(service: DecryptionService?, state: PackUiState) {
    val ctx = LocalContext.current
    val ps = service?.packState?.collectAsState()?.value
    val bs = service?.state?.collectAsState()?.value
    val jobLog = service?.batchLog?.collectAsState()?.value
    val logVersion = jobLog?.version?.collectAsState()?.value ?: 0
    LaunchedEffect(bs) {
        state.decryptRunning = bs is BatchState.Running
    }
    LaunchedEffect(ps, jobLog, logVersion) {
        // Settled = this pass replayed a bound service's pack
        // state (ps non-null): the incoming-delivery effect
        // waits for it before consuming against this state (see
        // PackScreen), exactly as the Decrypt mirror settles.
        state.serviceMirrorSettled = ps != null
        if (mayCatchUpPackLog(ps, jobLog, state.mirroredPackLog)) {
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
                state.lastPackResult = ps.result
                state.lastPackMode = ps.mode
                state.lastUnpackedCount = ps.unpackedCount
                // No status wording is mirrored here: the service
                // already logged the outcome's summary lines into
                // the BatchLog caught up above, and the bottom
                // bar pill reads its own label from the result.
                state.packStatus = ""
            }
            is PackState.Cancelled -> {
                if (!state.packLaunched) return@LaunchedEffect
                state.packRunning = false
                state.packStopping = false
                state.lastPackResult = DecryptResult.Cancelled
                state.lastPackMode = ps.mode
                // Q7: a cancelled unpack keeps its finished
                // files, one "kept:" log line each (the same
                // lines in the panel below); count them here so
                // the pill says they were kept, not only
                // "Cancelled". The log already carries the
                // cancelled line itself.
                val keptCount = if (ps.mode == PackJobMode.Unpack) {
                    state.packLogLines.count { it.startsWith("kept: ") }
                } else {
                    0
                }
                state.lastUnpackedCount = keptCount
                state.packStatus = ""
            }
            PackState.Idle, null -> {
                state.packRunning = false
                state.packStopping = false
            }
        }
    }
}
