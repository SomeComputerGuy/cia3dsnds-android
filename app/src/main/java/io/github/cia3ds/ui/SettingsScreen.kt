package io.github.cia3ds.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import io.github.cia3ds.wiiu.UrlAuth
import io.github.cia3ds.wiiu.WiiuKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class UrlAuthChoice { None, Basic, Bearer }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(onManageKeys: () -> Unit, keyStoreState: KeyStoreUiState) {
    val ctx = LocalContext.current
    val templateState = LocalOutputTemplate.current
    var template by templateState
    val scroll = rememberScrollState()
    val store = remember { WiiuKeyStore.get(ctx) }
    val revision by store.revision.collectAsState()
    val busy by keyStoreState.busy.collectAsState()
    val downloading by keyStoreState.downloading.collectAsState()
    val urlError by keyStoreState.urlError.collectAsState()
    val downloadSucceeded by keyStoreState.downloadSucceeded.collectAsState()

    // Null until the first load lands: "0 keys stored" and "Not set"
    // would be claims the store has not made yet, flashed on every
    // entry while keys.json parses.
    var keyCount by remember { mutableStateOf<Int?>(null) }
    var otpInfo by remember { mutableStateOf<ConsoleFileInfo?>(null) }
    var seepromInfo by remember { mutableStateOf<ConsoleFileInfo?>(null) }
    var consoleLoaded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    var removeKind by remember { mutableStateOf<ConsoleFile?>(null) }
    var showPaste by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var showUrl by remember { mutableStateOf(false) }
    var urlText by remember { mutableStateOf("") }
    var authChoice by remember { mutableStateOf(UrlAuthChoice.None) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }

    fun showResult(text: String, isError: Boolean = false) {
        message = text
        messageIsError = isError
    }

    fun clearUrlDialog() {
        urlText = ""
        keyStoreState.clearUrlError()
        authChoice = UrlAuthChoice.None
        username = ""
        password = ""
        token = ""
    }

    // Buffered one-shot results: anything that landed while
    // this screen was not composed waits in the view model's
    // channel and is shown here on entry.
    LaunchedEffect(Unit) {
        keyStoreState.messages.collect { outcome ->
            showResult(outcome.text, outcome.isError)
        }
    }

    LaunchedEffect(downloadSucceeded) {
        if (downloadSucceeded) {
            showUrl = false
            clearUrlDialog()
            keyStoreState.consumeDownloadSucceeded()
        }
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
        consoleLoaded = true
    }

    // One launcher per console kind, sharing the view-model
    // import: the kind must not ride in a plain remember variable,
    // which process death under the picker would lose while the
    // activity-result registry still redelivers the picked file.
    val otpLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) keyStoreState.importConsoleFile(ConsoleFile.Otp, uri)
    }
    val seepromLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) keyStoreState.importConsoleFile(ConsoleFile.Seeprom, uri)
    }

    // Multi-select: the same picker takes a keys.txt, a backup
    // package or loose json, and any number of loose tickets; the
    // view model sorts each picked file by content and reports one
    // combined result.
    val keyFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) keyStoreState.importKeyFiles(uris)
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
                    loading = !consoleLoaded,
                    enabled = !busy,
                    onImport = { otpLauncher.launch(arrayOf("*/*")) },
                    onRemove = { removeKind = ConsoleFile.Otp },
                )
                ConsoleFileRow(
                    kind = ConsoleFile.Seeprom,
                    info = seepromInfo,
                    loading = !consoleLoaded,
                    enabled = !busy,
                    onImport = { seepromLauncher.launch(arrayOf("*/*")) },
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
                    keyCount?.let { count ->
                        Text(
                            pluralStringResource(R.plurals.wiiu_keys_stored_count, count, count),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                    } ?: Spacer(Modifier.weight(1f))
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
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.wiiu_paste_keys))
                    }
                    OutlinedButton(
                        onClick = { keyFileLauncher.launch(arrayOf("*/*")) },
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.wiiu_import_key_file))
                    }
                    OutlinedButton(
                        onClick = { showUrl = true },
                        enabled = !busy,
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
                        keyStoreState.removeConsoleFile(kind)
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
            onDismissRequest = {
                pasteText = ""
                showPaste = false
            },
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
                    enabled = !busy,
                    onClick = {
                        val text = pasteText
                        pasteText = ""
                        showPaste = false
                        keyStoreState.addKeysFromText(
                            text,
                            ctx.getString(R.string.wiiu_source_pasted),
                        )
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
                    // No visible label, placeholder or hint inside
                    // this field: the app ships no example URLs.
                    // It still needs a name for TalkBack, so the
                    // heading's text goes on as a semantics
                    // content description instead.
                    OutlinedTextField(
                        value = urlText,
                        onValueChange = {
                            urlText = it
                            keyStoreState.clearUrlError()
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics {
                                contentDescription =
                                    ctx.getString(R.string.wiiu_url_label)
                            },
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
                            keyStoreState.setUrlError(
                                ctx.getString(R.string.wiiu_url_https_only),
                            )
                            return@TextButton
                        }
                        val auth = when (authChoice) {
                            UrlAuthChoice.None -> UrlAuth.None
                            UrlAuthChoice.Basic -> UrlAuth.Basic(username, password)
                            UrlAuthChoice.Bearer -> UrlAuth.Bearer(token)
                        }
                        // One coroutine in the view model: download,
                        // parse and store. The dialog stays open on
                        // failure (the view model puts the failure
                        // message in urlError — the downloader's, or
                        // the store-failure text — and the typed
                        // fields are untouched); it closes and
                        // clears only when the keys were stored,
                        // via the downloadSucceeded effect above.
                        keyStoreState.downloadKeys(trimmed, auth)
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
    loading: Boolean,
    enabled: Boolean,
    onImport: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(kind.fileName, style = MaterialTheme.typography.bodyMedium)
        // Until the first load lands there is no status to show:
        // "Not set" (and its Import button) would be a guess.
        if (loading) return@Column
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
            TextButton(
                onClick = onImport,
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(if (info == null) R.string.wiiu_import else R.string.wiiu_replace))
            }
            if (info != null) {
                TextButton(
                    onClick = onRemove,
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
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
