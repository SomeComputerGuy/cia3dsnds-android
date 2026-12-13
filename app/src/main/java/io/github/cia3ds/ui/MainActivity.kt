package io.github.cia3ds.ui

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.cia3ds.R
import io.github.cia3ds.prefs.rememberOutputTemplateState
import io.github.cia3ds.util.LogStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class IncomingFile(
    val uri: Uri,
    val isBundle: Boolean? = null,
    val grantHeld: Boolean = false,
    val releaseGrant: () -> Unit = {},
)

val LocalIncomingUri = compositionLocalOf<MutableState<IncomingFile?>> {
    error("LocalIncomingUri not provided")
}

val LocalOutputTemplate = compositionLocalOf<MutableState<String>> {
    error("LocalOutputTemplate not provided")
}

private const val KEY_INCOMING_URIS = "incomingUris"
private const val KEY_INCOMING_IS_BUNDLE = "incomingIsBundle"
private const val KEY_INCOMING_GRANT_HELD = "incomingGrantHeld"
private const val KEY_RESTORED_DECRYPT_GENERATION = "restoredDecryptGeneration"
private const val KEY_RESTORED_PACK_GENERATION = "restoredPackGeneration"

private const val TAG = "cia3ds-main"

private class QueuedIncomingState(
    initial: IncomingFile?,
    private val onDeliveryDropped: (IncomingFile) -> Unit = {},
) :
    MutableState<IncomingFile?> {

    private val pending = mutableStateOf(initial, referentialEqualityPolicy())

    var queued: IncomingFile? = null

    override var value: IncomingFile?
        get() = pending.value
        set(newValue) {
            val old = pending.value
            pending.value = if (newValue == null) {
                val next = queued
                queued = null
                next
            } else {
                newValue
            }
            if (newValue != null && old != null && old.uri != newValue.uri) {
                onDeliveryDropped(old)
            }
        }

    override operator fun component1(): IncomingFile? = value

    override operator fun component2(): (IncomingFile?) -> Unit =
        { newValue -> value = newValue }
}

internal fun consumeIncomingIfCurrent(
    slot: MutableState<IncomingFile?>,
    delivery: IncomingFile,
): Boolean {
    if (slot.value !== delivery) return false
    slot.value = null
    return true
}

internal fun stampIncomingIfCurrent(
    slot: MutableState<IncomingFile?>,
    delivery: IncomingFile,
    stamped: IncomingFile,
): Boolean {
    if (slot.value !== delivery) return false
    slot.value = stamped
    return true
}

internal fun dropIncomingIfCurrent(
    slot: MutableState<IncomingFile?>,
    delivery: IncomingFile,
): Boolean {
    if (slot.value !== delivery) return false
    delivery.releaseGrant()
    slot.value = null
    return true
}

class MainActivity : ComponentActivity() {

