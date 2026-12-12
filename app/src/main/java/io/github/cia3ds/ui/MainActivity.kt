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
import io.github.cia3ds.wiiu.SourcedKey
import io.github.cia3ds.wiiu.StreamTooLargeException
import io.github.cia3ds.wiiu.UrlAuth
import io.github.cia3ds.wiiu.VaultImportError
import io.github.cia3ds.wiiu.VaultImportException
import io.github.cia3ds.wiiu.VaultKind
import io.github.cia3ds.wiiu.VaultParseResult
import io.github.cia3ds.wiiu.WiiuKeyParser
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.wiiu.WiiuVaultParser
import io.github.cia3ds.wiiu.downloadKeyText
import io.github.cia3ds.wiiu.readBytesCapped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream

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
// outcome is published on `messages`, a buffered one-shot channel
// the composed screen collects and shows, including successes.
// One operation at a time: `busy` (read by the screens to disable
// their actions) is set for the whole coroutine and later calls
// are dropped while it is up, so results cannot overwrite each
// other. CancellationException always propagates.
class KeyStoreUiState(application: Application) : AndroidViewModel(application) {

    private val appContext: Context
        get() = getApplication<Application>()
    private val store: WiiuKeyStore
        get() = WiiuKeyStore.get(appContext)

    // Buffered one-shot results: a result landing while no
    // collector is composed (the user switched screens, or is on
    // the Decrypt screen) waits here until a screen collects it,
    // instead of being conflated into a single state slot.
    private val _messages = Channel<KeyStoreMessage>(Channel.BUFFERED)
    val messages: Flow<KeyStoreMessage> = _messages.receiveAsFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _downloading = MutableStateFlow(false)
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()

    // The downloader's own fixed failure message for the URL
    // dialog, so a failed download can be reported in the dialog
    // (which stays open, fields intact) instead of closing it.
    private val _urlError = MutableStateFlow<String?>(null)
    val urlError: StateFlow<String?> = _urlError.asStateFlow()

