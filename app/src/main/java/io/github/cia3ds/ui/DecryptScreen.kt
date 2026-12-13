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
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Delete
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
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
import io.github.cia3ds.util.panelLine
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
import io.github.cia3ds.util.isNdsRomName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.multiPickSplit
import io.github.cia3ds.util.readArchiveHeadBytes
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.scanSettledArchive
import io.github.cia3ds.util.settleArchiveEntryVerdictDetailed
import io.github.cia3ds.util.spaceFlagsForVerdict
import io.github.cia3ds.util.spaceChargeBytes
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

enum class InputMode { None, SingleFile, Archive, MultiPick }

// One batch candidate for the space preflight: its name, size and
// settled verdict, plus its uri for a direct file (null for an
// archive entry, whose extracted temp is a regular file: the preflight
// charges that temp as zipTemp instead of probing a staging fd).
private data class BatchSpaceCandidate(
    val name: String,
    val size: Long,
    val verdict: NdsVerdict,
    val uri: Uri?,
)

// One file a multi-pick did not take as a batch item, listed as
// skipped in the tile's file list: an archive (never expanded
// inside a multi-pick) or an unsupported name. Carries the Uri
// like every other tile: display names are not unique across
// folders, so keying (or removing) by name would collide on two
// same-named skipped files. It also carries the size the scan
// already queried for it (-1 when the provider reported none), so
// the Add files duplicate rule covers skipped tiles by name+size
// like entries.
data class MultiPickSkippedInfo(
    val uri: Uri,
    val name: String,
    val size: Long,
    val isArchive: Boolean,
)

// The current input's sniff verdict is held on DecryptUiState as
// the shared jni NdsVerdict: Unknown until a sniff has settled it,
// then Nds (with the info payload) or NotNds. Negative results are
// cached too -- a 3DS file must not be re-sniffed at every tap. A
// failed sniff never lands there (see storeNdsSniff), so the next
// tap re-sniffs instead of acting on a cached failure.

// Held in a ViewModel so the state survives activity recreation:
// the screen then re-attaches to a running service job (its
// StateFlow replays the current state on rebind) instead of
// starting from an empty screen. AndroidViewModel, not a plain
// ViewModel: its coroutines (archive/multi scans, batch prep) run for
// up to minutes in viewModelScope, and the only Context they may
// capture is the application one -- an Activity context would
// leak the dead Activity across recreation and serve its stale
// locale.
class DecryptUiState(application: Application) : AndroidViewModel(application) {
    private val appContext: Context
        get() = getApplication<Application>()
    // The never-cancelled scope the take-back cleanups run on
    // (deleteOutputAsync, deleteOutputsAsync, the staged-session
    // close in resetForNewInput): each owes a picker-created
    // output / a staged session back even when this ViewModel is
    // cleared in the queued window, which cancels viewModelScope
    // -- a cleanup launched there is born cancelled and its
    // NonCancellable body never starts. Nothing cancels this
    // scope; each cleanup runs to completion and the scope is
    // dropped with the ViewModel (the Pack twin's rule in
    // PackUiState).
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var inputMode by mutableStateOf(InputMode.None)
    // The installed VIEW delivery's persistable-grant release
    // (IncomingFile.releaseGrant), kept while the input it
    // installed lives here: the grant is the only access a
    // restored delivery's later opens (sniff retry, job reads)
    // have, so it runs when the input ends (resetForNewInput,
    // below) -- never at consume time. Null for picker inputs
    // (the picker's session grant covers them; see
    // acceptPickedUris).
    private var incomingGrantRelease: (() -> Unit)? = null
    // The uri that release belongs to: a reset that reinstalls
    // the same file (a multi-pick removed down to its survivor)
    // keeps the share only when the survivor is that file.
    private var incomingGrantUri: Uri? = null
    var singleFileUri by mutableStateOf<Uri?>(null)
    var singleFileName by mutableStateOf<String?>(null)
    // The single file's size, queried at pick time in the same IO
    // pass that reads its name (an archive entry and a multi-pick entry
    // already carry theirs): the output-pick space check charges
    // it instead of re-querying the provider in the picker callback.
    // -1 when the provider reported no size: unknown must stay
    // distinct from a measured 0, or the space charges read it as
    // a free (empty) input and no check can ever fire.
    var singleFileSize by mutableStateOf(-1L)
    var pickedArchiveUri by mutableStateOf<Uri?>(null)
    var pickedArchiveName by mutableStateOf<String?>(null)
    var archiveEntries by mutableStateOf<List<ArchiveEntryInfo>>(emptyList())
    // How many entries the settled scan dropped as unsupported
    // (see ArchiveScan.Entries.skippedEntryNames): the tile counts
    // them beside the entries kept, and the publish-time log line
    // names them -- only their count is held here, not the names
    // themselves, however many the archive held. Cleared with
    // every new input and every refused scan.
    var archiveSkippedEntryCount by mutableStateOf(0)
    var archiveScanning by mutableStateOf(false)
    // Why the last archive scan refused the whole archive (see
    // ArchiveScan.Refused): the left block's bottom shows that
    // one plain reason instead of the no-files wording a completed
    // empty scan earns. Cleared with every new input
    // (resetForNewInput) and
    // by every scan that completes with entries.
    var archiveScanRefusal by mutableStateOf<ArchiveScan.Refused?>(null)
    // Why the single-entry archive's last settle retry refused its
    // settling extraction (see archiveRefusalText), shown at the bottom
    // of the left block instead of only the generic unsettled wording.
    // Cleared with every new input and every retry that settles.
    var archiveEntryRefusalText by mutableStateOf<String?>(null)
    // The staged-archive copy the scan needed to read this archive
    // (a pipe-backed 7z), 0 when it needed none: the single/batch
    // space charges ride it on the cache side (see SpaceCheck),
    // once per job -- the service charges it when the first
    // archive item actually reaches extraction.
    var archiveStagedBytes by mutableStateOf(0L)
    // The one staged-copy session for this pick while no job has
    // taken it, owned here from its scan through batch prep's
    // settle retry: one staged copy per pick, not per phase.
    // When a started job takes it (on the archive items it is
    // handed, single or batch), this reference is dropped (see
    // dropArchiveSession): the job owns the session from then on
    // and closes it at job end, so the next use here -- a re-run
    // of the same pick -- creates a fresh session instead of
    // reusing the closed one (every stage of which refuses as
    // unreadable). A session still owned here is closed when the
    // pick is replaced/cleared (resetForNewInput). Null between
    // picks and after a hand-off.
    private var archiveSession: StagedArchiveSession? = null
    // The pick's staged session, created on first use: the scan
    // that starts a pick is its first use, and after a hand-off
    // the next use (a re-run of the same pick) creates a fresh
    // one the same way.
    internal fun archiveSessionOrCreate(): StagedArchiveSession =
        archiveSession ?: StagedArchiveSession().also { archiveSession = it }

    // Drops this pick's reference to a session a started job took
    // (on its archive items, which the service reads as the job's
    // session). The job owns that session from the hand-off and
    // closes it at job end; keeping the reference here would hand
    // the closed session to the next run of this pick. Only the
    // session the job took is dropped -- a different one owned
    // here now is left alone -- and a dispatch the service
    // refused never reaches this call, so the session stays owned
    // here for the retry.
    internal fun dropArchiveSession(session: StagedArchiveSession?) {
        if (archiveSession === session) {
            archiveSession = null
        }
    }

    // What the space preflights still owe for this pick's stage:
    // nothing while its session already holds the staged copy
    // (its bytes are already out of the cache volume's free
    // total, and the service charges it the same way), else the
    // scan-time stage size it will have to make again.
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
    // True while an Add files pick is being gathered (name+size on
    // IO) ahead of its settle scan: the scan has not started yet, so
    // multiPickScanning is still false, but no second append may
    // start either -- its gather would run against entries this
    // pick has not published yet, and its scan would then cancel
    // this pick's scan, losing these files. Cleared when the gather
    // hands over to the scan (which owns multiPickScanning from
    // then on) or drops out as all-duplicates, and with every new
    // input (resetForNewInput).
    var additionalAccepting by mutableStateOf(false)
    // True while a single-file pick is being gathered (its
    // name+size query on IO in acceptPickedUris): nothing is
    // installed yet, so the input still reads as the previous
    // one -- without this term in inputLocked the Start pill
    // would offer a start against that previous input, and the
    // gather's install would then land under the dispatched
    // job. Set synchronously at acceptPickedUris entry (like
    // additionalAccepting for appends); cleared when the gather
    // installs (resetForNewInput drops it with the old input,
    // and the install's own scan/sniff flag takes over in the
    // same synchronous turn) or settles as a rejection without
    // installing. A gather superseded by a reset or a newer
    // pick never clears it: the reset clears it, and the newer
    // pick owns it from its own entry.
    var singleAccepting by mutableStateOf(false)
    // The in-flight multi-pick settle scan, if any: a new scan (a
    // fresh pick, or more files added to the current input)
    // cancels it, so two scans never race to publish entries. A
    // scan publishes only while it is still this job (and its
    // input generation is still current), and only this job
    // clears multiPickScanning when it ends.
    private var multiPickScanJob: Job? = null
    // The in-flight Add files gather (name+size on IO ahead of its
    // settle scan), kept like the scans so a new input cancels it
    // outright instead of leaving it querying picked Uris for a
    // selection already replaced; the generation check at its
    // landing stays as backstop.
    private var additionalAcceptJob: Job? = null
    // The in-flight single-file accept (its name+size gather), kept
    // so a second pick supersedes a first pick still querying a
    // slow provider synchronously at entry (see acceptPickedUris)
    // and a new input cancels it like the scans.
    private var acceptJob: Job? = null
    // Per-file 3DS preview cache for the multi-pick tiles: a Uri
    // present here (even with a null value) has been fetched once
    // for this selection and is never re-fetched. NDS tiles need
    // no entry: their info rides on the entry verdict.
    val multiPickPreviews = mutableStateMapOf<Uri, GamePreview?>()
    val multiPickPreviewLoading = mutableStateMapOf<Uri, Boolean>()
    // The picked files whose preview fetch failed (never settled)
    // for this selection. Kept out of the cache and out of
    // loadMultiPickPreviews' pending filter, so a failed fetch is
    // not retried on every effect run; the tiles' retry message
    // clears this set and reloads (see retryFailedMultiPickPreviews).
    val multiPickPreviewFailed = mutableStateMapOf<Uri, Boolean>()
    private val multiPickPreviewSemaphore = Semaphore(3)
    // The in-flight preview fetches, by Uri, kept like the scans so
    // a new input (or a tile's removal) cancels them outright:
    // queued fetches must not keep opening discarded files (a
    // preview can even run a CDN seed lookup) while blocking the
    // new input's fetches on the semaphore. The generation and
    // entry checks at each landing stay as backstop.
    private val multiPickPreviewJobs = mutableMapOf<Uri, Job>()
    var format by mutableStateOf(OutputFormat.Cia)
    var ndsFormat by mutableStateOf(NdsOutputFormat.Nds)
    // The 3DS format the current/last job was launched with:
    // completion rendering (the format-fallback warning) reads
    // this, never the live chip above. The launched NDS format
    // needs no mirror here: completion rendering reads it
    // straight off the service's BatchState.Done, and nothing
    // reads it while a job runs.
    var requestedFormat by mutableStateOf(OutputFormat.Cia)
    var ndsVerdict by mutableStateOf<NdsVerdict>(NdsVerdict.Unknown)
    // The current single file's 3DS preview has been fetched once
    // (its result may be null -- no preview -- and is still the
    // fetched answer): startSingleSniff never re-reads the file
    // for a preview it already has. Cleared with every new input;
    // a multi-pick down to one entry seeds it from that entry's
    // cached preview instead.
    var singlePreviewFetched by mutableStateOf(false)
    private var singleSniffJob: Job? = null
    // The archive scan (and its single-entry retry): held like
    // singleSniffJob so a reset/re-pick cancels the superseded
    // scan instead of letting it stage and settle to completion
    // beside its replacement (the generation guard alone only
    // drops its result, not its work).
    private var archiveScanJob: Job? = null
    var archiveGrouped by mutableStateOf(false)
    // While this state's single job runs in the service: set at
    // launch for the immediate pill, then derived by ServiceMirror
    // fresh on every pass (never carried across one -- see there).
    var isRunning by mutableStateOf(false)
    var runningJob by mutableStateOf<Job?>(null)
    // True while this state's single-file fields should mirror a
    // job running in the foreground service (set at launch or when
    // a running job is adopted after relaunch, cleared by
    // resetRuntime and by the mirror's Idle arm -- a fresh bind
    // whose instance holds no terminal state of ours): a finished
    // job the service still holds must not resurrect onto a newly
    // picked input.
    var singleJob by mutableStateOf(false)
    // True while this state's batch view should show a batch job
    // the service holds (set at batch launch or when a held batch
    // state is adopted after relaunch, cleared by resetRuntime):
    // a finished batch the service still holds must not show on a
    // newly picked input. The batch twin of singleJob, with one
    // difference: the mirror's Idle arm does not clear it, because
    // it also carries the finished batch's display (log view and
    // summary) across the finished service's destruction.
    var batchJob by mutableStateOf(false)
    // Service-job mirrors written only by the mirror effect in
    // ServiceMirror: while a job runs, the state flow's running
    // value; after a batch finishes, its results (or its cancel),
    // so the finished batch's summary and log survive a trip to
    // Settings/About and the destruction of the finished service
    // alike, exactly like the single-job mirrors below. Cleared
    // with every new input (resetRuntime), which is also what
    // re-arms "Decrypt all" -- for a new input, never the same
    // finished one.
    var jobRunning by mutableStateOf(false)
    // True while a Pack job runs in the service (mirrored by
    // ServiceMirror from packState): Decrypt inputs are disabled
    // then exactly as during a decrypt job -- one engine job at a
    // time across both tabs, and the service refuses either start
    // while the other runs regardless.
    var packRunning by mutableStateOf(false)
    // The running pack job's whole Running payload (stopping,
    // mode, percent, status), mirrored beside packRunning exactly
    // as the Pack tab's PackMirror forwards it: while stopping
    // the pill shows "Stopping…" with no tap, the running pill
    // fills and labels itself from percent/status like the Pack
    // tab's, and the stop dialog titles a pack job for what it
    // is (creating vs unpacking), as the Pack tab's own dialog
    // does.
    var packStopping by mutableStateOf(false)
    var runningPackMode by mutableStateOf<PackJobMode?>(null)
    var packPercent by mutableStateOf(0)
    var packStatus by mutableStateOf("")
    var runningBatch by mutableStateOf<BatchState.Running?>(null)
    var finishedBatchResults by mutableStateOf<List<BatchResult>?>(null)
    var batchCancelled by mutableStateOf(false)
    // Why the mirrored job was cancelled (user stop vs the
    // Android 15 foreground-time limit), from
    // BatchState.Cancelled: the finished pill and the single
    // status/log wording read it instead of always claiming the
    // user cancelled. Cleared with the batch mirror and on Done.
    var cancelReason by mutableStateOf<CancelReason?>(null)
    // True while the output space preflight (onSingleOutputPicked /
    // onBatchOutputPicked) is running and until the PendingStart /
    // PendingSpaceWarning it produced is consumed or dismissed:
    // the start pill and the input switches stay disabled meanwhile
    // so a second tap cannot launch a second picker whose check
    // races (and overwrites) the first.
    var checkingSpace by mutableStateOf(false)
    // True once ServiceMirror has replayed the bound service's
    // first state into this state. An incoming VIEW intent must
    // not be consumed before that settles: in a fresh ViewModel
    // jobRunning/singleJob/batchJob all read false until the
    // mirror adopts a still-running job, and consuming against
    // that fresh state would install the new file over the old
    // job. Cleared whenever the mirror runs unbound.
    var serviceMirrorSettled by mutableStateOf(false)
    var percent by mutableStateOf(0)
    var lastResult by mutableStateOf<DecryptResult?>(null)
    var metadata by mutableStateOf(DecryptMetadata())
    var gamePreview by mutableStateOf<GamePreview?>(null)
    var previewLoading by mutableStateOf(false)
    // Bumped on every new input; async work snapshots it at click and
    // drops its result when the input has since changed.
    var inputGeneration by mutableStateOf(0)
    // Bumped on every user input change (every resetForNewInput --
    // a pick installing, a clear -- plus acceptAdditionalUris'
    // gather entry, whose append never resets, and every
    // multi-pick removal, whose partial case never resets
    // either): MainActivity's
    // restored-delivery probe snapshots it (and the Pack twin's
    // selectionGeneration) before its IO runs and drops its
    // survivors when it moved, so a delivery restored across a
    // recreation cannot overwrite a pick, an append or a clear
    // made while the probe ran -- none of which writes the
    // pending-delivery slot the publish checks. A plain counter,
    // not compose state: only the activity reads it, and every
    // writer runs on the main thread like PackSlotState.generation.
    var inputChangeGeneration = 0
    var preparingBatch by mutableStateOf(false)
    // The one input-lock rule: while a job (or batch prep) runs, a
    // space preflight is unconsumed, or a pick gather is still
    // collecting its files (a single pick's name+size query, or an
    // Add files gather ahead of its append scan), the input cannot
    // change. Every entry that replaces or appends to the input
    // derives its guard from this (plus its own scan/sniff window),
    // never re-lists it.
    val inputLocked: Boolean
        get() = isRunning || jobRunning || preparingBatch || checkingSpace ||
            additionalAccepting || singleAccepting || packRunning
    // True while a start this tab produced is still unlaunched:
    // batch prep running, a space preflight in flight (its
    // PendingStart/PendingSpaceWarning unconsumed keeps
    // checkingSpace set), or the PendingStart waiting for the
    // composable effect that consumes it -- which does not run
    // while this tab is off-screen, so the start can wait there
    // across a tab switch. The Pack tab's gate reads this (via
    // MainActivity) so its own start is not offered -- and then
    // refused Busy and dropped -- while this start waits; the
    // Pack twin (PackUiState.preStartBusy) gates this tab the
    // same way.
    val preStartBusy: Boolean
        get() = preparingBatch || checkingSpace || pendingStart != null
    var pendingLowSpace by mutableStateOf<PendingSpaceWarning?>(null)
    // A start the space preflight cleared (or a batch prep that
    // finished) while this coroutine could not call the
    // composition's notification launcher or the bound service
    // itself: those are only valid in the live composition, so
    // the ViewModel hands the start back as this event and the
    // composable consumes it with its current launcher and
    // service (see the pendingStart effect in DecryptScreen).
    // Cleared -- and a created single output taken back -- when
    // a new input supersedes it (resetForNewInput).
    var pendingStart by mutableStateOf<PendingStart?>(null)
    var singleFileError by mutableStateOf<String?>(null)
    val logLines = mutableStateListOf<String>().apply { addAll(SessionInfo.header()) }
    // How many of logLines below the header are mirrored service
    // lines: the panel invariant is header lines, then exactly
    // these. A count, not a copy of the lines -- the mirror
    // appends incrementally by cursor (catchUpSingleLog), so
    // there is no second list to keep in step.
    var mirroredLogSize = 0
    // Cursor state for the incremental mirrors: the BatchLog
    // instance being mirrored and how much of it has landed, per
    // view. A new instance (a new job) resets the cursor; the
    // readers below hand the cursor to BatchLog in one
    // synchronized read, which resyncs the mirror from the whole
    // log only when the cursor is out of range (the visible
    // sequence is append-only, so a valid cursor's slice never
    // shifts).
    var mirroredSingleLog: BatchLog? = null
    var singleLogSeen = 0
    // The terminal BatchState whose single-job outcome line the
    // mirror has already applied: a replayed mirror pass for the
    // same job (the same published instance) must neither add the
    // line again nor strip it through replaceLogBody. Cleared by
    // resetLog for the next job.
    var singleOutcomeLoggedFor: Any? = null
    // The batch view's mirror of the service's append-only
    // BatchLog, pulled by cursor as its version flow moves and
    // held here so it (with the finished results above) outlives
    // both this screen's composition and the service itself.
    val batchLogLines = mutableStateListOf<String>()
    var mirroredBatchLog: BatchLog? = null
    var batchLogSeen = 0
    // The store's eviction count at the last catch-up (see
    // BatchLog.CursorRead.evictedBodies): a change means the
    // store replaced lines this mirror still holds, so the
    // next catch-up replaces the mirror instead of appending.
    var batchLogEvicted = 0
    // The log panel's scroll state, held here rather than in the
    // panel's composition so the reading position survives
    // navigation away and layout switches (see LogPanel).
    val logListState = LazyListState()
    val logFollowing = mutableStateOf(true)
    // The controls card's scroll state, held here for the same
    // reason as the log's above: a composition-local one resets
    // on every Settings/About round-trip and on the portrait/
    // landscape branch switch, both of which uncompose the card.
    val controlsScrollState = ScrollState(0)
    // The portrait controls card's measured heights: the scroll
    // content's full height (recorded as it lays out inside its
    // verticalScroll column, where every non-tile row is measured
    // whole whatever the viewport shows and each tile group
    // contributes its lazy viewport's estimated-or-capped height,
    // see TileGroupList) and the pinned per-pick messages' height
    // below it. The portrait split sizes the card from them --
    // the height its content needs, capped -- instead of a fixed
    // share that can leave the last row half-cut at the fold.
    // Held here for the same reason as the scroll states above: a
    // composition-local holder resets on every Settings/About
    // round-trip, returning the first frame to the weighted share
    // and the jump that sizing was added to remove. Each height
    // is tagged with the width bucket (single-column: below
    // 600dp) it was measured at, and a value measured in the other
    // bucket is ignored until that layout re-measures: heights
    // taken at one layout's card width do not size the other's
    // card. Zero (unmeasured) keeps the weighted share.
    var controlsContentHeightPx by mutableStateOf(0)
    var controlsContentHeightSingleColumn by mutableStateOf(false)
    var pickMessagesHeightPx by mutableStateOf(0)
    var pickMessagesHeightSingleColumn by mutableStateOf(false)
    // The format rows' and the idle pick row's help-dialog
    // visibility, held here for the same reason as the scroll
    // states above: a composition-local flag dies when the 600dp
    // breakpoint switch (or a Settings/About round-trip)
    // uncomposes the controls card, closing a dialog the user is
    // reading. Cleared with every new input (resetForNewInput),
    // so a dialog left open over the old input never reappears
    // over the new one.
    var showThreeDsFormatHelp by mutableStateOf(false)
    var showNdsFormatHelp by mutableStateOf(false)
    var showAcceptedFormatsHelp by mutableStateOf(false)
    // The clear-files confirmation dialog's visibility (see
    // clearAllFiles below), held here like the help dialogs above
    // so it survives the same recompositions, and cleared with
    // every new input (resetForNewInput).
    var showClearFilesDialog by mutableStateOf(false)

