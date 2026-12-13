// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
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
import io.github.cia3ds.service.PackPartRequest
import io.github.cia3ds.service.PackPlatform
import io.github.cia3ds.service.PackState
import io.github.cia3ds.service.UnpackEntryRequest
import io.github.cia3ds.service.packSpaceCharges
import io.github.cia3ds.service.saturatingAdd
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
import io.github.cia3ds.util.panelLine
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
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.matchParts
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

// The Pack tab's state: a base slot, one update slot, any number
// of DLC slots, or a picked bundle to unpack -- never the Decrypt
// tab's input model, so it lives in its own ViewModel beside
// DecryptUiState and survives tab switches and rotation the same
// way. The platform follows the base pick (3DS today, set when a
// base or a bundle lands); slot and unpack-row models stay
// platform-neutral (name, kind, title ID, version, size, checked)
// so a later platform's base slot can set it without reshaping
// them, and no other platform packs yet.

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

// A low-space warning's charge snapshot: the built request is
// kept whole, so Continue starts exactly what was charged.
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
    data class Refused(val message: String) : PickOutcome
}

class PackUiState(application: Application) : AndroidViewModel(application) {
    private val appContext: Context
        get() = getApplication<Application>()

    // The platform the current base pick targets; null until a
    // base (or a bundle) lands, cleared with them.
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

    // The installed VIEW bundle delivery's persistable-grant
    // release (IncomingFile.releaseGrant), kept while the bundle
    // it installed lives here: the grant is the only access a
    // restored delivery's later opens have, so it runs when the
    // bundle ends (cleared, or superseded by a landed part) --
    // never at consume time. Null for picker bundles (the
    // picker's session grant covers them).
    private var incomingGrantRelease: (() -> Unit)? = null

    private fun releaseIncomingGrant() {
        val release = incomingGrantRelease
        incomingGrantRelease = null
        release?.invoke()
    }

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

    // Bumped when a slot pick job ends (resolvePicks' finally):
    // the anyLoading getter below reads it so a spared job's end
    // re-reads the gates even though its own slot may no longer
    // be composed to trigger them.
    private var slotJobsVersion by mutableStateOf(0)

    // True while any slot pick still resolves: the slots' own
    // loading flags, plus every still-active slot job. The jobs
    // matter for the spared case resetSlot keeps loading set on
    // a slot object a supersede then drops from dlcSlots
    // (installBundle, a base replacement): the flag leaves every
    // composed list with the object, so the gates would read
    // idle while the spared loop still resolves and lands.
    val anyLoading: Boolean
        get() {
            slotJobsVersion
            return baseSlot.loading || updateSlot.loading ||
                dlcSlots.any { it.loading } ||
                slotJobs.values.any { it.isActive }
        }

    // The never-cancelled scope the take-back cleanups run on
    // (deleteOutputAsync, closePartSession): both owe a picker-
    // created output / a staged session back even when this
    // ViewModel is cleared in the queued window, which cancels
    // viewModelScope -- a cleanup launched there is born
    // cancelled and its NonCancellable body never starts. Nothing
    // cancels this scope; each cleanup runs to completion and the
    // scope is dropped with the ViewModel (MainActivity's
    // cleanupScope rule).
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
    // Why the mirrored job was cancelled (user stop vs the
    // Android 15 foreground-time limit), from PackState.Cancelled:
    // the finished pill reads it instead of always claiming the
    // user cancelled. Cleared with the terminal mirror and on Done.
    var packCancelReason by mutableStateOf<CancelReason?>(null)
    var lastPackMode by mutableStateOf<PackJobMode?>(null)
    var lastUnpackedCount by mutableStateOf(0)

    // The pack log mirror: session header, then the current/last
    // pack job's BatchLog pulled by cursor (catchUpPackLog).
    val packLogLines = mutableStateListOf<String>().apply { addAll(SessionInfo.header()) }
    var mirroredPackLog: BatchLog? = null
    var packLogSeen = 0
    // The store's eviction count at the last catch-up (the
    // Decrypt mirror's twin, see BatchLog.CursorRead): a change
    // means the store replaced lines this mirror still holds.
    var packLogEvicted = 0
    val packListState = LazyListState()
    val packLogFollowing = mutableStateOf(true)

