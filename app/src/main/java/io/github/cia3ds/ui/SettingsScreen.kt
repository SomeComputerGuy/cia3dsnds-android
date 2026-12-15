package io.github.cia3ds.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.cia3ds.R
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.prefs.DEFAULT_OUTPUT_TEMPLATE
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.prefs.saveOutputTemplate
import io.github.cia3ds.wiiu.WiiuKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    var keyCount by remember { mutableStateOf<Int?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    var showPaste by remember { mutableStateOf(false) }
    var showUrl by remember { mutableStateOf(false) }
    var showImportTypes by remember { mutableStateOf(false) }
    var showNamingHelp by remember { mutableStateOf(false) }
    val busy by keyStoreState.busy.collectAsState()

    LaunchedEffect(Unit) {
        keyStoreState.messages.collect { outcome ->
            message = outcome.text
            messageIsError = outcome.isError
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = template,
                        onValueChange = {
                            template = it
                            saveOutputTemplate(ctx, it)
                        },
                        label = { Text(stringResource(R.string.settings_output_naming_template_label)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    CompositionLocalProvider(
                        LocalMinimumInteractiveComponentSize provides 36.dp,
                    ) {
                        HelpButton(
                            contentDescription = stringResource(R.string.settings_output_naming_help_description),
                            onClick = { showNamingHelp = true },
                        )
                    }
                }
                val example = applyTemplate(
                    template,
                    "MyGame",
                    OutputFormat.Cia,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.settings_output_naming_example, example),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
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
                    stringResource(R.string.wiiu_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onManageKeys,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            keyCount?.let {
                                stringResource(R.string.wiiu_manage_keys_count, it)
                            } ?: stringResource(R.string.wiiu_manage_keys)
                        )
                    }
                    if (loadError) {
                        Text(
                            stringResource(R.string.wiiu_keys_unreadable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    CompositionLocalProvider(
                        LocalMinimumInteractiveComponentSize provides 36.dp,
                    ) {
                        KeysHelpButton()
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedButton(
                        onClick = { keyFileLauncher.launch(arrayOf("*/*")) },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        modifier = Modifier.heightIn(min = 40.dp),
                    ) {
                        Text(
                            stringResource(R.string.wiiu_import_key_file),
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                        )
                    }
                    OutlinedButton(
                        onClick = { showUrl = true },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        modifier = Modifier.heightIn(min = 40.dp),
                    ) {
                        Text(
                            stringResource(R.string.wiiu_import_url),
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                        )
                    }
                    OutlinedButton(
                        onClick = { showPaste = true },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        modifier = Modifier.heightIn(min = 40.dp),
                    ) {
                        Text(
                            stringResource(R.string.wiiu_paste_keys),
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    CompositionLocalProvider(
                        LocalMinimumInteractiveComponentSize provides 36.dp,
                    ) {
                        HelpButton(
                            contentDescription = stringResource(R.string.wiiu_import_types_help_description),
                            onClick = { showImportTypes = true },
                        )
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

    if (showNamingHelp) {
        HelpDialog(
            title = stringResource(R.string.settings_output_naming_title),
            help = listOf(
                stringResource(R.string.settings_output_naming_help),
                stringResource(R.string.settings_output_naming_help_format),
                stringResource(R.string.settings_output_naming_help_extension),
                stringResource(R.string.settings_output_naming_help_decryption_only),
            ),
            onDismiss = { showNamingHelp = false },
        )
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

    if (showImportTypes) {
        HelpDialog(
            title = stringResource(R.string.wiiu_import_key_file),
            help = listOf(
                stringResource(R.string.wiiu_import_file_help),
                stringResource(R.string.wiiu_import_url_help_types),
            ),
            onDismiss = { showImportTypes = false },
        )
    }
}