    // Every cleared log starts again from the session header,
    // following the new tail.
    fun resetLog() {
        logLines.clear()
        logLines.addAll(SessionInfo.header())
        mirroredLogSize = 0
        mirroredSingleLog = null
        singleLogSeen = 0
        singleOutcomeLoggedFor = null
        logFollowing.value = true
    }

    // Drop the batch mirror (lines and finished outcome) without
    // touching the single-job fields: a new input, or a new batch
    // launch replacing the finished display.
    fun clearBatchMirror() {
        batchLogLines.clear()
        mirroredBatchLog = null
        batchLogSeen = 0
        batchLogEvicted = 0
        finishedBatchResults = null
        batchCancelled = false
        cancelReason = null
    }

    // Replace the mirrored log body under the existing header.
    // The header is stamped once per job (at launch by
    // startSingleAfterOutputPicked's resetLog, or by the initial
    // header above when a running job is adopted after relaunch),
    // so it does not churn its Started/RAM/storage lines on every
    // progress publish.
    fun replaceLogBody(lines: List<String>) {
        val headerSize = logLines.size - mirroredLogSize
        if (logLines.drop(headerSize) == lines) return
        val shrank = headerSize + lines.size < logLines.size
        while (logLines.size > headerSize) logLines.removeAt(logLines.lastIndex)
        logLines.addAll(lines)
        mirroredLogSize = lines.size
        // A shrank body leaves no position to keep: follow its end.
        if (shrank) logFollowing.value = true
    }

    // Append whatever the service's BatchLog has gained since the
    // last catch-up: only the new slice is copied, however many
    // ticks were missed while this screen was away. A different
    // BatchLog instance is a new job, replacing the old display.
    fun catchUpBatchLog(log: BatchLog) {
        val sizeBefore = batchLogLines.size
        if (mirroredBatchLog !== log) {
            mirroredBatchLog = log
            batchLogLines.clear()
            batchLogSeen = 0
            batchLogEvicted = 0
            finishedBatchResults = null
            batchCancelled = false
        }
        // One synchronized read: the cursor goes in and the slice
        // plus the new cursor come back from the same moment -- a
        // line appended mid-catch-up is in the slice or after the
        // cursor, never skipped between the two. The visible
        // sequence is append-only (a section body stops at its cap
        // instead of evicting), so a valid cursor's slice never
        // shifts and resync -- the whole log, replacing the
        // mirror -- happens only for an out-of-range cursor.
        val read = log.readFrom(batchLogSeen)
        if (!read.resynced && batchLogSeen != 0 &&
            read.evictedBodies != batchLogEvicted
        ) {
            // The store evicted a closed body this mirror already
            // holds: the slice still maps and appends cleanly,
            // but the placeholder replaced mirrored lines, so
            // appending would keep every evicted line in the
            // mirror past the store's bound. Replace the mirror
            // with the store's whole visible log instead (a
            // cursor-0 read), its cursor and eviction count
            // becoming the new catch-up point. A cursor of 0
            // needs no second read: its slice already is the
            // whole visible log, placeholders included.
            val whole = log.readFrom(0)
            batchLogLines.clear()
            batchLogLines.addAll(whole.lines)
            batchLogSeen = whole.cursor
            batchLogEvicted = whole.evictedBodies
        } else {
            if (read.resynced) batchLogLines.clear()
            if (read.lines.isNotEmpty()) batchLogLines.addAll(read.lines)
            batchLogSeen = read.cursor
            batchLogEvicted = read.evictedBodies
        }
        // A shrank mirror leaves no position to keep: follow its end.
        if (batchLogLines.size < sizeBefore) logFollowing.value = true
    }

    // The single-view twin: append the running item's body lines
    // gained since the last catch-up under the header.
    fun catchUpSingleLog(log: BatchLog) {
        if (mirroredSingleLog !== log) {
            mirroredSingleLog = log
            singleLogSeen = 0
        }
        // The batch reader's protocol for one item's body: one
        // synchronized read, resyncing the mirrored body whole
        // only for an out-of-range offset.
        val read = log.bodyFrom(0, singleLogSeen)
        if (!read.found) return
        if (read.resynced) {
            replaceLogBody(read.lines)
        } else if (read.lines.isNotEmpty()) {
            logLines.addAll(read.lines)
            mirroredLogSize += read.lines.size
        }
        singleLogSeen = read.offset
    }

    // Append one user-facing outcome line to the log the user is
    // looking at, at the moment it happens: a refusal or outcome
    // no service log line covers (a service that could not start,
    // a failed batch preparation, a finished single job's result
    // wording). There is no separate status line over the panel:
    // this log is the one place such a message shows, and a job
    // outcome additionally stays in the bottom bar as before.
    // The batch mirror when the batch view is showing and has
    // lines (its panel falls back to logLines while it is still
    // empty), else the single log under its header, counted with
    // the mirrored body so a later replaceLogBody or catch-up
    // keeps the header/body split. Every line also reaches the
    // saved log (LogStream.appendUiLine), so Save/Copy contain
    // what the panel showed even when no job ever started.
    // Callers that can replay (the single-job outcome mirror)
    // guard by job identity, never by comparing text: a second
    // identical refusal is a real second line and appends (and
    // scrolls) like the first.
    // scrollToEnd is for messages that happen before any job
    // starts (a refusal, a failed preparation): no panel tick
    // follows them, and a reader scrolled up in an earlier log
    // would never see them appended while not following, so
    // following is switched on and the panel scrolls to the new
    // last line (on return, if it is not composed just now).
    fun appendLogLine(line: String, scrollToEnd: Boolean = false) {
        // Escaped at this choke point: a picked or entry name carrying
        // CR/LF would otherwise forge extra visual panel lines (and
        // lines in the saved log), exactly as the shared
        // util.panelLine guards the service-fed lines at their
        // BatchLog store. The escaped text is also what reaches
        // the saved log, so panel and file agree.
        val safeLine = panelLine(line)
        val inBatchView = (batchJob || runningBatch?.isBatch == true) &&
            batchLogLines.isNotEmpty()
        if (inBatchView) {
            batchLogLines += safeLine
        } else {
            logLines += safeLine
            mirroredLogSize += 1
        }
        LogStream.appendUiLine(appContext, safeLine)
        if (scrollToEnd) {
            logFollowing.value = true
        }
    }

    // True when at least one file is added to the Decrypt tab: a
    // single file, a picked archive, or any multi-pick entry or
    // skipped tile. A multi-pick whose settle scan threw before
    // publishing anything counts too: its entries and skipped lists
    // are empty, but the pick is still the showing input, so the
    // clear control must stay reachable to leave it (the Add files
    // append beside it starts from those same empty lists). The
    // clear controls in the pinned bottom row (see controlsCard)
    // key on this through canClearFiles.
    val hasFilesAdded: Boolean
        get() = singleFileUri != null || pickedArchiveUri != null ||
            multiPickEntries.isNotEmpty() || multiPickSkipped.isNotEmpty() ||
            (inputMode == InputMode.MultiPick && multiPickScanFailed &&
                !multiPickScanning)

    // The pinned bottom row's one enable rule (Add files and
    // the trash icon beside it -- see
    // controlsCard in DecryptScreen): no job or input lock in
    // flight (inputLocked above; the Bundle tab's pre-start lock
    // joins it in the composition, the only place it is known)
    // and no scan or sniff for the showing input still running
    // -- a multi-pick scan, an archive scan, or a single file's
    // preview load. Every control in that row derives its
    // enable from this one predicate, so clearing or appending
    // can never race the work still settling the input.
    val inputControlsEnabled: Boolean
        get() = !inputLocked && !multiPickScanning && !archiveScanning &&
            !(inputMode == InputMode.SingleFile && previewLoading)

    // The clear controls' enable rule: files are added and the
    // bottom row's controls are enabled (above).
    val canClearFiles: Boolean
        get() = hasFilesAdded && inputControlsEnabled

    // Every uri the current input holds, for the confirm handler
    // (see dropPendingDeliveriesForUris): a delivery still pending
    // for one of these must not reinstall it after the clear.
    fun addedFileUris(): Set<Uri> = buildSet {
        singleFileUri?.let { add(it) }
        pickedArchiveUri?.let { add(it) }
        multiPickEntries.forEach { add(it.uri) }
        multiPickSkipped.forEach { add(it.uri) }
    }

    // Clear every added file back to the initial state, as on a
    // fresh launch -- no inputs, tiles, per-file status or
    // results, pending prompts or errors -- through the same
    // reset a tile's X or a replaced pick runs
    // (resetForNewInput): app-private staging copies are closed,
    // the installed VIEW delivery's grant share is released and
    // a picker-created pending output is taken back, while files
    // in user folders (inputs and decrypted outputs alike) are
    // never touched. The one difference from that reset: the log
    // stays exactly as it is, where the reset's own log handling
    // (resetLog / clearBatchMirror) would wipe it to the header.
    // The visible log lines are therefore kept verbatim across
    // the reset -- the batch view's lines when that view is
    // showing, moved under the session header the single log
    // carries (both logs start from the same SessionInfo.header()),
    // since the panel shows logLines once no batch view is active
    // -- and the mirror cursors restart with the reset, so a
    // finished job the service still holds cannot resurrect onto
    // the empty input. A no-op while clearing is disabled
    // (canClearFiles), so no caller can clear under a running job
    // or a scan/sniff still settling the input.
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

