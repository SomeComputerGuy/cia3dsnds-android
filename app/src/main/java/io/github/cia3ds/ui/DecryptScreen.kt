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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import io.github.cia3ds.util.isNdsRomName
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
import io.github.cia3ds.util.prepareWiiuFolderForProbe
import io.github.cia3ds.util.wiiuTreeDisplayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale

enum class InputMode { None, SingleFile, Archive, MultiPick, WiiuFolder }


// Why a Wii U probe settled without an info the card can show:
// the engine or provider could not read the input (Engine), the
// probe settled the disc but its structure failed (Corrupt), or
// the input is not a Wii U image at all (NotDisc). The card and
// the pill name each in one short line; the probe's detail stays
// in the log.
enum class WiiuProbeFailure { Engine, Corrupt, NotDisc }

// The failure a settled probe info carries, or null when it
// settled a usable disc or folder.
internal fun wiiuProbeFailureFor(info: WiiuInfo): WiiuProbeFailure? = when {
    !info.isWiiu -> WiiuProbeFailure.NotDisc
    info.state == WiiuProbeState.Corrupt -> WiiuProbeFailure.Corrupt
    else -> null
}

// Which single Wii U input a settled failure belongs to, derived
// once from the state (the screen body, the bottom bar and the
// preview card all read the same derivation, so the pill label,
// the retry row and the card icon cannot drift apart): a disc
// image whose probe failed (Disc), or a title folder whose
// probe failed or that settled as no title (Folder).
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

// The preview card's red-X mark, from the same state: a disc
// that is not a Wii U image at all (NotDisc), or a folder that
// settled as no title (its folderError is set; a folder still
// probing has neither a failure nor an error, so it never marks
// -- pending is not settled-not-a-title).
internal fun wiiuUnsupportedMarkOf(
    inputMode: InputMode,
    info: WiiuInfo?,
    failure: WiiuProbeFailure?,
    folderError: String?,
): Boolean = info == null &&
    (failure == WiiuProbeFailure.NotDisc ||
        (inputMode == InputMode.WiiuFolder && folderError != null))

// Which failure line a settled Wii U failure shows, derived once
// from the same state wiiuFailureKindOf reads, so the preview
// card and the bottom-bar pill read one mapping and cannot drift
// (a corrupt folder settle and a corrupt disc settle each keep
// their own line; an unreadable folder/disc keeps its own too).
// FolderMessage is the settle's own folderError text (the
// not-a-title / pick-one lines), carried separately because it is
// already a localized string on the state.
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

// Whether a key-store change cannot change this settle, so the
// revision watch skips its re-probe (the manual retry still
// re-checks): a settled installed folder (it needs no keys), a
// disc or folder probe that settled NotDisc/Corrupt (no key
// change alters a structural verdict), a folder that settled
// as no title, and an installed folder still pending or failed
// (its kind is known, and it needs no keys either way).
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

// A fingerprint of the candidate keys/title IDs a probe ran with:
// a key-store revision bump that leaves this unchanged (the
// probe's own match recording, a label-only edit) cannot change
// a probe outcome, so the revision watch skips its re-probe; one
// that changes it (a key added, deleted or re-titled) re-probes.
// Pure over the candidate lists, so it is unit-tested; never
// logged (the lists hold key material).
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

