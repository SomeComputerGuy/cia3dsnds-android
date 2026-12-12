package io.github.cia3ds.ui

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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.cia3ds.R
import io.github.cia3ds.prefs.rememberOutputTemplateState
import io.github.cia3ds.util.LogStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val LocalIncomingUri = compositionLocalOf<MutableState<Uri?>> {
    error("LocalIncomingUri not provided")
}

val LocalOutputTemplate = compositionLocalOf<MutableState<String>> {
    error("LocalOutputTemplate not provided")
}

class MainActivity : ComponentActivity() {

    private var incomingUriState: MutableState<Uri?>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Only a fresh create consumes the VIEW intent: on
        // recreation (rotation, font/locale change) the same intent
        // is re-delivered, and replaying it would reload the file it
        // first opened over whatever the user has since picked.
        // Later opens arrive through onNewIntent.
        val initial = if (savedInstanceState == null) extractUri(intent) else null
        // Created here, before setContent, and reused by the
        // composition below: assigning it inside the composition
        // left onNewIntent with nowhere to put a VIEW uri that
        // arrived before the first composition ran, and the uri
        // was silently dropped.
        val incoming = mutableStateOf(initial)
        incomingUriState = incoming
        setContent {
            Cia3dsApp(incoming)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractUri(intent)?.let { uri ->
            incomingUriState?.value = uri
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
fun Cia3dsApp(incomingUri: MutableState<Uri?>) {
    val themePref = rememberThemePrefState()
    val outputTemplate = rememberOutputTemplateState()
    CompositionLocalProvider(
        LocalThemePref provides themePref,
        LocalIncomingUri provides incomingUri,
        LocalOutputTemplate provides outputTemplate,
    ) {
        Cia3dsTheme(pref = themePref.value) {
            var screen by rememberSaveable { mutableStateOf(Screen.Decrypt) }
            val decryptState = viewModel<DecryptUiState>()
            BackHandler(enabled = screen != Screen.Decrypt) {
                screen = Screen.Decrypt
            }
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    when (screen) {
                        Screen.Decrypt -> DecryptTopBar(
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
                        Screen.Decrypt -> DecryptScreen(decryptState)
                        Screen.Settings -> SettingsScreen()
                        Screen.About -> AboutScreen()
                    }
                }
            }
        }
    }
}

private enum class Screen { Decrypt, Settings, About }

// Clipboard payloads travel through a binder transaction (about 1 MiB
// in total), so a long log is copied from its tail.
private const val MAX_CLIPBOARD_LOG_BYTES = 256 * 1024

// The top bar's log icon: a menu to save or copy the latest job
// log. Save runs the picker DecryptTopBar registered once above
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
// DecryptTopBar, above its width branch (onSaveLog), so a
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
                    val text = withContext(Dispatchers.IO) {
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
                    val clipboard = ctx.getSystemService(android.content.ClipboardManager::class.java)
                    val copied = text != null && clipboard != null && runCatching {
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("cia3dsnds log", text))
                    }.isSuccess
                    if (!copied) showLogError(R.string.log_copy_failed)
                }
            },
        )
    }
}

// The one overflow button a narrow top bar shows instead of the
// three separate actions (DecryptTopBar): Settings, Log and About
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

// Shorter than the 64dp Material default: the landscape handheld
// screen has little height to spare.
private val TOP_BAR_HEIGHT = 48.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DecryptTopBar(onSettings: () -> Unit, onAbout: () -> Unit) {
    // The log Save picker, registered once here, above the width
    // branch in the bar below: registering it inside either menu
    // would key the result to that menu's place in the tree, and
    // a recreation that flips the branch (rotate while the
    // picker is open) would lose the result and leave the empty
    // .txt the picker created. Both menus launch through
    // onSaveLog instead.
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    fun showLogError(resId: Int) {
        Toast.makeText(ctx, ctx.getString(resId), Toast.LENGTH_LONG).show()
    }
    val saveLogLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val src = LogStream.readableFile(ctx)
                val saved = src != null && runCatching {
                    val os = ctx.contentResolver.openOutputStream(uri, "wt")
                        ?: error("no output stream")
                    os.use { out -> src.inputStream().use { it.copyTo(out) } }
                }.isSuccess
                if (!saved) {
                    runCatching {
                        DocumentFile.fromSingleUri(ctx, uri)?.delete()
                    }
                    withContext(Dispatchers.Main) { showLogError(R.string.log_save_failed) }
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
    // the one overflow button (TopBarOverflowMenu), leaving the
    // title the rest of the bar beside that single button: at
    // 320dp the text slot is 320-16-28-10-48 = 218dp for ~138dp
    // of titleMedium glyphs at font scale 1.0 (~179dp at 1.3),
    // so the full title and the 28dp logo stay at every width
    // instead of shrinking, and the one-line ellipsis stays as
    // the safety net for larger font scales. At 380dp and above
    // — landscape included, since it is the bar's width that
    // counts — the title and the separate icons stay exactly as
    // they are. Keyed on the bar's own width, not the screen's,
    // so a narrow split-screen pane counts too.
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
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            expandedHeight = TOP_BAR_HEIGHT,
            actions = {
                if (compactTitle) {
                    TopBarOverflowMenu(
                        onSettings = onSettings,
                        onAbout = onAbout,
                        onSaveLog = onSaveLog,
                    )
                } else {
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
