package io.github.cia3ds.ui

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import androidx.compose.ui.platform.LocalResources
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
import kotlinx.coroutines.Dispatchers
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

private class QueuedIncomingState(initial: IncomingFile?) :
    MutableState<IncomingFile?> {

    private val pending = mutableStateOf(initial, referentialEqualityPolicy())

    var queued: IncomingFile? = null

    override var value: IncomingFile?
        get() = pending.value
        set(newValue) {
            pending.value = if (newValue == null) {
                val next = queued
                queued = null
                next
            } else {
                newValue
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
                        contentResolver.openFileDescriptor(uri, "r").use { }
                    }.isFailure
                }
            }
            heldRestoredDeliveries = emptyList()
            val superseded = decryptState.inputChangeGeneration != decryptGeneration ||
                decryptState.singleAccepting || decryptState.additionalAccepting ||
                packState.selectionGeneration != packGeneration ||
                packState.anyLoading
            queuedIncomingState?.let { state ->
                for (survivor in restored) {
                    if (survivor.uri in dead) {
                        survivor.releaseGrant()
                        continue
                    }
                    if (superseded) {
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
            if (state.value == null) {
                state.value = delivery
            } else {
                state.queued?.releaseGrant()
                state.queued = delivery
            }
        }
    }

    private fun extractUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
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
            var tab by rememberSaveable { mutableStateOf(PackTab.Decrypt) }
            val decryptState = viewModel<DecryptUiState>()
            val packState = viewModel<PackUiState>()
            val keyStoreState = viewModel<KeyStoreUiState>()
            BackHandler(enabled = screen != Screen.Decrypt) {
                screen = if (screen == Screen.Keys) Screen.Settings else Screen.Decrypt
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
                        Screen.Keys -> SubScreenTopBar(
                            titleRes = R.string.wiiu_title_keys_title,
                            onBack = { screen = Screen.Settings },
                        )
                        Screen.About -> SubScreenTopBar(
                            titleRes = R.string.about_title,
                            onBack = { screen = Screen.Decrypt },
                        )
                    }
                },
            ) { innerPadding ->
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    when (screen) {
                        Screen.Decrypt -> if (tab == PackTab.Pack) {
                            PackScreen(
                                packState,
                                decryptState.preStartBusy,
                                onNonBundleIncoming = { tab = PackTab.Decrypt },
                            )
                        } else {
                            DecryptScreen(
                                decryptState,
                                packState.preStartBusy,
                                onBundleIncoming = { tab = PackTab.Pack },
                            )
                        }
                        Screen.Settings -> SettingsScreen(
                            onManageKeys = { screen = Screen.Keys },
                            keyStoreState = keyStoreState,
                        )
                        Screen.Keys -> KeysScreen(keyStoreState)
                        Screen.About -> AboutScreen()
                    }
                }
            }
        }
    }
}

private enum class Screen { Decrypt, Settings, Keys, About }

internal enum class PackTab { Decrypt, Pack }

private const val MAX_CLIPBOARD_LOG_BYTES = 256 * 1024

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

@Composable
private fun LogDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onSaveLog: () -> Unit,
) {
    val ctx = LocalContext.current
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    var logFile by remember { mutableStateOf<java.io.File?>(null) }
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
                    val text = withContext(Dispatchers.IO) {
                        synchronized(LogStream) {
                            val f = LogStream.readableFile(ctx)
                            f?.let {
                                runCatching {
                                    java.io.RandomAccessFile(it, "r").use { raf ->
                                        val start = (raf.length() - MAX_CLIPBOARD_LOG_BYTES).coerceAtLeast(0)
                                        raf.seek(start)
                                        val buf = ByteArray((raf.length() - start).toInt())
                                        raf.readFully(buf)
                                        val tailStart = if (start > 0) {
                                            val nl = buf.indexOf('\n'.code.toByte())
                                            if (nl >= 0) nl + 1 else buf.size
                                        } else {
                                            0
                                        }
                                        val tail = String(buf, tailStart, buf.size - tailStart, Charsets.UTF_8)
                                        if (start > 0) {
                                            res.getString(R.string.log_copy_truncated) + "\n" + tail
                                        } else {
                                            tail
                                        }
                                    }
                                }.getOrNull()
                            }
                        }
                    }
                    val clipboard = ctx.getSystemService(android.content.ClipboardManager::class.java)
                    val copied = text != null && clipboard != null && runCatching {
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("cia3dsnds log", text))
                    }.isSuccess
                    if (!copied) Toast.makeText(ctx, res.getString(R.string.log_copy_failed), Toast.LENGTH_LONG).show()
                }
            },
        )
    }
}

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
                text = { Text(stringResource(R.string.log_menu)) },
                onClick = {
                    expanded = false
                    logExpanded = true
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.nav_settings)) },
                onClick = {
                    expanded = false
                    onSettings()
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TopBarViewSwitcher(tab: PackTab, onTab: (PackTab) -> Unit) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.height(48.dp)) {
        SegmentedButton(
            modifier = Modifier.height(48.dp),
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            onClick = { onTab(PackTab.Decrypt) },
            selected = tab == PackTab.Decrypt,
            label = { Text(stringResource(R.string.tab_decrypt)) },
        )
        SegmentedButton(
            modifier = Modifier.height(48.dp),
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            onClick = { onTab(PackTab.Pack) },
            selected = tab == PackTab.Pack,
            label = { Text(stringResource(R.string.tab_pack)) },
        )
    }
}

private val TOP_BAR_HEIGHT = 48.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MainTabTopBar(
    tab: PackTab,
    onTab: (PackTab) -> Unit,
    onSettings: () -> Unit,
    onAbout: () -> Unit,
) {
    val ctx = LocalContext.current
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    val saveLogLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val savedOk = runCatching {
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
                            tmp.delete()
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
                        snapshot.delete()
                    }
                }.isSuccess
                if (!savedOk) {
                    runCatching { DocumentFile.fromSingleUri(ctx, uri)?.delete() }
                    withContext(Dispatchers.Main) { Toast.makeText(ctx, res.getString(R.string.log_save_failed), Toast.LENGTH_LONG).show() }
                }
            }
        }
    }
    val onSaveLog: () -> Unit = {
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        saveLogLauncher.launch("cia3dsnds-log-$ts.txt")
    }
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
                    LogMenu(onSaveLog = onSaveLog)
                    IconButton(onClick = onSettings) {
                        Icon(
                            imageVector = Icons.Filled.Settings,
                            contentDescription = stringResource(R.string.nav_settings),
                        )
                    }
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
