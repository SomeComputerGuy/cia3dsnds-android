package io.github.cia3ds.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.cia3ds.R
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.prefs.DEFAULT_OUTPUT_TEMPLATE
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.prefs.saveOutputTemplate
import io.github.cia3ds.wiiu.ConsoleFile
import io.github.cia3ds.wiiu.ConsoleFileInfo
import io.github.cia3ds.wiiu.ConsoleImportResult
import io.github.cia3ds.wiiu.ParseResult
import io.github.cia3ds.wiiu.UrlAuth
import io.github.cia3ds.wiiu.WiiuKeyParser
import io.github.cia3ds.wiiu.WiiuKeyStore
import io.github.cia3ds.wiiu.downloadKeyText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class UrlAuthChoice { None, Basic, Bearer }

private data class KeyFileRead(val bytes: ByteArray?, val tooLarge: Boolean)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(onManageKeys: () -> Unit) {
    val ctx = LocalContext.current
    val templateState = LocalOutputTemplate.current
    var template by templateState
    val scroll = rememberScrollState()
    val store = remember { WiiuKeyStore.get(ctx) }
    val revision by store.revision.collectAsState()
    val scope = rememberCoroutineScope()

    var keyCount by remember { mutableIntStateOf(0) }
    var otpInfo by remember { mutableStateOf<ConsoleFileInfo?>(null) }
    var seepromInfo by remember { mutableStateOf<ConsoleFileInfo?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    var pendingConsoleKind by remember { mutableStateOf<ConsoleFile?>(null) }
    var removeKind by remember { mutableStateOf<ConsoleFile?>(null) }
    var showPaste by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var showUrl by remember { mutableStateOf(false) }
    var urlText by remember { mutableStateOf("") }
    var urlError by remember { mutableStateOf<String?>(null) }
    var authChoice by remember { mutableStateOf(UrlAuthChoice.None) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var downloading by remember { mutableStateOf(false) }

    fun showResult(text: String, isError: Boolean = false) {
        message = text
        messageIsError = isError
    }

    fun clearUrlDialog() {
        urlText = ""
        urlError = null
        authChoice = UrlAuthChoice.None
        username = ""
        password = ""
        token = ""
    }

    LaunchedEffect(revision) {
        val loaded = withContext(Dispatchers.IO) {
            Triple(
                store.keys().size,
                store.consoleFileInfo(ConsoleFile.Otp),
                store.consoleFileInfo(ConsoleFile.Seeprom),
            )
        }
        keyCount = loaded.first
        otpInfo = loaded.second
        seepromInfo = loaded.third
    }

    fun addParsedKeys(parsed: ParseResult, source: String) {
        scope.launch {
            val result = runCatching { store.add(parsed.keys, source) }.getOrNull()
            if (result == null) {
                showResult(ctx.getString(R.string.wiiu_store_failed), isError = true)
            } else {
                showResult(formatAddResult(ctx, parsed, result.added, result.alreadyStored))
            }
        }
    }

    // Parsing a several-thousand-line key file takes long enough to
    // jank the UI, so it runs on IO; store.add still does a single
    // write and a single revision bump for the whole batch.
    fun addKeysFromText(text: String, source: String) {
        scope.launch {
            val parsed = withContext(Dispatchers.IO) { WiiuKeyParser.parseText(text) }
            addParsedKeys(parsed, source)
        }
    }

    val consoleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val kind = pendingConsoleKind
        pendingConsoleKind = null
        if (uri != null && kind != null) {
            scope.launch {
                when (val result = store.importConsoleFile(kind, uri)) {
                    is ConsoleImportResult.Success ->
                        showResult(ctx.getString(R.string.wiiu_console_imported, kind.fileName))
                    is ConsoleImportResult.WrongSize -> showResult(
                        if (result.actual > result.expected) {
                            ctx.resources.getQuantityString(
                                R.plurals.wiiu_console_too_large,
                                result.expected,
                                kind.fileName,
                                result.expected,
                            )
                        } else {
                            ctx.resources.getQuantityString(
                                R.plurals.wiiu_console_wrong_size,
                                result.actual,
                                kind.fileName,
                                result.expected,
                                result.actual,
                            )
                        },
                        isError = true,
                    )
                    ConsoleImportResult.Failed -> showResult(
                        ctx.getString(R.string.wiiu_console_import_failed, kind.fileName),
                        isError = true,
                    )
                }
            }
        }
    }

    val keyFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val read = withContext(Dispatchers.IO) { readKeyFile(ctx, uri) }
                val bytes = read.bytes
                when {
                    read.tooLarge -> showResult(
                        ctx.getString(R.string.wiiu_key_file_too_large),
                        isError = true,
                    )
                    bytes == null -> showResult(
                        ctx.getString(R.string.wiiu_key_file_read_failed),
                        isError = true,
                    )
                    else -> {
                        val name = withContext(Dispatchers.IO) { displayName(ctx, uri) }
                        val parsed = withContext(Dispatchers.IO) {
                            WiiuKeyParser.parseFile(bytes, name)
                        }
                        if (parsed.looksLikeOtp) {
                            showResult(
                                ctx.getString(R.string.wiiu_looks_like_otp),
                                isError = true,
                            )
                        } else {
                            addParsedKeys(parsed, name)
                        }
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.settings_output_naming_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = template,
                    onValueChange = {
                        template = it
                        saveOutputTemplate(ctx, it)
                    },
                    label = { Text(stringResource(R.string.settings_output_naming_template_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.settings_output_naming_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val example = applyTemplate(template, "MyGame", OutputFormat.Cia)
                Text(
                    stringResource(R.string.settings_output_naming_example, example),
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(
                    onClick = {
                        template = DEFAULT_OUTPUT_TEMPLATE
                        saveOutputTemplate(ctx, DEFAULT_OUTPUT_TEMPLATE)
                    },
                ) {
                    Text(stringResource(R.string.settings_output_naming_reset))
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.settings_decryption_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.wiiu_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.wiiu_console_files_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                ConsoleFileRow(
                    kind = ConsoleFile.Otp,
                    info = otpInfo,
                    onImport = {
                        pendingConsoleKind = ConsoleFile.Otp
                        consoleLauncher.launch(arrayOf("*/*"))
                    },
                    onRemove = { removeKind = ConsoleFile.Otp },
                )
                ConsoleFileRow(
                    kind = ConsoleFile.Seeprom,
                    info = seepromInfo,
                    onImport = {
                        pendingConsoleKind = ConsoleFile.Seeprom
                        consoleLauncher.launch(arrayOf("*/*"))
                    },
                    onRemove = { removeKind = ConsoleFile.Seeprom },
                )
                Text(
                    stringResource(R.string.wiiu_console_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.wiiu_keys_label),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        pluralStringResource(R.plurals.wiiu_keys_stored_count, keyCount, keyCount),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = onManageKeys,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.wiiu_manage_keys))
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { showPaste = true },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.wiiu_paste_keys))
                    }
                    OutlinedButton(
                        onClick = { keyFileLauncher.launch(arrayOf("*/*")) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.wiiu_import_key_file))
                    }
                    OutlinedButton(
                        onClick = { showUrl = true },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.wiiu_import_url))
                    }
                }
                message?.let { text ->
                    Text(
                        text,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (messageIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }

    removeKind?.let { kind ->
        AlertDialog(
            onDismissRequest = { removeKind = null },
            title = {
                Text(stringResource(R.string.wiiu_remove_console_title, kind.fileName))
            },
            text = {
                Text(stringResource(R.string.wiiu_remove_console_message, kind.fileName))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        removeKind = null
                        scope.launch { store.removeConsoleFile(kind) }
                    },
                ) {
                    Text(
                        stringResource(R.string.wiiu_remove),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { removeKind = null }) {
                    Text(stringResource(R.string.wiiu_action_cancel))
                }
            },
        )
    }

    if (showPaste) {
        AlertDialog(
            onDismissRequest = { showPaste = false },
            title = { Text(stringResource(R.string.wiiu_paste_keys)) },
            text = {
                OutlinedTextField(
                    value = pasteText,
                    onValueChange = { pasteText = it },
                    label = { Text(stringResource(R.string.wiiu_paste_label)) },
                    singleLine = false,
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val text = pasteText
                        pasteText = ""
                        showPaste = false
                        addKeysFromText(text, ctx.getString(R.string.wiiu_source_pasted))
                    },
                ) {
                    Text(stringResource(R.string.wiiu_add))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pasteText = ""
                        showPaste = false
                    },
                ) {
                    Text(stringResource(R.string.wiiu_action_cancel))
                }
            },
        )
    }

    if (showUrl) {
        AlertDialog(
            onDismissRequest = {
                if (!downloading) {
                    showUrl = false
                    clearUrlDialog()
                }
            },
            title = { Text(stringResource(R.string.wiiu_import_url)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(R.string.wiiu_url_label),
                        fontWeight = FontWeight.SemiBold,
                    )
                    // No label, placeholder or hint inside this
                    // field: the app ships no example URLs.
                    OutlinedTextField(
                        value = urlText,
                        onValueChange = {
                            urlText = it
                            urlError = null
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(R.string.wiiu_url_https_only),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    urlError?.let { error ->
                        Text(
                            error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    AuthChoiceRow(
                        text = stringResource(R.string.wiiu_auth_none),
                        selected = authChoice == UrlAuthChoice.None,
                        onSelect = { authChoice = UrlAuthChoice.None },
                    )
                    AuthChoiceRow(
                        text = stringResource(R.string.wiiu_auth_basic),
                        selected = authChoice == UrlAuthChoice.Basic,
                        onSelect = { authChoice = UrlAuthChoice.Basic },
                    )
                    if (authChoice == UrlAuthChoice.Basic) {
                        OutlinedTextField(
                            value = username,
                            onValueChange = { username = it },
                            label = { Text(stringResource(R.string.wiiu_username)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text(stringResource(R.string.wiiu_password)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    AuthChoiceRow(
                        text = stringResource(R.string.wiiu_auth_bearer),
                        selected = authChoice == UrlAuthChoice.Bearer,
                        onSelect = { authChoice = UrlAuthChoice.Bearer },
                    )
                    if (authChoice == UrlAuthChoice.Bearer) {
                        OutlinedTextField(
                            value = token,
                            onValueChange = { token = it },
                            label = { Text(stringResource(R.string.wiiu_token)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (downloading) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp))
                            Text(
                                stringResource(R.string.wiiu_downloading),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !downloading && urlText.isNotBlank(),
                    onClick = {
                        val trimmed = urlText.trim()
                        if (!trimmed.startsWith("https://", ignoreCase = true)) {
                            urlError = ctx.getString(R.string.wiiu_url_https_only)
                            return@TextButton
                        }
                        val auth = when (authChoice) {
                            UrlAuthChoice.None -> UrlAuth.None
                            UrlAuthChoice.Basic -> UrlAuth.Basic(username, password)
                            UrlAuthChoice.Bearer -> UrlAuth.Bearer(token)
                        }
                        val host = runCatching { java.net.URI(trimmed).host }
                            .getOrNull()
                            ?.takeIf { it.isNotEmpty() }
                            ?: ctx.getString(R.string.wiiu_source_url)
                        downloading = true
                        scope.launch {
                            val result = downloadKeyText(trimmed, auth)
                            downloading = false
                            showUrl = false
                            clearUrlDialog()
                            result.fold(
                                onSuccess = { text ->
                                    addKeysFromText(text, host)
                                },
                                onFailure = {
                                    showResult(
                                        ctx.getString(R.string.wiiu_download_failed),
                                        isError = true,
                                    )
                                },
                            )
                        }
                    },
                ) {
                    Text(stringResource(R.string.wiiu_download))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !downloading,
                    onClick = {
                        showUrl = false
                        clearUrlDialog()
                    },
                ) {
                    Text(stringResource(R.string.wiiu_action_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConsoleFileRow(
    kind: ConsoleFile,
    info: ConsoleFileInfo?,
    onImport: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(kind.fileName, style = MaterialTheme.typography.bodyMedium)
        val status = if (info == null) {
            stringResource(R.string.wiiu_console_not_set)
        } else {
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(info.importedAt))
            stringResource(R.string.wiiu_console_stored, date)
        }
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onImport, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (info == null) R.string.wiiu_import else R.string.wiiu_replace))
            }
            if (info != null) {
                TextButton(onClick = onRemove, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(
                        stringResource(R.string.wiiu_remove),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun AuthChoiceRow(text: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onSelect() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(text)
    }
}

private fun formatAddResult(ctx: Context, parsed: ParseResult, added: Int, alreadyStored: Int): String {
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

private fun readKeyFile(ctx: Context, uri: Uri): KeyFileRead {
    return runCatching {
        val input = ctx.contentResolver.openInputStream(uri) ?: return KeyFileRead(null, false)
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_KEY_FILE_BYTES) return KeyFileRead(null, true)
                out.write(buffer, 0, read)
            }
            KeyFileRead(out.toByteArray(), false)
        }
    }.getOrElse { KeyFileRead(null, false) }
}

private const val MAX_KEY_FILE_BYTES = 1024 * 1024

private fun displayName(ctx: Context, uri: Uri): String {
    val fromCursor = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }.getOrNull()
    return fromCursor?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment
        ?: ctx.getString(R.string.wiiu_import_key_file)
}
