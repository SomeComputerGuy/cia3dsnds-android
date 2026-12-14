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
    var showUrlHelp by remember { mutableStateOf(false) }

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
        showUrlHelp = false
    }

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
                val example = applyTemplate(
                    template,
                    "MyGame",
                    OutputFormat.Cia,
                )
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
                if (downloading) {
                    keyStoreState.cancelDownload()
                } else {
                    showUrl = false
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
                                    ctx.getString(R.string.wiiu_url_label)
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
                                ctx.getString(R.string.wiiu_http_or_https_only),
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
                            showUrl = false
                            clearUrlDialog()
                            showResult(ctx.getString(R.string.single_cancelled))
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
