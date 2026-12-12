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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.Info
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
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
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
        setContent {
            val incoming = remember { mutableStateOf(initial) }
            incomingUriState = incoming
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
            val keyStoreState = viewModel<KeyStoreUiState>()
            BackHandler(enabled = screen != Screen.Decrypt) {
                screen = if (screen == Screen.Keys) Screen.Settings else Screen.Decrypt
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
                        Screen.Keys -> SubScreenTopBar(
                            titleRes = R.string.wiiu_keys_screen_title,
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
                        .padding(innerPadding)
                        .navigationBarsPadding(),
                ) {
                    when (screen) {
                        Screen.Decrypt -> DecryptScreen(decryptState)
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

// Clipboard payloads travel through a binder transaction (about 1 MiB
// in total), so a long log is copied from its tail.
private const val MAX_CLIPBOARD_LOG_BYTES = 256 * 1024

// The top bar's log icon: a menu to save or copy the latest job
// log. Opening the menu resolves LogStream's readable file once
// (the current job's log when it exists and is non-empty, else the
// previous process's log); Save and Copy then read that same file,
// so the file saved is the file that enabled the item. The items
// are disabled while there is no log yet, and a failed save or
// copy is reported instead of failing silently.
@Composable
private fun LogMenu() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var logFile by remember { mutableStateOf<java.io.File?>(null) }
    fun showLogError(detail: String) {
        Toast.makeText(ctx, ctx.getString(R.string.error_generic, detail), Toast.LENGTH_LONG).show()
    }
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val src = logFile
                val saved = src != null && runCatching {
                    val os = ctx.contentResolver.openOutputStream(uri, "wt")
                        ?: error("no output stream")
                    os.use { out -> src.inputStream().use { it.copyTo(out) } }
                }.isSuccess
                if (!saved) {
                    withContext(Dispatchers.Main) { showLogError("could not save log") }
                }
            }
        }
    }
    Box {
        IconButton(onClick = {
            logFile = null
            expanded = true
            scope.launch(Dispatchers.IO) {
                val f = LogStream.readableFile(ctx)
                logFile = if (f.exists() && f.length() > 0) f else null
            }
        }) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ReceiptLong,
                contentDescription = stringResource(R.string.log_menu),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.log_save)) },
                enabled = logFile != null,
                onClick = {
                    expanded = false
                    val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                        .format(java.util.Date())
                    saveLauncher.launch("cia3dsnds-log-$ts.txt")
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.log_copy)) },
                enabled = logFile != null,
                onClick = {
                    expanded = false
                    val src = logFile
                    scope.launch {
                        val text = src?.let { f ->
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    java.io.RandomAccessFile(f, "r").use { raf ->
                                        val start = (raf.length() - MAX_CLIPBOARD_LOG_BYTES).coerceAtLeast(0)
                                        raf.seek(start)
                                        val buf = ByteArray((raf.length() - start).toInt())
                                        raf.readFully(buf)
                                        String(buf, Charsets.UTF_8)
                                    }
                                }.getOrNull()
                            }
                        }
                        val clipboard = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        val copied = text != null && clipboard != null && runCatching {
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("cia3dsnds log", text))
                        }.isSuccess
                        if (!copied) showLogError("could not copy log")
                    }
                },
            )
        }
    }
}

// Shorter than the 64dp Material default: the landscape handheld
// screen has little height to spare.
private val TOP_BAR_HEIGHT = 48.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DecryptTopBar(onSettings: () -> Unit, onAbout: () -> Unit) {
    TopAppBar(
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    painter = painterResource(R.drawable.app_logo),
                    contentDescription = null,
                    modifier = Modifier.size(28.dp).clip(CircleShape),
                )
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium)
            }
        },
        expandedHeight = TOP_BAR_HEIGHT,
        actions = {
            IconButton(onClick = onSettings) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.nav_settings),
                )
            }
            LogMenu()
            IconButton(onClick = onAbout) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = stringResource(R.string.nav_about),
                )
            }
        },
    )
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
