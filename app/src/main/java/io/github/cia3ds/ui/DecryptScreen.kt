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
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.cia3ds.R
import io.github.cia3ds.jni.ActualFormat
import io.github.cia3ds.jni.Cia3ds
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
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.service.BatchItem
import io.github.cia3ds.service.BatchStart
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.service.MultiPickEntryInfo
import io.github.cia3ds.service.buildBatchItemsForDirect
import io.github.cia3ds.service.buildBatchItemsForZip
import io.github.cia3ds.service.deleteBatchOutputs
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.PickFileKind
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.ZipEntryInfo
import io.github.cia3ds.util.classifyPickedName
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.isNdsRomName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.isWiiuImageName
import io.github.cia3ds.util.isWiiuProbeInput
import io.github.cia3ds.util.multiPickSplit
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.scanSettledZip
import io.github.cia3ds.util.settleZipEntryVerdict
import io.github.cia3ds.util.spaceFlagsForVerdict
import io.github.cia3ds.util.spaceChargeBytes
import io.github.cia3ds.util.wiiuChargedDestBytes
import io.github.cia3ds.util.wiiuSpaceDestBytes
import io.github.cia3ds.util.WiiuFolderKind
import io.github.cia3ds.util.WiiuFolderPrep
import io.github.cia3ds.util.prepareWiiuFolder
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

enum class InputMode { None, SingleFile, Zip, MultiPick, WiiuFolder }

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