    // The matcher refusal wording the collect verdict last
    // logged (null when no refusal stands): the verdict is
    // derived state recomputed on every composition, and this
    // tab's composition is disposed on every tab switch while
    // this ViewModel survives, so the verdict effect's key alone
    // re-logs the same refusal on every return. Holding the last
    // logged wording here (the Decrypt mirror's
    // singleOutcomeLoggedFor rule) logs it once per continuous
    // refusal instead, until the verdict reads null, a
    // different refusal stands, or a bundle is picked
    // (installBundle, where the verdict footer is unmounted).
    var loggedRefusalText: String? = null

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

    fun matchOutcome(): MatchOutcome = matchParts(
        baseSlot.part?.toMatchPart(),
        updateSlot.part?.toMatchPart(),
        dlcSlots.mapNotNull { it.part?.toMatchPart() },
    )

    private fun slotById(id: Int): PackSlotState? =
        listOf(baseSlot, updateSlot).plus(dlcSlots).firstOrNull { it.id == id }

    // Where a refused pick's reason is written: the origin slot
    // while it is still rendered, exactly the test the DLC
    // landing resolves its slot by (installPart). A base
    // replacement earlier in the same batch clears dlcSlots
    // while sparing the resolving job, so its origin DLC slot
    // is orphaned -- no screen renders its error and the
    // verdict's hasSlotError scan never sees it, reading Valid
    // over a refusal. An orphaned origin attaches to the
    // trailing (empty) DLC selector, or the base slot when
    // there is none; in bundle mode only the base slot's error
    // renders, so every refusal lands there.
    private fun refusalErrorSlot(slot: PackSlotState): PackSlotState {
        if (bundle != null) return baseSlot
        if (slot === baseSlot || slot === updateSlot || slot in dlcSlots) {
            return slot
        }
        return dlcSlots.lastOrNull() ?: baseSlot
    }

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
        packLogEvicted = 0
        packLogFollowing.value = true
    }

    fun catchUpPackLog(log: BatchLog) {
        val sizeBefore = packLogLines.size
        if (mirroredPackLog !== log) {
            mirroredPackLog = log
            packLogLines.clear()
            packLogSeen = 0
            packLogEvicted = 0
            clearTerminalMirror()
        }
        // One synchronized cursor read (the batch mirror's
        // protocol): the slice plus the new cursor come back
        // from the same moment, and a resync replaces the
        // mirror whole. The BatchLog's own header rides the
        // read, so the cleared mirror regains it here. An
        // eviction behind the cursor (the Decrypt twin's case)
        // also replaces the mirror whole, or the evicted lines
        // would outlive the store's bound in this mirror.
        val read = log.readFrom(packLogSeen)
        if (!read.resynced && packLogSeen != 0 &&
            read.evictedBodies != packLogEvicted
        ) {
            val whole = log.readFrom(0)
            packLogLines.clear()
            packLogLines.addAll(whole.lines)
            packLogSeen = whole.cursor
            packLogEvicted = whole.evictedBodies
        } else {
            if (read.resynced) packLogLines.clear()
            if (read.lines.isNotEmpty()) packLogLines.addAll(read.lines)
            packLogSeen = read.cursor
            packLogEvicted = read.evictedBodies
        }
        if (packLogLines.size < sizeBefore) packLogFollowing.value = true
    }

    // Append one user-facing outcome line to the pack log the
    // user is looking at, at the moment it happens: a refusal no
    // service log line covers (the service could not start this
    // job). There is no separate status line over the panel: this
    // log is the one place such a message shows, and a job
    // outcome additionally stays in the bottom bar as before.
    // Every line also reaches the saved log
    // (LogStream.appendUiLine), so Save/Copy contain what the
    // panel showed even when no job ever started -- and a repeat
    // of the last line appends again (a second identical refusal
    // is a real second line), exactly like the Decrypt twin's
    // appendLogLine: never dedupe by text.
    fun appendPackLogLine(line: String) {
        // Escaped at this choke point, like the Decrypt twin's
        // appendLogLine: a name carrying CR/LF must not forge extra
        // visual panel lines (see the shared util.panelLine).
        val safeLine = panelLine(line)
        packLogLines += safeLine
        LogStream.appendUiLine(appContext, safeLine)
    }

    // Log the collect verdict's matcher refusal once per
    // continuous refusal (see loggedRefusalText): a null or
    // different wording ends the episode, so the same refusal
    // arising again after an intervening valid or empty state
    // logs again, while composition re-entry (a tab switch or a
    // rotation) with the refusal still standing does not. The
    // occurrence-site refusals above keep appendPackLogLine's
    // never-dedupe rule; only this derived verdict is guarded.
    fun logRefusalOnce(refusalText: String?) {
        if (refusalText == loggedRefusalText) return
        loggedRefusalText = refusalText
        if (refusalText != null) appendPackLogLine(refusalText)
    }

    // The picker already created this output; a superseded or
    // refused start takes it back on IO (a provider delete is a
    // binder call, never main-thread work in a picker callback),
    // under NonCancellable so clearing this ViewModel in the
    // queued window cannot strand it, with the outcome logged
    // rather than discarded (a refused delete strands the empty
    // output the same way a thrown one does). Suspends: callers
    // already inside a coroutine (the space check's finally)
    // run it inline, because launching into viewModelScope from
    // a coroutine that ViewModel clearing just cancelled would
    // be born cancelled and never enter the NonCancellable. The
    // launched form below runs on cleanupScope instead, for the
    // same born-cancelled reason: a ViewModel cleared before the
    // launch runs strands the empty output.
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

    // A pick temp's checked delete (deleteOutput's rule for cache
    // files): a refused delete strands up to a whole staged copy
    // of cache silently otherwise, so the outcome is logged. A
    // file that never came to exist (its staging refused before
    // creating it) is neither deleted nor logged.
    private fun deleteTempChecked(file: File) {
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        if (!deleted && file.exists()) {
            Log.e(TAG, "could not delete pack pick temp ${file.name}")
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

    // A pending start/warning holds a picker-created output no
    // job will write once this state is cleared (the activity
    // finishing while unbound): take both back here, on
    // cleanupScope like every other drop above, or the empty
    // outputs strand in user storage.
    override fun onCleared() {
        // The installed VIEW bundle's grant share too (as in
        // the drops above): no bundle end will run it once this
        // state is cleared, but a job running from the bundle
        // still opens its uri per part -- deferred to its settle
        // (releaseTransferredGrant).
        val release = incomingGrantRelease
        incomingGrantRelease = null
        if (release != null) DecryptionService.releaseTransferredGrant(release)
        dropPendingStart()
        dropPendingLowSpace()
        super.onCleared()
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
    // On cleanupScope, not viewModelScope: a ViewModel cleared
    // before the launch runs would strand the staged session
    // (deleteOutputAsync's born-cancelled rule above). joinJob is
    // the slot pick this supersede just cancelled (resetSlot): it
    // settles before the close, so the close never pulls staged
    // files or ZipFiles from under a pick still unwinding -- the
    // Decrypt twin's resetForNewInput join rule.
    private fun closePartSession(part: PackPartInfo, joinJob: Job? = null) {
        val session = (part.source as? BatchSource.ArchiveEntry)?.session
            ?: return
        cleanupScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { joinJob?.join() }
                session.close()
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
        // The cancelled pick settles before its part's session
        // closes (closePartSession's join rule); a spared job is
        // still landing this supersede and owns its session.
        slot.part?.let { closePartSession(it, cancelledJob) }
        slot.part = null
        if (!sparedJob) slot.loading = false
        slot.error = null
    }

    // Cancels slot jobs keyed by a slot no screen lists any
    // more: a supersede that spared its landing job (resetSlot's
    // exceptJob) then dropped that job's origin DLC slot
    // (installBundle, a base replacement), leaving the entry
    // keyed by an unlisted id while the spared batch goes on
    // resolving and can still land over a later clear. No listed
    // slot's reset can reach such an entry, so the
    // whole-selection supersedes sweep them here, after their
    // own resets (which cancel and join-capture every listed
    // slot's job as before); exceptJob, the landing job itself,
    // keeps resolving its batch.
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
        // Rereads anyLoading (see its getter): the cancelled
        // jobs no longer count as loading.
        slotJobsVersion += 1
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
        releaseIncomingGrant()
        bumpSelectionGeneration()
        // resetSlot below cancels each listed slot's job itself
        // and captures it for the join before its part session
        // closes; cancelOrphanedSlotJobs after the clear cancels
        // entries keyed by slots no longer listed (a spared
        // job's dropped origin), which no reset can reach.
        resetSlot(baseSlot)
        resetSlot(updateSlot)
        dlcSlots.toList().forEach { resetSlot(it) }
        dlcSlots.clear()
        cancelOrphanedSlotJobs()
        bundle = null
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
        // As in clearAllSlots: sweep jobs keyed by slots no
        // screen lists (a spared job's dropped origin), which
        // no reset can reach -- left running, one could still
        // land this cleared part when it finishes. The sweep
        // only cancels unlisted ids, so a parallel pick for a
        // still-listed slot keeps its snapshot, as above.
        cancelOrphanedSlotJobs()
        if (slot !== updateSlot) {
            // A cleared DLC leaves no gap: later DLCs keep their
            // pick order, and the trailing selector follows if
            // the cleared slot was the last filled one.
            dlcSlots.remove(slot)
            refreshEmptyDlcSlot()
        }
        clearTerminalMirror()
        packLaunched = false
    }

    fun clearBundle() {
        releaseIncomingGrant()
        bumpSelectionGeneration()
        // As in clearAllSlots: resetSlot cancels and captures
        // each listed slot's job itself, and
        // cancelOrphanedSlotJobs after the resets cancels
        // entries keyed by slots no longer listed.
        // Reset every slot as clearAllSlots does: a cancelled
        // re-pick never reaches the generation-mismatch clear
        // in resolvePick (the CancellationException rethrows
        // first), so without this the base slot's loading flag
        // sticks true and the collect-mode Choose button (which
        // requires !loading) never comes back.
        resetSlot(baseSlot)
        resetSlot(updateSlot)
        dlcSlots.toList().forEach { resetSlot(it) }
        cancelOrphanedSlotJobs()
        bundle = null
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

    fun resolvePick(
        uri: Uri,
        slotId: Int,
        knownBundle: Boolean = false,
        grantRelease: (() -> Unit)? = null,
    ) {
        resolvePicks(listOf(uri), slotId, knownBundle, grantRelease)
    }

    fun resolvePicks(
        uris: List<Uri>,
        slotId: Int,
        knownBundle: Boolean = false,
        grantRelease: (() -> Unit)? = null,
    ) {
        val slot = slotById(slotId) ?: return
        var pickGeneration = slot.generation
        slot.error = null
        slot.loading = true
        clearTerminalMirror()
        packLaunched = false
        slotJobs[slotId]?.cancel()
        var grantTransferred = false
        slotJobs[slotId] = viewModelScope.launch {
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
                        (outcome as? PickOutcome.Part)?.let {
                            closePartSession(it.info)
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
                    }
                    pickGeneration = slot.generation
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
        releaseIncomingGrant()
        dropPendingStart()
        dropPendingLowSpace()
        bumpSelectionGeneration()
        val target = classifyPartSlot(info.titleId) ?: when (slot) {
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
                platform = PackPlatform.ThreeDs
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
                updateSlot.error = null
                updateSlot.part = info
                refreshEmptyDlcSlot()
            }
            PartSlot.Dlc -> {
                val originDlc = slot.takeIf {
                    it !== baseSlot && it !== updateSlot &&
                        it in dlcSlots && it.part == null
                }
                val dlcSlot = originDlc ?: dlcSlots.firstOrNull {
                    it.part == null && !it.loading
                } ?: PackSlotState(nextSlotId++, R.string.pack_dlc_label)
                    .also { dlcSlots += it }
                bundle = null
                dlcSlot.error = null
                dlcSlot.part = info
                refreshEmptyDlcSlot()
            }
        }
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
        cancelOrphanedSlotJobs(exceptJob)
        loggedRefusalText = null
        platform = PackPlatform.ThreeDs
        bundle = picked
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

        if (name.isBundleName() || knownBundle) {
            return resolveBundleIo(uri, name, size)
        }
        val prefix = runCatchingCancellable {
            engine.isBundlePrefix(uri)
        }.getOrNull()
        if (prefix == true) return resolveBundleIo(uri, name, size)
        if (name.isArchiveName()) return resolveArchiveIo(uri, name)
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
                            inputNeedsStaging = true,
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
                deleteTempChecked(staged)
                LivePackPickTemps.unregister(staged)
            }
        }
        return PickOutcome.Part(
            packInfoFrom(
                source = BatchSource.Direct(uri),
                displayName = name,
                sizeBytes = size,
                preview = preview,
                inputNeedsStaging = inputNeedsStaging(appContext, uri),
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

    private suspend fun resolveArchiveIo(uri: Uri, archiveName: String): PickOutcome {
        val engine = Cia3ds.get(appContext)
        val session = StagedArchiveSession()
        sweepArchiveTmpDir(appContext)
        val scan = try {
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
            val entries = when (scan) {
                is ArchiveScan.Refused -> {
                    return PickOutcome.Refused(
                        archiveRefusalText(appContext, scan.reason, scan.neededBytes, scan.limitBytes),
                    )
                }
                is ArchiveScan.Entries -> scan.entries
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
                entryRawName = entry.rawName,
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
                    entryRawName = entry.rawName,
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
                        entryRawName = entry.rawName,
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
                    // Through the session: the extract registered
                    // the temp there, and dropTempFile deletes it
                    // and drops the tracking together.
                    session.dropTempFile(tmp)
                }
            } finally {
                session.dropTempFile(headTmp)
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
        // Null is listBundle's cannot-open-at-all verdict (the
        // open failure logged there), never a corrupt bundle:
        // a provider that died between the pick and this turn
        // in a batch refused the open, it did not serve a bad
        // bundle. The generic open-input wording is the same
        // one couldNotReadRefusal gives a ROM pick's cannot-open.
        val listed = engine.listBundle(uri)
            ?: return couldNotReadRefusal("cannot open input")
        if (listed.error == BUNDLE_LIST_NOT_REGULAR_ERROR) {
            return refused(R.string.pack_error_bundle_not_regular)
        }
        if (listed.error == 36) {
            // BUNDLE_TOO_MANY: past the lister's retained-entry cap.
            return refused(R.string.pack_refuse_bundle_too_many)
        }
        if (listed.error == 34) {
            // BUNDLE_IO_ERROR: the native walk could not read
            // the input (a provider dying mid-list reads the
            // same) -- an unreadable file, not a corrupt one.
            // The refusal text reaches the saved log through
            // resolvePicks; the code itself stays logcat-only,
            // as the sniff-failure reasons do.
            Log.e(TAG, "pack bundle list failed: could not read (error 34)")
            return refused(R.string.pack_refuse_unreadable)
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
        val ok = matchOutcome() as? MatchOutcome.Ok ?: return null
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
                    // service's own preflight and rechecks do. The
                    // probe set is built here (inputNeedsStaging is
                    // suspend now) and handed to packSpaceCharges as
                    // membership, as the service's preflight does.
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
                    val (cacheBytes, destBytes) = packSpaceCharges(
                        request.parts,
                        request.metadata.size,
                    ) { it in engineStagedParts }
                    resolveSpaceVolumes(appContext, outUri)
                        .checkFreeSpace(cacheBytes, destBytes)
                }
                if (selectionGeneration != checkGeneration) {
                    deleteOutput(outUri)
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
                // Inline, not deleteOutputAsync: in the
                // ViewModel-cleared case this coroutine is
                // cancelled, so a launched child in its scope
                // would never run; deleteOutput's own
                // NonCancellable context is what carries the
                // take-back through.
                if (!produced && !tookBack) {
                    deleteOutput(outUri)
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
                // Saturating sum of the entry sizes, like the
                // service's own unpack charge: a crafted bundle's
                // u64 sizes past Long.MAX_VALUE read negative as
                // signed, and a negative here charges
                // Long.MAX_VALUE so it refuses Low at this
                // preflight (after Continue the service refuses
                // the forged entry outright).
                val selectedBytes = request.unpackEntries.fold(0L) { acc, entry ->
                    saturatingAdd(
                        acc,
                        if (entry.size < 0L) Long.MAX_VALUE else entry.size,
                    )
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
        pendingStart = if (warning.request.mode == PackJobMode.Pack) {
            PackPendingStart.Pack(warning.request)
        } else {
            PackPendingStart.Unpack(warning.request)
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
                // every landed part's source with a fresh
                // session, so the next run of this selection
                // stages again instead of handing over the
                // closed session (every stage of which refuses
                // as unreadable) -- the Decrypt tab's
                // dropArchiveSession rule, per part here. A
                // refused dispatch never reaches this branch, so
                // the request's sessions stay the parts' own for
                // the retry.
                fun freshSource(source: BatchSource): BatchSource =
                    (source as? BatchSource.ArchiveEntry)
                        ?.copy(session = StagedArchiveSession()) ?: source
                listOf(baseSlot, updateSlot).plus(dlcSlots).forEach { slot ->
                    slot.part?.let { slot.part = it.copy(source = freshSource(it.source)) }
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
            BatchStart.Busy -> {
                // As on the Decrypt tab: another job already
                // owns the service (this tab's own still
                // stopping, or a decrypt job the cross-tab gate
                // let start while a start here waited off-tab),
                // so say so in this panel. A refusal is not a
                // started job: it must not land as a finished
                // Failure the action bar shows as a dead "Failed"
                // pill with no retry for this selection -- leave
                // lastPackResult null (the Decrypt Busy twins'
                // rule) so the Pack/Unpack button stays armed.
                val msg = appContext.getString(R.string.error_service_busy)
                lastPackResult = null
                packCancelReason = null
                lastPackMode = request.mode
                appendPackLogLine(
                    appContext.getString(R.string.error_could_not_start, msg),
                )
                request.output?.let { deleteOutputAsync(it) }
            }
            BatchStart.StartFailed -> {
                val msg = appContext.getString(R.string.error_service_start_failed)
                // As Busy above (and the Decrypt StartFailed twin):
                // a start refusal leaves the result null, never a
                // dead Failed pill over this selection.
                lastPackResult = null
                packCancelReason = null
                lastPackMode = request.mode
                // No service log line covers a refusal to start:
                // the wording goes into the log itself (once),
                // never over it.
                appendPackLogLine(
                    appContext.getString(R.string.error_could_not_start, msg),
                )
                request.output?.let { deleteOutputAsync(it) }
            }
        }
    }

    fun onServiceLaunchFailed(request: PackJobRequest) {
        val msg = appContext.getString(R.string.error_service_start_failed)
        // As Dispatch's StartFailed/Busy arms above: a refusal to
        // start leaves the result null, never a dead Failed pill.
        lastPackResult = null
        packCancelReason = null
        lastPackMode = request.mode
        appendPackLogLine(appContext.getString(R.string.error_could_not_start, msg))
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
    // runs (or either tab still has a start unlaunched -- this
    // tab's own space preflight or pending start included: its
    // check completing and launching mid-pick must not let the
    // pick land under the job it just started), this tab's
    // pickers and clears are disabled (the service's Busy
    // refusal is the backstop, and its branches here and on the
    // Decrypt tab log it).
    val inputSwitchDisabled = state.packRunning || state.decryptRunning ||
        state.preStartBusy || decryptPreStartBusy

    // Several files at once, like the Decrypt tab's picker: each
    // is resolved in pick order and sorted into its slot.
    val pickPart = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val slotId = state.pendingPickSlotId
        state.pendingPickSlotId = null
        // Recheck the state's live flags: a start may have
        // begun while the picker was up (this tab's own space
        // check completing into a job), and resolving now would
        // rewrite slots under it (the incoming effect's
        // recheck rule).
        val locked = state.packRunning || state.decryptRunning ||
            state.preStartBusy || decryptPreStartBusy
        if (!locked && uris.isNotEmpty() && slotId != null) {
            state.resolvePicks(uris, slotId)
        }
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
                // Identity-checked: a delivery cleared or
                // superseded since this effect read it must not
                // be spent (nor a successor consumed unseen).
                if (!consumeIncomingIfCurrent(incomingUriState, incoming)) {
                    return@LaunchedEffect
                }
                state.resolvePick(
                    uri, state.baseSlot.id, knownBundle = true,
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
        // The probe suspended: a job (either tab's) may have
        // started meanwhile, or a start on either tab may be
        // pre-launch (its space check running, its pending start
        // unconsumed). Re-read the live flags -- both tabs'
        // preStartBusy included, like the gate above -- and leave
        // the delivery pending -- this effect re-runs when the
        // job ends or the pending start clears -- instead of
        // resolving the pick over it.
        if (!state.serviceMirrorSettled || state.packRunning
            || state.decryptRunning || state.preStartBusy
            || decryptPreStartBusy) {
            return@LaunchedEffect
        }
        // An unsettled probe (null: the read failed, logged in
        // the probe) settles the delivery by dropping it, with
        // the same toast a dead restored grant gets: leaving it
        // pending without a verdict would strand it forever --
        // this effect's keys never move again, so nothing would
        // re-probe -- while forwarding it as a settled
        // non-bundle would misroute a bundle to Decrypt as one
        // on a transient provider error. Identity-checked, as
        // in the Decrypt twin: a delivery cleared or superseded
        // in the probe gap owns the slot's truth now and gets
        // no toast for a drop that was not this copy's.
        if (bundle == null) {
            if (dropIncomingIfCurrent(incomingUriState, incoming)) {
                Toast.makeText(
                    ctx, R.string.incoming_open_failed, Toast.LENGTH_LONG,
                ).show()
            }
            return@LaunchedEffect
        }
        if (!bundle) {
            // Identity-checked stamp, as in the Decrypt twin:
            // the probe suspended, and a cleared/superseded
            // slot must not take the stale copy back.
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
        state.resolvePick(
            uri, state.baseSlot.id, knownBundle = true,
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
        val bundleMode = state.bundle != null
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
                        footer = { PackCollectVerdict(state) },
                    ) {
                        PackControlsContent(
                            state = state,
                            inputSwitchDisabled = inputSwitchDisabled,
                            launchPick = ::launchPick,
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
                        footer = { PackCollectVerdict(state) },
                    ) {
                        PackControlsContent(
                            state = state,
                            inputSwitchDisabled = inputSwitchDisabled,
                            launchPick = ::launchPick,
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
                        .verticalScroll(rememberScrollState()),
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
            text = panelLine(msg),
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
// spot's text: it goes to the log once per continuous refusal,
// when it happens (the pick-time reasons at their assignment
// in resolvePicks / installPart, the matcher refusal here the
// moment the verdict first reads Invalid with it), never as a
// loose line here. The empty state (no part in any slot,
// nothing loading) keeps its own error + help rendering, and
// bundle mode renders its base-slot error in the entry list,
// so neither shows here.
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
    // The refusal's one-line reason, logged the moment this
    // refusal first reads Invalid. The effect stays registered
    // ahead of the early returns below so a refusal ending while
    // this composition lives (the slots cleared) ends the logged
    // episode in the surviving state; a bundle picked ends it
    // in installBundle instead, because bundle mode never
    // composes this footer, so the effect cannot observe that
    // transition. logRefusalOnce then suppresses the re-log a
    // tab switch or a rotation would cause when this
    // composition is recreated with the same refusal standing.
    // Recompositions and unrelated state ticks do not repeat it
    // either: the effect keys are the wording, the verdict and
    // the loading gate.
    //
    // The wording is gated on the verdict itself, not the raw
    // matcher refusal: while any pick still loads the verdict
    // reads None, and a refusal a later file in the same batch
    // supersedes (a demo base landed first, the real base next)
    // must never log -- it never read Invalid. While loading
    // the effect skips logRefusalOnce entirely instead of
    // calling it with null, which would end a standing refusal's
    // episode and re-log it unchanged after the batch; the
    // loading key re-runs the effect when the batch settles, so
    // a refusal still standing then logs (once) as before.
    val refusalText =
        if (state.bundle != null || verdict != BundleVerdict.Invalid) {
            null
        } else {
            refusal?.let { refusalMessage(it) }
        }
    LaunchedEffect(refusalText, verdict, anyLoading) {
        if (!anyLoading) {
            state.logRefusalOnce(refusalText)
        }
    }
    if (state.bundle != null) return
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
    inputSwitchDisabled: Boolean,
    launchPick: (Int) -> Unit,
) {
    var showAcceptedFormatsHelp by remember { mutableStateOf(false) }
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
    val anyLoading = state.anyLoading
    if (!anyPart && !anyLoading) {
        Button(
            enabled = !inputSwitchDisabled,
            onClick = { launchPick(state.baseSlot.id) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.pack_choose_game_or_bundle))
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
                    else -> R.string.pack_choose_dlc
                },
            ),
        )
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
            // visible however long the game name runs. panelLine
            // masks a crafted bundle name's bidi/C1 controls,
            // which would otherwise reorder the row visually.
            Row(verticalAlignment = Alignment.Top) {
                val dot = entry.name.lastIndexOf('.')
                val hasExt = dot > 0 && dot > entry.name.lastIndexOf('/')
                Text(
                    text = panelLine(if (hasExt) entry.name.substring(0, dot) else entry.name),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hasExt) {
                    Text(
                        text = panelLine(entry.name.substring(dot)),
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
    val anyLoading = state.anyLoading
    val match = state.matchOutcome()
    val canPack = !inputSwitchDisabled && serviceBound && !anyLoading &&
        !state.checkingSpace &&
        match is MatchOutcome.Ok && state.baseSlot.part != null
    // Unpack gates on loading like Pack: while a replacement
    // bundle lists, its Unpack must not start a job the landing
    // bundle would then mirror over (the bundle tile carries the
    // loading bar and the bar below says so; the old entries are
    // hidden until the new list is ready).
    val canUnpack = !inputSwitchDisabled && serviceBound && !anyLoading &&
        !state.checkingSpace &&
        bundle != null && bundle.selectedCount > 0

    val pill: ProgressPillState = when {
        state.packRunning && state.packStopping -> ProgressPillState(
            fill = state.packPercent / 100f,
            fillColor = scheme.primary,
            label = stringResource(R.string.progress_stopping),
        )
        state.packRunning -> ProgressPillState(
            fill = state.packPercent / 100f,
            fillColor = scheme.primary,
            // panelLine: the status embeds a bundle part's name,
            // as on the Decrypt tab's running pill.
            label = stringResource(
                R.string.progress_percent_status,
                state.packPercent,
                panelLine(state.packStatus),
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
                    fillColor = if (
                        state.packCancelReason == CancelReason.ForegroundTimeLimit
                    ) {
                        scheme.error
                    } else {
                        scheme.onSurfaceVariant
                    },
                    // A foreground-time-limit cancel reads as the
                    // limit, never a plain user cancel (the Decrypt
                    // twin's rule); a cancelled unpack keeps its
                    // finished files (Q7): the pill says so with the
                    // count the mirror took from the log's kept lines.
                    label = if (
                        state.packCancelReason == CancelReason.ForegroundTimeLimit
                    ) {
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
        bundle != null && state.baseSlot.loading -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.pack_loading_bundle),
            isButton = true,
            onClick = null,
        )
        bundle != null -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.pack_action_unpack),
            isButton = true,
            onClick = if (canUnpack) onUnpack else null,
        )
        // Parts picked but no base game yet: the verdict spot
        // stays empty, this bar says what is missing.
        state.baseSlot.part == null && !state.baseSlot.loading &&
            (state.updateSlot.part != null ||
                state.dlcSlots.any { it.part != null }) ->
            ProgressPillState(
                fill = 0f,
                fillColor = scheme.primary,
                label = stringResource(R.string.pack_need_base_hint),
                isButton = true,
                onClick = null,
            )
        state.baseSlot.part == null && !state.baseSlot.loading -> ProgressPillState(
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
// pack job's own log (isPackJob -- the service's one BatchLog
// is replaced per job, so a Decrypt job's log must never enter
// this panel, Running window included: a Running state can
// publish before the lazy pack job creates its tagged log,
// leaving the previous Decrypt log in the slot), seen under
// this tab's Running state, that very instance again for the
// final Done catch-up, or the log of a job this state launched
// (its Running pass may have been conflated away, or this tab
// was away while it finished). Also mirrors the Decrypt job's
// running flag, disabling this tab's inputs while a decrypt
// runs.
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
                state.packCancelReason = ps.reason
                state.lastPackResult = DecryptResult.Cancelled
                state.lastPackMode = ps.mode
                // Q7: a cancelled unpack keeps its finished
                // files; the count rides the terminal state
                // (Done's unpackedCount twin), so the pill says
                // they were kept, not only "Cancelled". The log
                // already carries the cancelled line itself.
                val keptCount = if (ps.mode == PackJobMode.Unpack) {
                    ps.unpackedCount
                } else {
                    0
                }
                state.lastUnpackedCount = keptCount
                state.packStatus = ""
            }
            PackState.Idle -> {
                state.packRunning = false
                state.packStopping = false
                // A fresh bind's Idle (a finished job's service was
                // destroyed while this tab was away): this instance
                // holds no terminal state of ours to mirror, so the
                // ownership flag ends with it, exactly as the Decrypt
                // mirror's singleJob does on BatchState.Idle. The
                // mirrored result stays for display until the next
                // pick resets it, and a job launched or adopted from
                // here sets packLaunched again.
                state.packLaunched = false
            }
            null -> {
                state.packRunning = false
                state.packStopping = false
            }
        }
    }
}
