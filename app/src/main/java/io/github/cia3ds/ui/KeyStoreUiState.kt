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
import io.github.cia3ds.util.detectArchiveKind
import io.github.cia3ds.util.extractArchiveEntryToTemp
import io.github.cia3ds.util.readArchiveHeadBytes
import io.github.cia3ds.util.readArchiveHeadBytesFromFile
import io.github.cia3ds.util.scanArchive
import io.github.cia3ds.wiiu.KeyFilesRead
import io.github.cia3ds.wiiu.ParseResult
import io.github.cia3ds.wiiu.SourcedKey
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
import java.util.UUID

data class KeyStoreMessage(val text: String, val isError: Boolean)

private data class PickedKeyFiles(val read: KeyFilesRead, val failedFiles: Int)

class KeyStoreUiState(application: Application) : AndroidViewModel(application) {

    private val appContext: Context
        get() = getApplication<Application>()
    private val store: WiiuKeyStore
        get() = WiiuKeyStore.get(appContext)

    private val _messages = Channel<KeyStoreMessage>(Channel.BUFFERED)
    val messages: Flow<KeyStoreMessage> = _messages.receiveAsFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _downloading = MutableStateFlow(false)
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()

    private val _urlError = MutableStateFlow<String?>(null)
    val urlError: StateFlow<String?> = _urlError.asStateFlow()

    private val _downloadSucceeded = MutableStateFlow(false)
    val downloadSucceeded: StateFlow<Boolean> = _downloadSucceeded.asStateFlow()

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

