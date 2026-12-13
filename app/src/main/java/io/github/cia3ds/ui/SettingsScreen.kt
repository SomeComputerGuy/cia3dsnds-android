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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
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
import io.github.cia3ds.net.UrlAuth
import io.github.cia3ds.wiiu.WiiuKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class UrlAuthChoice { None, Basic, Bearer }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(onManageKeys: () -> Unit, keyStoreState: KeyStoreUiState) {
    val ctx = LocalContext.current
    val templateState = LocalOutputTemplate.current
    var template by templateState
    val themePref = LocalThemePref.current
    val scroll = rememberScrollState()
    val store = remember { WiiuKeyStore.get(ctx) }
    val revision by store.revision.collectAsState()
    val loadError by store.loadError.collectAsState()
    val busy by keyStoreState.busy.collectAsState()
    val downloading by keyStoreState.downloading.collectAsState()
    val urlError by keyStoreState.urlError.collectAsState()
    val downloadSucceeded by keyStoreState.downloadSucceeded.collectAsState()

    // Null until the first load lands: "0 keys stored" would be a
    // claim the store has not made yet, flashed on every entry
    // while keys.json parses.
    var keyCount by remember { mutableStateOf<Int?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    var showPaste by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var showUrl by remember { mutableStateOf(false) }
    var urlText by remember { mutableStateOf("") }
    var authChoice by remember { mutableStateOf(UrlAuthChoice.None) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var showHttpsHelp by remember { mutableStateOf(false) }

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
        keyCount = withContext(Dispatchers.IO) { store.keys().size }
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
                    stringResource(R.string.settings_appearance_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                // A flow row, not a plain row: at a narrow window
                // (or a large font scale) the three chips do not
                // fit the card's inner width on one line, and a
                // dropped chip would be clipped off unreachable.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val options = listOf(
                        ThemePref.System to R.string.settings_appearance_system,
                        ThemePref.Light to R.string.settings_appearance_light,
                        ThemePref.Dark to R.string.settings_appearance_dark,
                    )
                    options.forEach { (value, labelRes) ->
                        FilterChip(
                            selected = themePref.value == value,
                            onClick = {
                                themePref.value = value
                                saveThemePref(ctx, value)
                            },
                            label = { Text(stringResource(labelRes)) },
                        )
                    }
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.wiiu_keys_label),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    KeysHelpButton()
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // An unreadable database is not an empty one:
                    // while the store could not load, say so instead
                    // of a count.
                    if (loadError) {
                        Text(
                            stringResource(R.string.wiiu_keys_unreadable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                    } else keyCount?.let { count ->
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
                // While downloading, dismissing cancels the
                // download (the dialog stays, fields intact, so
                // the user can retry); otherwise it just closes.
                if (downloading) {
                    keyStoreState.cancelDownload()
                } else {
                    showUrl = false
                    clearUrlDialog()
                }
            },
            title = { Text(stringResource(R.string.wiiu_import_url)) },
            text = {
                // The scroll viewport is capped to what the
                // window leaves outside title and buttons, so in
                // a short landscape window the dialog itself fits
                // the screen: every auth option and field stays
                // reachable by scrolling, and no field's border
                // is clipped at the dialog's edge. Uncapped, the
                // column measured its full height and the dialog
                // surface ran off the top and bottom of the window.
                // Landscape also compacts the stack (tighter gaps,
                // 40dp radio rows): at 8dp/48dp the expanded Basic
                // fields straddle the viewport edge even capped,
                // while compacted the whole stack fits inside it.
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.wiiu_https_only),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        HelpButton(
                            contentDescription = stringResource(R.string.wiiu_import_url_help_description),
                            onClick = { showHttpsHelp = true },
                        )
                    }
                    if (showHttpsHelp) {
                        HelpDialog(
                            title = stringResource(R.string.wiiu_import_url),
                            help = listOf(stringResource(R.string.wiiu_https_only_help)),
                            onDismiss = { showHttpsHelp = false },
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
                        if (!trimmed.startsWith("https://", ignoreCase = true)) {
                            keyStoreState.setUrlError(
                                ctx.getString(R.string.wiiu_https_only),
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
                        // failure (the view model puts the typed
                        // download error, mapped to a string, in
                        // urlError — or the store-failure text — and
                        // the typed fields are untouched); it closes
                        // and clears only when the keys were stored,
                        // via the downloadSucceeded effect above.
                        keyStoreState.downloadKeys(trimmed, auth)
                    },
                ) {
                    Text(stringResource(R.string.wiiu_download))
                }
            },
            dismissButton = {
                // Cancel: while downloading it cancels the download
                // (and keeps the dialog); otherwise it closes it.
                TextButton(
                    onClick = {
                        if (downloading) {
                            keyStoreState.cancelDownload()
                        } else {
                            showUrl = false
                            clearUrlDialog()
                        }
                    },
                ) {
                    Text(stringResource(R.string.wiiu_action_cancel))
                }
            },
        )
    }
}

@Composable
private fun AuthChoiceRow(
    text: String,
    selected: Boolean,
    onSelect: () -> Unit,
    // Landscape dialog compaction (see the URL dialog): 40dp
    // rows so the expanded auth fields fit the capped scroll
    // viewport whole. Portrait keeps the full 48dp rows.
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
