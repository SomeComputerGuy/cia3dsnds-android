package io.github.cia3ds.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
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
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.cia3ds.R
import io.github.cia3ds.prefs.rememberOutputTemplateState
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.wiiu.ConsoleFile
import io.github.cia3ds.wiiu.ConsoleImportResult
import io.github.cia3ds.wiiu.ParseResult
import io.github.cia3ds.wiiu.StreamTooLargeException
import io.github.cia3ds.wiiu.UrlAuth
import io.github.cia3ds.wiiu.WiiuKeyParser
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.wiiu.downloadKeyText
import io.github.cia3ds.wiiu.readBytesCapped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

// One result message from a key-store operation, handed from the
// view model to whichever screen is composed when it lands.
data class KeyStoreMessage(val text: String, val isError: Boolean)

// The Wii U key store's user-initiated writes (key imports, the
// URL download, console-file import/remove, key deletion), held
// at app level like DecryptUiState. These operations write a
// persistent database on the user's say-so, so they run in
// viewModelScope — which survives switching between the Settings
// and Keys screens — not in a screen's rememberCoroutineScope,
// which disposing the screen would cancel mid-import. Each call
// is one coroutine, end to end (parse and store included); the
// outcome is published on `message`, which the composed screen
// shows and consumes. CancellationException always propagates.
class KeyStoreUiState(application: Application) : AndroidViewModel(application) {

    private val appContext: Context
        get() = getApplication<Application>()
    private val store: WiiuKeyStore
        get() = WiiuKeyStore.get(appContext)

    private val _message = MutableStateFlow<KeyStoreMessage?>(null)
    val message: StateFlow<KeyStoreMessage?> = _message.asStateFlow()

    private val _downloading = MutableStateFlow(false)
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()

    // The downloader's own fixed failure message for the URL
    // dialog, so a failed download can be reported in the dialog
    // (which stays open, fields intact) instead of closing it.
    private val _urlError = MutableStateFlow<String?>(null)
    val urlError: StateFlow<String?> = _urlError.asStateFlow()

    private val _downloadSucceeded = MutableStateFlow(false)
    val downloadSucceeded: StateFlow<Boolean> = _downloadSucceeded.asStateFlow()

    fun consumeMessage() {
        _message.value = null
    }

    fun clearUrlError() {
        _urlError.value = null
    }

    fun setUrlError(message: String) {
        _urlError.value = message
    }

    fun consumeDownloadSucceeded() {
        _downloadSucceeded.value = false
    }

    private fun showMessage(text: String, isError: Boolean = false) {
        _message.value = KeyStoreMessage(text, isError)
    }

    fun addKeysFromText(text: String, source: String) {
        viewModelScope.launch {
            val parsed = withContext(Dispatchers.IO) { WiiuKeyParser.parseText(text) }
            addParsedKeys(parsed, source)
        }
    }

    fun importKeyFile(uri: Uri) {
        viewModelScope.launch {
            val read = withContext(Dispatchers.IO) { readKeyFile(appContext, uri) }
            val bytes = read.bytes
            when {
                read.tooLarge -> showMessage(
                    appContext.getString(R.string.wiiu_key_file_too_large),
                    isError = true,
                )
                bytes == null -> showMessage(
                    appContext.getString(R.string.wiiu_key_file_read_failed),
                    isError = true,
                )
                else -> {
                    val name = withContext(Dispatchers.IO) { displayName(appContext, uri) }
                    val parsed = withContext(Dispatchers.IO) {
                        WiiuKeyParser.parseFile(bytes, name)
                    }
                    if (parsed.looksLikeOtp) {
                        showMessage(
                            appContext.getString(R.string.wiiu_looks_like_otp),
                            isError = true,
                        )
                    } else {
                        addParsedKeys(parsed, name)
                    }
                }
            }
        }
    }