    private var queuedIncomingState: QueuedIncomingState? = null
    private var heldRestoredDeliveries: List<IncomingFile> = emptyList()
    private var restoredDecryptGeneration: Int? = null
    private var restoredPackGeneration: Int? = null
    companion object {
        private val heldPersistableGrants = mutableMapOf<Uri, Int>()

        private fun releasePersistableShare(
            resolver: ContentResolver,
            uri: Uri,
            grantHeld: Boolean,
        ) {
            if (!grantHeld) return
            val count = heldPersistableGrants[uri] ?: return
            if (count > 1) {
                heldPersistableGrants[uri] = count - 1
                return
            }
            heldPersistableGrants.remove(uri)
            runCatching {
                resolver.releasePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }

        private var persistedGrantsReconciled = false

        private fun reconcilePersistedGrants(resolver: ContentResolver) {
            if (persistedGrantsReconciled) return
            val persisted = runCatching { resolver.persistedUriPermissions }
                .getOrNull() ?: return
            persistedGrantsReconciled = true
            for (permission in persisted) {
                if (permission.isReadPermission &&
                    permission.uri !in heldPersistableGrants
                ) {
                    runCatching {
                        resolver.releasePersistableUriPermission(
                            permission.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val restoredDeliveries = savedInstanceState?.let { state ->
            restoredDeliveries(state)
        }.orEmpty()
        val initial = if (savedInstanceState == null) extractUri(intent) else null
        val hasRestored = restoredDeliveries.isNotEmpty()
        val incoming = QueuedIncomingState(
            if (hasRestored) null else initial?.let { stampedDelivery(it) },
            onDeliveryDropped = { delivery ->
                delivery.releaseGrant()
            },
        )
        queuedIncomingState = incoming
        if (hasRestored) {
            val inheritedShares = heldPersistableGrants.toMap()
            val adoptedShares = mutableMapOf<Uri, Int>()
            heldRestoredDeliveries = restoredDeliveries.map { delivery ->
                val adopted = delivery.grantHeld &&
                    (adoptedShares[delivery.uri] ?: 0) <
                    (inheritedShares[delivery.uri] ?: 0)
                if (adopted) {
                    adoptedShares[delivery.uri] =
                        (adoptedShares[delivery.uri] ?: 0) + 1
                }
                val taken = adopted || takePersistableIfOffered(delivery.uri)
                IncomingFile(
                    delivery.uri,
                    delivery.isBundle,
                    grantHeld = taken,
                    releaseGrant = grantReleaseCallback(delivery.uri, taken),
                )
            }
            restoredDecryptGeneration = savedInstanceState
                ?.getInt(KEY_RESTORED_DECRYPT_GENERATION, -1)
                ?.takeIf { it >= 0 }
            restoredPackGeneration = savedInstanceState
                ?.getInt(KEY_RESTORED_PACK_GENERATION, -1)
                ?.takeIf { it >= 0 }
            revalidateRestoredDeliveries(heldRestoredDeliveries)
        }
        reconcilePersistedGrants(contentResolver)
        setContent {
            Cia3dsApp(incoming)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val live = listOfNotNull(
            queuedIncomingState?.value,
            queuedIncomingState?.queued,
        ) + heldRestoredDeliveries
        if (live.isNotEmpty()) {
            outState.putStringArray(
                KEY_INCOMING_URIS,
                live.map { it.uri.toString() }.toTypedArray(),
            )
            outState.putIntArray(
                KEY_INCOMING_IS_BUNDLE,
                live.map {
                    when (it.isBundle) {
                        true -> 1
                        false -> 0
                        null -> -1
                    }
                }.toIntArray(),
            )
            outState.putIntArray(
                KEY_INCOMING_GRANT_HELD,
                live.map { if (it.grantHeld) 1 else 0 }.toIntArray(),
            )
            if (heldRestoredDeliveries.isNotEmpty()) {
                restoredDecryptGeneration?.let {
                    outState.putInt(KEY_RESTORED_DECRYPT_GENERATION, it)
                }
                restoredPackGeneration?.let {
                    outState.putInt(KEY_RESTORED_PACK_GENERATION, it)
                }
            }
        }
    }

    private fun restoredDeliveries(state: Bundle): List<IncomingFile> {
        val uris = state.getStringArray(KEY_INCOMING_URIS) ?: return emptyList()
        val bundles = state.getIntArray(KEY_INCOMING_IS_BUNDLE)
        val grantsHeld = state.getIntArray(KEY_INCOMING_GRANT_HELD)
        return uris.mapIndexed { index, uri ->
            IncomingFile(
                Uri.parse(uri),
                when (bundles?.getOrNull(index)) {
                    1 -> true
                    0 -> false
                    else -> null
                },
                grantHeld = grantsHeld?.getOrNull(index) == 1,
            )
        }
    }

    private fun takePersistableIfOffered(uri: Uri): Boolean {
        val taken = runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.isSuccess
        if (taken) {
            heldPersistableGrants[uri] = (heldPersistableGrants[uri] ?: 0) + 1
        }
        return taken
    }

    private fun stampedDelivery(uri: Uri): IncomingFile {
        val taken = takePersistableIfOffered(uri)
        return IncomingFile(
            uri,
            grantHeld = taken,
            releaseGrant = grantReleaseCallback(uri, taken),
        )
    }

    private fun grantReleaseCallback(uri: Uri, grantHeld: Boolean): () -> Unit {
        val resolver = applicationContext.contentResolver
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                releasePersistableShare(resolver, uri, grantHeld)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            val pending = listOfNotNull(
                queuedIncomingState?.value,
                queuedIncomingState?.queued,
            ) + heldRestoredDeliveries
            pending.forEach { it.releaseGrant() }
        }
    }

    private fun revalidateRestoredDeliveries(
        restored: List<IncomingFile>,
    ) {
        val candidates = restored.map { it.uri }.distinct()
        if (candidates.isEmpty()) return
        val decryptState = ViewModelProvider(this)[DecryptUiState::class.java]
        val packState = ViewModelProvider(this)[PackUiState::class.java]
        val decryptGeneration = restoredDecryptGeneration
            ?.takeIf { it <= decryptState.inputChangeGeneration }
            ?: decryptState.inputChangeGeneration
        val packGeneration = restoredPackGeneration
            ?.takeIf { it <= packState.selectionGeneration }
            ?: packState.selectionGeneration
        restoredDecryptGeneration = decryptGeneration
        restoredPackGeneration = packGeneration
        lifecycleScope.launch {
            val dead = withContext(Dispatchers.IO) {
                candidates.filter { uri ->
                    runCatching {
                        // A null descriptor is a dead grant like a
                        // throw (the Cia3ds callers' `?: fail`
                        // shape): counting it readable would
                        // publish the delivery dead for its tab
                        // to fail on deep in a pick lane.
                        contentResolver.openFileDescriptor(uri, "r")?.use { }
                            ?: error("no descriptor for $uri")
                    }.isFailure
                }
            }
            // Publish the survivors in restored order (pending
            // first, then the queued one) into the slots still
            // free; a survivor that finds both slots taken is
            // dropped behind the newer opens.
            heldRestoredDeliveries = emptyList()
            val superseded = decryptState.inputChangeGeneration != decryptGeneration ||
                decryptState.singleAccepting || decryptState.additionalAccepting ||
                packState.selectionGeneration != packGeneration ||
                packState.anyLoading
            queuedIncomingState?.let { state ->
                for (survivor in restored) {
                    // A dead grant leaves for good, and a survivor
                    // superseded by a pick, append or clear made
                    // while the probe ran (see above) -- or one
                    // that finds both slots taken -- is dropped
                    // behind the newer input: either way its share
                    // of the uri's persistable grant is released here.
                    if (survivor.uri in dead) {
                        survivor.releaseGrant()
                        continue
                    }
                    if (superseded) {
                        Log.w(
                            TAG,
                            "restored incoming superseded by a newer pick: ${survivor.uri}",
                        )
                        survivor.releaseGrant()
                        continue
                    }
                    when {
                        state.value == null -> state.value = survivor
                        state.queued == null -> state.queued = survivor
                        else -> survivor.releaseGrant()
                    }
                }
            }
            if (dead.isEmpty()) return@launch
            dead.forEach { uri ->
                Log.w(TAG, "restored incoming uri no longer readable: $uri")
            }
            Toast.makeText(
                this@MainActivity, R.string.incoming_open_failed, Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractUri(intent)?.let { uri ->
            val state = queuedIncomingState ?: return@let
            val delivery = stampedDelivery(uri)
            // A delivery still awaiting its tab keeps the slot:
            // the tabs clear the state only when they consume it,
            // and that clear hands a queued delivery into the
            // slot (see QueuedIncomingState), so this open queues
            // behind it instead of replacing it unseen or being
            // dropped. With nothing pending it takes the slot
            // directly.
            if (state.value == null) {
                state.value = delivery
            } else {
                // A third open replacing the queued delivery drops
                // it unseen: release its share of the uri's grant
                // (the per-uri count keeps the grant while the
                // same uri still lives in the slot or the new
                // queued delivery).
                state.queued?.releaseGrant()
                state.queued = delivery
            }
        }
    }

    private fun extractUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            // Some senders carry the uri only in the clip data,
            // with intent.data null: fall back to its first item
            // instead of dropping the delivery silently.
            Intent.ACTION_VIEW -> intent.data
                ?: intent.clipData
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.uri
            else -> null
        }
    }
}

@Composable
fun Cia3dsApp(incomingUri: MutableState<IncomingFile?>) {
    val themePref = rememberThemePrefState()
    val outputTemplate = rememberOutputTemplateState()
    CompositionLocalProvider(
        LocalThemePref provides themePref,
        LocalIncomingUri provides incomingUri,
        LocalOutputTemplate provides outputTemplate,
    ) {
        Cia3dsTheme(pref = themePref.value) {
            var screen by rememberSaveable { mutableStateOf(Screen.Decrypt) }
            // The persistent Decrypt | Pack tabs inside the 48dp
            // top bar (no extra row: landscape handhelds have
            // little height). Decrypt is the default, also after
            // process death (saveable). Screen.Settings/About
            // return here -- back from a sub-screen lands on the
            // active tab, because `tab` is untouched by sub-screen
            // navigation (the BackHandler and SubScreenTopBar
            // below both keep setting screen = Screen.Decrypt for
            // exactly that meaning).
            var tab by rememberSaveable { mutableStateOf(PackTab.Decrypt) }
            val decryptState = viewModel<DecryptUiState>()
            val packState = viewModel<PackUiState>()
            BackHandler(enabled = screen != Screen.Decrypt) {
                screen = Screen.Decrypt
            }
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    when (screen) {
                        Screen.Decrypt -> MainTabTopBar(
                            tab = tab,
                            onTab = { tab = it },
                            onSettings = { screen = Screen.Settings },
                            onAbout = { screen = Screen.About },
                        )
                        Screen.Settings -> SubScreenTopBar(
                            titleRes = R.string.settings_title,
                            onBack = { screen = Screen.Decrypt },
                        )
                        Screen.About -> SubScreenTopBar(
                            titleRes = R.string.about_title,
                            onBack = { screen = Screen.Decrypt },
                        )
                    }
                },
            ) { innerPadding ->
                // Scaffold's content padding already includes the
                // window insets (no bottom bar, so its bottom is
                // exactly the navigation-bar inset): adding
                // navigationBarsPadding() on top would double it
                // and leave a dead band under the bottom bar.
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    when (screen) {
                        Screen.Decrypt -> if (tab == PackTab.Pack) {
                            PackScreen(
                                packState,
                                // The Decrypt tab's pre-start phase
                                // also holds the mutual one-job gate.
                                decryptState.preStartBusy,
                                // A non-bundle VIEW delivery on
                                // the Pack tab switches to Decrypt
                                // (the inverse of Q3); PackScreen
                                // leaves it pending for
                                // DecryptScreen there.
                                onNonBundleIncoming = { tab = PackTab.Decrypt },
                            )
                        } else {
                            DecryptScreen(
                                decryptState,
                                // The Pack tab's pre-start phase
                                // likewise holds the gate here.
                                packState.preStartBusy,
                                // A bundle VIEW delivery switches to
                                // the Pack tab (Q3); DecryptScreen
                                // leaves it pending for PackScreen.
                                onBundleIncoming = { tab = PackTab.Pack },
                            )
                        }
                        Screen.Settings -> SettingsScreen()
                        Screen.About -> AboutScreen()
                    }
                }
            }
        }
    }
}

private enum class Screen { Decrypt, Settings, About }

// The two tabs inside the main top bar. Decrypt is the default;
// each tab keeps its own ViewModel state across switches.
internal enum class PackTab { Decrypt, Pack }

// Clipboard payloads travel through a binder transaction (about 1 MiB
// in total), so a long log is copied from its tail.
private const val MAX_CLIPBOARD_LOG_BYTES = 256 * 1024

// The top bar's log icon: a menu to save or copy the latest job
// log. Save runs the picker MainTabTopBar registered once above
// its width branch (see LogDropdownMenu); Save/Copy themselves
// live in LogDropdownMenu below, shared with the overflow menu a
// narrow top bar shows instead of the separate actions
// (TopBarOverflowMenu picks Log there and opens the same
// dropdown).
@Composable
private fun LogMenu(onSaveLog: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ReceiptLong,
                contentDescription = stringResource(R.string.log_menu),
            )
        }
        LogDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            onSaveLog = onSaveLog,
        )
    }
}