    // keepIncomingGrant: the reset's caller reinstalls the same
    // VIEW-installed file as the new input (a multi-pick removed
    // down to its VIEW file), so the installed delivery's grant
    // share must survive the reset with the input it still
    // serves; every other reset ends that input and releases it.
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
        val cancelledScanJob = archiveScanJob
        archiveScanJob?.cancel()
        archiveScanJob = null
        // The batch prep (runningJob) captured this same session
        // in startBatch and may still be extracting from it:
        // resetRuntime below cancels it, and the close below must
        // settle it too. Joining only the scan closed the session
        // under the unwinding prep, which then failed on the
        // deleted stage instead of settling as a clean cancel.
        val cancelledPrepJob = runningJob
        // The pick's staged copy ends with the pick: a replaced
        // archive's stage is deleted here, not left for the next
        // scan's sweep. A session a job took was already dropped
        // at hand-off (that job closes it at its end), so this
        // closes only a session this pick still owned (its scan
        // or prep made it, but no job started); close is
        // idempotent. The close settles the cancelled scan and
        // batch prep first and runs on IO: close() deletes staged
        // files and closes held ZipFiles under the session the
        // scan (or its retry, held in the same archiveScanJob
        // field) or the prep is still reading,
        // and file deletes must never sit on this calling thread.
        // The session reference drops synchronously below, so the
        // next pick creates a fresh one while this close runs.
        // On cleanupScope, not viewModelScope: a ViewModel cleared
        // before the launch runs would strand the staged session
        // (cleanupScope's born-cancelled rule above).
        val closingSession = archiveSession
        archiveSession = null
        if (closingSession != null) {
            cleanupScope.launch {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { cancelledScanJob?.join() }
                    runCatching { cancelledPrepJob?.join() }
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
        multiPickPreviewLoading.clear()
        multiPickPreviewFailed.clear()
        gamePreview = null
        ndsVerdict = NdsVerdict.Unknown
        previewLoading = false
        // The pending warning names this input's output Uri and
        // its available/needed numbers; a new input must not
        // inherit either. Every path that drops the input (tile X,
        // multi-pick removal) drops its error with it
        // (singleFileError, cleared below).
        // Dropping a single warning (or a pending single start)
        // also takes back the output the picker already created
        // for it: no job will ever write that empty file now.
        // A prepared batch's created outputs go the same way.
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
        // A help dialog left open over the old input must not
        // reappear over the new one.
        showThreeDsFormatHelp = false
        showNdsFormatHelp = false
        showAcceptedFormatsHelp = false
        showClearFilesDialog = false
        resetRuntime()
    }

    // This state cleared with its input still installed (the
    // activity finishing): the installed VIEW delivery's grant
    // share ends here, since no input reset will run it -- but
    // deferred while a job runs from that input, whose later
    // items still open the uri (releaseTransferredGrant).
    override fun onCleared() {
        val release = incomingGrantRelease
        incomingGrantRelease = null
        incomingGrantUri = null
        if (release != null) DecryptionService.releaseTransferredGrant(release)
        super.onCleared()
    }

    // The single writer for sniff verdicts: a settled result lands
    // exactly once per input, whichever async path ran the sniff,
    // and only while its generation is still current. A Failed
    // result is never cached and never overwrites a settled
    // verdict; while the verdict is still Unknown its reason is
    // logged (it is diagnostic detail, not shown to the user), and
    // the next tap (the retry) re-sniffs.
    fun storeNdsSniff(generation: Int, result: NdsSniffResult) {
        if (generation != inputGeneration) return
        ndsVerdict = when (result) {
            is NdsSniffResult.Nds -> NdsVerdict.Nds(result.info)
            NdsSniffResult.NotNds -> NdsVerdict.NotNds
            is NdsSniffResult.Failed -> ndsVerdict
        }
        if (result is NdsSniffResult.Failed && ndsVerdict == NdsVerdict.Unknown) {
            Log.e(TAG, "ERR: NDS sniff failed: ${result.reason}")
        }
    }

    // No name fallback: a single file's sniff runs at pick time
    // (startSingleSniff), and dispatch reuses its info when it has
    // one (sniffing authoritatively only a verdict settled by prefix).
    // The verdict rows, naming and the pick-time space check all
    // read for this input: the settled sniff when one has run
    // (reset with every new input, so it always belongs to the
    // current one), otherwise -- for a single-entry archive -- the
    // verdict the pick-time index scan stamped on that entry. A
    // single file still settling (or whose sniff failed) stays
    // Unknown here; canStart blocks on it (and on previewLoading)
    // and the UI shows detecting/failed with a retry, so no output
    // is ever named under a guessed family. The pick-time space
    // check still charges Unknown worst-case (spaceFlagsForVerdict)
    // while the service decides dispatch (on the carried info, or
    // its authoritative sniff when the verdict carries none).
    fun effectiveNdsVerdict(): NdsVerdict = when (val v = ndsVerdict) {
        NdsVerdict.Unknown -> archiveEntries.singleOrNull()?.verdict ?: NdsVerdict.Unknown
        else -> v
    }

    fun isNds(): Boolean = effectiveNdsVerdict() is NdsVerdict.Nds

    // The profile fields of a fetched preview, as the header-only
    // CiaProfile the already-decrypted decision and the batch
    // items carry: the preview already sniffed this file, so its
    // profile is handed along instead of sniffing the same uri
    // again downstream.
    private fun GamePreview.toCiaProfile(): CiaProfile = CiaProfile(
        kind = kind,
        alreadyDecrypted = alreadyDecrypted,
        isNcsd = isNcsd,
        container = container,
    )

    // The single-file already-decrypted decision on what the
    // pick-time sniff/preview already settled: an NDS verdict
    // carrying its info decides directly; a 3DS single file
    // decides from its fetched preview's profile fields. A
    // single-entry archive's 3DS entry has no preview and decides
    // nothing here -- the service's sniff decides it after the
    // extraction that sniff needs. True means starting would
    // only reproduce the input, so no output picker, space
    // charge or job runs for it at all.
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

    // Show a UI-decided skip exactly as a service-decided one
    // renders: the tertiary AlreadyDecrypted pill and the one
    // log line, with no job behind it.
    fun showAlreadyDecryptedSkip() {
        resetLog()
        appendLogLine(appContext.getString(R.string.error_already_decrypted))
        isRunning = false
        lastResult = DecryptResult.AlreadyDecrypted
        metadata = DecryptMetadata()
    }

    // A single decrypt is a one-item job handed to the foreground
    // service, like a batch: the service owns the extraction (for
    // a single archive entry), any sniff the verdict still needs, the
    // space check and the engine run, so the job keeps running -- and keeps reporting
    // progress through its notification -- while the app is in
    // the background. The fields above only mirror the service's
    // StateFlow back into the single-file display (see the mirror
    // effect in DecryptScreen); there is no second engine path.
    fun startSingleAfterOutputPicked(
        service: DecryptionService?,
        outUri: Uri,
        inputBytes: Long,
        format: OutputFormat,
        ndsFormat: NdsOutputFormat,
        ignoreLowSpace: Boolean = false,
    ) {
        // A decided already-decrypted no-op never starts a job:
        // show the skip and take back the picker's output. The
        // tap-time check keeps the picker itself from opening
        // for the common case; this guards every other entry
        // (the low-space Continue path included).
        if (singleAlreadyDecryptedNoOp()) {
            showAlreadyDecryptedSkip()
            deleteOutputAsync(outUri)
            return
        }
        // As in startBatch: the bound service is checked before
        // anything is handed to it. The start button is disabled
        // until bound (canStart); this also covers the low-space
        // Continue path, which can land here after a disconnect.
        // A refusal (no service, the foreground service cannot
        // start, or the service is busy) is not a started job: it
        // must not land as a finished Failure the start pill then
        // shows as a dead "Failed" with no retry. Leave
        // lastResult null and log the refusal, so the pill
        // stays armed for the same input.
        val boundService = service ?: run {
            Log.e(TAG, "ERR: decrypt service unavailable")
            val msg = appContext.getString(R.string.error_service_unavailable)
            lastResult = null
            appendLogLine(
                "ERR: " + appContext.getString(R.string.error_could_not_start, msg),
                scrollToEnd = true,
            )
            // The picker already created this (still empty) output;
            // no job will ever write it now.
            deleteOutputAsync(outUri)
            return
        }
        // Every return below that does not hand outUri to the
        // service takes the picker's still-empty output back: no
        // job will ever write it (the missing-input returns, like
        // the refusals above).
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
                    // The size the output-pick space check already
                    // charged for this uri (queried at pick time):
                    // reuse it instead of querying the provider again.
                    inputSizeBytes = inputBytes,
                    verdict = ndsVerdict,
                    isCia = name.isCiaName(),
                    // The fetched preview's profile when one
                    // exists: preview already sniffed this file,
                    // so the service decides the no-op from it
                    // instead of sniffing the same uri again. No
                    // preview fetched (or none settled) is
                    // NotTried, and the service sniffs once.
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
                        entryRawName = entry.rawName,
                    ),
                    output = outUri,
                    displayName = "$archiveDisplayName / $entryBase",
                    inputSizeBytes = entry.size,
                    // The entry's pick-time verdict: the service
                    // extracts the entry and reuses its info when
                    // the verdict carries one, sniffing its temp
                    // authoritatively only for a prefix-settled one.
                    verdict = entry.verdict,
                    isCia = entry.name.isCiaName(),
                    stagedArchiveBytes = archiveStagedBytes,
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
        // The service refuses while a previous job still owns it.
        // Only a Started result may set the optimistic running
        // mirror: on a refusal no state publish ever arrives to
        // correct it, so the pill would sit in a phantom Running
        // with the pickers disabled and nothing to stop.
        when (val startResult = boundService.startBatch(
            listOf(item), format, ndsFormat,
            isBatch = false,
            ignoreLowSpace = ignoreLowSpace,
        )) {
            BatchStart.Started -> {
                // The job took the pick's staged session on its
                // item and owns it from here (closing it at job
                // end): drop this pick's reference to it, so the
                // next run of this pick creates a fresh session
                // instead of reusing the closed one.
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
            BatchStart.Busy -> {
                // Another job already owns the service (this
                // tab's own still stopping, or a Pack job the
                // cross-tab gate let start while a start here
                // waited off-tab): say so in this panel, exactly
                // as a failed start does -- the service's own
                // still-stopping line lands in the running job's
                // log, not this one.
                lastResult = null
                appendLogLine(
                    "ERR: " + appContext.getString(
                        R.string.error_could_not_start,
                        appContext.getString(R.string.error_service_busy),
                    ),
                    scrollToEnd = true,
                )
                deleteOutputAsync(outUri)
            }
            BatchStart.StartFailed -> {
                lastResult = null
                appendLogLine(
                    "ERR: " + appContext.getString(
                        R.string.error_could_not_start,
                        appContext.getString(R.string.error_service_start_failed),
                    ),
                    scrollToEnd = true,
                )
                deleteOutputAsync(outUri)
            }
        }
    }

    // Delete a just-created (still empty) single output the service
    // will never write: a refusal or a missing service above. The
    // delete is a binder call, so it runs on IO, not in the picker
    // callback that reached this path. NonCancellable, like the
    // take-backs in the batch prep path: the delete is the whole
    // point of the call, so clearing this ViewModel (which cancels
    // viewModelScope) must not cancel it and leave the empty file
    // the picker created behind. The outcome is logged rather
    // than discarded (the Pack twin's rule: a refused delete
    // strands the empty output the same way a thrown one does).
    // Launched on cleanupScope, not viewModelScope: a ViewModel
    // cleared before the launch runs strands the empty output
    // the born-cancelled way (cleanupScope's rule above).
    private fun deleteOutputAsync(uri: Uri) {
        cleanupScope.launch { deleteOutputNow(uri) }
    }

    // The checked delete deleteOutputAsync launches, suspending so
    // a caller already inside a coroutine can run it inline: the
    // single-output space check's finally must use this form, not
    // the launched one -- inline, the delete completes before the
    // unwinding check returns, under NonCancellable in the check
    // coroutine itself, whatever cleared the ViewModel. Any
    // outcome other than a deleted document (a throw, a refusal,
    // or no document for the uri at all) is logged, never
    // discarded.
    private suspend fun deleteOutputNow(uri: Uri) {
        val result = withContext(NonCancellable + Dispatchers.IO) {
            runCatching { DocumentFile.fromSingleUri(appContext, uri)?.delete() }
        }
        val failure = result.exceptionOrNull()
        if (failure != null) {
            Log.e(TAG, "decrypt output delete failed for $uri", failure)
        }
        if (failure == null && result.getOrNull() != true) {
            Log.e(TAG, "decrypt output delete refused for $uri")
        }
    }

    // The batch twin of deleteOutputAsync: prep-created outputs a
    // dispatch will never own (a superseded pending start, a
    // service refusal at dispatch) are taken back on IO, under
    // NonCancellable for the same reason, launched on
    // cleanupScope for the same born-cancelled reason. The
    // grouped folder prep created for them is taken back too:
    // this launch may run unordered against the next prep, but
    // the folder delete is adoption-guarded (see
    // deleteBatchOutputs), so it lands only while these items'
    // prep is still the folder's latest adopter -- a live prep
    // that adopted the still-empty folder keeps it.
    private fun deleteOutputsAsync(items: List<BatchItem>) {
        cleanupScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                deleteBatchOutputs(appContext, items)
            }
        }
    }

    // Cancel/dismiss of the low-space dialog: the picker already
    // created this warning's single output, and no job will write
    // it now -- take it back like every other refusal path does.
    // A batch warning created nothing yet (prep has not run).
    fun dismissLowSpaceWarning() {
        val warning = pendingLowSpace
        pendingLowSpace = null
        checkingSpace = false
        if (warning is PendingSpaceWarning.Single) {
            deleteOutputAsync(warning.output)
        }
    }

    // The one way a picked or incoming delivery becomes the current
    // input: the picker/incoming callbacks only forward the Uris;
    // the name/size lookup and (for a single
    // file) the sniff run here on IO in viewModelScope, so no
    // provider work sits on the main thread, and an Activity
    // context is never captured. A single file's name split decides
    // archive vs single; two or more files become a multi-pick batch
    // (its scan does the same gather per file). Only the rejection
    // wording differs between entry points (unsupportedErrorRes).
    // An unsupported single file sets the error at the bottom of the
    // still-loaded input's block, exactly as before; a supported one
    // installs through resetForNewInput, which drops any stale error.
    // Generation-guarded: an input change while the IO gather runs
    // (the previous tile's X) drops the stale delivery. No
    // persistable grant is taken for any pick: nothing reopens
    // these Uris after the process (and with it any job) is gone,
    // so the picker's session grant covers every read here and
    // in the service job, and no finite persisted-grant quota is
    // spent on superseded inputs.
    fun acceptPickedUris(
        uris: List<Uri>,
        unsupportedErrorRes: Int,
        // A VIEW-intent delivery (another app's explicit open):
        // the other app's tap is not this app's gesture, so a
        // single supported file lands un-previewed -- no sniff,
        // no native preview parse (and no CDN seed fetch keyed by
        // a parsed title id) until the user taps the tile's retry
        // (see the Supported branch). Picker deliveries (the
        // default) preview at once, as before.
        fromViewDelivery: Boolean = false,
        // The consumed VIEW delivery's persistable-grant release
        // (IncomingFile.releaseGrant): stored on this state when
        // the delivery installs, released when that input ends
        // (resetForNewInput); a delivery that installs nothing
        // (rejected, superseded) releases it here instead. Null
        // for picker deliveries, which take no persistable grant.
        grantRelease: (() -> Unit)? = null,
    ) {
        if (uris.isEmpty()) return
        // Supersede a prior in-flight single-file accept
        // synchronously at entry, before any IO: while its query
        // runs nothing is installed yet (the input mode still
        // reads as the old input), so a second pick must win even
        // when the first pick's slow provider answers during the
        // second pick's query. Cancelling the tracked job here --
        // not bumping inputGeneration, which would strand the
        // current input's sniff with previewLoading stuck true --
        // makes the stale delivery drop itself; the generation
        // check below stays as backstop for an input change.
        acceptJob?.cancel()
        acceptJob = null
        val acceptGeneration = inputGeneration
        if (uris.size > 1) {
            // A VIEW delivery is one uri; a multi list here never
            // carries a grantRelease. Release one defensively:
            // nothing installs under it on this path.
            grantRelease?.invoke()
            resetForNewInput()
            inputMode = InputMode.MultiPick
            startMultiPickScan(uris)
            return
        }
        val uri = uris.single()
        // Lock the input synchronously at entry, like the Add
        // files gather: until this gather installs, the input
        // still reads as the previous one, and its Start must
        // not dispatch against that file (inputLocked above).
        // The superseded gather cancelled above never clears
        // the flag: its finally's identity check below keeps it,
        // and a reset clears it with the input it installs over.
        singleAccepting = true
        var gatherJob: Job? = null
        gatherJob = viewModelScope.launch {
            // Set where an install branch stores grantRelease on
            // this state (incomingGrantRelease); the finally
            // releases it on every path that stored nothing --
            // a stale delivery, a rejection -- so a consumed
            // delivery's share never strands.
            var grantTransferred = false
            try {
            val (name, size) = withContext(Dispatchers.IO) {
                // One provider query for name+size (see
                // queryPickedNameAndSize): DocumentFile.name and
                // .length() would each query the provider again.
                queryPickedNameAndSize(appContext, uri)
            }
            if (inputGeneration != acceptGeneration) return@launch
            when (classifyPickedName(name)) {
                PickFileKind.Archive -> {
                    resetForNewInput()
                    inputMode = InputMode.Archive
                    pickedArchiveUri = uri
                    pickedArchiveName = name
                    // The installed delivery's grant share lives
                    // with this input (released at its reset).
                    incomingGrantRelease = grantRelease
                    incomingGrantUri = uri
                    grantTransferred = true
                    startArchiveScan(uri, name)
                }
                PickFileKind.Supported -> {
                    resetForNewInput()
                    inputMode = InputMode.SingleFile
                    singleFileUri = uri
                    singleFileName = name
                    singleFileSize = size
                    incomingGrantRelease = grantRelease
                    incomingGrantUri = uri
                    grantTransferred = true
                    // Until the sniff below settles, the verdict is
                    // Unknown; mark it detecting now so the unsettled
                    // state never flashes as a failure for a
                    // just-picked file. A VIEW delivery installs
                    // without the sniff instead: the verdict stays
                    // Unknown with previewLoading clear, so the tile
                    // shows its retry -- the user's own tap in this
                    // app -- which runs the sniff and preview then.
                    if (!fromViewDelivery) {
                        previewLoading = true
                        startSingleSniff()
                    }
                }
                PickFileKind.Unsupported -> {
                    // An unsupported name can still be an archive
                    // under the wrong suffix (.cbr, .bin): its first
                    // bytes decide, by the same magic detectArchiveKind
                    // the archive scan uses, before it is rejected.
                    val looksArchive = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            detectArchiveKind(readArchiveHeadBytes(appContext, uri), name)
                        }.getOrNull() != null
                    }
                    if (inputGeneration != acceptGeneration) return@launch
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
                // Clear the entry lock only while this gather
                // still owns it: an install's reset (or a newer
                // pick's entry) owns the flag now -- clearing it
                // here would unlock under them.
                if (acceptJob === gatherJob) singleAccepting = false
            }
        }
        acceptJob = gatherJob
    }

    // More files picked onto the current input through the left
    // panel's Add files button: the picked files are appended to
    // the current single/multi-pick selection instead of replacing
    // it. Existing entries keep their settled verdicts, previews
    // and tiles -- only the new files are named and sniffed, by
    // the same multi-pick settle scan a fresh multi-pick runs. A
    // file already in the selection (the same Uri, or the same
    // display name and size -- an unknown size never matches) is
    // not added twice, including a file picked twice in one go;
    // the skipped names are said once in the log. A pick that
    // adds nothing changes nothing else. A finished job's result
    // still showing is cleared exactly as a new pick clears it
    // (resetRuntime) the moment a pick actually adds a file --
    // and only then. An archive picked here is not opened: the scan
    // lists it as skipped, exactly like an archive in a multi-pick.
    // Generation-guarded against an input change while the IO
    // gather runs, like acceptPickedUris.
    fun acceptAdditionalUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (inputMode != InputMode.SingleFile && inputMode != InputMode.MultiPick) return
        // An append cannot start while a scan (or an earlier
        // append's gather ahead of its scan) is still running:
        // starting one would cancel the running scan and its files
        // would never land, and the duplicate check below cannot
        // see files still being scanned. The Add files button is
        // disabled in both windows; this guard is the state-layer
        // counterpart (inputLocked plus both scan windows plus a
        // single file's still-running sniff), for a picker result
        // already in flight when the window opened. A fresh pick
        // still replaces the input through resetForNewInput, which
        // cancels a running scan deliberately.
        if (inputLocked || multiPickScanning ||
            (inputMode == InputMode.SingleFile && previewLoading)
        ) return
        inputChangeGeneration++
        additionalAccepting = true
        val acceptGeneration = inputGeneration
        additionalAcceptJob = viewModelScope.launch {
            // Name+size first, on IO (see acceptPickedUris): the
            // duplicate check below needs both, and no provider
            // work may sit on the picker callback.
            val picked = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    // The gather is blocking provider work with no
                    // suspension point of its own: without this
                    // check a cancelled job (resetForNewInput)
                    // would still query every remaining Uri.
                    currentCoroutineContext().ensureActive()
                    val (name, size) = queryPickedNameAndSize(appContext, uri)
                    Triple(
                        uri,
                        name ?: appContext.getString(R.string.fallback_input_name),
                        size,
                    )
                }
            }
            // A changed generation means resetForNewInput already
            // dropped this pick (and cleared additionalAccepting);
            // a newer input's own gather may own the flag now, so
            // this stale delivery must not clear it again.
            if (inputGeneration != acceptGeneration) return@launch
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
            // The gathered triples ride on to the scan below, so
            // each appended file is provider-queried once (here, for
            // the duplicate decision) and the tile names/sizes are
            // the very readings that decision was made on.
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
            // Capped like the archive skipped-names line, so a
            // huge duplicate pick cannot flood the log (or the
            // panel) with one unbounded line.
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
                // Nothing was added and no scan ran: an earlier
                // scan's failure no longer describes the showing
                // lists (the files it failed on never landed), so
                // drop its flag with this no-op -- otherwise it
                // keeps showing as scan-failed over them, and
                // resurfaces when the entries are later removed
                // down to empty.
                multiPickScanFailed = false
                additionalAccepting = false
                return@launch
            }
            // A pick that adds files clears a finished job's
            // display exactly as a new pick does, and drops any
            // stale error at the bottom of the old block. The input
            // itself is kept: entries, skipped tiles and cached previews
            // all survive (only resetForNewInput drops them).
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
            // A single file grows into a multi-pick carrying its
            // settled verdict, size and cached preview across,
            // like a multi-pick removed down to one entry does
            // the other way (afterMultiPickRemoval). Its sniff,
            // if still running, is superseded by the scan's. The
            // cached preview rides in multiPickPreviews below,
            // which startBatch reads -- the entry itself is built
            // with the default NotTried, as the scan builds them.
            if (inputMode == InputMode.SingleFile) {
                val uri = singleFileUri
                if (uri != null) {
                    singleSniffJob?.cancel()
                    singleSniffJob = null
                    multiPickEntries = listOf(
                        MultiPickEntryInfo(
                            uri,
                            singleFileName
                                ?: appContext.getString(R.string.fallback_input_name),
                            singleFileSize, ndsVerdict,
                        ),
                    )
                    if (singlePreviewFetched) {
                        multiPickPreviews[uri] = gamePreview
                    }
                    singleFileUri = null
                    singleFileName = null
                    singleFileSize = -1L
                    previewLoading = false
                }
            }
            inputMode = InputMode.MultiPick
            // The scan owns the running flag from here on:
            // startMultiPickScan sets multiPickScanning in the same
            // synchronous handover, so the button stays disabled
            // across the gather-to-scan seam. The gathered triples
            // go with it: the scan does not re-query these files.
            additionalAccepting = false
            startMultiPickScan(preGathered = fresh)
        }
    }

    // The single-file sniff + 3DS preview, in viewModelScope like
    // the archive/multi scans: launched once per install (and again on
    // the failed-sniff retry), it survives the screen leaving
    // composition and returning -- the settled verdict and preview
    // in this state are never re-derived on a tab round-trip. A
    // verdict already settled on entry (carried in from a
    // multi-pick removed down to this file) skips the sniff, and
    // a preview already fetched skips its fetch: only the missing
    // piece runs. A failed sniff caches no verdict (see
    // storeNdsSniff), so the retry re-sniffs; its preview, if one
    // was fetched, is kept. Generation-guarded like the scans.
    fun startSingleSniff() {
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
                // The tri-state result decides what settles: a
                // settled preview and a settled not-a-3DS answer
                // both mark the preview fetched, but a Failed sniff
                // must not -- marking it fetched would skip the
                // preview fetch forever for this selection, where
                // leaving it unfetched lets the retry fetch it again.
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

    // The single-output picker callback, forwarded from the
    // composable: the space preflight
    // (resolveSpaceVolumes -- StatFs, provider queries, an fd
    // open) run on IO in viewModelScope, never on main; the input
    // size is the one stored at pick time. The verdict/name/format
    // snapshot is taken at the tap, the result applied on main,
    // generation-guarded against an input change during the check.
    // A cleared check does not start the job from here: this
    // coroutine resumes after an async gap, where the
    // composition's notification launcher may be unregistered and
    // a tap-time service may be destroyed, so it hands back a
    // PendingStart.Single event for the composable to consume
    // with its current launcher and service. A stale generation
    // takes back the output the picker already created.
    fun onSingleOutputPicked(outUri: Uri) {
        // One check at a time: a second picker result while the
        // first check runs would race it (see checkingSpace).
        if (checkingSpace) {
            // Unreachable through the disabled pill; take the
            // just-created output back if it ever happens anyway.
            deleteOutputAsync(outUri)
            return
        }
        checkingSpace = true
        val pickGeneration = inputGeneration
        val inputBytes = if (inputMode == InputMode.SingleFile) {
            singleFileSize
        } else {
            archiveEntries.firstOrNull()?.size ?: -1L
        }
        val spaceName = singleFileName ?: archiveEntries.firstOrNull()?.name
            ?: appContext.getString(R.string.fallback_input_name)
        // The one display verdict (see effectiveNdsVerdict). The
        // service re-checks space on the verdict it dispatches on.
        val (spaceIsNds, spaceIsTwlCia) = spaceFlagsForVerdict(
            effectiveNdsVerdict(),
            spaceName.isCiaName(),
        )
        val fromArchive = inputMode == InputMode.Archive
        val stagedArchiveBytes = if (fromArchive) pendingArchiveStageBytes() else 0L
        val singleUri = singleFileUri
        // Snapshot both formats at the tap, like PreparedBatch
        // already did: the pending events carry them to dispatch,
        // so a chip change while the check (or the wait for a
        // bound service) runs cannot switch the job to a format
        // the preflight never charged for.
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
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
                    val (spaceCacheBytes, spaceDestBytes) = spaceChargeBytes(
                        inputBytes,
                        isNds = spaceIsNds,
                        isTwlCia = spaceIsTwlCia,
                        // An archive entry's extracted temp is charged
                        // as zipTemp; a direct file is charged for the
                        // staged copy only when its fd kind forces the
                        // native side to stage it (pipe/streaming) --
                        // and only when this charge would use it: the
                        // multiplier ignores staging for NDS/TWL (and
                        // under zipTemp), so an NDS/TWL or archive
                        // input never pays for the probe.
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
                    // Superseded while the check ran: the picker
                    // already created this output and no job will
                    // write it -- take it back inline (see
                    // deleteOutputNow: the delete completes here,
                    // before this check returns).
                    deleteOutputNow(outUri)
                    tookBack = true
                    return@launch
                }
                if (check is SpaceCheckResult.Low) {
                    Log.e(TAG, lowSpaceLogLine(inputBytes, check.needed, check.available))
                    pendingLowSpace = PendingSpaceWarning.Single(
                        outUri, inputBytes, check.available, check.needed,
                        capturedFormat, capturedNdsFormat,
                    )
                } else {
                    pendingStart = PendingStart.Single(
                        outUri, inputBytes, capturedFormat, capturedNdsFormat,
                    )
                }
                produced = true
            } finally {
                if (!produced && !tookBack) {
                    // Inline, not deleteOutputAsync's launch: the
                    // delete completes before this unwinding check
                    // returns (see deleteOutputNow).
                    deleteOutputNow(outUri)
                }
            }
        }.invokeOnCompletion {
            // Stays set while a pending start/warning from this
            // check is unconsumed (the composable clears it on
            // consumption/dismissal); cleared here only when the
            // check produced neither, or went stale (a new input's
            // resetForNewInput already cleared it -- the generation
            // guard keeps this from clearing a later check's flag).
            if (inputGeneration == pickGeneration &&
                pendingStart == null && pendingLowSpace == null
            ) {
                checkingSpace = false
            }
        }
    }

    // The batch-output tree picker callback, the batch twin of
    // onSingleOutputPicked: space preflight on IO, the
    // candidate snapshot at the tap, the verdict applied on main,
    // generation-guarded, and a cleared check handed back as a
    // PendingStart.BatchTree event for the composable (see
    // onSingleOutputPicked). One candidate list for both batch inputs:
    // an archive's entries and a multi-pick's direct files contribute
    // (name, size, settled verdict, uri) the same way; only the
    // archive charges carry the extracted-temp peak (zipTemp), and
    // only a direct file whose fd forces staging carries
    // needsStaging.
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
            InputMode.MultiPick -> multiPickEntries.map {
                BatchSpaceCandidate(it.name, it.size, it.verdict, it.uri)
            }
            else -> emptyList()
        }
        // Saturating sum (the PackJob space-charge twin): a forged
        // provider size can at most read as an enormous total in
        // the low-space log line, never wrap into a small or
        // negative one. (The space gate itself charges per-item
        // peaks below, not this total.)
        val totalBytes = spaceCandidates.fold(0L) { acc, cand ->
            try {
                Math.addExact(acc, cand.size)
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
        }
        val fromArchive = inputMode == InputMode.Archive
        val stagedArchiveBytes = if (fromArchive) pendingArchiveStageBytes() else 0L
        // Format snapshot at the tap, as in onSingleOutputPicked.
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                // Items run one at a time, so the upfront need is
                // the largest per-item peak on each volume (archive
                // temp + base peak in cache, one output at the
                // destination, on the same scanned verdicts the
                // service dispatches on; an unsettled .cia is
                // charged as DSiWare, its worst case), not a
                // multiplier of the summed sizes.
                var peakCacheBytes = 0L
                var peakDestBytes = 0L
                for (cand in spaceCandidates) {
                    // Blocking provider probes with no suspension
                    // point of their own: bail between candidates
                    // once this check is cancelled (the ViewModel
                    // cleared on Back/finish, or the input changed
                    // under it), instead of probing every remaining
                    // candidate's fd before the generation guard
                    // below can drop the result.
                    currentCoroutineContext().ensureActive()
                    // A candidate the settled verdict (and, for a
                    // multi-pick direct file, its cached tile
                    // preview) already decides is an
                    // already-decrypted no-op charges nothing:
                    // prep creates no output for it and the
                    // service will not run it.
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
                        // Probed only when this charge would use
                        // it: the multiplier ignores staging for
                        // NDS/TWL (and under zipTemp, where an
                        // archive candidate carries no uri
                        // anyway), so those candidates never pay
                        // for the probe.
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
                    capturedFormat, capturedNdsFormat,
                )
            } else {
                pendingStart = PendingStart.BatchTree(
                    template, treeUri, capturedFormat, capturedNdsFormat,
                )
            }
        }.invokeOnCompletion {
            if (inputGeneration != pickGeneration) return@invokeOnCompletion
            if (pendingStart == null && pendingLowSpace == null) {
                checkingSpace = false
            }
        }
    }

    // The pick-time archive settle scan. Runs in viewModelScope, so
    // it survives activity recreation with the rest of this state;
    // the finally clears archiveScanning only while this scan is
    // still the registered archiveScanJob, so a cancelled scan
    // cannot clear the flag a same-generation retry set -- nor
    // leave the spinner (and canStart's gate) stuck on. A refused
    // scan lands in archiveScanRefusal for the tile to report; a
    // scan that throws instead reports Unreadable the same way.
    fun startArchiveScan(uri: Uri, archiveName: String?) {
        val scanGeneration = inputGeneration
        archiveScanning = true
        val session = archiveSessionOrCreate()
        var scanJob: Job? = null
        scanJob = viewModelScope.launch {
            try {
                val scan = withContext(Dispatchers.IO) {
                    // Orphaned archive temps from a process death
                    // mid-scan/prep (a staged .stage and its entry
                    // temps nothing else deletes), swept before
                    // this scan stages afresh -- the job-start
                    // sweep alone would leave them eating cache
                    // across picks that never start a job. No job
                    // or prep is live here (the input gates), and
                    // resetForNewInput cancelled any previous scan.
                    sweepArchiveTmpDir(appContext)
                    scanSettledArchive(appContext, uri, archiveName, session)
                }
                if (inputGeneration == scanGeneration) {
                    when (scan) {
                        is ArchiveScan.Entries -> {
                            archiveEntries = scan.entries
                            archiveSkippedEntryCount = scan.skippedEntryNames.size
                            archiveStagedBytes = scan.stagedArchiveBytes
                            archiveScanRefusal = null
                            if (scan.skippedEntryNames.isNotEmpty()) {
                                // One log line naming what the
                                // settle dropped (capped, so a huge
                                // archive cannot flood the log):
                                // the tile counts the skipped files,
                                // this says which ones they were.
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

    // The pick-time multi-pick settle scan: the direct-file twin of
    // startArchiveScan. Name and size are gathered on IO alongside the
    // sniff of each supported file -- the picker callback must not
    // block the main thread on a provider query per picked file.
    // An append hands in the triples its gather already queried
    // (preGathered) and the scan does not re-query them; a fresh
    // pick passes its Uris and the scan queries them here, exactly
    // as before. The pick is split by those names, entries and
    // skipped land together (appended to any already listed, for
    // files added to an existing selection), and a failed sniff
    // leaves the entry Unknown for batch prep's retry. A size the
    // provider did not report lands as -1 (unknown), never a
    // measured-looking 0.
    fun startMultiPickScan(
        uris: List<Uri> = emptyList(),
        preGathered: List<Triple<Uri, String, Long>>? = null,
    ) {
        val scanGeneration = inputGeneration
        // A scan still running for an earlier pick (or an earlier
        // append) is superseded: cancel it so the two never race
        // to publish, and the identity checks below keep a
        // cancelled scan from clearing the new scan's running
        // flag or landing its failure.
        multiPickScanJob?.cancel()
        multiPickScanning = true
        var scanJob: Job? = null
        scanJob = viewModelScope.launch {
            try {
                val (entries, skipped) = withContext(Dispatchers.IO) {
                    // One provider query per Uri for name+size (see
                    // queryPickedNameAndSize), not one per property
                    // -- unless the gather already queried them
                    // (an append's preGathered triples).
                    val picked = preGathered ?: uris.map { uri ->
                        // Blocking provider queries, no suspension
                        // point: bail between Uris once this scan
                        // is cancelled (superseded or reset).
                        currentCoroutineContext().ensureActive()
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
                    val skippedList = picked.indices
                        .filter { it !in supportedSet }
                        .map { index ->
                            MultiPickSkippedInfo(
                                picked[index].first,
                                picked[index].second,
                                picked[index].third,
                                isArchive = index in skippedArchiveSet,
                            )
                        }
                    supported to skippedList
                }
                if (inputGeneration == scanGeneration && multiPickScanJob === scanJob) {
                    // Append onto what is already listed (a fresh
                    // pick's lists are empty, so this is the same
                    // publish): existing entries keep their
                    // settled verdicts and tiles, only the newly
                    // scanned files join them. No known-Uri filter
                    // is needed at this seam: the gather already
                    // dropped duplicates against the listed files
                    // (the single dedupe), and the identity check
                    // above lets only this, the latest scan land.
                    multiPickEntries = multiPickEntries + entries
                    multiPickSkipped = multiPickSkipped + skipped
                    // A scan that published supersedes any earlier
                    // scan's failure (the archive twin clears its
                    // refusal at its publish the same way, in
                    // startArchiveScan): without this the flag
                    // outlives the successful scan and keeps
                    // showing scan-failed over the lists it just
                    // published (and back as the empty-selection
                    // message once every entry is removed again).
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

    // Fetch the 3DS previews the multi-pick tiles show, through the
    // same Cia3ds.preview the single-file sniff uses, at most
    // three at a time. Each settled 3DS entry is fetched once per
    // selection (see multiPickPreviews); a null result is cached
    // too, so a file with no preview is not re-read on every
    // recomposition. The fetches are tracked in
    // multiPickPreviewJobs like the scans: a new input
    // (resetForNewInput) or the entry's own removal cancels them,
    // so queued fetches never open discarded files or hold the
    // semaphore ahead of the new input's fetches. A fetch landing
    // after its entry was removed, the input changed, or the same
    // Uri was removed and re-added (a second fetch now registered
    // for it) is dropped, never cached: it lands and clears its
    // loading flag only while it is still the registered job for
    // its Uri (the generation check stays as backstop).
    fun loadMultiPickPreviews() {
        if (inputMode != InputMode.MultiPick) return
        val loadGeneration = inputGeneration
        val appCtx = appContext
        val pending = multiPickEntries.filter { entry ->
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
                    // The get() construction rides the IO hop with
                    // the preview, as the single-sniff path does:
                    // on this Main-dispatched launch it would run
                    // the cold-process System.loadLibrary there
                    // (preview's own IO hop starts only once the
                    // instance exists).
                    val result = multiPickPreviewSemaphore.withPermit {
                        withContext(Dispatchers.IO) {
                            runCatchingCancellable { Cia3ds.get(appCtx).preview(entry.uri) }
                        }
                    }
                    result.exceptionOrNull()?.let {
                        Log.e(TAG, "multi-pick preview failed", it)
                    }
                    // Cached only when settled (a settled not-3DS
                    // counts, cached as null): a Failed sniff cached
                    // under the uri would read as fetched forever
                    // (the pending filter and the removal carry-over
                    // both key on the map). An unsettled fetch is
                    // marked failed instead (see
                    // multiPickPreviewFailed): the pending filter
                    // skips it, so nothing refetches it until the
                    // tiles' retry clears the mark.
                    val sniff = result.getOrNull()
                    if (sniff is PreviewSniffResult.Failed) {
                        Log.e(TAG, "multi-pick preview failed: ${sniff.reason}")
                    }
                    val settled = sniff is PreviewSniffResult.Preview ||
                        sniff is PreviewSniffResult.Not3ds
                    if (inputGeneration == loadGeneration &&
                        multiPickPreviewJobs[entry.uri] === previewJob &&
                        entry.uri !in multiPickPreviews
                    ) {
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
    }

    // Retry the multi-pick previews whose fetch never settled
    // (the tiles' retry message): clearing the failed marks
    // re-admits those files to loadMultiPickPreviews' pending
    // filter. This tap is the only caller, so a still-failing
    // fetch only re-marks its file -- no retry loop.
    fun retryFailedMultiPickPreviews() {
        if (multiPickPreviewFailed.isEmpty()) return
        multiPickPreviewFailed.clear()
        loadMultiPickPreviews()
    }

    // Remove one file from the multi-pick selection (its tile's X).
    // Removing down to a single entry with nothing skipped turns
    // the selection into the normal single-file input, carrying
    // that entry's settled verdict, size and cached preview across
    // (see afterMultiPickRemoval); removing the last file returns
    // to "Choose a file".
    fun removeMultiPickEntry(entry: MultiPickEntryInfo) {
        if (inputMode != InputMode.MultiPick) return
        val index = multiPickEntries.indexOf(entry)
        if (index < 0) return
        multiPickEntries = multiPickEntries.filterIndexed { i, _ -> i != index }
        if (multiPickEntries.none { it.uri == entry.uri }) {
            multiPickPreviews.remove(entry.uri)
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
        // Every removal changes the input selection, including
        // the partial ones the else branch below leaves otherwise
        // untouched (no reset): bump the counter MainActivity's
        // restored-delivery probe snapshots, so a survivor cannot
        // publish over the shrunk selection. The reset branches
        // bump again through resetForNewInput; the probe only
        // compares for change.
        inputChangeGeneration++
        when {
            multiPickEntries.isEmpty() && multiPickSkipped.isEmpty() -> {
                resetForNewInput()
                inputMode = InputMode.None
            }
            multiPickEntries.size == 1 && multiPickSkipped.isEmpty() -> {
                val entry = multiPickEntries.single()
                // Snapshot the settled work before the reset clears
                // the verdict and the preview caches: the survivor
                // is already known, so it must not flash back to
                // detecting, be re-sniffed or have its size
                // re-queried. startSingleSniff runs only what is
                // actually missing (nothing for a settled verdict
                // with its preview already fetched, a preview-only
                // fetch for a settled 3DS file not yet fetched, the
                // full sniff for one that never settled).
                val carriedVerdict = entry.verdict
                val previewFetched = multiPickPreviews.containsKey(entry.uri)
                val cachedPreview = multiPickPreviews[entry.uri]
                // The survivor may be the VIEW-installed file
                // itself (grown to a multi-pick by Add files):
                // its delivery's grant share stays with it
                // through this reset only then (see
                // resetForNewInput); a different survivor ends
                // the VIEW input and releases it.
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

    // Retry for a single-entry archive whose settle sniff failed (see
    // retrySniff in the composable): re-settle its one entry the
    // same way batch prep retries an unsettled entry, and land a
    // settled verdict the same way storeNdsSniff does for a sniff
    // result. A still-failed re-settle keeps the entry (and the
    // verdict) Unknown; when the settling extraction itself
    // refused, its plain refusal reason shows at the bottom of the
    // left block (archiveEntryRefusalText) instead of only the
    // generic unsettled message.
    fun retrySingleArchiveSniff() {
        val entry = archiveEntries.singleOrNull() ?: return
        val archiveUri = pickedArchiveUri ?: return
        val retryGeneration = inputGeneration
        archiveScanning = true
        archiveEntryRefusalText = null
        // Held in archiveScanJob like the scan itself: a reset
        // cancels the retry too, and a relaunch replaces it --
        // joining the replaced job first (below), so two retries
        // never settle the same entry against the session at
        // once.
        val previousJob = archiveScanJob
        archiveScanJob?.cancel()
        val session = archiveSessionOrCreate()
        var retryJob: Job? = null
        retryJob = viewModelScope.launch {
            try {
                // Join the job this retry replaced (the scan or an
                // earlier retry) before touching the session: its
                // settle may still be staging the entry, and two
                // settles copying the same pipe archive at once
                // waste a full copy and can refuse on space.
                // NonCancellable, as the session close's join: a
                // further relaunch cancels this job, and the join
                // must still land so the chain settles one at a
                // time rather than jumping ahead of a predecessor
                // whose cancelled settle is still unwinding.
                if (previousJob != null) {
                    withContext(NonCancellable) { previousJob.join() }
                }
                val settled = withContext(Dispatchers.IO) {
                    settleArchiveEntryVerdictDetailed(appContext, archiveUri, pickedArchiveName, entry, session)
                }
                if (inputGeneration != retryGeneration) return@launch
                val verdict = settled.verdict
                // The re-settle sniffed the extracted entry, so the
                // tile rebuilds from that verdict (its info when it
                // carries one) over the placeholder it held.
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
                        rawName = entry.rawName,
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
        service: DecryptionService?,
        template: String,
        treeUri: Uri,
        capturedFormatOverride: OutputFormat? = null,
        capturedNdsFormatOverride: NdsOutputFormat? = null,
        ignoreLowSpace: Boolean = false,
    ) {
        // One batch entry point for both batch inputs: an archive (its
        // entries) and a multi-pick (its direct files). Each prep
        // settles unsettled verdicts and names its outputs the same
        // way; only the item source differs.
        val archiveName = pickedArchiveName
            ?: appContext.getString(R.string.fallback_archive_name)
        val archiveSnapshot = if (inputMode == InputMode.Archive) {
            val archiveUri = pickedArchiveUri ?: return
            archiveUri to archiveEntries.toList()
        } else {
            null
        }
        val multiSnapshot = if (inputMode == InputMode.MultiPick) {
            // Hand prep the profile each tile preview already
            // settled, where one fetched: prep decides its no-op
            // from it instead of sniffing the same uri again, and
            // the settled attempt rides on to the BatchItem so the
            // service does not sniff it a third time either. An
            // entry whose preview never fetched (or settled null)
            // stays NotTried and prep sniffs it, as before.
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
        // The tap-time snapshot when the caller carries one (the
        // space preflight's pending events); the live chips for a
        // direct tree-pick start, where tap and entry coincide.
        val capturedFormat = capturedFormatOverride ?: format
        val capturedNdsFormat = capturedNdsFormatOverride ?: ndsFormat
        val capturedGrouped = archiveGrouped
        // The pick's staged session, captured for prep's settle
        // retry (prep does not close a caller session; dispatch
        // hands it to the service job on the items and drops
        // this reference when the job starts, so a re-run of
        // this pick captures a fresh session here instead of
        // the closed one the last job took). A multi-pick
        // carries no archive session, so none is created for it.
        val capturedSession = if (archiveSnapshot != null) {
            archiveSessionOrCreate()
        } else {
            archiveSession
        }
        // Check the service before preparation: prep creates
        // output files, so it must not run when there is no service
        // to hand the work to. The start button is disabled until
        // bound (canStart); this also covers the low-space Continue
        // path, which can land here after a disconnect. The check
        // is synchronous at entry; the service handed the prepared
        // items at dispatch is the composable's then-current one
        // (dispatchPreparedBatch, via the PendingStart event):
        // prep can run for minutes, across which a tap-time
        // service may be destroyed.
        if (service == null) {
            val err = "ERR: decrypt service unavailable"
            Log.e(TAG, err)
            appendLogLine(
                "ERR: " + appContext.getString(
                    R.string.error_could_not_start,
                    appContext.getString(R.string.error_service_unavailable),
                ),
                scrollToEnd = true,
            )
            return
        }
        if (preparingBatch) return
        val prepareGeneration = inputGeneration
        preparingBatch = true
        runningJob = viewModelScope.launch {
            // Entries prep's retry settles from Unknown, collected
            // on the prep thread and applied to the tiles below
            // once prep returns (their placeholder tiles rebuild
            // from the verdict prep's sniff carried).
            val prepSettled = mutableListOf<Pair<ArchiveEntryInfo, NdsVerdict>>()
            // Prep's items, hoisted so the catches below can take
            // back whatever prep created when this coroutine is
            // cancelled or fails after prep returns (the tile
            // rebuild is an IO round of its own) instead of
            // stranding the created outputs unpublished.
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
                            // The scan-time staged-copy charge this
                            // pick recorded: on a re-run the captured
                            // session is fresh (the last job took the
                            // scan's), so prep stamps this snapshot
                            // beside the session's own record.
                            stagedArchiveBytes = archiveStagedBytes,
                            onEntrySettled = { entry, verdict ->
                                prepSettled.add(entry to verdict)
                            },
                        )
                    } else {
                        buildBatchItemsForDirect(
                            ctx = appContext,
                            entries = multiSnapshot ?: emptyList(),
                            outDir = outDir,
                            format = capturedFormat,
                            ndsFormat = capturedNdsFormat,
                            template = template,
                        )
                    }
                } ?: emptyList()
                // Prep created the (empty) outputs; if it returns into
                // an already-cancelled job, or the input has since
                // changed, nothing will dispatch these items, so take
                // the files back instead of leaving them in the folder.
                // A cancellation throws into the outer catch below,
                // which takes them back the same way.
                currentCoroutineContext().ensureActive()
                if (inputGeneration != prepareGeneration) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                    return@launch
                }
                // Refresh the tiles prep's retry settled: rebuild
                // each from its settled verdict (a full-sniff NDS
                // verdict carries the banner info the placeholder
                // tile lacked), keeping the prefix only while the
                // verdict stays Unknown, as at pick settle.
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
                                rawName = current.rawName,
                            )
                        } ?: current
                    }
                }
                // The rebuild above is another IO round prep's
                // outputs sat through unpublished: re-check before
                // publishing, exactly as after prep itself. A
                // cancellation thrown here (or during the rebuild)
                // lands in the outer catch below, which takes the
                // prepared outputs back.
                currentCoroutineContext().ensureActive()
                if (inputGeneration != prepareGeneration) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                    return@launch
                }
                // Entries prep could not prepare ride along as
                // prep-failure items: the service records each
                // failed, named in its log section and counted
                // in the summary, like any other failed item.
                if (items.isEmpty()) {
                    val err = "ERR: no files could be prepared for batch output"
                    Log.e(TAG, err)
                    // The batch log panel shows the service log, which
                    // has not started yet; this log line is the
                    // visible channel for a preparation failure.
                    appendLogLine(
                        "ERR: " + appContext.getString(
                            R.string.error_could_not_start,
                            appContext.getString(R.string.error_batch_no_files_prepared),
                        ),
                        scrollToEnd = true,
                    )
                    return@launch
                }
                // Hand the prepared items back as an event instead
                // of dispatching them here: this coroutine resumes
                // after prep's async gap, where the tap-time bound
                // service may already be destroyed (the screen left
                // composition and unbound it). The composable
                // consumes the event with its current service
                // (dispatchPreparedBatch).
                pendingStart = PendingStart.PreparedBatch(
                    items, capturedFormat, capturedNdsFormat, ignoreLowSpace,
                )
            } catch (t: CancellationException) {
                // Prep's outputs were created but never published (a
                // cancel landing in prep's return or the tile
                // rebuild above): take this run's own files back
                // under NonCancellable, or the grouped folder prep
                // created is stranded in the user's output folder.
                if (items.isNotEmpty()) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                }
                if (inputGeneration == prepareGeneration) {
                    appendLogLine(appContext.getString(R.string.single_cancelled), scrollToEnd = true)
                }
                throw t
            } catch (t: Throwable) {
                // The same take-back for a failure after prep
                // returned (the tile rebuild): nothing will
                // dispatch these items once this catch has run.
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

    // Dispatch prep's items to the service. Called synchronously
    // by the composable when it consumes the PreparedBatch event,
    // so the service it hands the items to is the then-current
    // bound one -- never a tap-time instance captured across
    // prep's async gap. A refusal (the foreground service cannot
    // start, or the service declines the batch)
    // leaves the prep-created outputs owned by nobody: take them
    // back and show the error, and do not adopt the job (batchJob
    // stays with whoever launched or adopted the held state).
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
                // As at the single dispatch: the job took the
                // pick's staged session on its items and owns it
                // from here (closing it at job end), so drop this
                // pick's reference to it -- the next run of this
                // pick must create a fresh session, not reuse
                // the closed one. A multi-pick's items carry no
                // session, and dropping null is a no-op.
                dropArchiveSession(
                    items.firstNotNullOfOrNull { dispatched ->
                        (dispatched.source as? BatchSource.ArchiveEntry)?.session
                    },
                )
                requestedFormat = format
                batchJob = true
                // The new job replaces any finished batch
                // display at once, not when its first log
                // line lands.
                clearBatchMirror()
                logFollowing.value = true
            }
            BatchStart.Busy -> {
                // As at the single dispatch: another job already
                // owns the service, so say so in this panel --
                // the service's still-stopping line lands in the
                // running job's log, not this one.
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
    var showAcceptedFormatsHelp by state::showAcceptedFormatsHelp
    var requestedFormat by state::requestedFormat
    var archiveGrouped by state::archiveGrouped

    var runningJob by state::runningJob
    var metadata by state::metadata
    var gamePreview by state::gamePreview
    var previewLoading by state::previewLoading
    var preparingBatch by state::preparingBatch

    // Mirror the service job into this state (see ServiceMirror):
    // a leaf composable, so its per-tick collections recompose
    // only itself and the log/action leaves reading the mirrors --
    // never this root, and so never the input tiles below.
    ServiceMirror(service, state)

    // While the input is locked (DecryptUiState.inputLocked: a job
    // or batch prep runs, a space check runs, or an Add files gather
    // is still collecting its picks ahead of the append scan), the
    // input cannot change: the pickers are disabled on this
    // predicate, the start pill gates on the gather too (canStart),
    // and an incoming VIEW intent waits pending on it (see the
    // effect at the bottom of this composable). The Pack tab's
    // pre-start phase (packPreStartBusy, its unchecked space check
    // or unconsumed PendingStart) locks the same way, so a start
    // here cannot take the one service job out from under a pack
    // start waiting off-tab.
    val inputSwitchDisabled = state.inputLocked || packPreStartBusy

    var pendingLowSpace by state::pendingLowSpace

    // Tapping the running bottom bar asks first (see the stop
    // dialog below).
    var showStopDialog by remember { mutableStateOf(false) }

    // The measured portrait-card heights live on the state (see
    // DecryptUiState) so they survive composition leaving and the
    // 600dp branch switch, tagged with the bucket measured at.
    var controlsContentHeightPx by state::controlsContentHeightPx
    var controlsContentHeightSingleColumn by state::controlsContentHeightSingleColumn
    var pickMessagesHeightPx by state::pickMessagesHeightPx
    var pickMessagesHeightSingleColumn by state::pickMessagesHeightSingleColumn

    val isBatch = when (inputMode) {
        InputMode.Archive -> archiveEntryCount > 1
        InputMode.MultiPick -> true
        else -> false
    }

    fun resetForNewInput() = state.resetForNewInput()

    var singleFileError by state::singleFileError

    // Re-settle a single input whose sniff failed: a single file
    // re-runs its sniff in the state (startSingleSniff); a
    // single-entry archive re-sniffs its entry, the same retry batch
    // prep does per entry, and restamps the entry's verdict.
    fun retrySniff() {
        when (inputMode) {
            InputMode.SingleFile -> state.startSingleSniff()
            InputMode.Archive -> state.retrySingleArchiveSniff()
            InputMode.MultiPick, InputMode.None -> {}
        }
    }

    // OpenMultipleDocuments: one file lands in exactly the old
    // single-file flow, two or more become a multi-pick batch. The
    // callback only forwards the Uris: acceptance (name/size
    // gather, sniff) runs on IO in the state, so no provider work
    // sits on this main-thread callback.
    val pickFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        state.acceptPickedUris(uris, R.string.single_pick_rejected_other)
    }

    // The left panel's Add files button (see controlsCard): the
    // same picker, appending to the current selection instead of
    // replacing it (see acceptAdditionalUris).
    val pickAdditionalFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        state.acceptAdditionalUris(uris)
    }

    // The job notification is the only progress display while the
    // app is in the background, so ask for notification permission
    // (Android 13+) at the moment a job is about to start. The
    // result only affects whether the notification is shown; the
    // job itself runs either way.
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
        ignoreLowSpace: Boolean = false,
    ) {
        requestNotificationsIfNeeded()
        state.startSingleAfterOutputPicked(
            service, outUri, inputBytes, format, ndsFormat, ignoreLowSpace,
        )
    }

    // Only forwards the picked Uri: the space preflight runs on
    // IO in the state (see onSingleOutputPicked).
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
    ) {
        requestNotificationsIfNeeded()
        state.startBatch(
            service, outputTemplateState.value, uri, format, ndsFormat,
            ignoreLowSpace,
        )
    }

    // Only forwards the picked tree Uri: the space preflight runs
    // on IO in the state (see onBatchOutputPicked).
    val pickOutputTree = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            state.onBatchOutputPicked(outputTemplateState.value, uri)
        }
    }

    // Consume the starts the ViewModel's async checks handed back
    // (see PendingStart): this effect runs in the live
    // composition, so its notification launcher is registered and
    // `service` is the current binding. While no service is bound
    // yet the event stays pending (the key change re-runs the
    // effect when it binds) instead of dispatching into a stale
    // or missing service; a new input clears it in the state (and
    // takes back any created output) before it can be consumed.
    LaunchedEffect(state.pendingStart, service) {
        val pending = state.pendingStart ?: return@LaunchedEffect
        val boundService = service ?: return@LaunchedEffect
        state.pendingStart = null
        // The check that produced this event is consumed now: its
        // busy flag (checkingSpace, which held the pill/input
        // disabled) clears whatever the dispatch does -- a refusal
        // re-arms the pill with only a log line (see
        // startSingleAfterOutputPicked), a start takes over via
        // the job mirrors.
        state.checkingSpace = false
        when (pending) {
            is PendingStart.Single -> {
                requestNotificationsIfNeeded()
                state.startSingleAfterOutputPicked(
                    boundService, pending.output, pending.inputBytes,
                    pending.format, pending.ndsFormat, pending.ignoreLowSpace,
                )
            }
            is PendingStart.BatchTree -> {
                requestNotificationsIfNeeded()
                state.startBatch(
                    boundService, pending.template, pending.tree,
                    pending.format, pending.ndsFormat, pending.ignoreLowSpace,
                )
            }
            is PendingStart.PreparedBatch ->
                state.dispatchPreparedBatch(
                    boundService, pending.items, pending.format, pending.ndsFormat,
                    pending.ignoreLowSpace,
                )
        }
    }

    // Narrow windows (phone portrait) stack the controls above the
    // status and log so they keep their full width; wide windows
    // keep the side-by-side layout. 600dp is the compact-width
    // breakpoint: below it the two columns would squeeze each
    // other, above it they have room.
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val singleColumn = maxWidth < 600.dp
        // Captured here, where the BoxWithConstraints receiver is
        // in scope, for the portrait split below (its Column scope
        // would shadow it).
        val windowHeight = maxHeight
        val launchPicker: () -> Unit = { pickFile.launch(arrayOf("application/octet-stream", "application/x-nintendo-ds-rom", "application/zip", "*/*")) }
        val launchAdditionalPicker: () -> Unit = { pickAdditionalFiles.launch(arrayOf("application/octet-stream", "application/x-nintendo-ds-rom", "application/zip", "*/*")) }
        // The left panel's bottom button (see controlsCard): shown
        // whenever a picked file's tile is showing -- a single file
        // or a multi-pick selection, never an archive (remove the
        // archive to pick other files) and never while no input is
        // loaded (the pick button shows then). The row's one
        // enable rule is the state's inputControlsEnabled plus
        // the Bundle tab's pre-start lock, which only this
        // composition knows -- the same predicate enables Add
        // files and the trash icon beside it, so neither can act
        // while a job is in flight or
        // a scan/sniff for the showing input is still running.
        // A multi-pick whose settle scan threw before publishing
        // anything shows the row too, though its entries and
        // skipped lists are both empty: Add files appends onto
        // those empty lists and the trash clears the dead pick,
        // and without the row neither is reachable -- the pick
        // button shows only with no input loaded and no tile
        // carries a clear X, so the user could not leave or
        // refill the selection at all.
        val showInputButton = when (inputMode) {
            InputMode.SingleFile -> singleFileUri != null
            InputMode.MultiPick -> multiPickEntries.isNotEmpty() ||
                multiPickSkipped.isNotEmpty() ||
                (multiPickScanFailed && !multiPickScanning)
            else -> false
        }
        val inputButtonEnabled = state.inputControlsEnabled && !packPreStartBusy
        val entryVerdicts = when (inputMode) {
            InputMode.Archive -> archiveEntries.map { it.verdict }
            InputMode.MultiPick -> multiPickEntries.map { it.verdict }
            else -> emptyList()
        }
        val batchHasNds = entryVerdicts.any { it is NdsVerdict.Nds }
        val batchHas3ds = entryVerdicts.any { it == NdsVerdict.NotNds }
        val batchHasUnknown = entryVerdicts.any { it == NdsVerdict.Unknown }
        // An empty entry list is not "nothing settled": a multi-pick
        // where every file was skipped by name has no entry whose
        // verdict could settle, and the no-convertible message
        // already covers it.
        val batchNoSettled =
            isBatch && entryVerdicts.isNotEmpty() && !batchHasNds && !batchHas3ds
        // A non-batch input whose verdict is still Unknown: its
        // sniff is still running (detecting) or failed. Neither
        // format row may be shown for it --
        // Unknown must not collapse into the 3DS row -- and start
        // stays disabled until a retry settles it.
        val singleUnsettled = !isBatch && when (inputMode) {
            InputMode.SingleFile -> singleFileUri != null
            // Also while the initial scan still runs: with no
            // entry landed yet the verdict is Unknown, and the
            // 3DS row must not render (enabled) under the
            // "Scanning..." tile for an archive that may be
            // all-NDS.
            InputMode.Archive -> archiveScanning || archiveEntryCount == 1
            InputMode.MultiPick -> false
            InputMode.None -> false
        } && state.effectiveNdsVerdict() == NdsVerdict.Unknown
        val singleDetecting = singleUnsettled && (previewLoading || archiveScanning)
        // A settled single file whose preview fetch failed (never
        // settled, so singlePreviewFetched stayed false): the
        // verdict is in, so the unsettled retry above never
        // shows, but the tile stays generic until a refetch.
        // Preview-only -- starting stays available; the retry
        // re-runs startSingleSniff, which refetches the preview.
        val singlePreviewFailed = inputMode == InputMode.SingleFile &&
            singleFileUri != null && !previewLoading &&
            !state.singlePreviewFetched &&
            state.effectiveNdsVerdict() == NdsVerdict.NotNds
        // A refused archive scan has no entries to convert, so
        // neither format row applies to it. A completed scan with
        // no supported entries is the same state -- same tile, same
        // nothing-to-convert text -- so it earns the same bare tile
        // and no rows either.
        val archiveRefused = inputMode == InputMode.Archive && archiveScanRefusal != null
        val archiveEmpty = inputMode == InputMode.Archive && !archiveScanning &&
            archiveScanRefusal == null && archiveEntryCount == 0
        val showNdsRow = if (archiveRefused || archiveEmpty) false else if (isBatch) batchHasNds else state.isNds()
        val showThreeDsRow =
            if (archiveRefused || archiveEmpty) false else if (isBatch) batchHas3ds else !showNdsRow && !singleUnsettled
        val useNdsForAction = !isBatch && showNdsRow
        // Every job needs the bound service; single jobs
        // run through it too. previewLoading gates the
        // single-file sniff: until it settles, the verdict
        // (and with it the rows, the suggested name and the
        // pick-time charge) is not yet made. A settled-but-
        // failed sniff (singleUnsettled) blocks the same way
        // until its retry settles. A batch whose
        // entries all failed to settle cannot start either.
        // Single-entry archives have no separate preview flight:
        // their entries settled in the pick-time scan, which
        // archiveScanning above already gates.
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
                InputMode.Archive -> pickedArchiveUri != null && archiveEntryCount > 0
                InputMode.MultiPick -> multiPickEntries.isNotEmpty()
                else -> false
            }
        val decryptedStem = stringResource(R.string.fallback_decrypted_stem)
        val startAction: () -> Unit = {
                if (isBatch) {
                    pickOutputTree.launch(null)
                } else if (state.singleAlreadyDecryptedNoOp()) {
                    // Already decrypted and the requested output
                    // is the input's own type: processing would
                    // only reproduce the input, so skip entirely
                    // -- no picker, no space charge, no job.
                    state.showAlreadyDecryptedSkip()
                } else {
                    val baseName = when (inputMode) {
                        InputMode.SingleFile -> singleFileName?.substringBeforeLast('.')
                        InputMode.Archive -> archiveEntries.firstOrNull()?.name?.substringAfterLast('/')?.substringBeforeLast('.')
                        else -> null
                    }?.takeIf { it.isNotBlank() } ?: decryptedStem
                    val suggestedName = if (state.isNds()) {
                        applyTemplate(outputTemplateState.value, baseName, decryptedStem, ndsFormat)
                    } else {
                        applyTemplate(outputTemplateState.value, baseName, decryptedStem, format)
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

        // The per-pick message lines: a rejected pick, an archive
        // refusal or empty scan, a multi-pick with nothing to
        // convert or whose settle scan failed, and the
        // unsettled-verdict results. They render
        // pinned below the scrolling content in the controls card
        // (see controlsCard), just above its Add files button
        // and clear-files icon -- at the bottom of the card when there is no
        // button -- never above the tile, so the tile and the
        // format rows keep the top of the block and the messages
        // stay visible however long the scrolling content is.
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
                    // No loose progress line here: an archive scan's
                    // progress bar sits inside its tile (PreviewCard's
                    // scanning, in the scrolling content above).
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
                    if (!archiveScanning && archiveScanRefusal == null && archiveEntries.isEmpty()) {
                        Text(
                            stringResource(R.string.batch_archive_no_files),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (inputMode == InputMode.MultiPick) {
                    // The scan-failed arm is not gated on the
                    // entries being empty: a failed append scan
                    // publishes nothing over a showing selection,
                    // and this message is its only showing -- the
                    // no-convertible arm alone keeps that gate.
                    // While a scan is running neither shows:
                    // publish clears the flag, a failure sets it
                    // again.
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
                    // Tiles whose preview fetch failed never
                    // settled (see multiPickPreviewFailed): the
                    // retry clears their marks and refetches.
                    // Tile-only, like the single-file twin above.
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
                // A still-detecting input says so in the bottom bar
                // only; a failed sniff keeps its error and retry here.
                if (singleUnsettled && !singleDetecting) {
                    Text(
                        stringResource(R.string.nds_format_unsettled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(
                        onClick = { retrySniff() },
                        enabled = !inputSwitchDisabled,
                    ) { Text(stringResource(R.string.nds_format_retry)) }
                }
                // A settled verdict whose preview fetch failed:
                // tile-only, so no blocking error -- just the
                // retry that refetches it (see singlePreviewFailed).
                if (singlePreviewFailed) {
                    Text(
                        stringResource(R.string.preview_unsettled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
            // Remembered so the tile below keeps the same lambda
            // (and ClearAction equality) across recompositions.
            val clearInput = remember {
                {
                    resetForNewInput()
                    state.inputMode = InputMode.None
                }
            }
            if (inputMode == InputMode.None) {
                Button(
                    enabled = !inputSwitchDisabled,
                    onClick = launchPicker,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.single_pick))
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
                            stringResource(R.string.accepted_formats_archives),
                            stringResource(R.string.accepted_formats_compressed_archives),
                            stringResource(R.string.accepted_formats_compressed),
                        ),
                        onDismiss = { showAcceptedFormatsHelp = false },
                        hangingIndent = true,
                    )
                }
            }
            // Per-pick messages (a rejected pick, an archive
            // refusal or empty scan, a multi-pick with nothing to
            // convert) render pinned below this scrolling content
            // (see pickMessages), not above the tile.

            // A single-entry archive whose scan-time settle sniffed the
            // entry already carries its info on the entry verdict;
            // a prefix-settled entry carries none, and no banner is
            // fetched for it -- copying the whole entry just for the
            // card would duplicate the extraction the service does
            // (and the one full sniff it runs) for the job itself.
            val info = (state.ndsVerdict as? NdsVerdict.Nds)?.info
                ?: (archiveEntries.singleOrNull()?.verdict as? NdsVerdict.Nds)?.info
                // A single-entry archive whose scan captured the
                // banner shows that card from its tile info too (the
                // verdict stays info-less: the tile info is display
                // only). Header-only tiles fall through to the
                // archive card + tile below.
                ?: (archiveEntries.singleOrNull()?.tile as? ArchiveEntryTile.Nds)
                    ?.info?.takeIf { it.bannerTitle.isNotBlank() || it.icon != null }
            // The loaded input's tile takes the pick button's place;
            // its X unloads the input and brings the button back.
            val clear = ClearAction(onClick = clearInput, enabled = !inputSwitchDisabled)
            if (inputMode == InputMode.SingleFile) {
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
                // A single-entry archive sniffed as an NDS title gets
                // the card (banner icon included), with the archive's
                // format badge on it, instead.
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
                    // The skipped count can run the subtitle past
                    // one line at a narrow width: wrap it whole
                    // rather than cutting the count off.
                    subtitleMaxLines = 2,
                    scanning = archiveScanning,
                    reserveIconSlot = false,
                    archiveIcon = archiveIconKindOf(pickedArchiveName),
                    clear = clear,
                )
                MetadataLine(metadata)
                // One tile per game inside, grouped under the
                // archive like the multi-pick groups: the 3DS
                // entries first, then the NDS ones, unsettled last.
                // A refused or still-scanning archive has no tiles
                // (its header card above says why / that it scans).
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
                // Every picked file gets its own tile, grouped by
                // family like the single-file screen: the 3DS
                // games first, then the one 3DS output row, then
                // the NDS/DSi games, then the one NDS output row.
                // Files whose sniff failed sit after the NDS row;
                // skipped files (an archive, or an unsupported name)
                // close the list. Each group's row appears only
                // with its group, and each tile's X removes just
                // that file. Tiles exist only once the settle
                // scan has published its entries, so a fresh pick
                // has no tile while its scan runs -- but an append
                // scan (and the gather ahead of it) runs beside the
                // tiles already listed, so the tile X is disabled
                // while either window runs, exactly like the Add
                // files button: removing down to one entry or none
                // in that window would resetForNewInput and silently
                // cancel the append. The gather window is already
                // in inputSwitchDisabled; the scan window joins it
                // here.
                val tileClearEnabled = !inputSwitchDisabled && !multiPickScanning
                val threeDsEntries = multiPickEntries.filter {
                    it.verdict == NdsVerdict.NotNds
                }
                val ndsEntries = multiPickEntries.filter {
                    it.verdict is NdsVerdict.Nds
                }
                val unknownEntries = multiPickEntries.filter {
                    it.verdict == NdsVerdict.Unknown
                }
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
                        val onClear = remember(entry.uri) {
                            { state.removeMultiPickEntry(entry) }
                        }
                        val entryClear = ClearAction(
                            onClick = onClear,
                            enabled = tileClearEnabled,
                        )
                        // A multi-pick NDS verdict always carries its
                        // info (the scan builds it from the sniff
                        // result, and that is the only way a multi-pick
                        // entry is built), so every such tile is the
                        // banner card -- there is no info-less case to
                        // guard, and none may silently lose its tile
                        // (and with it the file's remove X).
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
                        val onClear = remember(entry.uri) {
                            { state.removeMultiPickEntry(entry) }
                        }
                        PreviewCard(
                            title = entry.name,
                            subtitle = stringResource(R.string.multi_pick_verdict_unsettled),
                            icon = null,
                            unsupported = true,
                            clear = ClearAction(
                                onClick = onClear,
                                enabled = tileClearEnabled,
                            ),
                        )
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
                        val onClear = remember(skipped) {
                            { state.removeMultiPickSkipped(skipped) }
                        }
                        PreviewCard(
                            title = skipped.name,
                            subtitle = stringResource(
                                if (skipped.isArchive) {
                                    R.string.multi_pick_skipped_archive_reason
                                } else {
                                    R.string.multi_pick_skipped_unsupported_reason
                                }
                            ),
                            // Both skipped reasons are longer than
                            // a narrow tile is wide: let them wrap
                            // to two lines whole instead of
                            // ellipsising mid-word ("...on its own
                            // inst...").
                            subtitleMaxLines = 2,
                            icon = null,
                            reserveIconSlot = false,
                            unsupported = !skipped.isArchive,
                            archiveIcon = if (skipped.isArchive) {
                                archiveIconKindOf(skipped.name)
                            } else {
                                null
                            },
                            clear = ClearAction(
                                onClick = onClear,
                                enabled = tileClearEnabled,
                            ),
                        )
                    }
                }
            } else {
                MetadataLine(metadata)
            }

            if (inputMode != InputMode.None) {
                // One verdict drives the rows. A single input follows
                // isNds(): a DSiWare .cia shows the NDS row though its
                // name looks 3DS, a sniffed-not-NDS file the 3DS row.
                // A batch follows its entries' settled verdicts
                // (archive entries scanned, multi-pick files sniffed, at
                // pick time): a settled NDS entry counts
                // toward the NDS row, a settled non-NDS entry toward
                // the 3DS row. An entry whose settling sniff failed
                // stays Unknown and counts toward neither row: when
                // some entries settled it is announced below and
                // settled again (or skipped) at batch prep, before
                // its output is named, never announced as both
                // families; when none settled there is no row to
                // pick from, the failure shows at the bottom and
                // start stays disabled. A single input whose sniff
                // failed is the same case (singleUnsettled below).
                // The unsettled results (none settled, a single
                // failed sniff with its retry, some entries
                // unsettled) are per-pick messages and render
                // pinned below this scrolling content (see
                // pickMessages), after the rows below.
                // A multi-pick renders its two rows between its
                // tile groups above; every other input renders
                // them here, after its tile.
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

                if (!singleUnsettled) {
                    FormatFallbackWarning(requested = requestedFormat, metadata = metadata)
                }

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
                        .fillMaxSize()
                        .padding(8.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(state.controlsScrollState),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // The measured box records the content's
                        // full height for the portrait split (see
                        // controlsContentHeightPx); the inner
                        // column keeps the spacing the scroll
                        // column had when it held the tiles itself.
                        Box(
                            Modifier.onSizeChanged { size ->
                                if (size.height != controlsContentHeightPx ||
                                    controlsContentHeightSingleColumn != singleColumn
                                ) {
                                    controlsContentHeightPx = size.height
                                    controlsContentHeightSingleColumn = singleColumn
                                }
                            },
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                controlsContent()
                            }
                        }
                    }
                    // The per-pick messages, pinned at the bottom
                    // of the scrolling content's block: below the
                    // tiles and format rows, just above the pinned
                    // input button (or at the card's bottom when
                    // there is none), visible without scrolling
                    // however long the content above is. Their
                    // measured height sizes the portrait card (see
                    // pickMessagesHeightPx).
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .onSizeChanged { size ->
                                if (size.height != pickMessagesHeightPx ||
                                    pickMessagesHeightSingleColumn != singleColumn
                                ) {
                                    pickMessagesHeightPx = size.height
                                    pickMessagesHeightSingleColumn = singleColumn
                                }
                            },
                    ) {
                        Column(modifier = Modifier.padding(top = 4.dp)) {
                            pickMessages()
                        }
                    }
                    if (showInputButton) {
                        // The input's bottom row, pinned under
                        // the scrolling tiles so it stays reachable
                        // however long the selection is: Add files
                        // appends to the selection showing above,
                        // and the trash icon beside it -- enabled
                        // exactly like Add files (inputButtonEnabled)
                        // -- clears every added file back to the
                        // initial state (after asking, see the dialog
                        // below; the log is kept).
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            OutlinedButton(
                                enabled = inputButtonEnabled,
                                onClick = launchAdditionalPicker,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.add_files))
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
                // The controls card takes the height its content
                // needs -- the measured scroll content, the card's
                // own padding and its pinned button -- up to a
                // capped share of the window, and the log panel
                // takes the rest. Sizing from the content (not a
                // fixed share of the stacked height) keeps a
                // single input's format row whole at the fold on
                // a short portrait window, where the old half-and-
                // half split cut the chips row a few dp short;
                // content taller than the cap (a long multi-pick,
                // a batch archive) still scrolls inside it, with
                // the log keeping the uncapped remainder. The
                // pinned per-pick messages below the scroll area
                // count in the height too (their measured height),
                // so they stay above the fold with the tiles and
                // rows whole instead of squeezing the scroll area.
                // The allowance for the button (its height, top
                // padding and a few dp of slack) keeps the last
                // row from sitting flush on the viewport edge.
                // Until the content measures (first frame) the
                // weighted share below stands in.
                val density = LocalDensity.current
                // A height measured in the wide layout is ignored
                // here: the weighted share stands in until this
                // layout re-measures.
                val controlsCardModifier = if (controlsContentHeightPx > 0 &&
                    controlsContentHeightSingleColumn == singleColumn
                ) {
                    val contentHeight = with(density) { controlsContentHeightPx.toDp() }
                    val messagesHeightPx = if (pickMessagesHeightSingleColumn == singleColumn) {
                        pickMessagesHeightPx
                    } else {
                        0
                    }
                    val messagesHeight = with(density) { messagesHeightPx.toDp() }
                    val needed = contentHeight + messagesHeight + 16.dp +
                        if (showInputButton) 56.dp else 0.dp
                    Modifier
                        .fillMaxWidth()
                        .height(needed.coerceAtMost(windowHeight * 0.6f))
                } else {
                    Modifier
                        .fillMaxWidth()
                        .weight(if (isBatch) 1.35f else 1f)
                }
                controlsCard(controlsCardModifier)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    JobLogPanel(state, Modifier.weight(1f))
                }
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
                Column(
                    modifier = Modifier
                        .weight(1.4f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    JobLogPanel(state, Modifier.weight(1f))
                }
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

    // The stop dialog belongs to a running job only: clear its
    // flag when the job ends, so it cannot stay open over the
    // finished bar (Stop would call cancel() on a finished job)
    // or reappear when the next job starts.
    LaunchedEffect(inputSwitchDisabled) {
        if (!inputSwitchDisabled) showStopDialog = false
    }

    if (showStopDialog && inputSwitchDisabled) {
        // A pack job tapped here titles the dialog for the bundle
        // job it would stop (creating vs unpacking, as the Pack
        // tab's own dialog does), never "Stop decrypting?" over a
        // non-decrypt job.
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

    // The clear-files confirmation (the trash icon beside Add
    // files asks here, like a stop tap): confirming runs the
    // state's clear (see
    // clearAllFiles), which keeps the log. The dialog belongs to
    // a clearable input only (files added, the bottom row's
    // controls enabled): a job or scan starting behind it --
    // which the modal already prevents -- or the clear itself
    // closes it.
    if (state.showClearFilesDialog && state.canClearFiles && !packPreStartBusy) {
        AlertDialog(
            onDismissRequest = { state.showClearFilesDialog = false },
            title = { Text(stringResource(R.string.clear_files_title)) },
            text = { Text(stringResource(R.string.clear_files_message)) },
            confirmButton = {
                TextButton(onClick = {
                    // Capture the cleared files' uris first: the
                    // reset releases the installed pick's grant,
                    // and a VIEW delivery still pending for one of
                    // them (saved across a restore, delivered
                    // while the input was locked) must not
                    // reinstall it once the clear lands.
                    val clearedUris = state.addedFileUris()
                    state.showClearFilesDialog = false
                    state.clearAllFiles()
                    dropPendingDeliveriesForUris(incomingUriState, clearedUris)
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
                    stringResource(
                        R.string.space_low_message,
                        formatBytes(warn.available),
                        formatBytes(warn.needed),
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val w = pendingLowSpace
                    pendingLowSpace = null
                    state.checkingSpace = false
                    when (w) {
                        // Continue is honoured for a single job and
                        // for a batch alike: the warning already told
                        // the user, and the service skips its own
                        // identical space refusal for this dispatch
                        // (ignoreLowSpace) instead of failing it. The
                        // batch arm carries the flag through prep to
                        // the dispatch (startBatchAfterTreePicked ->
                        // PreparedBatch -> dispatchPreparedBatch).
                        is PendingSpaceWarning.Single ->
                            startSingleAfterOutputPicked(
                                w.output, w.inputBytes, w.format, w.ndsFormat,
                                ignoreLowSpace = true,
                            )
                        is PendingSpaceWarning.Batch ->
                            startBatchAfterTreePicked(
                                w.tree, w.format, w.ndsFormat,
                                ignoreLowSpace = true,
                            )
                        null -> {}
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

    // The multi-pick tiles' 3DS previews, fetched off the main
    // thread a few at a time and cached per file in state (see
    // loadMultiPickPreviews); keyed on the entry list so a
    // settled scan or a removal starts exactly the missing
    // fetches, and recomposition alone starts none.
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
        // Do not consume against a fresh state before the bound
        // service's first state has been mirrored: jobRunning /
        // singleJob / batchJob all read false in a fresh ViewModel
        // until ServiceMirror adopts a still-running job, and
        // consuming first would install this file over that job
        // (its Done would then land under the new input's tile).
        // The effect re-runs when the service binds and the mirror
        // settles (the keys above).
        if (service == null || !state.serviceMirrorSettled) return@LaunchedEffect
        // Same gate as the pickers, re-read live at execution
        // time rather than trusting the composition-captured
        // inputSwitchDisabled: while a job runs, a space check
        // runs, or an Add files gather is collecting its picks, an
        // incoming file must not reset the UI (that would orphan
        // the job, which resetRuntime cannot cancel, or cancel the
        // gather's append). Leave it pending -- this effect re-runs
        // when the job ends and consumes it then; clearing it here
        // would drop the open silently.
        if (state.inputLocked) {
            return@LaunchedEffect
        }
        // A bundle (by name, or tar content under any name) belongs
        // to the Pack tab: switch to it and leave the uri pending
        // for PackScreen's own incoming effect to consume as its
        // bundle pick, instead of refusing it here as unsupported.
        // The verdict this probe settles travels with the uri
        // (IncomingFile.isBundle), so the Pack pick routes straight
        // to its one list without opening the file for the same
        // 512-byte answer again; a verdict the Pack tab already
        // settled (not a bundle, forwarded here) is consumed
        // without probing at all. Anything else keeps the Decrypt
        // behaviour below.
        when (incoming.isBundle) {
            true -> {
                onBundleIncoming()
                return@LaunchedEffect
            }
            false -> {
                // Identity-checked: a delivery cleared or
                // superseded since this effect read it must not
                // be spent (nor a successor consumed unseen).
                if (!consumeIncomingIfCurrent(incomingUriState, incoming)) {
                    return@LaunchedEffect
                }
                state.acceptPickedUris(
                    listOf(uri), R.string.single_pick_rejected_other,
                    fromViewDelivery = true,
                    // The delivery's grant share moves to the
                    // pick it installs (released at that
                    // input's reset), never at this consume.
                    grantRelease = incoming.releaseGrant,
                )
                return@LaunchedEffect
            }
            null -> {}
        }
        val bundle = withContext(Dispatchers.IO) {
            isIncomingBundle(ctx, uri)
        }
        // The probe suspended: a pick or job started meanwhile
        // owns the input now, and consuming this delivery would
        // overwrite it. Leave it pending (without a verdict) for
        // the gate above when the job ends, exactly as a delivery
        // that arrives already locked.
        if (state.inputLocked) {
            return@LaunchedEffect
        }
        // An unsettled probe (null: the read failed, logged in
        // the probe) settles the delivery by dropping it, with
        // the same toast a dead restored grant gets: leaving it
        // pending without a verdict would strand it forever --
        // this effect's keys never move again, so nothing would
        // re-probe -- while consuming it as a settled non-bundle
        // would misroute a bundle on a transient provider error.
        // Identity-checked: a delivery cleared or superseded in
        // the probe gap owns the slot's truth now and gets no
        // toast for a drop that was not this copy's.
        if (bundle == null) {
            if (dropIncomingIfCurrent(incomingUriState, incoming)) {
                Toast.makeText(
                    ctx, R.string.incoming_open_failed, Toast.LENGTH_LONG,
                ).show()
            }
            return@LaunchedEffect
        }
        if (bundle) {
            // Identity-checked stamp: the probe suspended, and
            // a Clear (or a superseding delivery) in the gap
            // owns the slot now -- stamping the captured copy
            // back in would resurrect a cleared delivery.
            if (!stampIncomingIfCurrent(
                    incomingUriState, incoming, incoming.copy(isBundle = true),
                )
            ) {
                return@LaunchedEffect
            }
            onBundleIncoming()
            return@LaunchedEffect
        }
        // Forward only: the name lookup and install run on
        // IO in the state (acceptPickedUris), generation-guarded.
        if (!consumeIncomingIfCurrent(incomingUriState, incoming)) {
            return@LaunchedEffect
        }
        state.acceptPickedUris(
                    listOf(uri), R.string.single_pick_rejected_other,
                    fromViewDelivery = true,
                    // The delivery's grant share moves to the
                    // pick it installs (released at that
                    // input's reset), never at this consume.
                    grantRelease = incoming.releaseGrant,
                )
    }
}

// Drop a still-pending VIEW delivery for a file the user just
// cleared (see clearAllFiles): the reset released the installed
// pick's grant share, but a delivery that arrived while the input
// was locked can still be sitting in the slot -- and is saved by
// onSaveInstanceState across a restore -- so its consuming effect
// would reinstall the cleared file once the lock lifts. Writing
// null consumes the slot like a tab consume does (promoting a
// queued delivery into it, which the loop then re-checks), so the
// dropped delivery's own grant share is released first: nothing
// will open the uri under it. A pending delivery for any other
// file is left alone.
internal fun dropPendingDeliveriesForUris(
    slot: MutableState<IncomingFile?>,
    clearedUris: Set<Uri>,
) {
    while (true) {
        val pending = slot.value ?: return
        if (pending.uri !in clearedUris) return
        pending.releaseGrant()
        slot.value = null
    }
}

// Only this tab's own job log may be caught up: a held
// Done/Cancelled must never adopt the other tab's job log (the
// service holds its one BatchLog per job and its terminal state
// indefinitely, so a Pack job's log can be the current one while
// this tab's Done is still held). At a terminal state the log
// qualifies by kind and ownership -- a Decrypt job's log (never a
// pack job's, tagged on the BatchLog at creation) for the job
// kind this state launched (singleJob/batchJob, set by the launch
// paths) -- or by being the very instance already mirrored while
// the job ran here. Ownership, not having-seen-Running, is what
// admits a job whose Running pass the StateFlow conflated away
// (an instant-fail job, or a tab switch in its first frames):
// its whole log would otherwise be dropped here while the
// terminal branches below apply its outcome.
internal fun mayCatchUpDecryptLog(
    bs: BatchState?,
    isBatchJob: Boolean,
    jobLog: BatchLog?,
    mirroredBatchLog: BatchLog?,
    mirroredSingleLog: BatchLog?,
    ownsBatchJob: Boolean,
    ownsSingleJob: Boolean,
): Boolean {
    if (jobLog == null || jobLog.isPackJob) return false
    return when {
        bs is BatchState.Running -> true
        isBatchJob -> jobLog === mirroredBatchLog || ownsBatchJob
        else -> jobLog === mirroredSingleLog || ownsSingleJob
    }
}

// Mirror a service job into DecryptUiState: the single-file
// fields, the batch log lines (pulled from the service's
// append-only BatchLog by cursor whenever its conflated version
// flow moves -- however many lines that spans, and catching up
// lines emitted while this screen was in Settings/About), the
// running-batch snapshot the action bar reads, and a finished
// batch's results/cancel, so all of it survives leaving this
// composition and the finished service's destruction alike.
// Keyed on the service state (a StateFlow, so a fresh bind
// replays its current value and re-attaches here).
//
// Ownership: a Running job is always adopted (inputSwitchDisabled
// blocks any new input while it runs, so it cannot be stale), and
// loads its log. A held Done/Cancelled is mirrored only for a job
// this state launched or adopted while running (singleJob /
// batchJob); after resetForNewInput clears those flags a held
// terminal state must not resurrect onto the new input. There is
// deliberately no adoption for a finished job when no input is
// loaded: a finished job stopSelf'd its service, so a fresh bind
// reads the new instance's Idle, never that Done -- such a
// branch could never run. Its display, when this state launched
// it, is already in the mirrors above.
@Composable
private fun ServiceMirror(service: DecryptionService?, state: DecryptUiState) {
    val ctx = LocalContext.current
    val bs = service?.state?.collectAsState()?.value
    // The Pack tab's job mirror twin: a running pack job disables
    // Decrypt inputs (inputLocked) and stops an incoming
    // delivery from being consumed here while it runs. The whole
    // Running payload forwards, exactly as PackMirror does --
    // percent always, status only when the job publishes a
    // non-empty one (a job's empty-status ticks must not blank
    // the last wording), cleared when no pack job runs.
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
        // isRunning mirrors the same way, derived fresh on every
        // pass: a single job that finished while this tab was
        // off-screen stopSelf'd its service, so the returning bind
        // replays only Idle, and a carried-over true would keep
        // inputLocked set (pickers, Clear, Start) until process
        // death. Deriving it here also covers the terminal arms'
        // ownership-guard early returns below, which therefore
        // never have to clear it on their way out.
        state.isRunning = bs is BatchState.Running && !bs.isBatch
        // Settled = this pass replayed a bound service's state
        // (bs non-null): the incoming-intent effect waits for it
        // before consuming against this state (see DecryptScreen).
        state.serviceMirrorSettled = bs != null
        val bs = bs ?: return@LaunchedEffect
        // The dispatcher's own classification (BatchState.isBatch),
        // never a count guess: a batch whose prep yielded exactly
        // one item must still mirror as a batch (finished summary,
        // no re-armed start pill), and a one-item single job never
        // as a batch.
        val isBatchJob = when (bs) {
            is BatchState.Running -> bs.isBatch
            is BatchState.Done -> bs.isBatch
            is BatchState.Cancelled -> bs.isBatch
            BatchState.Idle -> false
        }
        if (bs is BatchState.Running && isBatchJob) state.batchJob = true
        // Catch the log mirrors up first (cursor reads, a no-op
        // when already current), so terminal branches below see
        // every line -- including ones emitted between the last
        // Running pass and this Done/Cancelled. Gated to this
        // tab's own job log (mayCatchUpDecryptLog): a held
        // terminal must not pull the other tab's job log in.
        if (mayCatchUpDecryptLog(
                bs, isBatchJob, jobLog,
                state.mirroredBatchLog, state.mirroredSingleLog,
                state.batchJob, state.singleJob,
            )
        ) {
            if (isBatchJob) {
                state.catchUpBatchLog(jobLog!!)
            } else {
                state.catchUpSingleLog(jobLog!!)
            }
        }
        when (bs) {
            is BatchState.Running -> {
                if (isBatchJob) return@LaunchedEffect
                state.singleJob = true
                state.isRunning = true
                // Adopt the launched format too: a job adopted
                // after relaunch never went through a launch
                // here, so without this the fallback warning
                // below would read the Cia default until Done.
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
                // The item's one log copy lives in the BatchLog
                // section; the catch-up above already mirrored it
                // incrementally, this makes the finished body exact.
                // One read from offset 0 returns the whole body with
                // its offset from the same moment.
                // The outcome wording the service did not log lands
                // as the log's last line (the bar keeps its own
                // Done/Failed/Cancelled pill): the already-decrypted
                // outcomes are the service's own per-item lines
                // (nothing-to-do, converted), so the mirror adds
                // nothing for them. Both the body replacement and
                // the added line happen once per job, guarded by
                // the job's identity (singleOutcomeLoggedFor): a
                // replayed pass must neither strip the line through
                // replaceLogBody nor add it again.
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
                            // An already-decrypted input this run
                            // only converted already has the
                            // service's converted line per item.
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
                    // Keep the results the run finished before the
                    // cut for the finished display below; the pill
                    // still reads cancelled (batchCancelled wins there).
                    state.finishedBatchResults = bs.results
                    state.cancelReason = bs.reason
                    state.isRunning = false
                    return@LaunchedEffect
                }
                if (!state.singleJob) return@LaunchedEffect
                state.isRunning = false
                state.lastResult = DecryptResult.Cancelled
                state.cancelReason = bs.reason
                // A foreground-time-limit cancel must not read as
                // "cancelled by user": both the bar and the log
                // line carry the limit wording for it, once each.
                val timeLimit = bs.reason == CancelReason.ForegroundTimeLimit
                // The catch-up above already mirrored the log up
                // to the cancel (BatchState.Cancelled carries no
                // log copy); the service owns the time-limit line
                // (logged just before its cancelled marker), so
                // the mirror adds only the user-cancel line, once
                // per job by the same identity guard as the Done
                // outcome above.
                val outcomeKey: Any = bs
                if (state.singleOutcomeLoggedFor !== outcomeKey) {
                    if (!timeLimit) {
                        state.appendLogLine(ctx.getString(R.string.log_cancelled_by_user))
                    }
                    state.singleOutcomeLoggedFor = outcomeKey
                }
            }
            BatchState.Idle -> {
                // A fresh bind's Idle (the finished job's service was
                // destroyed while this tab was away; see the ownership
                // note above): this instance holds no terminal state
                // of ours to mirror, so the single-job ownership ends
                // with it. The mirrored log and result stay for
                // display, and a job launched or adopted from here
                // sets singleJob again. batchJob deliberately stays
                // set across it: it is also the finished batch's
                // display flag, kept across the service's destruction.
                state.singleJob = false
            }
        }
    }
}

// The job's log panel, reading only DecryptUiState mirrors: a
// leaf, so log ticks recompose it without touching the controls
// (tiles included) beside it. A multi-item job renders the batch
// view even when this state has no batch input loaded (relaunched
// while a batch runs or after it ended, while this state launched
// it); a finished batch renders from the mirrors above, so it is
// still here after a Settings/About round-trip destroyed the
// service that produced it. Outcome lines for anything no service
// log line covers are appended to this log itself (see
// appendLogLine), never shown over it.
@Composable
private fun JobLogPanel(state: DecryptUiState, modifier: Modifier = Modifier) {
    val batchJobView = state.batchJob || state.runningBatch?.isBatch == true
    // The mirrored whole-batch log (header, one section per item,
    // the summary at the end); the session-header logLines only
    // stand in before the first catch-up lands.
    val lines = if (batchJobView) state.batchLogLines.ifEmpty { state.logLines }
        else state.logLines
    LogPanel(
        lines = lines,
        listState = state.logListState,
        following = state.logFollowing,
        modifier = modifier,
    )
}

// The bar along the bottom: the start button and the progress in
// one. Tap it to start, it fills while the job runs and says how
// the job ended; tapping it while a job runs (or while a batch is
// being prepared) asks first (onStopTap). A leaf reading only
// DecryptUiState mirrors, so a progress tick recomposes this bar
// alone. A finished batch (finishedBatchResults) shows its
// summary bar instead of re-arming the start button for the same
// input, and a cancelled batch shows its cancelled pill over the
// results it finished before the cut; resetForNewInput clearing
// the mirror is what re-arms it.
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
    // A pack job's pill labels its stop for the bundle job, as
    // the Pack tab's pill does (stop_action); a decrypt job's
    // keeps its own name.
    val stopLabel = stringResource(
        if (state.packRunning) R.string.stop_action else R.string.stop_decrypting,
    )
    val tapToStop = stringResource(R.string.tap_to_stop)
    // The batch arm's name and the running arms' status strings can
    // carry a provider-controlled name (an archive entry's, a bundle
    // part's): panelLine-mask those arguments here, as the tiles and
    // the log do -- ProgressPill draws its label verbatim, and a
    // crafted name's bidi/line controls would otherwise reorder or
    // break the one line that is always on screen.
    val pill: ProgressPillState = when {
        // A stopped job whose native call is still returning is
        // still Running in the service: its bar says so, without
        // a tap (Stop already happened; a second tap would do
        // nothing) and without offering a new start. Checked
        // before both running pills below, single and batch.
        bs != null && bs.stopping -> ProgressPillState(
            fill = if (bs.isBatch) {
                ((bs.index + bs.currentPercent.coerceIn(0, 100) / 100f) / bs.total.coerceAtLeast(1))
            } else {
                bs.currentPercent.coerceIn(0, 100) / 100f
            },
            fillColor = scheme.primary,
            label = stringResource(R.string.progress_stopping),
        )
        // The batch pill (index/total/percent/name) is for batch
        // jobs only: a single job's Running also lands in
        // runningBatch, and showing the batch label for it hid
        // the single progress/status branch below entirely.
        bs != null && bs.isBatch -> ProgressPillState(
            fill = ((bs.index + bs.currentPercent.coerceIn(0, 100) / 100f) / bs.total.coerceAtLeast(1)),
            fillColor = scheme.primary,
            label = stringResource(
                R.string.batch_running,
                bs.index + 1, bs.total, bs.currentPercent, panelLine(bs.currentName),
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
        // A Bundle job running on the other tab locks every
        // control here (inputLocked): say so instead of a stale
        // finished pill over the locked input, ahead of the
        // finished and start pills below. Tap-to-stop goes
        // through the same dialog, whose confirm cancels the
        // service job -- bundle job included.
        // A pack job already stopping (Stop tapped on either
        // tab): say so without a tap, exactly as the stopping
        // decrypt pill above and the Pack tab's pill do -- a
        // second tap would only re-open the stop dialog over a
        // job already settling. Both pack pills fill and label
        // from the mirrored percent/status, as the Pack tab's
        // do.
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
                        panelLine(it),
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
                        panelLine(it),
                    )
                }
                ?: stringResource(R.string.progress_percent, state.percent),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        // Checked before the finished-summary pill: a cancelled
        // batch mirrors the results it finished before the cut,
        // but its pill still reads
        // cancelled (or the foreground time limit), never a done
        // summary over the items that never ran.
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
        // Ownership, not the input's isBatch, gates the finished
        // single pills: a 1-item batch's mirrors are batch-owned
        // (finishedBatchResults above), never lastResult.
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
                // The output is picked and its space preflight is
                // still running (canStart already greys the pill
                // out): say so instead of sitting on the start
                // label, as the detecting/unsettled labels do.
                state.checkingSpace -> stringResource(R.string.space_checking)
                singleDetecting -> stringResource(R.string.nds_format_detecting)
                singleUnsettled -> stringResource(R.string.nds_format_unsettled)
                // The multi-pick settle scan's progress is stated
                // here: on a fresh pick no tile exists yet while it
                // runs (its entries land together at the end), and
                // on an append the bar still says the scan is
                // running instead of offering a start over it.
                state.multiPickScanning -> stringResource(R.string.archive_scanning)
                else -> actionLabel
            },
            onClick = startAction.takeIf { canStart },
            isButton = true,
        )
    }
    ProgressPill(pill, modifier = Modifier.fillMaxWidth())
}

// One multi-pick 3DS tile: reads its own preview from the state's
// maps, so one file's preview landing recomposes only its tile,
// and a service tick recomposes none of them (the maps are not
// touched by job state, and the clear callback is remembered).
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
    // Subtitles stay on one line (ellipsised) unless a caller
    // asks for more: the skipped-archive reason wraps to two
    // lines instead of cutting mid-word at a narrow tile.
    subtitleMaxLines: Int = 1,
    loading: Boolean = false,
    reserveIconSlot: Boolean = true,
    filterQuality: FilterQuality = FilterQuality.Low,
    // A scan progress bar along the tile's bottom edge, inside
    // the card: the archive tile's scanning state, never a loose
    // line above the tile.
    scanning: Boolean = false,
    clear: ClearAction? = null,
    // The picked archive's format icon (see archiveIconKindOf):
    // drawn in the icon slot when the tile has no game icon of
    // its own (an archive tile, a skipped multi-pick archive),
    // and -- with archiveBadge -- as the small badge on the game
    // icon when it has one (a single-entry archive's game card).
    // A plain game tile passes neither.
    archiveIcon: ArchiveIconKind? = null,
    archiveBadge: Boolean = false,
    // An unsupported (or unidentified) file's tile: a red X in
    // the icon slot, at the game icons' size and place, instead
    // of an empty slot. Takes the slot over an archive icon --
    // the skipped-archive tiles that keep theirs never set it.
    unsupported: Boolean = false,
    // The placeholder cartridge for a tile whose game bytes were
    // not read (true = 3DS, false = NDS): drawn in the icon slot
    // when there is no game icon and no format icon, with the
    // archive badge on it like a game icon's.
    placeholderIsThreeDs: Boolean? = null,
) {
    // Wrapped once per distinct bitmap: asImageBitmap() per
    // recomposition would re-wrap every tile icon on each tick.
    val imageBitmap = remember(icon) { icon?.asImageBitmap() }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        // A scan in flight draws its bar along the tile's bottom
        // edge, inside the tile (clipped to its shape), so nothing
        // is inserted above the tile and the layout does not jump
        // when the scan starts or ends.
        Box(modifier = Modifier.clip(MaterialTheme.shapes.medium)) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The 3DS card always reserves the 48dp slot (spinner
                // while reading, empty when there is no icon); the NDS
                // card is text-only without a banner icon. An archive
                // tile's format icon takes the same slot at the same
                // size, scanning or settled.
                if (icon != null || reserveIconSlot || archiveIcon != null
                    || unsupported || placeholderIsThreeDs != null
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (imageBitmap != null) {
                            // Low is the bitmap Image default (the 3DS
                            // card); the NDS card passes None for sharp
                            // 32x32 banner pixels.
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
                            // Decorative, like the game and archive
                            // icons above: the tile's subtitle already
                            // carries the verdict ("Not a supported
                            // game or archive", "Not identified yet"),
                            // so the X itself announces nothing --
                            // least of all a verdict the subtitle
                            // does not say.
                            Icon(
                                imageVector = Icons.Filled.Cancel,
                                contentDescription = null,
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
                        } else if (loading) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    // Display only: a title/subtitle/badge can carry
                    // a provider or entry name, and a crafted name's
                    // bidi/C1 controls would reorder the tile
                    // visually (a VIEW sender controls its names).
                    // panelLine masks the panel-control set, as the
                    // log does; clean strings pass through unchanged.
                    Text(
                        text = panelLine(title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle.isNotEmpty()) {
                        Text(
                            text = panelLine(subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = subtitleMaxLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (badge != null) {
                        Text(
                            text = panelLine(badge),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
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

// One archive format's file icon in the game-icon slot (or, at
// badge size, on a game icon): the converted vivid icon for the
// format (see archiveIconKindOf). ZST/LZMA have no icon in the
// set, so they take the zip icon's body with its label removed
// and their type drawn here in the same top bar the set's labels
// sit in (glyphs at x 6..38 of 72, y 6..21 of 96), white and bold
// like them, scaled off the box so the badge draws it too. The
// drawn label is measured and scaled down to that band, so a
// long one ("LZMA") stops at the fold instead of running over
// the dog-ear; Unknown takes the same body with no label drawn.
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
    // The icon's own 72:96 shape, centred in whatever box the
    // caller gives (the square game-icon slot, the small badge
    // box): an Image fitted by the painter's intrinsic size
    // alone overflows the slot and clips its left edge.
    Box(modifier, contentAlignment = Alignment.Center) {
        BoxWithConstraints(Modifier.aspectRatio(72f / 96f).fillMaxHeight()) {
            Image(
                painter = painterResource(drawable),
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
            if (label != null) {
                // Fit the label to the band left of the fold (x
                // 6..38 of 72): at the set's own size a four-letter
                // label runs over the dog-ear, so measure it and
                // scale it down to the band. At badge size the
                // band and the glyphs shrink together, and the
                // same fit holds.
                val density = LocalDensity.current
                val baseFontSize = with(density) { (maxHeight * 0.21f).toSp() }
                val labelStyle = TextStyle(
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = baseFontSize,
                )
                val bandWidthPx = with(density) { (maxWidth * (32f / 72f)).toPx() }
                val measuredWidthPx = textMeasurer.measure(AnnotatedString(label), labelStyle).size.width
                val fittedStyle = if (measuredWidthPx > bandWidthPx && measuredWidthPx > 0) {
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

// The placeholder cartridge for a tile whose game bytes were not
// read: the converted placeholder artwork (a dark DS card, a light
// 3DS card with its side tab, each with the blue label panel) with
// its DS/3DS label drawn here in the panel, white and bold like the
// artwork's. Sized to the slot like ArchiveFormatIcon (the icon's
// own square shape centred in the box); the card colours are the
// artwork's own, in either theme.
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

// One tile group's viewport in the controls card's plain
// verticalScroll column: a bounded LazyColumn, so only the tiles
// in its viewport compose and measure however many the group
// holds (an archive can carry 10,000 entries; the column
// composed and measured every one on every layout pass). The
// viewport's height is the group's estimated full height below
// the cap (tileGroupHeight), so the measured-box height the
// portrait split sizes the card from keeps its meaning: exact
// enough while the content fits under the cap, and past it the
// group scrolls inside its capped viewport while the column
// scrolls around it.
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

// A tile group's viewport height: its tiles at their estimated
// height, capped at the share the portrait card itself is capped
// at, past which the group scrolls inside the viewport instead of
// growing the measured content. The estimate is PreviewCard's real
// maximum, so a tallest tile (two-line title over a subtitle and
// badge, or over a two-line subtitle) is never clipped at the
// viewport's edge: 16dp of vertical padding around the text
// column -- two titleSmall lines (2 x 20sp) plus two bodySmall
// lines (2 x 16sp), 72sp of text that scales with the font scale
// while the padding does not -- or around the 48dp icon slot beside
// a shorter column, whichever is taller.
@Composable
private fun tileGroupHeight(count: Int, cap: Dp): Dp {
    if (count <= 0) return 0.dp
    val textHeight = 72.dp * LocalDensity.current.fontScale
    val perTile = 16.dp + maxOf(textHeight, 48.dp)
    val estimated = perTile * count + 4.dp * (count - 1)
    return if (estimated.value < cap.value) estimated else cap
}

// One game inside a picked archive, under its archive card: the
// same cards plain files get (the banner card for a captured
// banner, with the archive's badge), a header-only or 3DS-prefix
// tile on the placeholder cartridge with the real text the scan
// read, and the file-list placeholder for an entry no capture read.
// No X: archive entries are removed by removing the archive (the
// header card's X).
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
        // The titleId the title fell back to is not repeated in
        // the subtitle under itself.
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
    // Set only for a single-entry archive's card: the archive's
    // format badge on the banner icon (or the format icon itself
    // when the ROM carried no banner). A direct file passes none.
    archiveIcon: ArchiveIconKind? = null,
) {
    // FilterQuality.None keeps the 32x32 banner pixels sharp
    // (nearest-neighbour) at 48dp.
    val title = info.bannerTitle.takeIf { it.isNotBlank() }
        ?: info.title.takeIf { it.isNotBlank() }
        ?: info.gamecode.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.nds_preview_unknown_title)
    PreviewCard(
        title = title,
        subtitle = buildList {
            // Not repeated when it already is the title.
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

// The X on a loaded input's tile.
// A data class so a tile's params compare equal across
// recompositions (with a remembered onClick): without equality
// every service tick would recompose and re-wrap every tile.
internal data class ClearAction(val onClick: () -> Unit, val enabled: Boolean)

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

// runCatching for async callers: a CancellationException from the block
// propagates instead of being swallowed, so a superseded launch/effect
// stops instead of writing its stale result into state.
internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        Result.failure(t)
    }

// Name+size for one picked Uri in a single provider query:
// DocumentFile.name and .length() each query the provider
// separately (two queries per file -- hundreds for a large
// multi-pick). DISPLAY_NAME/SIZE are the DocumentsContract
// column names, which media-style providers carry under the
// same names. Fallbacks keep the old behavior when the provider
// reports neither: the name falls back to the Uri's last segment
// (below), the size to -1 (unknown, never a measured-looking 0).
// Callers run this on IO.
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
                // Each column resolved on its own: a provider
                // without SIZE (or without DISPLAY_NAME) reports
                // -1 for the missing one, and the other value
                // must survive -- reading by position would throw
                // for the missing column and lose both.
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
    // The name fallback (a provider without DISPLAY_NAME still
    // gets a classifiable name from the Uri's last segment) lives
    // here so every caller keeps it by construction.
    val (name, size) = queried ?: (null to -1L)
    return (name ?: uri.lastPathSegment) to size
}

// The sniff of one direct file (a single pick or a multi-pick
// settle): the file is already on disk behind its uri, so no temp
// copy is needed the way an archive entry's is. Batch prep's retry of an
// unsettled multi-pick entry sniffs the same way in BatchPrep.
private suspend fun sniffDirectNds(ctx: Context, uri: Uri): NdsSniffResult =
    runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(uri) }
        .getOrElse { NdsSniffResult.Failed(it.message ?: "NDS sniff failed") }

// Whether an incoming VIEW delivery is a ROM bundle bound for the
// Pack tab (Q3): by bundle name when the provider gives one, else
// by content -- a renamed bundle (tar content, any extension) is
// settled by its first 512-byte tar header alone (a ROM/container
// file's first block does not parse as one), so the probe never
// lists or sniffs-enriches the whole archive the Pack pick then
// lists exactly once. A failed name query falls back to the
// uri's last segment for the name check (the resolvePickIo
// shape), so only a failed content read settles nothing (null,
// logged here or in isBundlePrefix): the caller drops the
// delivery with the incoming_open_failed toast instead of
// forwarding it as a settled non-bundle on a transient provider
// error, or leaving it pending where no effect key would ever
// re-probe it.
internal suspend fun isIncomingBundle(ctx: Context, uri: Uri): Boolean? {
    val name = runCatchingCancellable {
        DocumentFile.fromSingleUri(ctx, uri)?.name
    }.getOrNull() ?: uri.lastPathSegment
    if (name != null && name.isBundleName()) return true
    return try {
        Cia3ds.get(ctx).isBundlePrefix(uri)
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        Log.e(TAG, "incoming bundle probe failed", t)
        null
    }
}

sealed interface PendingSpaceWarning {
    val available: Long
    val needed: Long

    // inputBytes is the size the space check already queried for
    // the input: Continue hands it to the launch instead of
    // querying the provider again.
    data class Single(
        val output: Uri,
        val inputBytes: Long,
        override val available: Long,
        override val needed: Long,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
    ) : PendingSpaceWarning
    data class Batch(
        val tree: Uri,
        override val available: Long,
        override val needed: Long,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
    ) : PendingSpaceWarning
}

// A start cleared by the ViewModel's async space check (or a
// finished batch prep) that the composable must perform with its
// current notification launcher and bound service: handing a
// composition lambda or a tap-time service into a viewModelScope
// coroutine would call them after an async gap, when the launcher
// may be unregistered and the service destroyed. The composable
// consumes the event synchronously (see the pendingStart effect).
sealed interface PendingStart {
    // inputBytes is the size the space check already charged.
    // format/ndsFormat are the tap-time snapshot the check charged
    // for (see onSingleOutputPicked): dispatch runs exactly that
    // job, never a later chip position. ignoreLowSpace is only
    // set by a low-space Continue consumption, never by a check
    // that cleared.
    data class Single(
        val output: Uri,
        val inputBytes: Long,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
        val ignoreLowSpace: Boolean = false,
    ) : PendingStart
    data class BatchTree(
        val template: String,
        val tree: Uri,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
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

// The skipped-entry names for the archive log line, capped so a
// huge archive cannot flood it: the first 20 names in scan order,
// then the caller's "+N more" for the rest (the tile already
// carries the total count).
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

// The ? help button every help row shares: the outlined-?
// icon at 20.dp inside a standard IconButton (its 48.dp touch
// target), labelled for accessibility by the caller.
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

// The dialog every ? opens: its title, one paragraph per help
// line, and the usual OK dismiss. With hangingIndent, a line
// starting "• " is a bullet: the bullet stands alone and the
// text after it wraps under itself, not under the bullet, at a
// narrow width.
@OptIn(ExperimentalLayoutApi::class)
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
            // Bounded and scrollable: the dialog measures its
            // buttons and title first and gives the text only the
            // remaining window height, so the longest help (the
            // accepted-formats list) would clip its last lines
            // unreachable in landscape without the bound -- the
            // cap (400dp, past the longest text at the default
            // font scale) is what the column scrolls inside, and
            // a shorter window binds it tighter still.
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
                            // One Text per word, trailing space
                            // included, in a flow row: a word
                            // (an extension like ".tar.zst") then
                            // wraps whole, so the line breaker can
                            // only break at the spaces between
                            // words, never inside a word after a
                            // '.'. The words' own semantics are
                            // replaced by the whole line's text,
                            // exactly as the single Text read.
                            val body = line.substring(2)
                            val words = body.split(" ")
                            FlowRow(
                                modifier = Modifier
                                    .weight(1f)
                                    .clearAndSetSemantics { text = AnnotatedString(body) },
                            ) {
                                words.forEachIndexed { index, word ->
                                    Text(
                                        text = if (index < words.lastIndex) {
                                            "$word "
                                        } else {
                                            word
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }
                    } else {
                        Text(line, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
    )
}

// One output-format section: its heading and selector, with the
// per-format explanations in a help dialog instead of under the
// chips. When the shortened heading ("3DS Output:"), the selector
// and the help button all fit the available width on one row they
// share it -- heading left, selector after it, help at the row's
// end; otherwise the heading keeps its full wording over the
// centred selector, as before. The fit is decided in the single
// measure pass below -- heading width from the text measurer,
// selector and help button from measuring them loose, before any
// heading text is composed -- so the first frame already has its
// final height and nothing below the heading jumps when the row
// enters composition. Neither measured width depends on the
// layout chosen -- the selector is the same row either way -- so
// the decision settles instead of flipping back and forth, and a
// larger font scale breaks to the stacked layout sooner.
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
    // Read here, in composition: the measure pass below is not a
    // composable context, and the heading style is a composition
    // local.
    val labelStyle = MaterialTheme.typography.labelLarge
    SubcomposeLayout(modifier = Modifier.fillMaxWidth()) { constraints ->
        val maxWidth = constraints.maxWidth
        // The selector and the help button first, measured loose
        // at the available width: their widths decide the layout
        // (the shorter heading's from the text measurer, as the
        // inline row's fit has always been decided), and neither
        // depends on the layout chosen, so the decision below
        // needs no second pass.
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

// The one 3DS output selector. Shared by the single-file and
// multi-pick layouts so the row reads and behaves identically in
// both (see FormatSection for the inline/stacked choice). A flow
// row, not a plain row: just over the wide breakpoint the
// controls card is narrow, and three chips that do not fit must
// wrap instead of clipping the last one off the card's edge.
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

// The one NDS output selector, the NDS twin of ThreeDsFormatRow:
// the .nds/.dsi chips pick the extension, the Trim checkbox picks
// whether the output is cut down to the used size. A flow row
// like its twin: on a narrow controls card the Trim toggle wraps
// below the chips instead of clipping off the card's edge.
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
            // One toggleable row: the checkbox and its label are a
            // single 48dp-tall target, locked while a job runs
            // like the chips beside it.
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

