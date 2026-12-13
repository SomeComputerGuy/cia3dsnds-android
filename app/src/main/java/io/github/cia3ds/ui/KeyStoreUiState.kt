package io.github.cia3ds.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.cia3ds.R
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.net.UrlAuth
import io.github.cia3ds.net.UrlFetchErrorKind
import io.github.cia3ds.net.UrlFetchException
import io.github.cia3ds.net.fetchUrlStream
import io.github.cia3ds.util.ARCHIVE_TMP_DIR_NAME
import io.github.cia3ds.util.ArchiveExtract
import io.github.cia3ds.util.ArchiveRefusal
import io.github.cia3ds.util.ArchiveScan
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.extractArchiveEntryToTemp
import io.github.cia3ds.util.scanArchive
import io.github.cia3ds.wiiu.KeyFilesRead
import io.github.cia3ds.wiiu.ParseResult
import io.github.cia3ds.wiiu.WiiuKeyParser
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.wiiu.WiiuVaultParser
import io.github.cia3ds.wiiu.readKeyFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.PushbackInputStream

// One result message from a key-store operation, handed from the
// view model to whichever screen is composed when it lands.
data class KeyStoreMessage(val text: String, val isError: Boolean)

// The Wii U key store's user-initiated writes (key imports, the
// URL download, key deletion), held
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

    // The download's own failure message for the URL dialog (the
    // typed downloader error mapped to a string resource here), so
    // a failed download can be reported in the dialog
    // (which stays open, fields intact) instead of closing it.
    private val _urlError = MutableStateFlow<String?>(null)
    val urlError: StateFlow<String?> = _urlError.asStateFlow()

    private val _downloadSucceeded = MutableStateFlow(false)
    val downloadSucceeded: StateFlow<Boolean> = _downloadSucceeded.asStateFlow()

    // The running download, so its Cancel can stop it: cancelling
    // the job disconnects the connection (see fetchUrlStream),
    // which is what unblocks a trickling server's read.
    private var downloadJob: Job? = null

    fun clearUrlError() {
        _urlError.value = null
    }

    fun setUrlError(message: String) {
        _urlError.value = message
    }

    fun consumeDownloadSucceeded() {
        _downloadSucceeded.value = false
    }

    fun cancelDownload() {
        downloadJob?.cancel()
    }

    private fun showMessage(text: String, isError: Boolean = false) {
        _messages.trySend(KeyStoreMessage(text, isError))
    }

    // Runs one operation at a time: while `busy` is up, further
    // calls are dropped (the screens also disable their actions,
    // so this is the backstop, not the only guard). Returns the
    // job, or null when the call was dropped.
    private fun launchOp(block: suspend () -> Unit): Job? {
        if (_busy.value) return null
        _busy.value = true
        return viewModelScope.launch {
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
    // stored: a file past a vault cap, a damaged archive or a read
    // failure stops the whole batch with nothing stored, so a
    // multi-select never lands half of itself. Ticket title keys
    // are unwrapped by native under the bundled common key, which
    // never leaves the engine.
    fun importKeyFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        launchOp {
            val read = try {
                withContext(Dispatchers.IO) {
                    val sources = uris.map { uri ->
                        displayName(appContext, uri) to {
                            appContext.contentResolver.openInputStream(uri)
                        }
                    }
                    // The engine is resolved only if a ticket
                    // actually needs unwrapping: a ticketless
                    // import never loads native, and a failed load
                    // folds into the ticket's corrupt result.
                    readKeyFiles(sources) { encrypted, titleId ->
                        try {
                            Cia3ds.get(appContext).wiiuUnwrapTicketKey(encrypted, titleId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            null
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KeyFilesRead.ReadFailed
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
                        ),
                    )
                }
                else -> showMessage(
                    keyFilesReadErrorText(read) ?: appContext.getString(
                        R.string.wiiu_key_file_read_failed,
                    ),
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

    // Fetches, parses and stores in this one coroutine. The
    // fetched stream goes to the same content-sniffing reader as
    // the key-file picker (text, gzip and vault packages alike),
    // which caps each format while streaming (text at 1 MiB, a
    // vault at its decompressed cap). On any failure the dialog stays up with
    // its fields intact:
    // urlError carries the message there (the typed fetch error
    // mapped to a string, or the store-failure text when the
    // download worked but the keys could not be saved). Only a
    // stored download sets downloadSucceeded, which tells the
    // dialog to close and clear. Cancellable via cancelDownload
    // while it runs.
    fun downloadKeys(url: String, auth: UrlAuth) {
        _urlError.value = null
        val host = try {
            java.net.URI(url).host?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        } ?: appContext.getString(R.string.wiiu_source_url)
        // Only a started download replaces downloadJob: launchOp
        // returns null when dropped (busy), and overwriting with
        // that null would strand the running download's Cancel.
        val job = launchOp {
            _downloading.value = true
            try {
                val result = fetchUrlStream(appContext, url, auth)
                result.fold(
                    onSuccess = { stream ->
                        val read = try {
                            withContext(Dispatchers.IO) {
                                readFetchedKeys(stream, host)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            KeyFilesRead.ReadFailed
                        }
                        // A cancel that landed while the importer
                        // was reading surfaces there as a failed
                        // read (the disconnect ends its blocking
                        // read); a cancelled download reports
                        // nothing and stores nothing.
                        currentCoroutineContext().ensureActive()
                        when (read) {
                            is KeyFilesRead.Success -> {
                                val stored = try {
                                    store.addAll(read.items)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    null
                                }
                                if (stored != null) {
                                    showMessage(
                                        formatAddResult(
                                            appContext,
                                            added = stored.added,
                                            alreadyStored = stored.alreadyStored,
                                            ignoredLines = read.ignoredLines,
                                            ignoredEntries = read.ignoredEntries,
                                            skippedPersonalized =
                                                read.skippedPersonalized,
                                        ),
                                    )
                                    _downloadSucceeded.value = true
                                } else {
                                    _urlError.value =
                                        appContext.getString(R.string.wiiu_store_failed)
                                }
                            }
                            else -> {
                                _urlError.value = keyFilesReadErrorText(read)
                                    ?: appContext.getString(
                                        R.string.wiiu_key_file_read_failed,
                                    )
                            }
                        }
                    },
                    onFailure = { e ->
                        _urlError.value = downloadErrorText(e)
                    },
                )
            } finally {
                _downloading.value = false
            }
        }
        if (job != null) {
            downloadJob = job
        } else {
            _urlError.value = appContext.getString(R.string.wiiu_download_failed)
        }
    }

    private suspend fun readFetchedKeys(stream: InputStream, host: String): KeyFilesRead {
        val unwrapTitleKey: (ByteArray, ByteArray) -> ByteArray? = { encrypted, titleId ->
            try {
                Cia3ds.get(appContext).wiiuUnwrapTicketKey(encrypted, titleId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
        }
        val peeked = PushbackInputStream(stream, 512)
        val head = ByteArray(512)
        var headRead = 0
        while (headRead < head.size) {
            currentCoroutineContext().ensureActive()
            val read = peeked.read(head, headRead, head.size - headRead)
            if (read < 0) break
            headRead += read
        }
        peeked.unread(head, 0, headRead)
        if (!isDownloadedArchiveHead(head, headRead)) {
            return readKeyFiles(listOf(host to { peeked }), unwrapTitleKey)
        }
        return readDownloadedArchive(peeked, unwrapTitleKey)
    }

    private suspend fun readDownloadedArchive(
        stream: InputStream,
        unwrapTitleKey: (ByteArray, ByteArray) -> ByteArray?,
    ): KeyFilesRead {
        val tmpDir = File(appContext.cacheDir, ARCHIVE_TMP_DIR_NAME)
        tmpDir.mkdirs()
        val staged = File(tmpDir, DOWNLOADED_ARCHIVE_NAME)
        val session = StagedArchiveSession()
        val extractedFiles = mutableListOf<File>()
        try {
            var stagedBytes = 0L
            var tooLarge = false
            stream.use {
                staged.outputStream().use { out ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        stagedBytes += read
                        if (stagedBytes > WiiuVaultParser.MAX_DECOMPRESSED_BYTES) {
                            tooLarge = true
                            break
                        }
                        out.write(buffer, 0, read)
                    }
                }
            }
            if (tooLarge) return KeyFilesRead.TooLarge
            currentCoroutineContext().ensureActive()
            val uri = Uri.fromFile(staged)
            val entries = when (val scan = scanArchive(appContext, uri, staged.name, session)) {
                is ArchiveScan.Refused -> return if (scan.reason == ArchiveRefusal.NotEnoughSpace) {
                    KeyFilesRead.TooLarge
                } else {
                    KeyFilesRead.Corrupt
                }
                is ArchiveScan.Entries -> scan.entries
            }
            val sources = mutableListOf<Pair<String, () -> InputStream?>>()
            for (entry in entries) {
                if (entry.name.endsWith("/")) continue
                currentCoroutineContext().ensureActive()
                when (
                    val extracted = extractArchiveEntryToTemp(
                        appContext, uri, staged.name, entry.index, entry.name, entry.size,
                        kind = entry.kind, session = session,
                        maxBytes = WiiuVaultParser.MAX_DECOMPRESSED_BYTES.toLong(),
                    )
                ) {
                    is ArchiveExtract.Extracted -> {
                        val file = extracted.file
                        extractedFiles += file
                        sources += entry.name to { file.inputStream() }
                    }
                    is ArchiveExtract.Refused -> return if (
                        extracted.reason == ArchiveRefusal.NotEnoughSpace
                    ) {
                        KeyFilesRead.TooLarge
                    } else {
                        KeyFilesRead.Corrupt
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            return readKeyFiles(sources, unwrapTitleKey)
        } finally {
            extractedFiles.forEach { file -> runCatching { file.delete() } }
            session.close()
            runCatching { staged.delete() }
        }
    }

    // The typed fetch error as a user string: one fixed text
    // per kind, the HTTP code kept as a formatted argument. No
    // exception text ever reaches the screen.
    private fun downloadErrorText(e: Throwable): String {
        val error = e as? UrlFetchException
            ?: return appContext.getString(R.string.wiiu_download_failed)
        return when (error.kind) {
            UrlFetchErrorKind.InvalidUrl ->
                appContext.getString(R.string.wiiu_download_invalid_url)
            UrlFetchErrorKind.Offline ->
                appContext.getString(R.string.wiiu_download_offline)
            UrlFetchErrorKind.RedirectNoLocation ->
                appContext.getString(R.string.wiiu_download_redirect_no_location)
            UrlFetchErrorKind.TooManyRedirects ->
                appContext.getString(R.string.wiiu_download_too_many_redirects)
            UrlFetchErrorKind.Http ->
                appContext.getString(R.string.wiiu_download_http_failed, error.httpCode)
            UrlFetchErrorKind.Failed ->
                appContext.getString(R.string.wiiu_download_failed)
        }
    }

    // A failed key-file read as a user string, shared by the
    // picker import and the URL import; null on success.
    private fun keyFilesReadErrorText(read: KeyFilesRead): String? =
        when (read) {
            is KeyFilesRead.Success -> null
            KeyFilesRead.TextTooLarge ->
                appContext.getString(R.string.wiiu_key_file_too_large)
            KeyFilesRead.TooLarge ->
                appContext.getString(R.string.wiiu_import_too_large)
            KeyFilesRead.Corrupt ->
                appContext.getString(R.string.wiiu_vault_unreadable)
            KeyFilesRead.ReadFailed ->
                appContext.getString(R.string.wiiu_key_file_read_failed)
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
    if (parts.isEmpty()) {
        return ctx.getString(R.string.wiiu_no_keys_found)
    }
    return parts.joinToString(", ")
}

private const val DOWNLOADED_ARCHIVE_NAME = "keys-download.bin"

private fun isDownloadedArchiveHead(head: ByteArray, read: Int): Boolean {
    fun startsWith(vararg bytes: Int): Boolean =
        read >= bytes.size && bytes.indices.all { (head[it].toInt() and 0xFF) == bytes[it] }
    return startsWith(0x50, 0x4B, 0x03, 0x04) ||
        startsWith(0x50, 0x4B, 0x05, 0x06) ||
        startsWith(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) ||
        startsWith(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07) ||
        startsWith(0x42, 0x5A, 0x68) ||
        startsWith(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) ||
        startsWith(0x28, 0xB5, 0x2F, 0xFD)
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