// The log Save/Copy dropdown. Opening it resolves LogStream's
// readable file once (the current job's log when it exists and is
// non-empty, else the previous process's log, else none) to enable
// the items; Copy then re-resolves when it runs, so it copies the
// log current at the tap rather than the file judged when the menu
// opened. Save launches the picker registered once in
// MainTabTopBar, above its width branch (onSaveLog), so a
// recreation that flips the branch while the picker is open
// still delivers the result;
// the save itself re-resolves the log file when the result
// lands, for the same reason. The items are disabled while
// there is no log yet, and a failed save or copy is reported
// with its own string instead of failing silently; a failed
// save also takes back the destination the picker created for
// it, so no empty .txt is left behind looking like a saved log.
@Composable
private fun LogDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onSaveLog: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var logFile by remember { mutableStateOf<java.io.File?>(null) }
    fun showLogError(resId: Int) {
        Toast.makeText(ctx, ctx.getString(resId), Toast.LENGTH_LONG).show()
    }
    LaunchedEffect(expanded) {
        if (expanded) {
            logFile = null
            logFile = withContext(Dispatchers.IO) { LogStream.readableFile(ctx) }
        }
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.log_save)) },
            enabled = logFile != null,
            onClick = {
                onDismissRequest()
                onSaveLog()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.log_copy)) },
            enabled = logFile != null,
            onClick = {
                onDismissRequest()
                scope.launch {
                    // NonCancellable read: this scope dies with
                    // the composition (navigating to
                    // Settings/About), and a cancel landing at
                    // the read's suspension point must not
                    // suppress the copy itself. A cancellation
                    // that still surfaces from the read is
                    // caught as null below, so the outcome is
                    // reported as a failed copy in the
                    // NonCancellable block instead of vanishing
                    // with the cancelled scope.
                    val text = try {
                        withContext(NonCancellable + Dispatchers.IO) {
                            // Read under LogStream's own lock, the one
                            // its writers hold (@Synchronized append,
                            // start's truncate): reading outside it
                            // races a starting job's in-place truncate
                            // of current.log -- the copy could get the
                            // new job's header spliced in, or short-read
                            // and fail spuriously.
                            synchronized(LogStream) {
                                val f = LogStream.readableFile(ctx)
                                f?.let {
                                    runCatching {
                                        java.io.RandomAccessFile(it, "r").use { raf ->
                                            val start = (raf.length() - MAX_CLIPBOARD_LOG_BYTES).coerceAtLeast(0)
                                            raf.seek(start)
                                            val buf = ByteArray((raf.length() - start).toInt())
                                            raf.readFully(buf)
                                            // A tail cut lands at an
                                            // arbitrary byte: start at
                                            // the next line boundary so
                                            // the paste never begins
                                            // mid-line (or mid-UTF-8
                                            // character), and mark the
                                            // truncation for whoever
                                            // reads the pasted log.
                                            val tailStart = if (start > 0) {
                                                val nl = buf.indexOf('\n'.code.toByte())
                                                if (nl >= 0) nl + 1 else buf.size
                                            } else {
                                                0
                                            }
                                            val tail = String(buf, tailStart, buf.size - tailStart, Charsets.UTF_8)
                                            if (start > 0) {
                                                ctx.getString(R.string.log_copy_truncated) + "\n" + tail
                                            } else {
                                                tail
                                            }
                                        }
                                    }.getOrNull()
                                }
                            }
                        }
                    } catch (_: CancellationException) {
                        null
                    }
                    withContext(NonCancellable) {
                        val clipboard = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        val copied = text != null && clipboard != null && runCatching {
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("cia3dsnds log", text))
                        }.isSuccess
                        if (!copied) showLogError(R.string.log_copy_failed)
                    }
                }
            },
        )
    }
}