    private val _downloadSucceeded = MutableStateFlow(false)
    val downloadSucceeded: StateFlow<Boolean> = _downloadSucceeded.asStateFlow()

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
        _messages.trySend(KeyStoreMessage(text, isError))
    }

    // Runs one operation at a time: while `busy` is up, further
    // calls are dropped (the screens also disable their actions,
    // so this is the backstop, not the only guard).
    private fun launchOp(block: suspend () -> Unit) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                block()
            } finally {
                _busy.value = false
            }
        }
    }

    fun addKeysFromText(text: String, source: String) {
        launchOp {
            val parsed = withContext(Dispatchers.IO) { WiiuKeyParser.parseText(text) }
            if (!addParsedKeys(parsed, source)) {
                showMessage(appContext.getString(R.string.wiiu_store_failed), isError = true)
            }
        }
    }

    // Every picked file is read and parsed before anything is
    // stored: a file past a vault cap, a damaged archive, an
    // otp.bin lookalike or a read failure stops the whole batch
    // with nothing stored, so a multi-select never lands half of
    // itself. The common key a ticket needs is fetched lazily —
    // only a picked ticket (loose, or inside a package) asks for
    // it, once per batch — as a copy wiped when the batch is read,
    // so a plain keys.txt batch never touches the store for it.
    fun importKeyFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        launchOp {
            var fetchedCommonKey: ByteArray? = null
            var commonKeyFetched = false
            val read = try {
                withContext(Dispatchers.IO) {
                    readKeyFiles(appContext, uris) {
                        if (!commonKeyFetched) {
                            commonKeyFetched = true
                            fetchedCommonKey = store.commonKey()
                        }
                        fetchedCommonKey
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KeyFilesRead.ReadFailed
            } finally {
                fetchedCommonKey?.fill(0)
            }
            when (read) {
                is KeyFilesRead.Success -> {
                    val result = try {
                        store.addAll(read.items)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        showMessage(
                            appContext.getString(R.string.wiiu_store_failed),
                            isError = true,
                        )
                        return@launchOp
                    }
                    showMessage(
                        formatAddResult(
                            appContext,
                            added = result.added,
                            alreadyStored = result.alreadyStored,
                            ignoredLines = read.ignoredLines,
                            ignoredEntries = read.ignoredEntries,
                            skippedPersonalized = read.skippedPersonalized,
                            skippedNeedsCommonKey = read.skippedNeedsCommonKey,
                        ),
                    )
                }
                KeyFilesRead.TextTooLarge -> showMessage(
                    appContext.getString(R.string.wiiu_key_file_too_large),
                    isError = true,
                )
                KeyFilesRead.TooLarge -> showMessage(
                    appContext.getString(R.string.wiiu_import_too_large),
                    isError = true,
                )
                KeyFilesRead.Corrupt -> showMessage(
                    appContext.getString(R.string.wiiu_vault_unreadable),
                    isError = true,
                )
                KeyFilesRead.LooksLikeOtp -> showMessage(
                    appContext.getString(R.string.wiiu_looks_like_otp),
                    isError = true,
                )
                KeyFilesRead.ReadFailed -> showMessage(
                    appContext.getString(R.string.wiiu_key_file_read_failed),
                    isError = true,
                )
            }
        }
    }

    fun importConsoleFile(kind: ConsoleFile, uri: Uri) {
        launchOp {
            val result = try {
                store.importConsoleFile(kind, uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(
                    appContext.getString(R.string.wiiu_console_import_failed, kind.fileName),
                    isError = true,
                )
                return@launchOp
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
        launchOp {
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
        launchOp {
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
    // any failure the dialog stays up with its fields intact:
    // urlError carries the message there (the downloader's, or
    // the store-failure text when the download worked but the
    // keys could not be saved). Only a stored download sets
    // downloadSucceeded, which tells the dialog to close and
    // clear.
    fun downloadKeys(url: String, auth: UrlAuth) {
        val host = try {
            java.net.URI(url).host?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: appContext.getString(R.string.wiiu_source_url)
        launchOp {
            _downloading.value = true
            try {
                val result = downloadKeyText(url, auth)
                result.fold(
                    onSuccess = { text ->
                        val parsed = withContext(Dispatchers.IO) {
                            WiiuKeyParser.parseText(text)
                        }
                        if (addParsedKeys(parsed, host)) {
                            _downloadSucceeded.value = true
                        } else {
                            _urlError.value =
                                appContext.getString(R.string.wiiu_store_failed)
                        }
                    },
                    onFailure = { e ->
                        _urlError.value = e.message
                            ?.takeIf { it.isNotBlank() }
                            ?: appContext.getString(R.string.wiiu_download_failed)
                    },
                )
            } finally {
                _downloading.value = false
            }
        }
    }

    // True when the keys were stored (and the success result
    // shown); false on a store failure, with no message sent —
    // the caller reports it where it belongs (the settings card
    // for pasted text, the URL dialog for a download).
    private suspend fun addParsedKeys(parsed: ParseResult, source: String): Boolean {
        val result = try {
            store.add(parsed.keys, source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        showMessage(
            formatAddResult(
                appContext,
                added = result.added,
                alreadyStored = result.alreadyStored,
                ignoredLines = parsed.ignoredLines,
            ),
        )
        return true
    }
}

private fun formatAddResult(
    ctx: Context,
    added: Int,
    alreadyStored: Int,
    ignoredLines: Int = 0,
    ignoredEntries: Int = 0,
    skippedPersonalized: Int = 0,
    skippedNeedsCommonKey: Int = 0,
): String {
    val parts = ArrayList<String>()
    if (added > 0) {
        parts += ctx.resources.getQuantityString(R.plurals.wiiu_result_added, added, added)
    }
    if (alreadyStored > 0) {
        parts += ctx.resources.getQuantityString(R.plurals.wiiu_result_stored, alreadyStored, alreadyStored)
    }
    if (ignoredLines > 0) {
        parts += ctx.resources.getQuantityString(
            R.plurals.wiiu_result_ignored,
            ignoredLines,
            ignoredLines,
        )
    }
    if (ignoredEntries > 0) {
        parts += ctx.resources.getQuantityString(
            R.plurals.wiiu_result_ignored_entries,
            ignoredEntries,
            ignoredEntries,
        )
    }
    if (skippedPersonalized > 0) {
        parts += ctx.resources.getQuantityString(
            R.plurals.wiiu_result_skipped_personalized,
            skippedPersonalized,
            skippedPersonalized,
        )
    }
    if (skippedNeedsCommonKey > 0) {
        parts += ctx.resources.getQuantityString(
            R.plurals.wiiu_result_skipped_needs_common,
            skippedNeedsCommonKey,
            skippedNeedsCommonKey,
        )
    }
    if (parts.isEmpty()) {
        return ctx.getString(R.string.wiiu_no_keys_found)
    }
    return parts.joinToString(", ")
}

private sealed interface KeyFilesRead {
    data class Success(
        val items: List<SourcedKey>,
        val ignoredLines: Int,
        val ignoredEntries: Int,
        val skippedPersonalized: Int,
        val skippedNeedsCommonKey: Int,
    ) : KeyFilesRead

    // A text key file past the 1 MiB cap (its own long-standing
    // message), and a vault source past one of its caps.
    data object TextTooLarge : KeyFilesRead
    data object TooLarge : KeyFilesRead
    data object Corrupt : KeyFilesRead
    data object LooksLikeOtp : KeyFilesRead
    data object ReadFailed : KeyFilesRead
}

private const val MAX_KEY_FILE_BYTES = 1024 * 1024

// Reads every picked file by content: the first 512 bytes of each
// are peeked and pushed back, then the file is treated as a vault
// package (gzip or plain tar), a loose json, one ticket, or -
// anything else - exactly as before (text keys under the 1 MiB cap,
// a 16-byte binary key, the otp.bin lookalike). Vault results merge
// into the same batch; the first failure ends the read and the
// caller stores nothing. A gzip file whose decompressed stream is
// not a tar, and a '[' file that does not parse as JSON, fall back
// to that text treatment instead of failing the batch: the sniff
// claims formats by their first bytes, and text can share them.
// `commonKey` is asked for only when a ticket actually needs it.
private suspend fun readKeyFiles(
    ctx: Context,
    uris: List<Uri>,
    commonKey: suspend () -> ByteArray?,
): KeyFilesRead {
    val items = ArrayList<SourcedKey>()
    var ignoredLines = 0
    var ignoredEntries = 0
    var skippedPersonalized = 0
    var skippedNeedsCommonKey = 0

    fun merge(result: VaultParseResult, source: String) {
        result.keys.mapTo(items) { SourcedKey(it, source) }
        ignoredEntries += result.ignoredEntries
        skippedPersonalized += result.skippedPersonalized
        skippedNeedsCommonKey += result.skippedNeedsCommonKey
    }

    // The text treatment, for the unclaimed branch and for the two
    // fallbacks above: parses the bytes, merges any keys, and
    // returns the failure to stop the batch with, or null.
    fun textKeys(bytes: ByteArray, source: String): KeyFilesRead? {
        val parsed = WiiuKeyParser.parseFile(bytes, source)
        if (parsed.looksLikeOtp) {
            return KeyFilesRead.LooksLikeOtp
        }
        ignoredLines += parsed.ignoredLines
        parsed.keys.mapTo(items) { SourcedKey(it, source) }
        return null
    }

    // A gzip file: a package when its decompressed stream starts
    // with a tar header (or an empty tar's zero block), parsed as
    // one; anything else is a gzipped text key file and takes the
    // text treatment on the decompressed bytes. A stream that is
    // not gzip at all behind the magic is Corrupt, as a package
    // claimed by content failing to decompress always was.
    suspend fun readGzipped(
        raw: InputStream,
        commonKey: suspend () -> ByteArray?,
        source: String,
    ): KeyFilesRead? {
        val gunzipped = try {
            GZIPInputStream(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw VaultImportException(VaultImportError.Corrupt)
        }
        val pushed = PushbackInputStream(gunzipped, 512)
        val head = ByteArray(512)
        var headRead = 0
        try {
            while (headRead < head.size) {
                val n = pushed.read(head, headRead, head.size - headRead)
                if (n < 0) break
                headRead += n
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw VaultImportException(VaultImportError.Corrupt)
        }
        pushed.unread(head, 0, headRead)
        val isPackage = headRead == head.size &&
            (WiiuVaultParser.isTarHeader(head) ||
                head.all { it == 0.toByte() })
        if (isPackage) {
            merge(WiiuVaultParser.parseArchive(pushed, gzipped = false, commonKey), source)
            return null
        }
        val bytes = try {
            pushed.readBytesCapped(MAX_KEY_FILE_BYTES)
        } catch (e: StreamTooLargeException) {
            return KeyFilesRead.TextTooLarge
        }
        return textKeys(bytes, source)
    }

    for (uri in uris) {
        val name = displayName(ctx, uri)
        val raw = try {
            ctx.contentResolver.openInputStream(uri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return KeyFilesRead.ReadFailed
        } ?: return KeyFilesRead.ReadFailed
        val failure = raw.use { stream ->
            val peek = PushbackInputStream(stream, 512)
            val header = ByteArray(512)
            var read = 0
            try {
                while (read < header.size) {
                    val n = peek.read(header, read, header.size - read)
                    if (n < 0) break
                    read += n
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@use KeyFilesRead.ReadFailed
            }
            peek.unread(header, 0, read)
            try {
                when (WiiuVaultParser.sniff(header, read)) {
                    VaultKind.GzipTar -> {
                        val failure = readGzipped(peek, commonKey, name)
                        if (failure != null) return@use failure
                    }
                    VaultKind.Tar ->
                        merge(WiiuVaultParser.parseArchive(peek, gzipped = false, commonKey), name)
                    VaultKind.Json -> {
                        val bytes = try {
                            peek.readBytesCapped(WiiuVaultParser.MAX_JSON_BYTES)
                        } catch (e: StreamTooLargeException) {
                            return@use KeyFilesRead.TooLarge
                        }
                        try {
                            merge(
                                WiiuVaultParser.parseJson(bytes.toString(Charsets.UTF_8)),
                                name,
                            )
                        } catch (e: VaultImportException) {
                            // Claimed as JSON by its first bytes but
                            // does not parse as one: fall back to the
                            // text parser on the same bytes (within
                            // the text cap), never a hard failure.
                            if (e.error != VaultImportError.Corrupt ||
                                bytes.size > MAX_KEY_FILE_BYTES
                            ) {
                                throw e
                            }
                            val failure = textKeys(bytes, name)
                            if (failure != null) return@use failure
                        } finally {
                            bytes.fill(0)
                        }
                    }
                    VaultKind.Ticket -> {
                        val bytes = try {
                            peek.readBytesCapped(WiiuVaultParser.MAX_TICKET_BYTES)
                        } catch (e: StreamTooLargeException) {
                            return@use KeyFilesRead.TooLarge
                        }
                        try {
                            merge(WiiuVaultParser.parseTicket(bytes, commonKey()), name)
                        } finally {
                            bytes.fill(0)
                        }
                    }
                    null -> {
                        val bytes = try {
                            peek.readBytesCapped(MAX_KEY_FILE_BYTES)
                        } catch (e: StreamTooLargeException) {
                            return@use KeyFilesRead.TextTooLarge
                        }
                        val failure = textKeys(bytes, name)
                        if (failure != null) return@use failure
                    }
                }
            } catch (e: VaultImportException) {
                return@use when (e.error) {
                    VaultImportError.TooLarge -> KeyFilesRead.TooLarge
                    VaultImportError.Corrupt -> KeyFilesRead.Corrupt
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@use KeyFilesRead.ReadFailed
            }
            null
        }
        if (failure != null) return failure
    }
    return KeyFilesRead.Success(
        items = items,
        ignoredLines = ignoredLines,
        ignoredEntries = ignoredEntries,
        skippedPersonalized = skippedPersonalized,
        skippedNeedsCommonKey = skippedNeedsCommonKey,
    )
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