// skipped in the tile's file list: a .zip (never expanded inside a
// multi-pick), a Wii U image (picked one at a time instead) or an
// unsupported name.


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
// inside a multi-pick), a Wii U image (picked one at a time
// instead) or an unsupported name. Carries the Uri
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
    val isWiiu: Boolean = false,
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
    var inputMode by mutableStateOf(InputMode.None)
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
    private val multiPickPreviewSemaphore = Semaphore(3)
    // The in-flight preview fetches, by Uri, kept like the scans so
    // a new input (or a tile's removal) cancels them outright:
    // queued fetches must not keep opening discarded files while
    // blocking the new input's fetches on the semaphore. The
    // entry checks at each landing stay as backstop.
    private val multiPickPreviewJobs = mutableMapOf<Uri, Job>()
    var format by mutableStateOf(OutputFormat.Cia)
    var ndsFormat by mutableStateOf(NdsOutputFormat.Nds)
    // The chosen Wii U output for a Wii U single file. WUA is the
    // default for both containers; the other chip is the container
    // conversion (WUX for a .wud input, WUD for a .wux one).
    var wiiuFormat by mutableStateOf(WiiuOp.Wua)
    // The settled Wii U probe for the current single file (a .wud/
    // .wux pick): null until a probe settles one, and again when a
    // probe fails (see wiiuProbeFailure -- those show the same
    // unsettled/failed treatment as a failed NDS sniff: verdict
    // stays Unknown, the retry re-probes). Never carries key
    // material: indices into the key store's candidates only.
    var wiiuInfo by mutableStateOf<WiiuInfo?>(null)
    var wiiuProbeFailure by mutableStateOf<WiiuProbeFailure?>(null)
    // The settled probe's disc icon, decoded off the main thread
    // when the probe settled (see probeWiiuAndApply): the card
    // shows it as-is and never decodes in composition.
    var wiiuIcon by mutableStateOf<Bitmap?>(null)
    // "Still no matching key" after a tap on the greyed Wii U run
    // button re-probed without a match (see onWiiuBlockedTap).
    var wiiuKeyFeedback by mutableStateOf<String?>(null)
    // Names of .wud/.wux entries skipped out of a picked zip (a zip
    // never batches a Wii U image; pick it on its own instead).
    var skippedWiiuNames by mutableStateOf<List<String>>(emptyList())
    // The picked Wii U title folder (InputMode.WiiuFolder): its
    // tree Uri, display name, detected kind and listed size. The
    // settled folder probe lands in wiiuInfo like a disc's (its
    // container is Nus/Folder); a folder that is no title keeps
    // wiiuFolderError (the card's subtitle) with no probe info.
    // The output is always WUA (wiiuFormat stays Wua): a folder
    // has no container conversion like a disc image does.
    var wiiuFolderUri by mutableStateOf<Uri?>(null)
    var wiiuFolderName by mutableStateOf<String?>(null)
    var wiiuFolderKind by mutableStateOf<WiiuFolderKind?>(null)
    var wiiuFolderSize by mutableStateOf(0L)
    var wiiuFolderError by mutableStateOf<String?>(null)
    private var wiiuRevisionJob: Job? = null
    // The Wii U probe's own job slot (not the NDS sniff's): one
    // probe runs at a time here. A probe requested while one is in
    // flight does not cancel it -- it sets wiiuProbePending, and the
    // running loop re-probes once with fresh candidates after the
    // in-flight probe settles (see startWiiuProbe). wiiuSettledCallback
    // is the latest non-null completion callback a caller left: a
    // blocked-button tap arriving mid-probe replaces it, and the loop
    // invokes it once with the freshest settled info.
    private var wiiuProbeJob: Job? = null
    private var wiiuProbePending = false
    private var wiiuSettledCallback: ((WiiuInfo?) -> Unit)? = null
    // The fingerprint of the candidates the latest probe ran with
    // (see wiiuCandidatesFingerprint): the revision watch
    // re-probes only when a store change actually moved it, which
    // is what tells the probe's own match recording (same keys,
    // same title IDs) apart from a genuine key change without
    // predicting the revision the recording will produce.
    private var probedCandidatesHash: Long? = null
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
    var isRunning by mutableStateOf(false)
    var runningJob by mutableStateOf<Job?>(null)
    // True while this state's single-file fields should mirror a
    // job running in the foreground service (set at launch or when
    // a running job is adopted after relaunch, cleared by
    // resetRuntime): a finished job the service still holds must
    // not resurrect onto a newly picked input.
    var singleJob by mutableStateOf(false)
    // True while this state's batch view should show a batch job
    // the service holds (set at batch launch or when a held batch
    // state is adopted after relaunch, cleared by resetRuntime):
    // a finished batch the service still holds must not show on a
    // newly picked input. The batch twin of singleJob.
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
    var preparingBatch by mutableStateOf(false)
    // The one input-lock rule: while a job (or batch prep) runs, a
    // space preflight is unconsumed, or an Add files gather is still
    // collecting its picks, the input cannot change. Every entry
    // that replaces or appends to the input derives its guard from
    // this (plus its own scan/sniff window), never re-lists it.
    val inputLocked: Boolean
        get() = isRunning || jobRunning || preparingBatch || checkingSpace ||
            additionalAccepting || packRunning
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
    // verticalScroll column, where it is measured whole whatever
    // the viewport shows) and the pinned per-pick messages' height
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
        if (read.resynced) batchLogLines.clear()
        if (read.lines.isNotEmpty()) batchLogLines.addAll(read.lines)
        batchLogSeen = read.cursor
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

    // True once the last finished job on the current input produced
    // at least one Success (a single job's result, or any batch
    // item's): the left panel's bottom button then offers Clear all
    // instead of adding more files. An AlreadyDecrypted skip is not
    // a success. A cancelled batch carries the results it finished
    // before the cut (BatchState.Cancelled), so a batch stopped by
    // the user or cut by the foreground time limit after some items
    // succeeded reads as a success here too, and one stopped before
    // any item finished reads as none. Cleared with the finished
    // display itself (resetRuntime, via every new input): a new
    // pick or a new run returns the button to its normal state.
    fun hasSuccessfulRun(): Boolean =
        lastResult is DecryptResult.Success ||
            finishedBatchResults?.any { it.result is DecryptResult.Success } == true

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

    fun resetForNewInput() {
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
        wiiuInfo = null
        wiiuProbeFailure = null
        wiiuIcon = null
        wiiuKeyFeedback = null
        wiiuFormat = WiiuOp.Wua
        skippedWiiuNames = emptyList()
        wiiuFolderUri = null
        wiiuFolderName = null
        wiiuFolderKind = null
        wiiuFolderSize = 0L
        wiiuFolderError = null
        val cancelledScanJob = archiveScanJob
        archiveScanJob?.cancel()
        archiveScanJob = null
        // The pick's staged copy ends with the pick: a replaced
        // archive's stage is deleted here, not left for the next
        // scan's sweep. A session a job took was already dropped
        // at hand-off (that job closes it at its end), so this
        // closes only a session this pick still owned (its scan
        // or prep made it, but no job started); close is
        // idempotent. The close settles the cancelled scan first
        // and runs on IO: close() deletes staged files and closes
        // held ZipFiles under the session the scan (or its retry,
        // held in the same archiveScanJob field) is still reading,
        // and file deletes must never sit on this calling thread.
        // The session reference drops synchronously below, so the
        // next pick creates a fresh one while this close runs.
        val closingSession = archiveSession
        archiveSession = null
        if (closingSession != null) {
            viewModelScope.launch {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { cancelledScanJob?.join() }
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
        multiPickPreviews.clear()
        multiPickPreviewLoading.clear()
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
        resetRuntime()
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

    // The current input is a single Wii U image whose probe has
    // settled: the Wii U card and format row show, the 3DS/NDS rows
    // and the unsettled treatment do not.
    fun isWiiuSingle(): Boolean =
        (inputMode == InputMode.SingleFile &&
            singleFileName?.isWiiuImageName() == true && wiiuInfo != null) ||
            (inputMode == InputMode.WiiuFolder &&
                wiiuFolderUri != null && wiiuInfo != null)

    // The settled Wii U failure of the current single input, if
    // any (see wiiuFailureKindOf): the one derivation the screen
    // body and the bottom bar read.
    fun wiiuFailureKind(): WiiuFailureKind? = wiiuFailureKindOf(
        inputMode, singleFileName, wiiuInfo, wiiuProbeFailure, wiiuFolderError,
    )

    // The settled failure's message kind (see wiiuFailureTextOf):
    // the card and the pill both render this one derivation.
    fun wiiuFailureText(): WiiuFailureText? = wiiuFailureTextOf(
        wiiuFailureKind(), wiiuProbeFailure, wiiuFolderError,
    )

    // Whether the preview card shows its red-X unsupported mark
    // for the current single input (see wiiuUnsupportedMarkOf).
    fun wiiuShowUnsupportedMark(): Boolean =
        wiiuUnsupportedMarkOf(inputMode, wiiuInfo, wiiuProbeFailure, wiiuFolderError)

    // The estimated output size of the chosen Wii U job, from the
    // settled probe (see wiiuSpaceDestBytes): the space preflight's
    // destination charge, carried on the BatchItem to the service.
    // A zero estimate charges the input-size fallback (see
    // wiiuChargedDestBytes), the same charge the service applies.
    fun wiiuOutputBytesEstimate(): Long {
        val info = wiiuInfo ?: return 0L
        val estimate = wiiuSpaceDestBytes(
            wiiuFormat, info.dataBytes, info.imageSize,
            // A title's fileCount is -1 when its folder listing
            // failed: it counts no files, never a negative charge.
            info.titles.sumOf { it.fileCount.coerceAtLeast(0) },
        )
        val fallbackSize = if (inputMode == InputMode.WiiuFolder) {
            wiiuFolderSize
        } else {
            singleFileSize
        }
        return wiiuChargedDestBytes(estimate, fallbackSize)
    }

    // The {name} for a Wii U output: the first title's name (else its
    // short name, else the product code), sanitised for a file name,
    // falling back to the input file's stem when the probe knows
    // neither.
    fun wiiuOutputBaseName(): String {
        val info = wiiuInfo
        val fromTitle = info?.titles?.firstOrNull()
            ?.let { it.name.ifBlank { it.shortName } }
            ?.trim()
            ?.filterNot { it == '/' || it == '\\' || it.isISOControl() }
            ?.trim()
            .orEmpty()
        if (fromTitle.isNotBlank()) return fromTitle
        val product = info?.productCode?.trim().orEmpty()
        if (product.isNotBlank()) return product
        return singleFileName?.substringBeforeLast('.')
            ?: wiiuFolderName?.trim()?.ifBlank { null }
            ?: "decrypted"
    }

    // The profile fields of a fetched preview, as the header-only
    // CiaProfile the already-decrypted decision and the batch
    // items carry: the preview already sniffed this file, so its
    // profile is handed along instead of sniffing the same uri
    // again downstream.
    private fun GamePreview.toCiaProfile(): CiaProfile = CiaProfile(
        kind = kind,
        alreadyDecrypted = alreadyDecrypted,
        isNcsd = isNcsd,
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
        // The tap-time Wii U snapshot (see PendingStart.Single):
        // dispatch runs exactly this op and estimate, never a
        // later chip position or a re-derived estimate.
        wiiuOp: WiiuOp?,
        wiiuOutputBytes: Long,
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
                val name = singleFileName ?: "input"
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
                    isThreeDsRom = name.isThreeDsRomName(),
                    // A settled Wii U single: the service dispatches
                    // on the tap-time snapshotted op and estimate
                    // (never the live chip, never a re-derived
                    // estimate) and re-reads the key candidates at
                    // run time (keys never ride on the item).
                    wiiuOp = wiiuOp.takeIf { isWiiuSingle() },
                    wiiuOutputBytes = if (isWiiuSingle()) wiiuOutputBytes else 0L,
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
                BatchItem(
                    source = BatchSource.ArchiveEntry(
                        archiveUri, pickedArchiveName ?: "archive", entry.name, entry.index,
                        entry.kind, session = archiveSessionOrCreate(),
                    ),
                    output = outUri,
                    displayName = "${pickedArchiveName ?: "archive"} / $entryBase",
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
            InputMode.WiiuFolder -> {
                val treeUri = wiiuFolderUri ?: return
                BatchItem(
                    // A picked title folder is its own source kind:
                    // the service rebuilds the title from the tree
                    // at run time (files stream through the folder
                    // access, never carried as bytes) and writes
                    // WUA only. The kind is the pick-time detection.
                    source = BatchSource.Folder(treeUri, wiiuFolderKind),
                    output = outUri,
                    displayName = wiiuFolderName ?: "folder",
                    // The listed folder size the space preflight
                    // charged (the tap-time snapshot, see
                    // PendingStart.Single) when the probe reported
                    // no estimate.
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
    private fun deleteOutputAsync(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(NonCancellable + Dispatchers.IO) {
                runCatching { DocumentFile.fromSingleUri(appContext, uri)?.delete() }
            }
            result.exceptionOrNull()?.let {
                Log.e(TAG, "decrypt output delete failed", it)
            }
            if (result.getOrNull() == false) {
                Log.e(TAG, "decrypt output delete refused")
            }
        }
    }

    // The batch twin of deleteOutputAsync: prep-created outputs a
    // dispatch will never own (a superseded pending start, a
    // service refusal at dispatch) are taken back on IO, under
    // NonCancellable for the same reason.
    private fun deleteOutputsAsync(items: List<BatchItem>) {
        viewModelScope.launch {
            withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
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
        // no native preview parse until the user taps the tile's
        // retry (see the Supported branch). Picker deliveries (the
        // default) preview at once, as before.
        fromViewDelivery: Boolean = false,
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
            resetForNewInput()
            inputMode = InputMode.MultiPick
            startMultiPickScan(uris)
            return
        }
        val uri = uris.single()
        acceptJob = viewModelScope.launch {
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
                    startArchiveScan(uri, name)
                }
                PickFileKind.Supported, PickFileKind.WiiuImage -> {
                    resetForNewInput()
                    inputMode = InputMode.SingleFile
                    singleFileUri = uri
                    singleFileName = name
                    singleFileSize = size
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
                        startArchiveScan(uri, name)
                    } else {
                        singleFileError = appContext.getString(unsupportedErrorRes)
                    }
                }
            }
        }
    }

    // A picked Wii U title folder (the tree picker forwards only
    // the Uri): the display name is read on IO, the folder
    // installs as the current input, and its probe (detection,
    // title build, then the native folder probe) runs through
    // the same probe slot as a disc's. No persistable grant is
    // taken: the read grant covers the job itself. Like
    // acceptPickedUris, the accept runs in the one acceptJob slot
    // and a prior in-flight accept is cancelled synchronously at
    // entry, before any IO: while its name query runs nothing is
    // installed yet, so a later explicit pick (file or folder)
    // must win even when the earlier pick's slow provider answers
    // during the later pick's query -- the generation check below
    // (and resetForNewInput's cancel of acceptJob) stays as
    // backstop for a cross-type pick.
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
            resetForNewInput()
            inputMode = InputMode.WiiuFolder
            wiiuFolderUri = treeUri
            wiiuFolderName = name
            // Until the probe settles, mark it detecting so the
            // unsettled state never flashes as a failure for a
            // just-picked folder (as for a single file).
            previewLoading = true
            ensureWiiuRevisionWatch()
            startWiiuProbe()
        }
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
                    Triple(uri, name ?: uri.lastPathSegment ?: "", size)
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
                            uri, singleFileName ?: "", singleFileSize, ndsVerdict,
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
        // A Wii U image or a picked title folder gets the Wii U
        // probe instead of the NDS sniff and the 3DS preview (its
        // own card, row and run button), plus the key-store
        // revision watch that re-probes it when the stored keys
        // change. This dispatch comes before the single-file-uri
        // guard below: a folder input never sets singleFileUri, so
        // guarded on it the folder probe (and its retry) would be
        // unreachable. The failed-probe retry is this same entry
        // point.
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
                val preview = withContext(Dispatchers.IO) {
                    runCatchingCancellable { Cia3ds.get(appContext).preview(uri) }
                        .getOrNull()
                }
                if (inputGeneration != sniffGeneration) return@launch
                gamePreview = preview
                singlePreviewFetched = true
            }
            previewLoading = false
        }
    }

    // One Wii U probe of the current single file, applied to the
    // state: returns the settled info, or null when the probe
    // failed to settle one (those set wiiuProbeFailure -- Engine,
    // Corrupt or NotDisc -- and clear wiiuInfo, so the screen
    // shows the failed/unsettled treatment and the retry
    // re-probes). Generation-guarded like the sniff: a result
    // landing after an input change is dropped. The settled info
    // is published first (its icon decoded on IO beside it), then
    // its matched keys are recorded in one batched store call
    // (see recordWiiuMatches): the card shows the match at once,
    // and the recording's revision bump cannot re-probe this
    // probe because the candidate fingerprint it ran with is
    // unchanged by recording (see wiiuCandidatesFingerprint). The
    // store and the probe each switch to IO themselves; this
    // runs in viewModelScope. CancellationException propagates.
    private suspend fun probeWiiuAndApply(generation: Int): WiiuInfo? {
        val store = WiiuKeyStore.get(appContext)
        val candidates = store.candidates()
        if (inputGeneration == generation) {
            probedCandidatesHash = wiiuCandidatesFingerprint(
                candidates.dbKeys, candidates.titleIds,
            )
        }
        val probe: WiiuProbe = if (inputMode == InputMode.WiiuFolder) {
            // A picked title folder: detect and prepare it on IO
            // (one root listing per probe, so a folder changed
            // since the pick is seen as it is now), then probe it
            // -- a NUS folder natively over its built title, an
            // installed folder in Kotlin from its identity files
            // alone (no whole-tree walk; the run enumerates).
            // A folder that is no title (or a parent of titles)
            // settles here with its message on the card, no probe
            // info: the retry re-detects.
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
                    // The size is the run's to measure (the probe
                    // does not walk the tree); the service charges
                    // the size its own run-time build enumerates.
                    wiiuFolderSize = 0L
                    wiiuFolderError = null
                    WiiuProbe.Parsed(prep.info)
                }
                WiiuFolderProbePrep.NotTitle, WiiuFolderProbePrep.SeveralTitles -> {
                    if (inputGeneration != generation) return null
                    wiiuFolderError = appContext.getString(
                        if (prep == WiiuFolderProbePrep.NotTitle) {
                            R.string.wiiu_folder_not_title
                        } else {
                            R.string.wiiu_folder_pick_one
                        },
                    )
                    wiiuInfo = null
                    wiiuProbeFailure = null
                    wiiuIcon = null
                    wiiuKeyFeedback = null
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
                Log.e(TAG, "ERR: Wii U probe failed: ${probe.reason}")
                wiiuInfo = null
                wiiuProbeFailure = WiiuProbeFailure.Engine
                // This settle's own cause only: a folder error
                // from an earlier settle must not outlive it on
                // the card and the pill.
                wiiuFolderError = null
                wiiuIcon = null
                wiiuKeyFeedback = null
                null
            }
            is WiiuProbe.Parsed -> {
                val info = probe.info
                val failure = wiiuProbeFailureFor(info)
                if (failure != null) {
                    Log.e(TAG, "ERR: Wii U probe did not settle a disc: state=${info.state} failure=$failure")
                    wiiuInfo = null
                    wiiuProbeFailure = failure
                    wiiuFolderError = null
                    wiiuIcon = null
                    wiiuKeyFeedback = null
                    null
                } else {
                    // The disc icon decodes here, on IO, from the
                    // settled probe -- never in composition on the
                    // main thread (see wiiuIcon).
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

    // Probe the current Wii U single file in its own job slot: at
    // pick time, on the failed-probe retry, on a key-store revision
    // change (ensureWiiuRevisionWatch) and on a tap of the greyed
    // run button (onWiiuBlockedTap). A probe requested while one is
    // already in flight never cancels it: it sets the pending flag
    // (and, when it carries a completion callback, becomes the
    // callback the loop invokes), and the running loop re-probes
    // once with fresh candidates after the in-flight probe settles.
    // The previous settled info stays on screen while a re-probe
    // runs; previewLoading gates the start button meanwhile and is
    // cleared by this probe's own finally, under its own generation
    // check, so a superseded probe cannot clear it underneath the
    // probe that replaced the input.
    fun startWiiuProbe(onSettled: ((WiiuInfo?) -> Unit)? = null) {
        if (singleFileUri == null && wiiuFolderUri == null) return
        if (wiiuProbeJob?.isActive == true) {
            wiiuProbePending = true
            if (onSettled != null) wiiuSettledCallback = onSettled
            return
        }
        val probeGeneration = inputGeneration
        if (onSettled != null) wiiuSettledCallback = onSettled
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
                        // The engine load (Cia3ds.get) or the candidate
                        // read failing before the probe could run: the
                        // same failed treatment as a failed probe.
                        if (inputGeneration == probeGeneration) {
                            Log.e(TAG, "ERR: Wii U probe failed", t)
                            wiiuInfo = null
                            wiiuProbeFailure = WiiuProbeFailure.Engine
                            wiiuFolderError = null
                            wiiuIcon = null
                            wiiuKeyFeedback = null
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

    // Record the keys a settled probe matched: the disc key by trial
    // decryption, and each title key a TID-matched database row
    // supplied directly. A title matched through the bundled common
    // key records nothing (it is no database row). All matches go
    // in one batched store call: the store writes once, bumps the
    // revision at most once, and leaves an unchanged row alone, so
    // this caller needs no unchanged-row guard of its own. A failed
    // recording never reaches the caller (see the catch below).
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
        // Recording is bookkeeping on a result that has already
        // settled: a failed write (storage full, keys.json
        // unreadable) must not turn the settled probe into a
        // failed one here, so it is logged and dropped, and the
        // probe result standing in wiiuInfo carries the match.
        try {
            store.recordMatches(matches)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "ERR: recording Wii U probe matches failed", e)
        }
    }

    // Re-probe the current Wii U single whenever the stored keys
    // actually change (keys added, deleted or re-titled): a disc
    // that could not decrypt a moment ago may match now, without
    // the user re-picking it. A bump that leaves the candidate
    // fingerprint unchanged -- the probe's own match recording,
    // a label-only edit -- cannot change a probe outcome and is
    // skipped (see wiiuCandidatesFingerprint), as is any bump
    // whose settle no key change can alter (see
    // wiiuSettleKeyIndependent: a settled installed folder, a
    // structural NotDisc/Corrupt verdict, a folder that is no
    // title, an installed folder still pending or failed; the
    // manual retry re-checks those). A
    // bump landing while a probe runs coalesces into that
    // probe's pending re-probe instead of cancelling it (see
    // startWiiuProbe). Collected in the ViewModel while a Wii U
    // file is selected; resetForNewInput cancels it on every
    // input change, and each probe is generation-guarded like
    // the sniff. The first collected value is the revision at
    // watch start (StateFlow replays it) and is not a change.
    private fun ensureWiiuRevisionWatch() {
        if (wiiuRevisionJob?.isActive == true) return
        val watchGeneration = inputGeneration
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
                    Log.e(TAG, "ERR: Wii U candidate fingerprint failed", t)
                    null
                }
                if (inputGeneration != watchGeneration) return@collect
                if (hash != null && hash == probedCandidatesHash) return@collect
                startWiiuProbe()
            }
        }
    }

    // A tap on the greyed Wii U run button (WUA chosen, no key
    // match yet): re-probe with the current keys; a now-ready disc
    // continues into the normal output-picker flow (onReady), a
    // settled-but-unmatched one leaves "Still no matching key" under
    // the button. A failed or corrupt re-probe leaves no such text:
    // the failed-probe treatment under the card already says why.
    // Runs through the one probe helper (startWiiuProbe), so a tap
    // landing mid-probe coalesces instead of cancelling it.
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
        val inputBytes = when (inputMode) {
            InputMode.SingleFile -> singleFileSize
            InputMode.WiiuFolder -> wiiuFolderSize
            else -> archiveEntries.firstOrNull()?.size ?: -1L
        }
        val spaceName = singleFileName ?: wiiuFolderName
            ?: archiveEntries.firstOrNull()?.name ?: "input"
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
        // A Wii U single charges the estimated output alone (no
        // cache staging; see wiiuSpaceDestBytes), snapshotted at
        // the tap like the verdict flags above -- the op beside
        // its estimate, so a chip change while the check runs
        // cannot switch the dispatched job to the other Wii U op.
        val wiiuDestBytes = wiiuOutputBytesEstimate().takeIf { isWiiuSingle() }
        val capturedWiiuOp = wiiuFormat.takeIf { isWiiuSingle() }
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
                    // A Wii U single charges the estimated output
                    // alone (no cache staging; see
                    // wiiuSpaceDestBytes), snapshotted at the tap.
                    val (spaceCacheBytes, spaceDestBytes) = if (wiiuDestBytes != null) {
                        0L to wiiuDestBytes
                    } else spaceChargeBytes(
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
                    // write it -- take it back.
                    deleteOutputAsync(outUri)
                    tookBack = true
                    return@launch
                }
                if (check is SpaceCheckResult.Low) {
                    Log.e(TAG, lowSpaceLogLine(inputBytes, check.needed, check.available))
                    pendingLowSpace = PendingSpaceWarning.Single(
                        outUri, inputBytes, check.available, check.needed,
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
                if (!produced && !tookBack) {
                    deleteOutputAsync(outUri)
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
                            // Wii U images inside the archive are
                            // partitioned out as skipped (listed
                            // under the archive tile, one at a time,
                            // like a multi-pick); the batch keeps
                            // only the 3DS/NDS entries.
                            skippedWiiuNames = scan.skippedEntryNames
                                .filter { it.isWiiuImageName() }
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
                                        archiveName ?: "?",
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
                        Triple(uri, name ?: uri.lastPathSegment ?: "", size)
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
                                isWiiu = index in split.skippedWiiuIndices.toSet(),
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
                multiPickPreviewLoading[entry.uri] != true
        }
        pending.forEach { entry ->
            multiPickPreviewLoading[entry.uri] = true
            var previewJob: Job? = null
            previewJob = viewModelScope.launch {
                try {
                    val preview = multiPickPreviewSemaphore.withPermit {
                        runCatchingCancellable { Cia3ds.get(appCtx).preview(entry.uri) }
                            .getOrNull()
                    }
                    if (inputGeneration == loadGeneration &&
                        multiPickPreviewJobs[entry.uri] === previewJob &&
                        entry.uri !in multiPickPreviews
                    ) {
                        multiPickPreviews[entry.uri] = preview
                    }
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    Log.e(TAG, "multi-pick preview failed", t)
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
                resetForNewInput()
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
        // cancels the retry too, and a relaunch replaces it.
        archiveScanJob?.cancel()
        val session = archiveSessionOrCreate()
        var retryJob: Job? = null
        retryJob = viewModelScope.launch {
            try {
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
    ) {
        // One batch entry point for both batch inputs: an archive (its
        // entries) and a multi-pick (its direct files). Each prep
        // settles unsettled verdicts and names its outputs the same
        // way; only the item source differs.
        val archiveName = pickedArchiveName ?: "archive"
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
            try {
                val prep = withContext(Dispatchers.IO) {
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
                val items = prep
                // Prep created the (empty) outputs; if it returns into
                // an already-cancelled job, or the input has since
                // changed, nothing will dispatch these items, so take
                // the files back instead of leaving them in the folder.
                try {
                    currentCoroutineContext().ensureActive()
                    if (inputGeneration != prepareGeneration) {
                        withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                        return@launch
                    }
                } catch (t: CancellationException) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                    throw t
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
                            )
                        } ?: current
                    }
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
                pendingStart = PendingStart.PreparedBatch(items, capturedFormat, capturedNdsFormat)
            } catch (t: CancellationException) {
                if (inputGeneration == prepareGeneration) {
                    appendLogLine(appContext.getString(R.string.single_cancelled), scrollToEnd = true)
                }
                throw t
            } catch (t: Throwable) {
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
            InputMode.WiiuFolder -> state.startSingleSniff()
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

    // The Wii U title-folder picker, beside the file picker: the
    // callback only forwards the tree Uri (acceptance runs its
    // detection and probe on IO in the state).
    val pickWiiuFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) state.acceptWiiuFolder(uri)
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
    ) {
        requestNotificationsIfNeeded()
        state.startBatch(service, outputTemplateState.value, uri, format, ndsFormat)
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
                    pending.format, pending.ndsFormat,
                    pending.wiiuOp, pending.wiiuOutputBytes,
                    pending.ignoreLowSpace,
                )
            }
            is PendingStart.BatchTree -> {
                requestNotificationsIfNeeded()
                state.startBatch(
                    boundService, pending.template, pending.tree,
                    pending.format, pending.ndsFormat,
                )
            }
            is PendingStart.PreparedBatch ->
                state.dispatchPreparedBatch(boundService, pending.items, pending.format, pending.ndsFormat)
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
        // loaded (the pick button shows then). It follows the same
        // disabled predicate as the pickers, and stays disabled
        // while a scan/sniff for the showing input is still running
        // -- including an append still gathering ahead of its scan,
        // before multiPickScanning rises -- so an append cannot
        // start in either window and cancel the scan it would
        // supersede.
        val showInputButton = when (inputMode) {
            InputMode.SingleFile -> singleFileUri != null
            InputMode.MultiPick -> multiPickEntries.isNotEmpty() || multiPickSkipped.isNotEmpty()
            else -> false
        }
        val inputButtonShowsClearAll = showInputButton && state.hasSuccessfulRun()
        val inputButtonEnabled = !inputSwitchDisabled && !multiPickScanning &&
            !(inputMode == InputMode.SingleFile && previewLoading)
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
            InputMode.WiiuFolder -> wiiuFolderUri != null
            // Also while the initial scan still runs: with no
            // entry landed yet the verdict is Unknown, and the
            // 3DS row must not render (enabled) under the
            // "Scanning..." tile for an archive that may be
            // all-NDS.
            InputMode.Archive -> archiveScanning || archiveEntryCount == 1
            InputMode.MultiPick -> false
            InputMode.None -> false
        } && state.effectiveNdsVerdict() == NdsVerdict.Unknown && state.wiiuInfo == null
        // A Wii U single whose probe failed is unsettled in the same
        // sense (its verdict stays Unknown), but it is not an NDS
        // question: its card already carries the Wii U failure line,
        // and below the card it gets only the retry re-probe. One
        // derivation for the retry row here and the pill label in
        // JobActionBar (see wiiuFailureKindOf).
        val wiiuFailure = state.wiiuFailureKind()
        val singleDetecting = singleUnsettled && (previewLoading || archiveScanning)
        // A refused archive scan has no entries to convert, so
        // neither format row applies to it. A completed scan with
        // no supported entries is the same state -- same tile, same
        // nothing-to-convert text -- so it earns the same bare tile
        // and no rows either.
        val archiveRefused = inputMode == InputMode.Archive && archiveScanRefusal != null
        val archiveEmpty = inputMode == InputMode.Archive && !archiveScanning &&
            archiveScanRefusal == null && archiveEntryCount == 0
        // A settled Wii U single: its own card and row, neither the
        // 3DS nor the NDS one (its verdict stays Unknown -- it is
        // a third family the NDS verdict does not describe).
        val showWiiuRow = state.isWiiuSingle()
        val wiiuInfo = state.wiiuInfo
        val showNdsRow = if (archiveRefused || archiveEmpty) false else if (isBatch) batchHasNds else state.isNds()
        val showThreeDsRow =
            if (archiveRefused || archiveEmpty) false else if (isBatch) batchHas3ds else !showNdsRow && !singleUnsettled && !showWiiuRow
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
                InputMode.WiiuFolder -> wiiuFolderUri != null && state.wiiuInfo != null
                InputMode.Archive -> pickedArchiveUri != null && archiveEntryCount > 0
                InputMode.MultiPick -> multiPickEntries.isNotEmpty()
                else -> false
            }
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
                        InputMode.WiiuFolder -> wiiuFolderName
                        InputMode.Archive -> archiveEntries.firstOrNull()?.name?.substringAfterLast('/')?.substringBeforeLast('.')
                        else -> null
                    } ?: "decrypted"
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

        // The per-pick message lines: a rejected pick, an archive
        // refusal or empty scan, a multi-pick with nothing to
        // convert, and the unsettled-verdict results. They render
        // pinned below the scrolling content in the controls card
        // (see controlsCard), just above its Add files / Clear all
        // button -- at the bottom of the card when there is no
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
                    if (!multiPickScanning && multiPickEntries.isEmpty()) {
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
                    // A failed Wii U probe/folder keeps only its
                    // retry here: its card above already carries the
                    // failure line, so no second unsettled line.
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
                            stringResource(R.string.accepted_formats_wiiu),
                            stringResource(R.string.accepted_formats_archives),
                            stringResource(R.string.accepted_formats_compressed_archives),
                            stringResource(R.string.accepted_formats_compressed),
                        ),
                        onDismiss = { showAcceptedFormatsHelp = false },
                        hangingIndent = true,
                    )
                }
                OutlinedButton(
                    enabled = !inputSwitchDisabled,
                    onClick = { pickWiiuFolder.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.wiiu_pick_folder))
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
                    // Pending (still probing) shows the spinner and
                    // no failure line: the mapping is null until a
                    // settle derives one (see wiiuFailureTextOf).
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
                    GamePreviewCard(gamePreview, previewLoading, singleFileName ?: "?", clear)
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
                    title = pickedArchiveName ?: "?",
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
                    tileEntries.forEach { entry ->
                        key(entry.index) {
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
                threeDsEntries.forEach { entry ->
                    key(entry.uri) {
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
                ndsEntries.forEach { entry ->
                    key(entry.uri) {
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
                unknownEntries.forEach { entry ->
                    key(entry.uri) {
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
                multiPickSkipped.forEach { skipped ->
                    key(skipped.uri) {
                        val onClear = remember(skipped) {
                            { state.removeMultiPickSkipped(skipped) }
                        }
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
                            // Both skipped reasons are longer than
                            // a narrow tile is wide: let them wrap
                            // to two lines whole instead of
                            // ellipsising mid-word ("...on its own
                            // inst...").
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
                                onClick = onClear,
                                enabled = tileClearEnabled,
                            ),
                        )
                    }
                }
            } else {
                MetadataLine(metadata)
            }

            // Wii U images inside the archive, skipped one at a time
            // like a multi-pick's -- independent of which preview card
            // the surviving entry got, so a lone NDS entry's card
            // never swallows the skipped list (see startArchiveScan).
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

                if (showWiiuRow && wiiuInfo != null) {
                    WiiuFormatRow(
                        label = stringResource(R.string.format_label_wiiu),
                        op = wiiuFormat,
                        // A title folder converts to WUA only: no
                        // other-container chip (null).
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
                        // The input's bottom button, pinned under
                        // the scrolling tiles so it stays reachable
                        // however long the selection is: Add files
                        // appends to the selection showing above;
                        // once a run on this input succeeded it is
                        // Clear all instead, removing every tile
                        // (succeeded and failed alike).
                        OutlinedButton(
                            enabled = inputButtonEnabled,
                            onClick = {
                                if (inputButtonShowsClearAll) {
                                    resetForNewInput()
                                    state.inputMode = InputMode.None
                                } else {
                                    launchAdditionalPicker()
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                        ) {
                            Text(
                                stringResource(
                                    if (inputButtonShowsClearAll) {
                                        R.string.clear_all
                                    } else {
                                        R.string.add_files
                                    },
                                ),
                            )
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
                        // Continue is honoured for a single job:
                        // the warning already told the user, and
                        // the service skips its own identical space
                        // refusal for this dispatch
                        // (ignoreLowSpace) instead of failing it.
                        is PendingSpaceWarning.Single ->
                            startSingleAfterOutputPicked(
                                w.output, w.inputBytes, w.format, w.ndsFormat,
                                w.wiiuOp, w.wiiuOutputBytes,
                                ignoreLowSpace = true,
                            )
                        is PendingSpaceWarning.Batch ->
                            startBatchAfterTreePicked(w.tree, w.format, w.ndsFormat)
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
                incomingUriState.value = null
                state.acceptPickedUris(
                    listOf(uri), R.string.single_pick_rejected_other,
                    fromViewDelivery = true,
                )
                return@LaunchedEffect
            }
            null -> {}
        }
        val bundle = withContext(Dispatchers.IO) {
            runCatchingCancellable { isIncomingBundle(ctx, uri) }.getOrDefault(false)
        }
        // The probe suspended: a pick or job started meanwhile
        // owns the input now, and consuming this delivery would
        // overwrite it. Leave it pending (without a verdict) for
        // the gate above when the job ends, exactly as a delivery
        // that arrives already locked.
        if (state.inputLocked) {
            return@LaunchedEffect
        }
        if (bundle) {
            incomingUriState.value = incoming.copy(isBundle = true)
            onBundleIncoming()
            return@LaunchedEffect
        }
        // Forward only: the name lookup and install run on
        // IO in the state (acceptPickedUris), generation-guarded.
        incomingUriState.value = null
        state.acceptPickedUris(
                    listOf(uri), R.string.single_pick_rejected_other,
                    fromViewDelivery = true,
                )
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
                    // cut: hasSuccessfulRun decides Clear all from
                    // them, so a stopped batch with a success offers
                    // it like a finished one. The pill below still
                    // reads cancelled (batchCancelled wins there).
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
            BatchState.Idle -> {}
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
    val wiiuBlocked = state.isWiiuSingle() && state.wiiuFormat == WiiuOp.Wua &&
        state.wiiuInfo?.ready != true
    val wiiuFailureText = state.wiiuFailureText()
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
                ?.let { stringResource(R.string.progress_percent_status, state.packPercent, it) }
                ?: stringResource(R.string.progress_percent, state.packPercent),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        state.isRunning -> ProgressPillState(
            fill = state.percent.coerceIn(0, 100) / 100f,
            fillColor = scheme.primary,
            label = bs?.statusMessage?.takeIf { it.isNotEmpty() }
                ?.let { stringResource(R.string.progress_percent_status, state.percent, it) }
                ?: stringResource(R.string.progress_percent, state.percent),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        // Checked before the finished-summary pill: a cancelled
        // batch mirrors the results it finished before the cut
        // (for the Clear all decision), but its pill still reads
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
                // WUA chosen but the probe found no disc/title key
                // match: the pill goes greyed with the setup label,
                // yet stays tappable -- a tap re-probes and runs the
                // normal flow once the keys match (see
                // onWiiuBlockedTap). The specific reason is the
                // card's short key line and its ? pop-up, not a
                // second line under the pill.
                wiiuBlocked -> stringResource(R.string.wiiu_cant_decrypt)
                // A settled Wii U failure: the card carries the
                // specific wording (see wiiuFailureTextOf), so
                // the pill reads the generic failed label only --
                // the same sentence twice, on the card and here,
                // was duplication, not emphasis.
                wiiuFailureText != null -> stringResource(R.string.progress_failed)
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
            onClick = if (wiiuBlocked) {
                ({ state.onWiiuBlockedTap { startAction() } }).takeIf { canStart }
            } else {
                startAction.takeIf { canStart }
            },
            isButton = true,
            dimmed = wiiuBlocked,
        )
    }
    // The blocked-tap feedback renders on the card's key line
    // (keyFeedback above), not under this pill: at the screen's
    // bottom edge in landscape it sat hard against the edge,
    // away from the reason it refers to.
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
    // A format icon for a tile with no game artwork (a skipped
    // Wii U image in a multi-pick or an archive): the same slot at
    // the same size.
    formatIconRes: Int? = null,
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
                if (icon != null || reserveIconSlot || archiveIcon != null || unsupported ||
                    formatIconRes != null || placeholderIsThreeDs != null) {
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
                    archiveName ?: "archive",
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

// The one rendering of a settled Wii U failure kind (see
// wiiuFailureTextOf), read by the preview card's failed line
// only: a corrupt folder settle says corrupt there, never a
// read failure. The bottom-bar pill stays generic (Failed),
// so the specific sentence appears once.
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

// The specific "why not" line for a Wii U probe with no key match,
// shown short on the card; the detail behind it (which disc or
// title, what to do) is the ? pop-up's wiiuBlockDetail below. The
// title-key wording does not claim the keys are wrong for sure: a
// corrupt GM partition fails the same trial, so no key would match
// it either.
@Composable
private fun wiiuBlockReason(info: WiiuInfo): String = when {
    // An installed folder is already decrypted: no key is needed
    // at all, whatever the probe's key fields say.
    info.container == WiiuContainer.Folder -> stringResource(R.string.wiiu_folder_no_keys_needed)
    info.ready -> stringResource(
        if (info.container == WiiuContainer.Nus) {
            R.string.wiiu_folder_key_ready
        } else {
            R.string.wiiu_key_status_ready
        },
    )
    // A NUS folder has no disc key to miss: only its title key
    // can be unmatched.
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

// The Wii U twin of the preview cards: the same surface-variant
// card and 48dp icon slot (the disc icon the probe decoded, a
// disc icon when it could not, a red X -- showUnsupportedMark,
// derived once on the state -- when the input is not a
// Wii U image or folder at all), the title name or product code
// as its heading, one subtitle line, one fact line, and the
// short key-status line whose ? explains a missing key. A failed
// probe keeps the file name and its own short failure line (see
// failure/failedMessage); the retry below the card is that
// failure's too.
@Composable
private fun WiiuPreviewCard(
    info: WiiuInfo?,
    failure: WiiuProbeFailure?,
    showUnsupportedMark: Boolean,
    icon: Bitmap?,
    fileName: String,
    clear: ClearAction,
    selectedOp: WiiuOp,
    // True while the probe is still running for this input: with
    // no settled info or failure the card shows GamePreviewCard's
    // spinner in the icon slot and no failure line -- pending is
    // not a settle, so no mark and no failedMessage until one
    // lands. A settled info keeps its icon/disc art while a
    // re-probe runs, exactly like PreviewCard's loading branch.
    loading: Boolean = false,
    failedMessage: String? = null,
    // The blocked-tap feedback ("Still no matching key"): shown
    // on this card's key line, where the reason it refers to
    // sits, never as a loose line under the bottom-bar pill.
    keyFeedback: String? = null,
) {
    var showKeysHelp by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (icon != null) {
                    Image(
                        bitmap = icon.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (showUnsupportedMark) {
                    Icon(
                        imageVector = Icons.Filled.Cancel,
                        contentDescription = stringResource(R.string.unsupported_file),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (loading && info == null && failure == null) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                } else if (info != null || failure != null) {
                    Icon(
                        painter = painterResource(R.drawable.ic_wiiu_disc),
                        contentDescription = null,
                        tint = Color.Unspecified,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                val heading = info?.titles?.firstOrNull()
                    ?.let { it.name.ifBlank { it.shortName } }
                    ?.ifBlank { null }
                    ?: info?.productCode?.ifBlank { null }
                    ?: fileName
                Text(
                    text = heading,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (info == null) {
                    if (failedMessage != null) {
                        Text(
                            text = failedMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    val formatPart = when (info.container) {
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
                    val productLine = buildList {
                        // The product code is the heading when
                        // the disc carries no title name: never
                        // repeat it as the subtitle's first part.
                        if (!heading.equals(info.productCode, ignoreCase = true)) {
                            info.productCode.ifBlank { null }?.let { add(it) }
                        }
                        info.regionHint.ifBlank { null }?.let { add(it) }
                    }.joinToString("  ·  ")
                    // One subtitle line that fits: the product
                    // code and region identify the disc; the
                    // container and its size facts sit on the
                    // fact line below.
                    val subtitle = productLine.ifEmpty { formatPart }
                    if (subtitle.isNotEmpty()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val factLine = buildList {
                        // The container part sits on the fact line
                        // only when it is not already the subtitle
                        // (a folder has no product line, so its
                        // kind is the subtitle and must not repeat
                        // here, pushing the title ID off the line).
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
                        // A folder's size comes last, after the
                        // title ID: at narrow widths the line
                        // ellipsizes its tail, and the ID (who the
                        // title is) must survive whole before the
                        // size (how big) is cut.
                        if ((info.container == WiiuContainer.Nus ||
                                info.container == WiiuContainer.Folder) &&
                            info.dataBytes > 0
                        ) {
                            add(formatBytes(info.dataBytes))
                        }
                    }.joinToString("  ·  ")
                    if (factLine.isNotEmpty()) {
                        Text(
                            text = factLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // The key line is an error only for the blocked
                    // WUA run: on a keyless format (WUX/WUD) no key is
                    // needed, so the same words stay informational.
                    // Its ? pop-up carries the detail (see
                    // wiiuBlockDetail).
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = wiiuBlockReason(info),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!info.ready && selectedOp == WiiuOp.Wua) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (!info.ready) {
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
            }
            IconButton(onClick = clear.onClick, enabled = clear.enabled) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.action_clear),
                )
            }
        }
    }
    if (showKeysHelp && info != null) {
        HelpDialog(
            title = stringResource(R.string.wiiu_keys_screen_title),
            help = wiiuBlockDetail(info),
            onDismiss = { showKeysHelp = false },
        )
    }
}

// Decode a meta/iconTex.tga (128x128 32-bit uncompressed true-color
// on a real disc) defensively: a type-2 TGA at 24 or 32 bpp, sized
// exactly to its header, at most 128x128 (nothing larger is a real
// icon), or null -- the card simply shows no icon for anything
// else. Pixel rows follow the descriptor's origin bit (bit 5 set:
// top row first; TGA's default bottom-first rows are flipped
// here). Runs on the probe's IO thread, never in composition.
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

// The X on a loaded input's tile.
// A data class so a tile's params compare equal across
// recompositions (with a remembered onClick): without equality
// every service tick would recompose and re-wrap every tile.
internal data class ClearAction(val onClick: () -> Unit, val enabled: Boolean)

// The largest icon edge the disc format carries (iconTex.tga is
// 128x128 on a real disc): anything bigger is not an icon.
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
// lists exactly once. A failed probe reads as not a bundle, so
// the Decrypt path below keeps its old behaviour for everything
// this cannot settle.
internal suspend fun isIncomingBundle(ctx: Context, uri: Uri): Boolean {
    val name = DocumentFile.fromSingleUri(ctx, uri)?.name ?: uri.lastPathSegment
    if (name != null && name.isBundleName()) return true
    // A .wua is a bundle too: it forwards to the Pack tab, whose
    // pick routes it by name to the .wua lister (see PackScreen).
    if (name != null && name.lowercase(Locale.ROOT).endsWith(".wua")) return true
    return runCatchingCancellable { Cia3ds.get(ctx).isBundlePrefix(uri) }
        .getOrDefault(false)
}

sealed interface PendingSpaceWarning {
    val available: Long
    val needed: Long

    // inputBytes is the size the space check already queried for
    // the input: Continue hands it to the launch instead of
    // querying the provider again. wiiuOp/wiiuOutputBytes are the
    // same tap-time Wii U snapshot PendingStart.Single carries, so
    // a Continue dispatches the job the warning charged for.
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
    // job, never a later chip position. wiiuOp/wiiuOutputBytes are
    // the Wii U twin of that snapshot (a folder item carries the
    // estimate only -- its op is always Wua): null/0 when the tap
    // was not a Wii U single. ignoreLowSpace is only
    // set by a low-space Continue consumption, never by a check
    // that cleared.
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
    ) : PendingStart
    data class PreparedBatch(
        val items: List<BatchItem>,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
// An output-format heading with a help button at its right edge: the
// per-format explanations live in a dialog instead of under the chips.
@Composable
private fun FormatHeader(label: String, help: List<String>) {
    var showHelp by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.weight(1f),
        )
        HelpButton(
            contentDescription = stringResource(R.string.format_help),
            onClick = { showHelp = true },
        )
    }
    if (showHelp) {
        HelpDialog(
            title = label,
            help = help,
            onDismiss = { showHelp = false },
        )
    }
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

// The one Wii U output selector, the Wii U twin of ThreeDsFormatRow:
// WUA (the decrypted Cemu archive, the default) beside the other
// container -- WUX for a .wud input, WUD for a .wux one. A title
// folder has no other container: otherOp is null there and WUA
// is the only chip.
@Composable
private fun WiiuFormatRow(
    label: String,
    op: WiiuOp,
    otherOp: WiiuOp?,
    onOpChange: (WiiuOp) -> Unit,
    enabled: Boolean,
) {
    FormatHeader(
        label = label,
        help = buildList {
            add(stringResource(R.string.format_desc_wua))
            if (otherOp != null) {
                add(
                    stringResource(
                        if (otherOp == WiiuOp.Wux) {
                            R.string.format_desc_wux
                        } else {
                            R.string.format_desc_wud
                        },
                    ),
                )
            }
        },
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        FilterChip(
            selected = op == WiiuOp.Wua,
            onClick = { onOpChange(WiiuOp.Wua) },
            enabled = enabled,
            label = { Text(".${WiiuOp.Wua.extension}") },
        )
        if (otherOp != null) {
            FilterChip(
                selected = op == otherOp,
                onClick = { onOpChange(otherOp) },
                enabled = enabled,
                label = { Text(".${otherOp.extension}") },
            )
        }
    }
}