// The one overflow button a narrow top bar shows instead of the
// three separate actions (MainTabTopBar): Settings, Log and About
// in a dropdown, in the same order as the icons. Picking Log
// closes this menu and opens the log dropdown in its place,
// anchored to the same button, so Save and Copy stay behind it.
@Composable
private fun TopBarOverflowMenu(onSettings: () -> Unit, onAbout: () -> Unit, onSaveLog: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var logExpanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = Icons.Filled.MoreVert,
                contentDescription = stringResource(R.string.more_options),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.nav_settings)) },
                onClick = {
                    expanded = false
                    onSettings()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.log_menu)) },
                onClick = {
                    expanded = false
                    logExpanded = true
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.nav_about)) },
                onClick = {
                    expanded = false
                    onAbout()
                },
            )
        }
        LogDropdownMenu(
            expanded = logExpanded,
            onDismissRequest = { logExpanded = false },
            onSaveLog = onSaveLog,
        )
    }
}

// The joined Decrypt | Bundle switch a narrow top bar shows
// instead of the two tabs (MainTabTopBar), immediately left of
// the overflow button: both views stay visible with the active
// one filled, one tap to switch; the segments are the full
// 48dp bar height, so each touch target stays 48dp. Choosing
// the active view does nothing -- onTab is not called, so the
// view is neither reloaded nor reset; choosing the other view
// switches tab, and each tab keeps its own ViewModel state
// (picked files, log, running job) across the switch.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TopBarViewSwitcher(tab: PackTab, onTab: (PackTab) -> Unit) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.height(48.dp)) {
        SegmentedButton(
            modifier = Modifier.height(48.dp),
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            onClick = {
                if (tab != PackTab.Decrypt) onTab(PackTab.Decrypt)
            },
            selected = tab == PackTab.Decrypt,
            label = { Text(stringResource(R.string.tab_decrypt)) },
        )
        SegmentedButton(
            modifier = Modifier.height(48.dp),
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            onClick = {
                if (tab != PackTab.Pack) onTab(PackTab.Pack)
            },
            selected = tab == PackTab.Pack,
            label = { Text(stringResource(R.string.tab_pack)) },
        )
    }
}