// One file a multi-pick did not take as a batch item, listed as
// skipped in the tile's file list: a .zip (never expanded inside a
// multi-pick), a Wii U image (picked one at a time instead) or an
// unsupported name.
data class MultiPickSkippedInfo(
    val name: String,
    val isZip: Boolean,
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
// ViewModel: its coroutines (zip/multi scans, batch prep) run for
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
    // pass that reads its name (a zip entry and a multi-pick entry
    // already carry theirs): the output-pick space check charges
    // it instead of re-querying the provider in the picker callback.
    var singleFileSize by mutableStateOf(0L)
    var pickedZipUri by mutableStateOf<Uri?>(null)
    var pickedZipName by mutableStateOf<String?>(null)
    var zipEntries by mutableStateOf<List<ZipEntryInfo>>(emptyList())
    var zipScanning by mutableStateOf(false)
    var multiPickEntries by mutableStateOf<List<MultiPickEntryInfo>>(emptyList())
    var multiPickSkipped by mutableStateOf<List<MultiPickSkippedInfo>>(emptyList())
    var multiPickScanning by mutableStateOf(false)
    // Per-file 3DS preview cache for the multi-pick tiles: a Uri
    // present here (even with a null value) has been fetched once
    // for this selection and is never re-fetched. NDS tiles need
    // no entry: their info rides on the entry verdict.
    val multiPickPreviews = mutableStateMapOf<Uri, GamePreview?>()
    val multiPickPreviewLoading = mutableStateMapOf<Uri, Boolean>()
    private val multiPickPreviewSemaphore = Semaphore(3)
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
    var zipSkippedWiiuNames by mutableStateOf<List<String>>(emptyList())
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
    var zipGrouped by mutableStateOf(false)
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
    var percent by mutableStateOf(0)
    var status by mutableStateOf("")
    var lastResult by mutableStateOf<DecryptResult?>(null)
    var metadata by mutableStateOf(DecryptMetadata())
    var gamePreview by mutableStateOf<GamePreview?>(null)
    var previewLoading by mutableStateOf(false)
    // Bumped on every new input; async work snapshots it at click and
    // drops its result when the input has since changed.
    var inputGeneration by mutableStateOf(0)
    var preparingBatch by mutableStateOf(false)
    var pendingLowSpace by mutableStateOf<PendingSpaceWarning?>(null)
    var singleFileError by mutableStateOf<String?>(null)
    val logLines = mutableStateListOf<String>().apply { addAll(SessionInfo.header()) }
    // The service log lines currently mirrored below the header
    // in logLines: the panel invariant is header lines, then
    // exactly these. Tracking them lets a publish that did not
    // change the log skip the panel rebuild (and its header
    // restamp) entirely.
    var mirroredLog: List<String> = emptyList()

    // Every cleared log starts again from the session header.
    fun resetLog() {
        logLines.clear()
        logLines.addAll(SessionInfo.header())
        mirroredLog = emptyList()
    }

    // Replace the mirrored log body under the existing header.
    // The header is stamped once per job (at launch by
    // startSingleAfterOutputPicked's resetLog, or by the initial
    // header above when a running job is adopted after relaunch),
    // so it does not churn its Started/RAM/storage lines on every
    // progress publish.
    fun replaceLogBody(lines: List<String>) {
        if (lines == mirroredLog) return
        val headerSize = logLines.size - mirroredLog.size
        while (logLines.size > headerSize) logLines.removeAt(logLines.lastIndex)
        logLines.addAll(lines)
        mirroredLog = lines
    }

    fun resetRuntime() {
        isRunning = false
        singleJob = false
        batchJob = false
        requestedFormat = OutputFormat.Cia
        preparingBatch = false
        runningJob?.cancel()
        runningJob = null
        percent = 0
        status = ""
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
        zipSkippedWiiuNames = emptyList()
        wiiuFolderUri = null
        wiiuFolderName = null
        wiiuFolderKind = null
        wiiuFolderSize = 0L
        wiiuFolderError = null
        singleFileUri = null
        singleFileName = null
        singleFileSize = 0L
        singlePreviewFetched = false
        pickedZipUri = null
        pickedZipName = null
        zipEntries = emptyList()
        zipScanning = false
        multiPickEntries = emptyList()
        multiPickSkipped = emptyList()
        multiPickScanning = false
        multiPickPreviews.clear()
        multiPickPreviewLoading.clear()
        gamePreview = null
        ndsVerdict = NdsVerdict.Unknown
        previewLoading = false
        // The pending warning names this input's output Uri and
        // its available/needed numbers; a new input must not
        // inherit either (the incoming-intent path can accept a
        // file while the dialog is up). The rejection error over
        // the old tile goes the same way: every path that drops
        // the input (tile X, multi-pick removal) drops its error.
        pendingLowSpace = null
        singleFileError = null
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
    // current one), otherwise -- for a single-entry zip -- the
    // verdict the pick-time index scan stamped on that entry. A
    // single file still settling (or whose sniff failed) stays
    // Unknown here; canStart blocks on it (and on previewLoading)
    // and the UI shows detecting/failed with a retry, so no output
    // is ever named under a guessed family. The pick-time space
    // check still charges Unknown worst-case (spaceFlagsForVerdict)
    // while the service decides dispatch (on the carried info, or
    // its authoritative sniff when the verdict carries none).
    fun effectiveNdsVerdict(): NdsVerdict = when (val v = ndsVerdict) {
        NdsVerdict.Unknown -> zipEntries.singleOrNull()?.verdict ?: NdsVerdict.Unknown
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

    // A single decrypt is a one-item job handed to the foreground
    // service, like a batch: the service owns the extraction (for
    // a single zip entry), any sniff the verdict still needs, the
    // space check and the engine run, so the job keeps running -- and keeps reporting
    // progress through its notification -- while the app is in
    // the background. The fields above only mirror the service's
    // StateFlow back into the single-file display (see the mirror
    // effect in DecryptScreen); there is no second engine path.
    fun startSingleAfterOutputPicked(
        service: DecryptionService?,
        outUri: Uri,
        inputBytes: Long,
    ) {
        // As in startBatch: the bound service is checked before
        // anything is handed to it. The start button is disabled
        // until bound (canStart); this also covers the low-space
        // Continue path, which can land here after a disconnect.
        val boundService = service ?: run {
            Log.e(TAG, "ERR: decrypt service unavailable")
            val msg = appContext.getString(R.string.error_service_unavailable)
            lastResult = DecryptResult.Failure(msg)
            status = appContext.getString(R.string.error_generic, msg)
            // The picker already created this (still empty) output;
            // no job will ever write it now.
            deleteOutputAsync(outUri)
            return
        }
        val item = when (inputMode) {
            InputMode.SingleFile -> {
                val inUri = singleFileUri ?: return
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
                    // on the op and re-reads the key candidates at
                    // run time (keys never ride on the item).
                    wiiuOp = wiiuFormat.takeIf { isWiiuSingle() },
                    wiiuOutputBytes = wiiuOutputBytesEstimate().takeIf { isWiiuSingle() } ?: 0L,
                )
            }
            InputMode.Zip -> {
                val zipUri = pickedZipUri ?: return
                val entry = zipEntries.firstOrNull() ?: return
                val entryBase = entry.name.substringAfterLast('/').ifBlank { "entry.bin" }
                BatchItem(
                    source = BatchSource.ZipEntry(zipUri, entry.name, entry.index),
                    output = outUri,
                    displayName = "${pickedZipName ?: "zip"} / $entryBase",
                    inputSizeBytes = entry.size,
                    // The entry's pick-time verdict: the service
                    // extracts the entry and reuses its info when
                    // the verdict carries one, sniffing its temp
                    // authoritatively only for a prefix-settled one.
                    verdict = entry.verdict,
                    isCia = entry.name.isCiaName(),
                    isThreeDsRom = entry.name.isThreeDsRomName(),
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
                    // charged (see wiiuOutputBytesEstimate)
                    // when the probe reported no estimate.
                    inputSizeBytes = inputBytes,
                    verdict = ndsVerdict,
                    wiiuOutputBytes = wiiuOutputBytesEstimate(),
                )
            }
            InputMode.MultiPick -> return
            InputMode.None -> return
        }
        if (!DecryptionService.launch(appContext)) {
            val msg = appContext.getString(R.string.error_service_start_failed)
            lastResult = DecryptResult.Failure(msg)
            status = appContext.getString(R.string.error_generic, msg)
            deleteOutputAsync(outUri)
            return
        }
        // The service refuses while a previous job (or its
        // finishing native call) still owns it. Only a Started
        // result may set the optimistic running mirror: on a
        // refusal no state publish ever arrives to correct it, so
        // the pill would sit in a phantom Running with the
        // pickers disabled and nothing to stop.
        when (val startResult = boundService.startBatch(listOf(item), format, ndsFormat)) {
            BatchStart.Started -> {
                singleJob = true
                isRunning = true
                percent = 0
                status = if (inputMode == InputMode.Zip) appContext.getString(R.string.status_extracting_zip) else ""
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
                    }
                )
                lastResult = DecryptResult.Failure(msg)
                status = appContext.getString(R.string.error_generic, msg)
                deleteOutputAsync(item.output)
            }
        }
    }

    // Delete a just-created (still empty) single output the service
    // will never write: a refusal or a missing service above. The
    // delete is a binder call, so it runs on IO, not in the picker
    // callback that reached this path.
    private fun deleteOutputAsync(uri: Uri) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { DocumentFile.fromSingleUri(appContext, uri)?.delete() }
            }
        }
    }

    // The one way a picked or incoming delivery becomes the current
    // input: the picker/incoming callbacks only forward the Uris;
    // the permission grant, the name/size lookup and (for a single
    // file) the sniff run here on IO in viewModelScope, so no
    // provider work sits on the main thread, and an Activity
    // context is never captured. A single file's name split decides
    // zip vs single; two or more files become a multi-pick batch
    // (its scan does the same gather per file). Only the rejection
    // wording differs between entry points (unsupportedErrorRes).
    // An unsupported single file sets the error over the still-
    // loaded input, exactly as before; a supported one installs
    // through resetForNewInput, which drops any stale error.
    // Generation-guarded: an input change while the IO gather runs
    // (the previous tile's X) drops the stale delivery.
    fun acceptPickedUris(uris: List<Uri>, unsupportedErrorRes: Int) {
        if (uris.isEmpty()) return
        val acceptGeneration = inputGeneration
        if (uris.size > 1) {
            resetForNewInput()
            inputMode = InputMode.MultiPick
            startMultiPickScan(uris)
            return
        }
        val uri = uris.single()
        viewModelScope.launch {
            val (name, size) = withContext(Dispatchers.IO) {
                val doc = runCatchingCancellable {
                    DocumentFile.fromSingleUri(appContext, uri)
                }.getOrNull()
                val docName = doc?.name
                // The grant is taken only for a file that becomes
                // the input (as before); an unsupported pick just
                // sets the rejection error below.
                if (classifyPickedName(docName) != PickFileKind.Unsupported) {
                    runCatching {
                        appContext.contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
                val docSize = runCatchingCancellable {
                    doc?.length()?.takeIf { it > 0 } ?: 0L
                }.getOrDefault(0L)
                docName to docSize
            }
            if (inputGeneration != acceptGeneration) return@launch
            when (classifyPickedName(name)) {
                PickFileKind.Zip -> {
                    resetForNewInput()
                    inputMode = InputMode.Zip
                    pickedZipUri = uri
                    pickedZipName = name
                    startZipScan(uri)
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
                    // just-picked file.
                    previewLoading = true
                    startSingleSniff()
                }
                PickFileKind.Unsupported -> {
                    singleFileError = appContext.getString(unsupportedErrorRes)
                }
            }
        }
    }

    // A picked Wii U title folder (the tree picker forwards only
    // the Uri): the display name is read on IO, the folder
    // installs as the current input, and its probe (detection,
    // title build, then the native folder probe) runs through
    // the same probe slot as a disc's. No persistable grant is
    // taken: the read grant covers the job itself. Generation-
    // guarded like acceptPickedUris.
    fun acceptWiiuFolder(treeUri: Uri) {
        val acceptGeneration = inputGeneration
        viewModelScope.launch {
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

    // The single-file sniff + 3DS preview, in viewModelScope like
    // the zip/multi scans: launched once per install (and again on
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
            // A picked title folder: detect and build its title
            // on IO (one root listing per probe, so a folder
            // changed since the pick is seen as it is now), then
            // the native folder probe over it. A folder that is
            // no title (or a parent of titles) settles here with
            // its message on the card, no probe info: the retry
            // re-detects.
            val treeUri = wiiuFolderUri ?: return null
            when (val prep = withContext(Dispatchers.IO) {
                prepareWiiuFolder(appContext, treeUri)
            }) {
                is WiiuFolderPrep.Title -> {
                    if (inputGeneration != generation) return null
                    wiiuFolderKind = prep.kind
                    wiiuFolderSize = prep.sizeBytes
                    wiiuFolderError = null
                    Cia3ds.get(appContext).wiiuProbeFolder(
                        prep.title, candidates.keys, candidates.titleIds,
                    )
                }
                WiiuFolderPrep.NotTitle, WiiuFolderPrep.SeveralTitles -> {
                    if (inputGeneration != generation) return null
                    wiiuFolderError = appContext.getString(
                        if (prep == WiiuFolderPrep.NotTitle) {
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
                WiiuFolderPrep.Failed -> WiiuProbe.Failed("cannot read this folder")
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
    // while a settled installed folder is showing: it needs no
    // keys at all, so no key change can change its result. A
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
                if (inputMode == InputMode.WiiuFolder &&
                    wiiuInfo?.container == WiiuContainer.Folder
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
    // composable: the write grant and the space preflight
    // (resolveSpaceVolumes -- StatFs, provider queries, an fd
    // open) run on IO in viewModelScope, never on main; the input
    // size is the one stored at pick time. The verdict/name/format
    // snapshot is taken at the tap, the result applied on main,
    // generation-guarded against an input change during the check.
    fun onSingleOutputPicked(
        service: DecryptionService?,
        outUri: Uri,
        requestNotifications: () -> Unit,
    ) {
        val pickGeneration = inputGeneration
        val inputBytes = when (inputMode) {
            InputMode.SingleFile -> singleFileSize
            InputMode.WiiuFolder -> wiiuFolderSize
            InputMode.Zip -> zipEntries.firstOrNull()?.size ?: 0L
            else -> 0L
        }
        val spaceName = singleFileName ?: wiiuFolderName
            ?: zipEntries.firstOrNull()?.name ?: "input"
        // The one display verdict (see effectiveNdsVerdict). The
        // service re-checks space on the verdict it dispatches on.
        val (spaceIsNds, spaceIsTwlCia) = spaceFlagsForVerdict(
            effectiveNdsVerdict(),
            spaceName.isCiaName(),
        )
        val fromZip = inputMode == InputMode.Zip
        val threeDsRomName = spaceName.isThreeDsRomName()
        val useNcsdRebuild = format.useNcsdRebuild
        // A Wii U single charges the estimated output alone (no
        // cache staging; see wiiuSpaceDestBytes), snapshotted at
        // the tap like the verdict flags above.
        val wiiuDestBytes = wiiuOutputBytesEstimate().takeIf { isWiiuSingle() }
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                runCatching {
                    appContext.contentResolver.takePersistableUriPermission(
                        outUri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                val (spaceCacheBytes, spaceDestBytes) = if (wiiuDestBytes != null) {
                    0L to wiiuDestBytes
                } else {
                    spaceChargeBytes(
                        inputBytes,
                        isNds = spaceIsNds,
                        isTwlCia = spaceIsTwlCia,
                        fromZip = fromZip,
                        threeDsRomName = threeDsRomName,
                        useNcsdRebuild = useNcsdRebuild,
                    )
                }
                resolveSpaceVolumes(appContext, outUri)
                    .checkFreeSpace(spaceCacheBytes, spaceDestBytes)
            }
            if (inputGeneration != pickGeneration) return@launch
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(inputBytes, check.needed, check.available))
                pendingLowSpace =
                    PendingSpaceWarning.Single(outUri, inputBytes, check.available, check.needed)
            } else {
                requestNotifications()
                startSingleAfterOutputPicked(service, outUri, inputBytes)
            }
        }
    }

    // The batch-output tree picker callback, the batch twin of
    // onSingleOutputPicked: grant + space preflight on IO, the
    // candidate snapshot at the tap, the verdict applied on main,
    // generation-guarded. One candidate list for both batch inputs:
    // a zip's entries and a multi-pick's direct files contribute
    // (name, size, settled verdict) the same way; only the zip
    // charges carry the extracted-temp peak (fromZip).
    fun onBatchOutputPicked(
        service: DecryptionService?,
        template: String,
        treeUri: Uri,
        requestNotifications: () -> Unit,
    ) {
        val pickGeneration = inputGeneration
        val spaceCandidates: List<Triple<String, Long, NdsVerdict>> = when (inputMode) {
            InputMode.Zip -> zipEntries.map { Triple(it.name, it.size, it.verdict) }
            InputMode.MultiPick -> multiPickEntries.map { Triple(it.name, it.size, it.verdict) }
            else -> emptyList()
        }
        val totalBytes = spaceCandidates.sumOf { it.second }
        val fromZip = inputMode == InputMode.Zip
        val useNcsdRebuild = format.useNcsdRebuild
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                runCatching {
                    appContext.contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                // Items run one at a time, so the upfront need is
                // the largest per-item peak on each volume (zip
                // temp + base peak in cache, one output at the
                // destination, on the same scanned verdicts the
                // service dispatches on; an unsettled .cia is
                // charged as DSiWare, its worst case), not a
                // multiplier of the summed sizes.
                var peakCacheBytes = 0L
                var peakDestBytes = 0L
                for ((candName, candSize, candVerdict) in spaceCandidates) {
                    val (entryIsNds, entryIsTwlCia) = spaceFlagsForVerdict(
                        candVerdict,
                        candName.isCiaName(),
                    )
                    val (entryCacheBytes, entryDestBytes) = spaceChargeBytes(
                        candSize,
                        isNds = entryIsNds,
                        isTwlCia = entryIsTwlCia,
                        fromZip = fromZip,
                        threeDsRomName = candName.isThreeDsRomName(),
                        useNcsdRebuild = useNcsdRebuild,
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
                pendingLowSpace =
                    PendingSpaceWarning.Batch(treeUri, check.available, check.needed)
            } else {
                requestNotifications()
                startBatch(service, template, treeUri)
            }
        }
    }

    // The pick-time zip settle scan. Runs in viewModelScope, so it
    // survives activity recreation with the rest of this state; the
    // finally always clears zipScanning for its own generation, so a
    // cancelled scan cannot leave the spinner (and canStart's gate)
    // stuck on.
    fun startZipScan(uri: Uri) {
        val scanGeneration = inputGeneration
        zipScanning = true
        viewModelScope.launch {
            try {
                val scan = withContext(Dispatchers.IO) { scanSettledZip(appContext, uri) }
                if (inputGeneration == scanGeneration) {
                    // The scan partitioned the Wii U images out as
                    // skipped (listed under the zip tile, one at a
                    // time, like a multi-pick); the batch keeps only
                    // the 3DS/NDS entries, their scan indices intact.
                    zipSkippedWiiuNames = scan.skippedWiiuNames
                    zipEntries = scan.entries
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "zip scan failed", t)
            } finally {
                if (inputGeneration == scanGeneration) {
                    zipScanning = false
                }
            }
        }
    }

    // The pick-time multi-pick settle scan: the direct-file twin of
    // startZipScan. The read grants are taken here too, then name
    // and size are gathered on IO alongside the sniff of each
    // supported file -- the picker callback must not block the main
    // thread on a provider query per picked file. The pick is
    // split by those names, entries and skipped land together,
    // and a failed sniff leaves the entry Unknown for batch
    // prep's retry.
    fun startMultiPickScan(uris: List<Uri>) {
        val scanGeneration = inputGeneration
        multiPickScanning = true
        viewModelScope.launch {
            try {
                val (entries, skipped) = withContext(Dispatchers.IO) {
                    uris.forEach { uri ->
                        runCatching {
                            appContext.contentResolver.takePersistableUriPermission(
                                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            )
                        }
                    }
                    val picked = uris.map { uri ->
                        val doc = runCatchingCancellable {
                            DocumentFile.fromSingleUri(appContext, uri)
                        }.getOrNull()
                        Triple(
                            uri,
                            doc?.name ?: uri.lastPathSegment ?: "",
                            doc?.length()?.takeIf { it > 0 } ?: 0L,
                        )
                    }
                    val split = multiPickSplit(picked.map { it.second })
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
                        .filter { it !in split.supportedIndices.toSet() }
                        .map { index ->
                            MultiPickSkippedInfo(
                                picked[index].second,
                                isZip = index in split.skippedZipIndices.toSet(),
                                isWiiu = index in split.skippedWiiuIndices.toSet(),
                            )
                        }
                    supported to skippedList
                }
                if (inputGeneration == scanGeneration) {
                    multiPickEntries = entries
                    multiPickSkipped = skipped
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "multi-pick settle scan failed", t)
            } finally {
                if (inputGeneration == scanGeneration) {
                    multiPickScanning = false
                }
            }
        }
    }

    // Fetch the 3DS previews the multi-pick tiles show, through the
    // same Cia3ds.preview the single-file sniff uses, at most
    // three at a time. Each settled 3DS entry is fetched once per
    // selection (see multiPickPreviews); a null result is cached
    // too, so a file with no preview is not re-read on every
    // recomposition. A fetch landing after its entry was removed
    // or the input changed is dropped, never cached.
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
            viewModelScope.launch {
                try {
                    val preview = multiPickPreviewSemaphore.withPermit {
                        runCatchingCancellable { Cia3ds.get(appCtx).preview(entry.uri) }
                            .getOrNull()
                    }
                    if (inputGeneration == loadGeneration &&
                        entry.uri !in multiPickPreviews &&
                        multiPickEntries.any { it.uri == entry.uri }
                    ) {
                        multiPickPreviews[entry.uri] = preview
                    }
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    Log.e(TAG, "multi-pick preview failed", t)
                } finally {
                    if (inputGeneration == loadGeneration) {
                        multiPickPreviewLoading.remove(entry.uri)
                    }
                }
            }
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

    // Retry for a single-entry zip whose settle sniff failed (see
    // retrySniff in the composable): re-settle its one entry the
    // same way batch prep retries an unsettled entry, and land a
    // settled verdict the same way storeNdsSniff does for a sniff
    // result. A still-failed re-settle keeps the entry (and the
    // verdict) Unknown, with the generic unsettled message.
    fun retrySingleZipSniff() {
        val entry = zipEntries.singleOrNull() ?: return
        val zipUri = pickedZipUri ?: return
        val retryGeneration = inputGeneration
        zipScanning = true
        viewModelScope.launch {
            try {
                val verdict = withContext(Dispatchers.IO) {
                    settleZipEntryVerdict(appContext, zipUri, entry)
                }
                if (inputGeneration != retryGeneration) return@launch
                zipEntries = listOf(
                    ZipEntryInfo(
                        entry.name,
                        entry.size,
                        entry.index,
                        prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                        verdict = verdict,
                    )
                )
                if (verdict != NdsVerdict.Unknown) {
                    ndsVerdict = verdict
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "zip entry re-settle failed", t)
            } finally {
                if (inputGeneration == retryGeneration) {
                    zipScanning = false
                }
            }
        }
    }

    fun startBatch(
        service: DecryptionService?,
        template: String,
        treeUri: Uri,
    ) {
        // One batch entry point for both batch inputs: a zip (its
        // entries) and a multi-pick (its direct files). Each prep
        // settles unsettled verdicts and names its outputs the same
        // way; only the item source differs.
        val zipName = pickedZipName ?: "archive.zip"
        val zipSnapshot = if (inputMode == InputMode.Zip) {
            val zipUri = pickedZipUri ?: return
            zipUri to zipEntries.toList()
        } else {
            null
        }
        val multiSnapshot = if (inputMode == InputMode.MultiPick) {
            multiPickEntries.toList()
        } else {
            null
        }
        if (zipSnapshot == null && multiSnapshot == null) return
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
        val capturedGrouped = zipGrouped
        // Check the service before preparation: prep creates
        // output files, so it must not run when there is no service
        // to hand the work to. The start button is disabled until
        // bound (canStart); this also covers the low-space Continue
        // path, which can land here after a disconnect.
        val boundService = service ?: run {
            val err = "ERR: decrypt service unavailable"
            Log.e(TAG, err)
            status = appContext.getString(
                R.string.error_generic,
                appContext.getString(R.string.error_service_unavailable),
            )
            return
        }
        if (preparingBatch) return
        val prepareGeneration = inputGeneration
        preparingBatch = true
        status = ""
        runningJob = viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    val outDir = DocumentFile.fromTreeUri(appContext, treeUri) ?: return@withContext null
                    if (zipSnapshot != null) {
                        buildBatchItemsForZip(
                            ctx = appContext,
                            zipUri = zipSnapshot.first,
                            zipName = zipName,
                            entries = zipSnapshot.second,
                            outDir = outDir,
                            format = capturedFormat,
                            ndsFormat = capturedNdsFormat,
                            zipGrouped = capturedGrouped,
                            template = template,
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
                if (items.isEmpty()) {
                    val err = "ERR: no files could be prepared for batch output"
                    Log.e(TAG, err)
                    // The batch log panel shows the service log, which
                    // has not started yet; the status line is the
                    // visible channel for a preparation failure.
                    status = appContext.getString(
                        R.string.error_generic,
                        appContext.getString(R.string.error_batch_no_files_prepared),
                    )
                    return@launch
                }
                if (!DecryptionService.launch(appContext)) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                    status = appContext.getString(
                        R.string.error_generic,
                        appContext.getString(R.string.error_service_start_failed),
                    )
                    return@launch
                }
                // A startBatch refusal leaves the prep-created
                // outputs this call just made owned by nobody --
                // no job will write or clean them. Treat it
                // exactly like the launch() failure above: take
                // the outputs back and show the error, and do not
                // adopt the job (batchJob stays with whoever
                // launched or adopted the held state).
                when (val startResult = boundService.startBatch(items, capturedFormat, capturedNdsFormat)) {
                    BatchStart.Started -> {
                        requestedFormat = capturedFormat
                        batchJob = true
                    }
                    BatchStart.Busy, BatchStart.StartFailed -> {
                        withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                        status = appContext.getString(
                            R.string.error_generic,
                            appContext.getString(
                                if (startResult == BatchStart.Busy) {
                                    R.string.error_service_busy
                                } else {
                                    R.string.error_service_start_failed
                                }
                            ),
                        )
                    }
                }
            } catch (t: CancellationException) {
                if (inputGeneration == prepareGeneration) {
                    status = appContext.getString(R.string.single_cancelled)
                }
                throw t
            } catch (t: Throwable) {
                if (inputGeneration == prepareGeneration) {
                    val err = "ERR: batch preparation failed: ${t.message}"
                    Log.e(TAG, err, t)
                    status = appContext.getString(
                        R.string.error_generic,
                        appContext.getString(R.string.error_batch_prepare_failed),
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
}

@Composable
fun DecryptScreen(state: DecryptUiState) {
    val ctx = LocalContext.current
    val service = rememberBoundService(ctx)
    val outputTemplateState = LocalOutputTemplate.current
    val incomingUriState = LocalIncomingUri.current

    var inputMode by state::inputMode
    var singleFileUri by state::singleFileUri
    var singleFileName by state::singleFileName
    var pickedZipUri by state::pickedZipUri
    var pickedZipName by state::pickedZipName
    var zipEntries by state::zipEntries
    var zipScanning by state::zipScanning
    var multiPickEntries by state::multiPickEntries
    var multiPickSkipped by state::multiPickSkipped
    var multiPickScanning by state::multiPickScanning
    val zipEntryCount = zipEntries.size

    var format by state::format
    var ndsFormat by state::ndsFormat
    var wiiuFormat by state::wiiuFormat
    var requestedFormat by state::requestedFormat
    var zipGrouped by state::zipGrouped
    var zipSkippedWiiuNames by state::zipSkippedWiiuNames
    var wiiuFolderUri by state::wiiuFolderUri
    var wiiuFolderName by state::wiiuFolderName
    var wiiuFolderError by state::wiiuFolderError

    var isRunning by state::isRunning
    var runningJob by state::runningJob
    var percent by state::percent
    var status by state::status
    var lastResult by state::lastResult
    var metadata by state::metadata
    var gamePreview by state::gamePreview
    var previewLoading by state::previewLoading
    var preparingBatch by state::preparingBatch
    val logLines = state.logLines

    val batchState = service?.state?.collectAsState()

    // While a job runs (single, batch or batch prep) the input cannot
    // change: the pickers are disabled on this predicate, and an
    // incoming VIEW intent waits pending on it (see the effect at
    // the bottom of this composable).
    val inputSwitchDisabled = isRunning ||
        batchState?.value is BatchState.Running || preparingBatch

    var pendingLowSpace by state::pendingLowSpace

    // Tapping the running bottom bar asks first (see the stop
    // dialog below); the dialog's Stop does the old stop icon's job.
    var showStopDialog by remember { mutableStateOf(false) }

    val isBatch = when (inputMode) {
        InputMode.Zip -> zipEntryCount > 1
        InputMode.MultiPick -> true
        else -> false
    }

    fun resetForNewInput() = state.resetForNewInput()

    // Mirror a single-file service job into the single fields
    // above. Keyed on the service state (a StateFlow, so a fresh
    // bind replays its current value and re-attaches here). A
    // Running job is always adopted: inputSwitchDisabled blocks
    // any new input while it runs, so it cannot be stale. A held
    // Done/Cancelled is mirrored only for a job this state
    // launched or adopted (state.singleJob), or adopted outright
    // when no input is loaded (relaunch after the job ended);
    // after resetForNewInput clears singleJob and loads a new
    // input, a held Done must not resurrect onto it.
    LaunchedEffect(batchState?.value) {
        val bs = batchState?.value ?: return@LaunchedEffect
        // Adopt a batch job this state owns, before the single
        // mirror below: a Running batch always (inputSwitchDisabled
        // blocks any new input while it runs, so it cannot be
        // stale), a held Done/Cancelled batch only when this state
        // launched it (state.batchJob) or adopted it outright with
        // no input loaded (relaunch) -- the same guard the single
        // Done mirror applies. A held batch state from a previous
        // input (batchJob cleared by resetForNewInput) is never
        // adopted onto the new one.
        when (bs) {
            is BatchState.Running -> if (bs.total > 1) state.batchJob = true
            is BatchState.Done -> if (bs.results.size > 1 &&
                (state.batchJob || inputMode == InputMode.None)
            ) {
                state.batchJob = true
            }
            is BatchState.Cancelled -> if (bs.total > 1 &&
                (state.batchJob || inputMode == InputMode.None)
            ) {
                state.batchJob = true
            }
            BatchState.Idle -> {}
        }
        if (isBatch) return@LaunchedEffect
        when (bs) {
            is BatchState.Running -> {
                if (bs.total != 1) return@LaunchedEffect
                state.singleJob = true
                isRunning = true
                // Adopt the launched format too: a job adopted
                // after relaunch never went through a launch
                // here, so without this the fallback warning
                // below would read the Cia default until Done.
                requestedFormat = bs.requestedFormat
                percent = bs.currentPercent
                if (bs.statusMessage.isNotEmpty()) status = bs.statusMessage
                metadata = bs.currentMetadata
                state.replaceLogBody(bs.currentLog)
            }
            is BatchState.Done -> {
                if (!state.singleJob && inputMode != InputMode.None) return@LaunchedEffect
                val r = bs.results.singleOrNull() ?: return@LaunchedEffect
                requestedFormat = bs.requestedFormat
                isRunning = false
                lastResult = r.result
                metadata = r.metadata
                state.replaceLogBody(r.log)
                status = when (val result = r.result) {
                    is DecryptResult.Success -> {
                        // The input was already decrypted and this
                        // run only converted it (the service logged
                        // the same line per item): mirror it as the
                        // status, with the format actually written --
                        // from the result metadata for a 3DS title,
                        // the requested NDS format otherwise.
                        val converted = when {
                            !r.metadata.alreadyDecrypted -> null
                            r.metadata.ndsFamily != null -> bs.requestedNdsFormat.extension
                            r.metadata.actualFormat == ActualFormat.Cia -> "cia"
                            else -> bs.requestedFormat.extension
                        }
                        if (converted != null) {
                            ctx.getString(R.string.already_decrypted_converted, converted)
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
                    }
                    is DecryptResult.AlreadyDecrypted ->
                        ctx.getString(R.string.error_already_decrypted)
                    is DecryptResult.Cancelled ->
                        ctx.getString(R.string.single_cancelled)
                    is DecryptResult.Failure ->
                        ctx.getString(R.string.error_generic, result.message)
                }
            }
            is BatchState.Cancelled -> {
                // A batch cancel is the batch view's, never a
                // single result. A single cancel gets the same
                // None adoption as Done above.
                if (bs.total > 1) return@LaunchedEffect
                if (!state.singleJob && inputMode != InputMode.None) return@LaunchedEffect
                isRunning = false
                lastResult = DecryptResult.Cancelled
                status = ctx.getString(R.string.single_cancelled)
                val cancelledLine = ctx.getString(R.string.log_cancelled_by_user)
                if (logLines.lastOrNull() != cancelledLine) {
                    logLines += cancelledLine
                    state.mirroredLog = state.mirroredLog + cancelledLine
                }
            }
            BatchState.Idle -> {}
        }
    }

    var singleFileError by state::singleFileError

    // Re-settle a single input whose sniff failed: a single file
    // re-runs its sniff in the state (startSingleSniff); a
    // single-entry zip re-sniffs its entry, the same retry batch
    // prep does per entry, and restamps the entry's verdict.
    fun retrySniff() {
        when (inputMode) {
            InputMode.SingleFile -> state.startSingleSniff()
            InputMode.WiiuFolder -> state.startSingleSniff()
            InputMode.Zip -> state.retrySingleZipSniff()
            InputMode.MultiPick, InputMode.None -> {}
        }
    }

    // OpenMultipleDocuments: one file lands in exactly the old
    // single-file flow, two or more become a multi-pick batch. The
    // callback only forwards the Uris: acceptance (grant, name/size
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

    fun startSingleAfterOutputPicked(outUri: Uri, inputBytes: Long) {
        requestNotificationsIfNeeded()
        state.startSingleAfterOutputPicked(service, outUri, inputBytes)
    }

    // Only forwards the picked Uri: the write grant and the space
    // preflight run on IO in the state (see onSingleOutputPicked).
    val pickOutputFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            state.onSingleOutputPicked(service, uri) { requestNotificationsIfNeeded() }
        }
    }

    fun startBatchAfterTreePicked(uri: Uri) {
        requestNotificationsIfNeeded()
        state.startBatch(service, outputTemplateState.value, uri)
    }

    // Only forwards the picked tree Uri: the grant and the space
    // preflight run on IO in the state (see onBatchOutputPicked).
    val pickOutputTree = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            state.onBatchOutputPicked(
                service, outputTemplateState.value, uri,
            ) { requestNotificationsIfNeeded() }
        }
    }

    // Narrow windows (phone portrait) stack the controls above the
    // status and log so they keep their full width; wide windows
    // keep the side-by-side layout. 600dp is the compact-width
    // breakpoint: below it the two columns would squeeze each
    // other, above it they have room.
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val singleColumn = maxWidth < 600.dp
        val launchPicker: () -> Unit = { pickFile.launch(arrayOf("application/octet-stream", "application/x-nintendo-ds-rom", "application/zip", "*/*")) }
        val entryVerdicts = when (inputMode) {
            InputMode.Zip -> zipEntries.map { it.verdict }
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
            InputMode.Zip -> zipEntryCount == 1
            InputMode.MultiPick -> false
            InputMode.None -> false
        } && state.effectiveNdsVerdict() == NdsVerdict.Unknown && state.wiiuInfo == null
        // A Wii U single whose probe failed is unsettled in the same
        // sense (its verdict stays Unknown), but it is not an NDS
        // question: its card already carries the Wii U failure line,
        // and below the card it gets only the retry re-probe.
        val wiiuFailureSingle = inputMode == InputMode.SingleFile &&
            singleFileName?.isWiiuImageName() == true &&
            state.wiiuProbeFailure != null && state.wiiuInfo == null
        // The folder twin: a folder probe that failed to settle,
        // or a folder that settled as no title, gets the same
        // retry-only treatment under its card.
        val wiiuFolderFailedSingle = inputMode == InputMode.WiiuFolder &&
            state.wiiuInfo == null &&
            (state.wiiuProbeFailure != null || wiiuFolderError != null)
        val singleDetecting = singleUnsettled && (previewLoading || zipScanning)
        // A settled Wii U single: its own card and row, neither the
        // 3DS nor the NDS one (its verdict stays Unknown -- it is
        // a third family the NDS verdict does not describe).
        val showWiiuRow = state.isWiiuSingle()
        val wiiuInfo = state.wiiuInfo
        val showNdsRow = if (isBatch) batchHasNds else state.isNds()
        val showThreeDsRow = if (isBatch) {
            batchHas3ds
        } else {
            // A zip whose entries were all skipped (e.g. only Wii U
            // images inside) has nothing to batch: no format row.
            !showNdsRow && !singleUnsettled && !showWiiuRow &&
                !(inputMode == InputMode.Zip && zipEntryCount == 0)
        }
        val useNdsForAction = !isBatch && showNdsRow
        // Every job needs the bound service; single jobs
        // run through it too. previewLoading gates the
        // single-file sniff: until it settles, the verdict
        // (and with it the rows, the suggested name and the
        // pick-time charge) is not yet made. A settled-but-
        // failed sniff (singleUnsettled) blocks the same way
        // until its retry settles. A batch whose
        // entries all failed to settle cannot start either.
        // Single-entry zips have no separate preview flight:
        // their entries settled in the pick-time scan, which
        // zipScanning above already gates.
        val canStart = !isRunning &&
            !previewLoading &&
            !singleUnsettled &&
            !preparingBatch &&
            service != null &&
            (batchState?.value !is BatchState.Running) &&
            !zipScanning &&
            !multiPickScanning &&
            !batchNoSettled &&
            when (inputMode) {
                InputMode.SingleFile -> singleFileUri != null
                InputMode.WiiuFolder -> wiiuFolderUri != null && state.wiiuInfo != null
                InputMode.Zip -> pickedZipUri != null && zipEntryCount > 0
                InputMode.MultiPick -> multiPickEntries.isNotEmpty()
                else -> false
            }
        val startAction: () -> Unit = {
                if (isBatch) {
                    pickOutputTree.launch(null)
                } else {
                    val baseName = when (inputMode) {
                        InputMode.SingleFile -> singleFileName?.substringBeforeLast('.')
                        InputMode.WiiuFolder -> wiiuFolderName
                        InputMode.Zip -> zipEntries.firstOrNull()?.name?.substringAfterLast('/')?.substringBeforeLast('.')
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

        val controlsContent: @Composable () -> Unit = {
            val clearInput = { resetForNewInput(); inputMode = InputMode.None }
            if (inputMode == InputMode.None) {
                Button(
                    enabled = !inputSwitchDisabled,
                    onClick = launchPicker,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.single_pick))
                }
                Text(
                    stringResource(R.string.single_pick_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    enabled = !inputSwitchDisabled,
                    onClick = { pickWiiuFolder.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.wiiu_pick_folder))
                }
            }
            if (inputMode == InputMode.Zip) {
                if (zipScanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            if (inputMode == InputMode.MultiPick) {
                if (multiPickScanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            // A single-entry zip whose scan-time settle sniffed the
            // entry already carries its info on the entry verdict;
            // a prefix-settled entry carries none, and no banner is
            // fetched for it -- copying the whole entry just for the
            // card would duplicate the extraction the service does
            // (and the one full sniff it runs) for the job itself.
            val info = (state.ndsVerdict as? NdsVerdict.Nds)?.info
                ?: (zipEntries.singleOrNull()?.verdict as? NdsVerdict.Nds)?.info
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
                    icon = state.wiiuIcon,
                    fileName = if (inputMode == InputMode.WiiuFolder) {
                        wiiuFolderName ?: "?"
                    } else {
                        singleFileName ?: "?"
                    },
                    clear = clear,
                    selectedOp = wiiuFormat,
                    failedMessage = wiiuFolderError ?: if (inputMode == InputMode.WiiuFolder) {
                        stringResource(R.string.wiiu_folder_probe_failed)
                    } else {
                        null
                    },
                )
            } else if (inputMode == InputMode.SingleFile) {
                if (info != null) {
                    NdsPreviewCard(info, clear)
                } else {
                    GamePreviewCard(gamePreview, previewLoading, singleFileName ?: "?", clear)
                }
            } else if (inputMode == InputMode.Zip && !isBatch && info != null) {
                // A single-entry zip sniffed as an NDS title gets
                // the card (banner icon included) instead.
                NdsPreviewCard(info, clear)
            } else if (inputMode == InputMode.Zip) {
                PreviewCard(
                    title = pickedZipName ?: "?",
                    subtitle = if (zipScanning) {
                        stringResource(R.string.zip_scanning)
                    } else {
                        pluralStringResource(R.plurals.zip_entries_inside, zipEntryCount, zipEntryCount)
                    },
                    icon = null,
                    reserveIconSlot = false,
                    clear = clear,
                )
                MetadataLine(metadata)
            } else if (inputMode == InputMode.MultiPick) {
                // Every picked file gets its own tile, grouped by
                // family like the single-file screen: the 3DS
                // games first, then the one 3DS output row, then
                // the NDS/DSi games, then the one NDS output row.
                // Files whose sniff failed sit after the NDS row;
                // skipped files (a .zip, or an unsupported name)
                // close the list. Each group's row appears only
                // with its group, and each tile's X removes just
                // that file. Tiles exist only once the settle
                // scan has published its entries (scanning clears
                // in the same step), so there is no tile to remove
                // while the scan runs.
                val tileClearEnabled = !inputSwitchDisabled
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
                    GamePreviewCard(
                        preview = state.multiPickPreviews[entry.uri],
                        loading = state.multiPickPreviewLoading[entry.uri] == true,
                        fileName = entry.name,
                        clear = ClearAction(
                            onClick = { state.removeMultiPickEntry(entry) },
                            enabled = tileClearEnabled,
                        ),
                    )
                }
                if (threeDsEntries.isNotEmpty()) {
                    ThreeDsFormatRow(
                        label = stringResource(R.string.format_label_3ds),
                        format = format,
                        onFormatChange = { format = it },
                        enabled = !inputSwitchDisabled,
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
                    val entryClear = ClearAction(
                        onClick = { state.removeMultiPickEntry(entry) },
                        enabled = tileClearEnabled,
                    )
                    // A multi-pick NDS verdict always carries its
                    // info (the scan builds it from the sniff
                    // result), so every such tile is the banner
                    // card -- there is no info-less fallback.
                    val entryInfo = (entry.verdict as NdsVerdict.Nds).info
                    if (entryInfo != null) {
                        NdsPreviewCard(entryInfo, entryClear)
                    }
                }
                if (ndsEntries.isNotEmpty()) {
                    NdsFormatRow(
                        label = stringResource(R.string.format_label_nds),
                        ndsFormat = ndsFormat,
                        onFormatChange = { ndsFormat = it },
                        enabled = !inputSwitchDisabled,
                    )
                }
                unknownEntries.forEach { entry ->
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
                multiPickSkipped.forEach { skipped ->
                    PreviewCard(
                        title = skipped.name,
                        subtitle = stringResource(
                            when {
                                skipped.isWiiu -> R.string.wiiu_skipped_reason
                                skipped.isZip -> R.string.multi_pick_skipped_zip_reason
                                else -> R.string.multi_pick_skipped_unsupported_reason
                            }
                        ),
                        icon = null,
                        reserveIconSlot = false,
                        unsupported = !skipped.isWiiu && !skipped.isZip,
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
                MetadataLine(metadata)
            } else {
                MetadataLine(metadata)
            }

            // Wii U images inside the zip, skipped one at a time like
            // a multi-pick's -- independent of which preview card the
            // surviving entry got, so a lone NDS entry's card never
            // swallows the skipped list (see startZipScan).
            if (inputMode == InputMode.Zip) {
                zipSkippedWiiuNames.forEach { skippedName ->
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
                // (zip entries scanned, multi-pick files sniffed, at
                // pick time): a settled NDS entry counts
                // toward the NDS row, a settled non-NDS entry toward
                // the 3DS row. An entry whose settling sniff failed
                // stays Unknown and counts toward neither row: when
                // some entries settled it is announced below and
                // settled again (or skipped) at batch prep, before
                // its output is named, never announced as both
                // families; when none settled there is no row to
                // pick from, the failure takes the label's place and
                // start stays disabled. A single input whose sniff
                // failed is the same case (singleUnsettled below).
                if (batchNoSettled) {
                    if (!zipScanning && !multiPickScanning) {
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
                }
                if (singleUnsettled) {
                    if (singleDetecting) {
                        Text(
                            stringResource(R.string.nds_format_detecting),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (wiiuFailureSingle || wiiuFolderFailedSingle) {
                        // The Wii U card above already carries the
                        // failure line; only the retry is missing.
                        TextButton(
                            onClick = { retrySniff() },
                            enabled = !inputSwitchDisabled,
                        ) { Text(stringResource(R.string.nds_format_retry)) }
                    } else {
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
                }
                // A multi-pick renders its two rows between its
                // tile groups above; every other input renders
                // them here, after its tile.
                if (showThreeDsRow && inputMode != InputMode.MultiPick) {
                    ThreeDsFormatRow(
                        label = stringResource(R.string.format_label_3ds),
                        format = format,
                        onFormatChange = { format = it },
                        enabled = !inputSwitchDisabled,
                    )
                }
                if (showNdsRow && inputMode != InputMode.MultiPick) {
                    NdsFormatRow(
                        label = stringResource(R.string.format_label_nds),
                        ndsFormat = ndsFormat,
                        onFormatChange = { ndsFormat = it },
                        enabled = !inputSwitchDisabled,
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

                if (isBatch && batchHasUnknown && (batchHasNds || batchHas3ds)) {
                    Text(
                        stringResource(R.string.batch_format_unsettled_some),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (isBatch && inputMode != InputMode.MultiPick && batchHas3ds && format != OutputFormat.Cia) {
                    Text(
                        stringResource(R.string.batch_format_fallback_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (isBatch && inputMode == InputMode.Zip) {
                    Text(stringResource(R.string.batch_zip_output_label))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !zipGrouped,
                            onClick = { zipGrouped = false },
                            enabled = !inputSwitchDisabled,
                            label = { Text(stringResource(R.string.batch_zip_flat)) },
                        )
                        FilterChip(
                            selected = zipGrouped,
                            onClick = { zipGrouped = true },
                            enabled = !inputSwitchDisabled,
                            label = { Text(stringResource(R.string.batch_zip_grouped)) },
                        )
                    }
                    Text(
                        text = if (zipGrouped)
                            stringResource(R.string.batch_zip_grouped_help)
                        else stringResource(R.string.batch_zip_flat_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (!singleUnsettled) {
                    FormatFallbackWarning(requested = requestedFormat, metadata = metadata)
                }

            }

            // Per-pick error and refusal messages sit at the
            // bottom of the left block, never above the tiles.
            singleFileError?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (inputMode == InputMode.Zip &&
                !zipScanning && zipEntries.isEmpty() && zipSkippedWiiuNames.isEmpty()
            ) {
                Text(
                    stringResource(R.string.batch_zip_no_files),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (inputMode == InputMode.MultiPick &&
                !multiPickScanning && multiPickEntries.isEmpty()
            ) {
                Text(
                    stringResource(R.string.multi_pick_no_convertible),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Box(modifier = Modifier.fillMaxWidth())
        }
        val statusLogContent: @Composable ColumnScope.() -> Unit = {
            // A multi-item service job renders the batch view even
            // when this state has no zip loaded (relaunched while a
            // batch runs or after it ended).
            val bs = batchState?.value
            // The batch view is this state's own batch job: one it
            // launched or adopted (state.batchJob, set by the
            // mirror effect above), or one still Running (which
            // blocks any new input, so it cannot be stale). A held
            // Done/Cancelled from a previous input falls through
            // to the single view (the new input's own log) instead
            // of showing the old batch's log under it.
            val batchJobView = state.batchJob ||
                (bs is BatchState.Running && bs.total > 1)
            if (batchJobView) {
                if (batchState?.value !is BatchState.Running && status.isNotEmpty()) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // The whole batch log from the service (header,
                // one section per item, the summary at the end),
                // kept across recomposition and recreation by the
                // state flow; the session-header logLines only
                // stand in before a job publishes anything.
                val batchLog = when (bs) {
                    is BatchState.Running -> bs.batchLog
                    is BatchState.Done -> bs.batchLog
                    is BatchState.Cancelled -> bs.batchLog
                    else -> emptyList()
                }
                LogPanel(
                    lines = batchLog.ifEmpty { logLines },
                    modifier = Modifier.weight(1f),
                )
            } else {
                // The single-mode status line, as in the batch
                // branch above: while running the pill carries it,
                // and once finished it is the only place the outcome
                // wording (incl. launch failures no log line covers)
                // reaches the screen.
                if (!isRunning && status.isNotEmpty()) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = when (lastResult) {
                            is DecryptResult.Failure -> MaterialTheme.colorScheme.error
                            is DecryptResult.AlreadyDecrypted -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                LogPanel(
                    lines = logLines,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        // The bar along the bottom is the start button and the
        // progress in one: tap it to start, it fills while the job
        // runs and says how the job ended. Tapping it while a job
        // runs (or while a batch is being prepared) asks first.
        val actionBar: @Composable () -> Unit = {
            val bs = batchState?.value
            val scheme = MaterialTheme.colorScheme
            val stopLabel = stringResource(R.string.stop_decrypting)
            val tapToStop = stringResource(R.string.tap_to_stop)
            // WUA chosen but the probe found no disc/title key
            // match: the pill goes greyed with the setup label,
            // yet stays tappable -- a tap re-probes and runs the
            // normal flow once the keys match (see
            // onWiiuBlockedTap). The specific reason is the
            // card's short key line and its ? pop-up, not a
            // second line under the pill.
            val wiiuBlocked = showWiiuRow && wiiuFormat == WiiuOp.Wua &&
                wiiuInfo?.ready != true
            val pill: ProgressPillState = when {
                bs is BatchState.Running -> ProgressPillState(
                    fill = ((bs.index + bs.currentPercent.coerceIn(0, 100) / 100f) / bs.total.coerceAtLeast(1)),
                    fillColor = scheme.primary,
                    label = stringResource(
                        R.string.batch_running,
                        bs.index + 1, bs.total, bs.currentPercent, bs.currentName,
                    ),
                    trailingHint = tapToStop,
                    onClick = { showStopDialog = true },
                    onClickLabel = stopLabel,
                )
                preparingBatch -> ProgressPillState(
                    fill = 0f,
                    fillColor = scheme.primary,
                    label = stringResource(R.string.batch_preparing),
                    trailingHint = tapToStop,
                    onClick = { showStopDialog = true },
                    onClickLabel = stopLabel,
                )
                isRunning -> ProgressPillState(
                    fill = percent.coerceIn(0, 100) / 100f,
                    fillColor = scheme.primary,
                    label = (if (status.isNotEmpty()) {
                        stringResource(R.string.progress_percent_status, percent, status)
                    } else {
                        stringResource(R.string.progress_percent, percent)
                    }),
                    trailingHint = tapToStop,
                    onClick = { showStopDialog = true },
                    onClickLabel = stopLabel,
                )
                // A held Done/Cancelled is this state's batch
                // result only when it launched or adopted it
                // (state.batchJob): after a new input is loaded
                // (resetForNewInput cleared batchJob) a previous
                // batch's Done must fall through to the start pill
                // below, not deadlock it with a dead summary.
                state.batchJob && bs is BatchState.Done -> {
                    val ok = bs.results.count { it.result is DecryptResult.Success }
                    val skipped = bs.results.count { it.result is DecryptResult.AlreadyDecrypted }
                    val failed = bs.results.count { it.result is DecryptResult.Failure }
                    ProgressPillState(
                        fill = 1f,
                        fillColor = if (failed > 0) scheme.error else scheme.primary,
                        label = stringResource(R.string.batch_done_summary, ok, skipped, failed),
                    )
                }
                state.batchJob && bs is BatchState.Cancelled ->
                    ProgressPillState(1f, scheme.onSurfaceVariant, stringResource(R.string.progress_cancelled))
                !isBatch && lastResult is DecryptResult.Success ->
                    ProgressPillState(1f, scheme.primary, stringResource(R.string.progress_done))
                !isBatch && lastResult is DecryptResult.AlreadyDecrypted ->
                    ProgressPillState(1f, scheme.tertiary, stringResource(R.string.already_decrypted))
                !isBatch && lastResult is DecryptResult.Cancelled ->
                    ProgressPillState(1f, scheme.onSurfaceVariant, stringResource(R.string.progress_cancelled))
                !isBatch && lastResult is DecryptResult.Failure ->
                    ProgressPillState(1f, scheme.error, stringResource(R.string.progress_failed))
                inputMode == InputMode.None -> ProgressPillState(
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
                        wiiuFolderFailedSingle -> wiiuFolderError
                            ?: stringResource(R.string.wiiu_folder_probe_failed)
                        singleDetecting -> stringResource(R.string.nds_format_detecting)
                        wiiuFailureSingle -> when (state.wiiuProbeFailure) {
                            WiiuProbeFailure.Corrupt ->
                                stringResource(R.string.wiiu_disc_corrupt)
                            WiiuProbeFailure.NotDisc ->
                                stringResource(R.string.wiiu_not_supported)
                            else -> stringResource(R.string.wiiu_probe_failed)
                        }
                        singleUnsettled -> stringResource(R.string.nds_format_unsettled)
                        else -> actionLabel
                    },
                    onClick = when {
                        wiiuBlocked -> ({ state.onWiiuBlockedTap { startAction() } })
                            .takeIf { canStart }
                        else -> startAction.takeIf { canStart }
                    },
                    isButton = true,
                    dimmed = wiiuBlocked,
                )
            }
            Column(modifier = Modifier.fillMaxWidth()) {
                ProgressPill(pill, modifier = Modifier.fillMaxWidth())
                state.wiiuKeyFeedback?.let { feedback ->
                    Text(
                        text = feedback,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
        }
        val controlsCard: @Composable (Modifier) -> Unit = { modifier ->
            Card(
                modifier = modifier,
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    controlsContent()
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
                // A batch zip stacks both format rows and the zip
                // output row in the controls, taller than a single
                // file's controls; give the card the larger share
                // of the stacked height so its action button fits.
                controlsCard(
                    Modifier
                        .fillMaxWidth()
                        .weight(if (isBatch) 1.35f else 1f),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    statusLogContent()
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
                    statusLogContent()
                }
            }
        }
        actionBar()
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
        AlertDialog(
            onDismissRequest = { showStopDialog = false },
            title = { Text(stringResource(R.string.stop_decrypting_title)) },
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
            onDismissRequest = { pendingLowSpace = null },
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
                    when (w) {
                        is PendingSpaceWarning.Single ->
                            startSingleAfterOutputPicked(w.output, w.inputBytes)
                        is PendingSpaceWarning.Batch -> startBatchAfterTreePicked(w.tree)
                        null -> {}
                    }
                }) { Text(stringResource(R.string.space_low_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingLowSpace = null }) {
                    Text(stringResource(R.string.space_low_cancel))
                }
            },
        )
    }

    // The single-file sniff + preview run in the state
    // (startSingleSniff, launched at install and on retry), not
    // in an effect here: a settled file must not be re-sniffed
    // just because this screen left composition and returned.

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

    LaunchedEffect(incomingUriState.value, inputSwitchDisabled) {
        val uri = incomingUriState.value ?: return@LaunchedEffect
        // Same gate as the pickers: while a job runs, an incoming
        // file must not reset the UI (that would orphan the job,
        // which resetRuntime cannot cancel). Leave it pending --
        // this effect re-runs when the job ends and consumes it
        // then; clearing it here would drop the open silently.
        if (inputSwitchDisabled) return@LaunchedEffect
        // Forward only: the grant, name lookup and install run on
        // IO in the state (acceptPickedUris), generation-guarded.
        incomingUriState.value = null
        state.acceptPickedUris(listOf(uri), R.string.incoming_unsupported)
    }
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
private fun PreviewCard(
    title: String,
    subtitle: String,
    icon: Bitmap?,
    badge: String? = null,
    loading: Boolean = false,
    reserveIconSlot: Boolean = true,
    filterQuality: FilterQuality = FilterQuality.Low,
    clear: ClearAction? = null,
    // An unsupported (or unidentified) file's tile: a red X in
    // the icon slot, at the game icons' size and place, instead
    // of an empty slot.
    unsupported: Boolean = false,
    // A format icon for a tile with no game artwork (a skipped
    // Wii U image in a multi-pick or a zip): the same slot at
    // the same size.
    formatIconRes: Int? = null,
) {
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
            // The 3DS card always reserves the 48dp slot (spinner
            // while reading, empty when there is no icon); the NDS
            // card is text-only without a banner icon.
            if (icon != null || reserveIconSlot || unsupported || formatIconRes != null) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (icon != null) {
                        // Low is the bitmap Image default (the 3DS
                        // card); the NDS card passes None for sharp
                        // 32x32 banner pixels.
                        Image(
                            bitmap = icon.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            filterQuality = filterQuality,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (unsupported) {
                        Icon(
                            imageVector = Icons.Filled.Cancel,
                            contentDescription = stringResource(R.string.unsupported_file),
                            tint = MaterialTheme.colorScheme.error,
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
                        // The unsupported reason is longer than a
                        // narrow tile is wide: let it wrap whole
                        // to two lines instead of ellipsising
                        // mid-word.
                        maxLines = if (unsupported) 2 else 1,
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
    }
}

@Composable
private fun GamePreviewCard(
    preview: GamePreview?,
    loading: Boolean,
    fileName: String,
    clear: ClearAction,
) {
    PreviewCard(
        title = preview?.name
            ?: preview?.titleId?.takeIf { it.isNotBlank() }
            ?: fileName,
        subtitle = titleSubtitleParts(preview?.kind, preview?.version, preview?.titleId)
            .joinToString("  ·  "),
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
private fun NdsPreviewCard(info: NdsInfo, clear: ClearAction) {
    // FilterQuality.None keeps the 32x32 banner pixels sharp
    // (nearest-neighbour) at 48dp.
    PreviewCard(
        title = info.bannerTitle.takeIf { it.isNotBlank() }
            ?: info.title.takeIf { it.isNotBlank() }
            ?: info.gamecode.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.nds_preview_unknown_title),
        subtitle = buildList {
            info.gamecode.takeIf { it.isNotBlank() }?.let { add(it) }
            info.maker.takeIf { it.isNotBlank() }?.let { add(it) }
        }.joinToString("  ·  "),
        icon = info.icon,
        badge = buildList {
            add(info.family.display)
            if (info.alreadyDecrypted) add(stringResource(R.string.already_decrypted))
        }.joinToString("  ·  "),
        reserveIconSlot = false,
        filterQuality = FilterQuality.None,
        clear = clear,
    )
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
// disc icon when it could not, a red X when the input is not a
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
    icon: Bitmap?,
    fileName: String,
    clear: ClearAction,
    selectedOp: WiiuOp,
    failedMessage: String? = null,
) {
    // The red X is the not-supported mark: an unreadable or
    // corrupt disc keeps the disc icon, while a folder that is
    // no title (failedMessage with no probe failure) is
    // unsupported too.
    val showUnsupportedMark = info == null &&
        (failure == WiiuProbeFailure.NotDisc ||
            (failure == null && failedMessage != null))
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
                    if (failure != null || failedMessage != null) {
                        Text(
                            text = failedMessage ?: when (failure) {
                                WiiuProbeFailure.Corrupt ->
                                    stringResource(R.string.wiiu_disc_corrupt)
                                WiiuProbeFailure.NotDisc ->
                                    stringResource(R.string.wiiu_not_supported)
                                else -> stringResource(R.string.wiiu_probe_failed)
                            },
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
                        info.productCode.ifBlank { null }?.let { add(it) }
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
private class ClearAction(val onClick: () -> Unit, val enabled: Boolean)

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
private fun rememberBoundService(ctx: Context): DecryptionService? {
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

private fun titleSubtitleParts(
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
private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        Result.failure(t)
    }

// The sniff of one direct file (a single pick or a multi-pick
// settle): the file is already on disk behind its uri, so no temp
// copy is needed the way a zip entry's is. Batch prep's retry of an
// unsettled multi-pick entry sniffs the same way in BatchPrep.
private suspend fun sniffDirectNds(ctx: Context, uri: Uri): NdsSniffResult =
    runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(uri) }
        .getOrElse { NdsSniffResult.Failed(it.message ?: "NDS sniff failed") }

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
    ) : PendingSpaceWarning
    data class Batch(val tree: Uri, override val available: Long, override val needed: Long) : PendingSpaceWarning
}

private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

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
// line, and the usual OK dismiss.
@Composable
internal fun HelpDialog(title: String, help: List<String>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
        },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                help.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        },
    )
}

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

// The one 3DS output selector: its heading (with help) over the
// centred format chips. Shared by the single-file and multi-pick
// layouts so the row reads and behaves identically in both.
@Composable
private fun ThreeDsFormatRow(
    label: String,
    format: OutputFormat,
    onFormatChange: (OutputFormat) -> Unit,
    enabled: Boolean,
) {
    FormatHeader(
        label = label,
        help = listOf(
            stringResource(R.string.format_desc_cia),
            stringResource(R.string.format_desc_cci),
            stringResource(R.string.format_desc_3ds),
        ),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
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

// The one NDS output selector, the NDS twin of ThreeDsFormatRow.
@Composable
private fun NdsFormatRow(
    label: String,
    ndsFormat: NdsOutputFormat,
    onFormatChange: (NdsOutputFormat) -> Unit,
    enabled: Boolean,
) {
    FormatHeader(
        label = label,
        help = listOf(
            stringResource(R.string.format_desc_nds_decrypted, "nds"),
            stringResource(R.string.format_desc_nds_decrypted, "dsi"),
            stringResource(R.string.format_desc_nds_trimmed_help),
        ),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        NdsOutputFormat.entries.filter { !it.trimmed }.forEach { f ->
            FilterChip(
                selected = ndsFormat.extension == f.extension,
                onClick = { onFormatChange(ndsFormat.withExtension(f.extension)) },
                enabled = enabled,
                label = { Text(".${f.extension}") },
            )
        }
        FilterChip(
            selected = ndsFormat.trimmed,
            onClick = { onFormatChange(ndsFormat.withTrimmed(!ndsFormat.trimmed)) },
            enabled = enabled,
            label = { Text(stringResource(R.string.nds_trimmed)) },
        )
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