    fun importConsoleFile(kind: ConsoleFile, uri: Uri) {
        viewModelScope.launch {
            val result = try {
                store.importConsoleFile(kind, uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(
                    appContext.getString(R.string.wiiu_console_import_failed, kind.fileName),
                    isError = true,
                )
                return@launch
            }
            when (result) {
                is ConsoleImportResult.Success ->
                    showMessage(appContext.getString(R.string.wiiu_console_imported, kind.fileName))
                is ConsoleImportResult.WrongSize -> showMessage(
                    if (result.actual > result.expected) {
                        appContext.resources.getQuantityString(
                            R.plurals.wiiu_console_too_large,
                            result.expected,
                            kind.fileName,
                            result.expected,
                        )
                    } else {
                        appContext.resources.getQuantityString(
                            R.plurals.wiiu_console_wrong_size,
                            result.actual,
                            kind.fileName,
                            result.expected,
                            result.actual,
                        )
                    },
                    isError = true,
                )
                ConsoleImportResult.Failed -> showMessage(
                    appContext.getString(R.string.wiiu_console_import_failed, kind.fileName),
                    isError = true,
                )
            }
        }
    }

    fun removeConsoleFile(kind: ConsoleFile) {
        viewModelScope.launch {
            val removed = try {
                store.removeConsoleFile(kind)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!removed) {
                showMessage(
                    appContext.getString(R.string.wiiu_console_remove_failed, kind.fileName),
                    isError = true,
                )
            }
        }
    }

    // Deletes on success only: the caller clears its selection in
    // onResult, and a failed delete is reported here instead of
    // looking done while the rows stay put.
    fun deleteKeys(keys: Collection<String>, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val deleted = try {
                store.delete(keys)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(
                    appContext.getString(R.string.wiiu_store_failed),
                    isError = true,
                )
                false
            }
            onResult(deleted)
        }
    }

    // Downloads, parses and stores in this one coroutine. On
    // failure the dialog stays up: urlError carries the
    // downloader's fixed message there. On success
    // downloadSucceeded tells the dialog to close and clear.
    fun downloadKeys(url: String, auth: UrlAuth) {
        val host = try {
            java.net.URI(url).host?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: appContext.getString(R.string.wiiu_source_url)
        viewModelScope.launch {
            _downloading.value = true
            val result = downloadKeyText(url, auth)
            _downloading.value = false
            result.fold(
                onSuccess = { text ->
                    val parsed = withContext(Dispatchers.IO) {
                        WiiuKeyParser.parseText(text)
                    }
                    addParsedKeys(parsed, host)
                    _downloadSucceeded.value = true
                },
                onFailure = { e ->
                    _urlError.value = e.message
                        ?.takeIf { it.isNotBlank() }
                        ?: appContext.getString(R.string.wiiu_download_failed)
                },
            )
        }
    }

    private suspend fun addParsedKeys(parsed: ParseResult, source: String) {
        val result = try {
            store.add(parsed.keys, source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showMessage(appContext.getString(R.string.wiiu_store_failed), isError = true)
            return
        }
        showMessage(formatAddResult(appContext, parsed, result.added, result.alreadyStored))
    }
}

private fun formatAddResult(
    ctx: Context,
    parsed: ParseResult,
    added: Int,
    alreadyStored: Int,
): String {
    if (added == 0 && alreadyStored == 0 && parsed.ignoredLines == 0) {
        return ctx.getString(R.string.wiiu_no_keys_found)
    }
    val parts = ArrayList<String>()
    if (added > 0) {
        parts += ctx.resources.getQuantityString(R.plurals.wiiu_result_added, added, added)
    }
    if (alreadyStored > 0) {
        parts += ctx.resources.getQuantityString(R.plurals.wiiu_result_stored, alreadyStored, alreadyStored)
    }
    if (parsed.ignoredLines > 0) {
        parts += ctx.resources.getQuantityString(
            R.plurals.wiiu_result_ignored,
            parsed.ignoredLines,
            parsed.ignoredLines,
        )
    }
    return parts.joinToString(", ")
}

private data class KeyFileRead(val bytes: ByteArray?, val tooLarge: Boolean)

private const val MAX_KEY_FILE_BYTES = 1024 * 1024

private fun readKeyFile(ctx: Context, uri: Uri): KeyFileRead {
    try {
        val input = ctx.contentResolver.openInputStream(uri) ?: return KeyFileRead(null, false)
        input.use { stream ->
            return try {
                KeyFileRead(stream.readBytesCapped(MAX_KEY_FILE_BYTES), tooLarge = false)
            } catch (e: StreamTooLargeException) {
                KeyFileRead(null, tooLarge = true)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return KeyFileRead(null, tooLarge = false)
    }
}

private fun displayName(ctx: Context, uri: Uri): String {
    val fromCursor = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    return fromCursor?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment
        ?: ctx.getString(R.string.wiiu_import_key_file)
}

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