// Shorter than the 64dp Material default: the landscape handheld
// screen has little height to spare.
private val TOP_BAR_HEIGHT = 48.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MainTabTopBar(
    tab: PackTab,
    onTab: (PackTab) -> Unit,
    onSettings: () -> Unit,
    onAbout: () -> Unit,
) {
    // The log Save picker, registered once here, above the width
    // branch in the bar below: registering it inside either menu
    // would key the result to that menu's place in the tree, and
    // a recreation that flips the branch (rotate while the
    // picker is open) would lose the result and leave the empty
    // .txt the picker created. Both menus launch through
    // onSaveLog instead.
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // The save-log take-back's scope, deliberately not tied to
    // this composition: the cleanup hangs off the save job's
    // completion (see the launcher below), which can fire after
    // this composition has left -- a scope cancelled with the
    // composition would be born cancelled there and strand the
    // empty document. Nothing cancels it; each cleanup launched
    // into it runs to completion and the scope is dropped with
    // the composition.
    val cleanupScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    fun showLogError(resId: Int) {
        Toast.makeText(ctx, ctx.getString(resId), Toast.LENGTH_LONG).show()
    }
    val saveLogLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            // Flips only once the copy has settled, on the IO
            // thread; the completion handler reads it from
            // whichever thread settles the job.
            val saved = AtomicBoolean(false)
            scope.launch(Dispatchers.IO) {
                val savedOk = runCatching {
                    // Snapshot the log to a cache temp under
                    // LogStream's own lock, the one its writers
                    // hold (@Synchronized append, start's
                    // truncate): resolving and reading outside it
                    // races a starting job's in-place truncate of
                    // current.log, which would splice the new job's
                    // header into the saved log mid-copy. The
                    // snapshot copy itself is local-disk work; the
                    // write to the picked document below runs
                    // after the lock is released, so a slow SD or
                    // cloud provider no longer stalls every
                    // LogStream.append from the running job behind
                    // this copy. The temp is deleted once streamed.
                    val snapshot = synchronized(LogStream) {
                        val src = LogStream.readableFile(ctx)
                            ?: error("no log file")
                        val tmp = java.io.File(
                            ctx.cacheDir,
                            "log-save-${java.util.UUID.randomUUID()}.tmp",
                        )
                        try {
                            tmp.outputStream().use { out ->
                                src.inputStream().use { it.copyTo(out) }
                            }
                            tmp
                        } catch (t: Throwable) {
                            // Checked, like the success path's
                            // snapshot delete below: a refused
                            // delete leaks the cache temp silently
                            // otherwise.
                            if (runCatching { tmp.delete() }.getOrDefault(false) != true) {
                                android.util.Log.e(
                                    "MainActivity",
                                    "could not delete log-save snapshot ${tmp.name}",
                                )
                            }
                            throw t
                        }
                    }
                    try {
                        val os = ctx.contentResolver.openOutputStream(uri, "wt")
                            ?: error("no output stream")
                        os.use { out ->
                            snapshot.inputStream().use { it.copyTo(out) }
                        }
                    } finally {
                        if (runCatching { snapshot.delete() }.getOrDefault(false) != true) {
                            android.util.Log.e(
                                "MainActivity",
                                "could not delete log-save snapshot ${snapshot.name}",
                            )
                        }
                    }
                }.isSuccess
                saved.set(savedOk)
                if (!savedOk) {
                    // NonCancellable: this scope dies with the
                    // composition (navigating to Settings/About),
                    // and a cancel landing here must not suppress
                    // the failure toast. The empty-document
                    // take-back itself hangs off the job's
                    // completion below, not this body: a cancel
                    // before the body even starts (leaving the
                    // composition between the picker return and
                    // the IO dispatch) never reaches here, and a
                    // take-back registered only inside the body
                    // would strand the empty .txt.
                    withContext(NonCancellable + Dispatchers.Main) {
                        showLogError(R.string.log_save_failed)
                    }
                }
            }.invokeOnCompletion {
                if (!saved.get()) {
                    // Checked, like every other created-document
                    // take-back: a refused delete() would leave
                    // the empty .txt behind looking like a saved
                    // log, silently. Runs on the cleanup scope
                    // (never cancelled with this composition), so
                    // it lands even when the body above never
                    // started or was cancelled mid-copy.
                    cleanupScope.launch {
                        val deleted = runCatching {
                            DocumentFile.fromSingleUri(ctx, uri)?.delete()
                        }.getOrNull() == true
                        if (!deleted) {
                            android.util.Log.e(
                                "MainActivity",
                                "could not delete empty saved-log document $uri",
                            )
                        }
                    }
                }
            }
        }
    }
    val onSaveLog: () -> Unit = {
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        saveLogLauncher.launch("cia3dsnds-log-$ts.txt")
    }
    // Under 380dp of bar width the three actions collapse into
    // the one overflow button (TopBarOverflowMenu) and the two
    // tabs into the joined Decrypt | Bundle switch beside it
    // (TopBarViewSwitcher), both views always visible. The
    // title text is dropped there (the logo stays) to make room
    // for both labels. At 380dp and above — landscape included,
    // since it is the bar's width that counts — the title and
    // the separate icons stay exactly as they are. Keyed on the
    // bar's own width, not the screen's, so a narrow
    // split-screen pane counts too.
    BoxWithConstraints {
        val compactTitle = maxWidth < 380.dp
        TopAppBar(
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(
                        painter = painterResource(R.drawable.app_logo),
                        contentDescription = null,
                        modifier = Modifier.size(28.dp).clip(CircleShape),
                    )
                    if (!compactTitle) {
                        Spacer(Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            expandedHeight = TOP_BAR_HEIGHT,
            actions = {
                if (compactTitle) {
                    TopBarViewSwitcher(tab = tab, onTab = onTab)
                    TopBarOverflowMenu(
                        onSettings = onSettings,
                        onAbout = onAbout,
                        onSaveLog = onSaveLog,
                    )
                } else {
                    // Material3 Tab: proper tab semantics (role, selected,
                    // position) for accessibility, standalone in the
                    // actions row. No underline: a standalone Tab draws
                    // none (the indicator belongs to TabRow), which is
                    // what the 48dp bar needs. A Tab sizes to the width
                    // its parent offers (TabRow divides its row between
                    // tabs), so standalone it must be pinned to its
                    // content width, or the first tab takes the whole
                    // actions row and pushes the title, the other tab
                    // and the icons off screen.
                    Tab(
                        selected = tab == PackTab.Decrypt,
                        onClick = { onTab(PackTab.Decrypt) },
                        modifier = Modifier.width(IntrinsicSize.Max).height(40.dp),
                        text = {
                            Text(
                                text = stringResource(R.string.tab_decrypt),
                                fontWeight = if (tab == PackTab.Decrypt) {
                                    FontWeight.SemiBold
                                } else {
                                    FontWeight.Normal
                                },
                                color = if (tab == PackTab.Decrypt) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        },
                    )
                    Tab(
                        selected = tab == PackTab.Pack,
                        onClick = { onTab(PackTab.Pack) },
                        modifier = Modifier.width(IntrinsicSize.Max).height(40.dp),
                        text = {
                            Text(
                                text = stringResource(R.string.tab_pack),
                                fontWeight = if (tab == PackTab.Pack) {
                                    FontWeight.SemiBold
                                } else {
                                    FontWeight.Normal
                                },
                                color = if (tab == PackTab.Pack) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        },
                    )
                    IconButton(onClick = onSettings) {
                        Icon(
                            imageVector = Icons.Filled.Settings,
                            contentDescription = stringResource(R.string.nav_settings),
                        )
                    }
                    LogMenu(onSaveLog = onSaveLog)
                    IconButton(onClick = onAbout) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = stringResource(R.string.nav_about),
                        )
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubScreenTopBar(titleRes: Int, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(stringResource(titleRes), style = MaterialTheme.typography.titleMedium) },
        expandedHeight = TOP_BAR_HEIGHT,
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                )
            }
        },
    )
}
