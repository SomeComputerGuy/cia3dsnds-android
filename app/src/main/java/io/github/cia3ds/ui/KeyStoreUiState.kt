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
import io.github.cia3ds.wiiu.KeyFilesRead
import io.github.cia3ds.wiiu.ParseResult
import io.github.cia3ds.wiiu.WiiuKeyParser
import io.github.cia3ds.wiiu.WiiuKeyStore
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

data class KeyStoreMessage(val text: String, val isError: Boolean)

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
                    val sources = uris.map { uri ->
                        displayName(appContext, uri) to {
                            appContext.contentResolver.openInputStream(uri)
                        }
                    }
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
        val job = launchOp {
            _downloading.value = true
            try {
                val result = fetchUrlStream(appContext, url, auth)
                result.fold(
                    onSuccess = { stream ->
                        val read = try {
                            withContext(Dispatchers.IO) {
                                readKeyFiles(
                                    listOf(host to { stream }),
                                ) { encrypted, titleId ->
                                    try {
                                        Cia3ds.get(appContext)
                                            .wiiuUnwrapTicketKey(encrypted, titleId)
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
