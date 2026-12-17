package io.github.cia3ds.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.github.cia3ds.net.UrlAuth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.cia3ds.R
import io.github.cia3ds.wiiu.WiiuKey
import io.github.cia3ds.wiiu.WiiuKeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun KeysScreen(keyStoreState: KeyStoreUiState) {
    val ctx = LocalContext.current
    val store = remember { WiiuKeyStore.get(ctx) }
    val revision by store.revision.collectAsState()
    val loadError by store.loadError.collectAsState()
    val busy by keyStoreState.busy.collectAsState()

    var keys by remember { mutableStateOf<List<WiiuKey>?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmDelete by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var storeResult by remember { mutableStateOf<KeyStoreMessage?>(null) }
    var showPaste by remember { mutableStateOf(false) }
    var showUrl by remember { mutableStateOf(false) }

    val keyFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) keyStoreState.importKeyFiles(uris)
    }

    LaunchedEffect(revision) {
        val loaded = store.keys()
        keys = loaded
        selected = selected.intersect(loaded.mapTo(HashSet()) { it.key })
    }

    LaunchedEffect(Unit) {
        keyStoreState.messages.collect { outcome ->
            storeResult = outcome
        }
    }

    val loadedKeys = keys.orEmpty()
    val trimmedQuery = query.trim()
    val filtered = remember(loadedKeys, trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            loadedKeys
        } else {
            loadedKeys.filter { row ->
                row.label.contains(trimmedQuery, ignoreCase = true) ||
                    row.titleId?.contains(trimmedQuery, ignoreCase = true) == true ||
                    row.productCode?.contains(trimmedQuery, ignoreCase = true) == true
            }
        }
    }
    val visibleKeys = remember(filtered) { filtered.mapTo(HashSet()) { it.key } }

    var menuExpanded by remember { mutableStateOf(false) }
    var importMenuExpanded by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (loadedKeys.isNotEmpty()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.wiiu_keys_search)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            KeysHelpButton()
            Box {
                IconButton(onClick = { importMenuExpanded = true }) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = stringResource(R.string.wiiu_import_menu),
                    )
                }
                DropdownMenu(
                    expanded = importMenuExpanded,
                    onDismissRequest = { importMenuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.wiiu_import_key_file)) },
                        enabled = !busy,
                        onClick = {
                            importMenuExpanded = false
                            keyFileLauncher.launch(arrayOf("*/*"))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.wiiu_import_url)) },
                        enabled = !busy,
                        onClick = {
                            importMenuExpanded = false
                            showUrl = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.wiiu_paste_keys)) },
                        enabled = !busy,
                        onClick = {
                            importMenuExpanded = false
                            showPaste = true
                        },
                    )
                }
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = stringResource(R.string.wiiu_keys_menu),
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.wiiu_select_all)) },
                        enabled = visibleKeys.isNotEmpty(),
                        onClick = {
                            menuExpanded = false
                            selected = selected + visibleKeys
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.wiiu_select_none)) },
                        enabled = selected.isNotEmpty(),
                        onClick = {
                            menuExpanded = false
                            selected = emptySet()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(R.string.wiiu_delete_selected, selected.size),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        enabled = selected.isNotEmpty() && !busy,
                        onClick = {
                            menuExpanded = false
                            confirmDelete = true
                        },
                    )
                }
            }
        }

        storeResult?.let { result ->
            Text(
                result.text,
                style = MaterialTheme.typography.bodySmall,
                color = if (result.isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(top = 8.dp),
            )
        }

        if (loadedKeys.isNotEmpty()) {
            Text(
                text = stringResource(R.string.wiiu_keys_shown, filtered.size, loadedKeys.size, selected.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
            )
        }

        if (keys == null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 24.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp))
                Text(
                    stringResource(R.string.wiiu_keys_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (keys?.isEmpty() == true) {
            Column(
                modifier = Modifier.fillMaxSize().padding(top = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (loadError) {
                    Text(
                        stringResource(R.string.wiiu_keys_unreadable),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(stringResource(R.string.wiiu_keys_empty), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.wiiu_keys_empty_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else if (filtered.isEmpty()) {
            Text(
                stringResource(R.string.wiiu_keys_no_match),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(top = 24.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filtered, key = { it.key }) { row ->
                    val checked = row.key in selected
                    fun toggle() {
                        selected = if (checked) selected - row.key else selected + row.key
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { toggle() }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { toggle() },
                            )
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = row.label.ifEmpty { stringResource(R.string.wiiu_no_label) },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                )
                                Text(
                                    text = row.key,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                row.titleId?.let { titleId ->
                                    Text(
                                        text = titleId,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    text = sourceLine(row),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPaste) {
        PasteKeysDialog(
            keyStoreState = keyStoreState,
            onDismiss = { showPaste = false },
        )
    }

    if (showUrl) {
        ImportUrlDialog(
            keyStoreState = keyStoreState,
            onDismiss = { showUrl = false },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.wiiu_delete_keys_title)) },
            text = {
                Text(
                    androidx.compose.ui.res.pluralStringResource(
                        R.plurals.wiiu_delete_keys_message,
                        selected.size,
                        selected.size,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        val toDelete = selected
                        storeResult = null
                        keyStoreState.deleteKeys(toDelete) { deleted ->
                            if (deleted) selected = selected - toDelete
                        }
                    },
                ) {
                    Text(
                        stringResource(R.string.wiiu_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.wiiu_action_cancel))
                }
            },
        )
    }
}

@Composable
internal fun KeysHelpButton() {
    var showHelp by remember { mutableStateOf(false) }
    HelpButton(
        contentDescription = stringResource(R.string.wiiu_keys_help_description),
        onClick = { showHelp = true },
    )
    if (showHelp) {
        HelpDialog(
            title = stringResource(R.string.wiiu_title_keys_title),
            help = listOf(
                stringResource(R.string.wiiu_keys_help_intro),
                stringResource(R.string.wiiu_keys_help_disc),
                stringResource(R.string.wiiu_keys_help_title),
            ),
            onDismiss = { showHelp = false },
        )
    }
}

@Composable
private fun sourceLine(row: WiiuKey): String {
    val date = remember(row.addedAt) {
        if (row.addedAt > 0) {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(row.addedAt))
        } else {
            ""
        }
    }
    return listOf(row.source, date).filter { it.isNotEmpty() }.joinToString(" · ")
}

private enum class UrlAuthChoice { None, Basic, Bearer }

@Composable
internal fun PasteKeysDialog(keyStoreState: KeyStoreUiState, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val res = LocalResources.current
    val busy by keyStoreState.busy.collectAsState()
    var pasteText by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = {
            pasteText = ""
            onDismiss()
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
                    onDismiss()
                    keyStoreState.addKeysFromText(
                        text,
                        res.getString(R.string.wiiu_source_pasted),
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
                    onDismiss()
                },
            ) {
                Text(stringResource(R.string.wiiu_action_cancel))
            }
        },
    )
}

@Composable
internal fun ImportUrlDialog(keyStoreState: KeyStoreUiState, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val res = LocalResources.current
    val downloading by keyStoreState.downloading.collectAsState()
    val urlError by keyStoreState.urlError.collectAsState()
    val downloadSucceeded by keyStoreState.downloadSucceeded.collectAsState()
    var urlText by remember { mutableStateOf("") }
    var authChoice by remember { mutableStateOf(UrlAuthChoice.None) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var showUrlHelp by remember { mutableStateOf(false) }

    fun clearUrlDialog() {
        urlText = ""
        keyStoreState.clearUrlError()
        authChoice = UrlAuthChoice.None
        username = ""
        password = ""
        token = ""
        showUrlHelp = false
    }

    LaunchedEffect(downloadSucceeded) {
        if (downloadSucceeded) {
            onDismiss()
            clearUrlDialog()
            keyStoreState.consumeDownloadSucceeded()
        }
    }

    AlertDialog(
        onDismissRequest = {
            if (downloading) {
                keyStoreState.cancelDownload()
            } else {
                onDismiss()
                clearUrlDialog()
            }
        },
        title = { Text(stringResource(R.string.wiiu_import_url)) },
        text = {
            val urlConfig = LocalConfiguration.current
            val urlLandscape = urlConfig.screenWidthDp > urlConfig.screenHeightDp
            val urlTextMaxHeight =
                (urlConfig.screenHeightDp - 160)
                    .coerceAtLeast(200).dp
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = urlTextMaxHeight)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(
                    if (urlLandscape) 4.dp else 8.dp,
                ),
            ) {
                Text(
                    stringResource(R.string.wiiu_url_label),
                    fontWeight = FontWeight.SemiBold,
                )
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
                                res.getString(R.string.wiiu_url_label)
                        },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.wiiu_http_or_https_only),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    HelpButton(
                        contentDescription = stringResource(R.string.wiiu_import_url_help_description),
                        onClick = { showUrlHelp = true },
                    )
                }
                if (showUrlHelp) {
                    HelpDialog(
                        title = stringResource(R.string.wiiu_import_url),
                        help = listOf(stringResource(R.string.wiiu_http_or_https_only_help)),
                        onDismiss = { showUrlHelp = false },
                    )
                }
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
                    compact = urlLandscape,
                )
                AuthChoiceRow(
                    text = stringResource(R.string.wiiu_auth_basic),
                    selected = authChoice == UrlAuthChoice.Basic,
                    onSelect = { authChoice = UrlAuthChoice.Basic },
                    compact = urlLandscape,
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
                    compact = urlLandscape,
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
                    if (!trimmed.startsWith("http://", ignoreCase = true) &&
                        !trimmed.startsWith("https://", ignoreCase = true)
                    ) {
                        keyStoreState.setUrlError(
                            res.getString(R.string.wiiu_http_or_https_only),
                        )
                        return@TextButton
                    }
                    val auth = when (authChoice) {
                        UrlAuthChoice.None -> UrlAuth.None
                        UrlAuthChoice.Basic -> UrlAuth.Basic(username, password)
                        UrlAuthChoice.Bearer -> UrlAuth.Bearer(token)
                    }
                    keyStoreState.downloadKeys(trimmed, auth)
                },
            ) {
                Text(stringResource(R.string.wiiu_download))
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    if (downloading) {
                        keyStoreState.cancelDownload()
                    }
                    onDismiss()
                    clearUrlDialog()
                },
            ) {
                Text(stringResource(R.string.wiiu_action_cancel))
            }
        },
    )
}

@Composable
private fun AuthChoiceRow(
    text: String,
    selected: Boolean,
    onSelect: () -> Unit,
    compact: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (compact) 40.dp else 48.dp)
            .clickable { onSelect() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (compact) {
            CompositionLocalProvider(
                LocalMinimumInteractiveComponentSize provides 40.dp,
            ) {
                RadioButton(selected = selected, onClick = onSelect)
            }
        } else {
            RadioButton(selected = selected, onClick = onSelect)
        }
        Text(text)
    }
}