    fun importKeyFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        launchOp {
            val read = try {
                withContext(Dispatchers.IO) {
                    readPickedKeyFiles(uris)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PickedKeyFiles(KeyFilesRead.ReadFailed, 0)
            }
            when (val result = read.read) {
                is KeyFilesRead.Success -> {
                    val stored = try {
                        store.addAll(result.items)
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
                            added = stored.added,
                            alreadyStored = stored.alreadyStored,
                            ignoredLines = result.ignoredLines,
                            ignoredEntries = result.ignoredEntries,
                            skippedPersonalized = result.skippedPersonalized,
                            failedFiles = read.failedFiles,
                        ),
                    )
                }
                else -> showMessage(
                    keyFilesReadErrorText(result) ?: appContext.getString(
                        R.string.wiiu_key_file_read_failed,
                    ),
                    isError = true,
                )
            }
        }
    }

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

    fun downloadKeys(url: String, auth: UrlAuth) {
        _urlError.value = null
        val host = try {
            java.net.URI(url).host?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        } ?: appContext.getString(R.string.wiiu_source_url)
        val leaf = url.substringBefore('?').substringBefore('#')
            .substringAfterLast('/').takeIf { it.isNotBlank() }
        val job = launchOp {
            _downloading.value = true
            try {
                val result = fetchUrlStream(appContext, url, auth)
                result.fold(
                    onSuccess = { stream ->
                        val read = try {
                            withContext(Dispatchers.IO) {
                                readFetchedKeys(stream, host, leaf)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            KeyFilesRead.ReadFailed
                        }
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

    private suspend fun readPickedKeyFiles(uris: List<Uri>): PickedKeyFiles {
        val unwrapTitleKey: (ByteArray, ByteArray) -> ByteArray? = { encrypted, titleId ->
            try {
                Cia3ds.get(appContext).wiiuUnwrapTicketKey(encrypted, titleId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
        }
        val session = StagedArchiveSession()
        try {
            val items = ArrayList<SourcedKey>()
            var ignoredLines = 0
            var ignoredEntries = 0
            var skippedPersonalized = 0
            var failedFiles = 0
            var anySucceeded = false
            var firstFailure: KeyFilesRead? = null
            for (uri in uris) {
                currentCoroutineContext().ensureActive()
                val name = displayName(appContext, uri)
                val head = try {
                    readArchiveHeadBytes(appContext, uri)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (head == null) {
                    failedFiles++
                    if (firstFailure == null) {
                        firstFailure = KeyFilesRead.ReadFailed
                    }
                    continue
                }
                val pickedRead = if (
                    WiiuVaultParser.sniff(head, head.size) == null &&
                        detectArchiveKind(head, name) != null
                ) {
                    readArchiveKeys(uri, name, session, unwrapTitleKey)
                } else {
                    readKeyFiles(
                        listOf(name to {
                            appContext.contentResolver.openInputStream(uri)
                        }),
                        unwrapTitleKey,
                    )
                }
                when (pickedRead) {
                    is KeyFilesRead.Success -> {
                        anySucceeded = true
                        items.addAll(pickedRead.items)
                        ignoredLines += pickedRead.ignoredLines
                        ignoredEntries += pickedRead.ignoredEntries
                        skippedPersonalized += pickedRead.skippedPersonalized
                    }
                    else -> {
                        failedFiles++
                        if (firstFailure == null) {
                            firstFailure = pickedRead
                        }
                    }
                }
            }
            val read = if (anySucceeded) {
                KeyFilesRead.Success(
                    items = items,
                    ignoredLines = ignoredLines,
                    ignoredEntries = ignoredEntries,
                    skippedPersonalized = skippedPersonalized,
                )
            } else {
                firstFailure ?: KeyFilesRead.ReadFailed
            }
            return PickedKeyFiles(read, failedFiles)
        } finally {
            session.close()
        }
    }

    private suspend fun readArchiveKeys(
        uri: Uri,
        archiveName: String?,
        session: StagedArchiveSession,
        unwrapTitleKey: (ByteArray, ByteArray) -> ByteArray?,
    ): KeyFilesRead {
        val entries = when (val scan = scanArchive(appContext, uri, archiveName, session)) {
            is ArchiveScan.Refused -> return if (
                scan.reason == ArchiveRefusal.NotEnoughSpace ||
                    scan.reason == ArchiveRefusal.EntryTooLarge
            ) {
                KeyFilesRead.TooLarge
            } else {
                KeyFilesRead.Corrupt
            }
            is ArchiveScan.Entries -> scan.entries
        }
        val extractedCap = WiiuVaultParser.MAX_DECOMPRESSED_BYTES.toLong()
        val items = ArrayList<SourcedKey>()
        var ignoredLines = 0
        var ignoredEntries = 0
        var skippedPersonalized = 0
        var extractedTotal = 0L
        var anySucceeded = false
        var sawTooLarge = false
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            if (entry.name.endsWith("/")) continue
            val remaining = extractedCap - extractedTotal
            if (remaining <= 0L) {
                sawTooLarge = true
                ignoredEntries++
                continue
            }
            if (entry.size >= 0L && entry.size > remaining) {
                sawTooLarge = true
                ignoredEntries++
                continue
            }
            when (
                val extracted = extractArchiveEntryToTemp(
                    appContext, uri, archiveName, entry.index, entry.name, entry.size,
                    kind = entry.kind, session = session, maxBytes = remaining,
                )
            ) {
                is ArchiveExtract.Refused -> {
                    if (extracted.reason == ArchiveRefusal.EntryTooLarge ||
                        extracted.reason == ArchiveRefusal.NotEnoughSpace
                    ) {
                        sawTooLarge = true
                    }
                    ignoredEntries++
                }
                is ArchiveExtract.Extracted -> {
                    val file = extracted.file
                    extractedTotal += file.length()
                    try {
                        when (
                            val entryRead = readKeyFiles(
                                listOf(entry.name to { file.inputStream() }),
                                unwrapTitleKey,
                            )
                        ) {
                            is KeyFilesRead.Success -> {
                                anySucceeded = true
                                items.addAll(entryRead.items)
                                ignoredLines += entryRead.ignoredLines
                                ignoredEntries += entryRead.ignoredEntries
                                skippedPersonalized +=
                                    entryRead.skippedPersonalized
                            }
                            KeyFilesRead.TextTooLarge, KeyFilesRead.TooLarge -> {
                                sawTooLarge = true
                                ignoredEntries++
                            }
                            else -> ignoredEntries++
                        }
                    } finally {
                        session.dropTempFile(file)
                    }
                }
            }
        }
        if (!anySucceeded) {
            return if (sawTooLarge) {
                KeyFilesRead.TooLarge
            } else {
                KeyFilesRead.Corrupt
            }
        }
        return KeyFilesRead.Success(
            items = items,
            ignoredLines = ignoredLines,
            ignoredEntries = ignoredEntries,
            skippedPersonalized = skippedPersonalized,
        )
    }

    private suspend fun readFetchedKeys(
        stream: InputStream,
        host: String,
        leaf: String?,
    ): KeyFilesRead {
        val unwrapTitleKey: (ByteArray, ByteArray) -> ByteArray? = { encrypted, titleId ->
            try {
                Cia3ds.get(appContext).wiiuUnwrapTicketKey(encrypted, titleId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
        }
        val session = StagedArchiveSession()
        val tmpDir = File(appContext.cacheDir, ARCHIVE_TMP_DIR_NAME)
        tmpDir.mkdirs()
        val staged = File(tmpDir, UUID.randomUUID().toString() + ".download")
        session.trackTempFile(staged)
        try {
            var stagedBytes = 0L
            var tooLarge = false
            stream.use { input ->
                staged.outputStream().use { out ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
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
            val head = readArchiveHeadBytesFromFile(staged)
            if (WiiuVaultParser.sniff(head, head.size) != null ||
                detectArchiveKind(head, leaf) == null
            ) {
                return readKeyFiles(
                    listOf(host to { staged.inputStream() }),
                    unwrapTitleKey,
                )
            }
            val uri = Uri.fromFile(staged)
            return readArchiveKeys(uri, leaf, session, unwrapTitleKey)
        } finally {
            session.dropTempFile(staged)
            session.close()
        }
    }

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
    failedFiles: Int = 0,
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
    if (failedFiles > 0) {
        parts += ctx.resources.getQuantityString(
            R.plurals.wiiu_result_failed_files,
            failedFiles,
            failedFiles,
        )
    }
    if (parts.isEmpty()) {
        return ctx.getString(R.string.wiiu_no_keys_found)
    }
    return parts.joinToString(", ")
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
