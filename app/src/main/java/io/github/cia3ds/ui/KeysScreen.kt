package io.github.cia3ds.ui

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.cia3ds.R
import io.github.cia3ds.wiiu.KeyRole
import io.github.cia3ds.wiiu.WiiuKey
import io.github.cia3ds.wiiu.WiiuKeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KeysScreen(keyStoreState: KeyStoreUiState) {
    val ctx = LocalContext.current
    val store = remember { WiiuKeyStore.get(ctx) }
    val revision by store.revision.collectAsState()
    val loadError by store.loadError.collectAsState()
    val busy by keyStoreState.busy.collectAsState()

    // Null until the first load lands: emptyList would render
    // "No keys stored yet" over a database that simply has not
    // been read yet.
    var keys by remember { mutableStateOf<List<WiiuKey>?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmDelete by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var storeResult by remember { mutableStateOf<KeyStoreMessage?>(null) }

    LaunchedEffect(revision) {
        val loaded = store.keys()
        keys = loaded
        selected = selected.intersect(loaded.mapTo(HashSet()) { it.key })
    }

    // Every outcome lands here, successes included: a result
    // that arrived while this screen was composed must not be
    // consumed and dropped (it is buffered in the view model
    // until some screen collects it, and this is that screen).
    LaunchedEffect(Unit) {
        keyStoreState.messages.collect { outcome ->
            storeResult = outcome
        }
    }

    val loadedKeys = keys.orEmpty()
    // Filtering runs over the whole stored list (which can be
    // several thousand rows), so it is remembered on the keys and
    // the trimmed query instead of redoing the scan per recompose.
    val trimmedQuery = query.trim()
    val filtered = remember(loadedKeys, trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            loadedKeys
        } else {
            loadedKeys.filter { row ->
                row.label.contains(trimmedQuery, ignoreCase = true) ||
                    row.titleId?.contains(trimmedQuery, ignoreCase = true) == true ||
                    row.productCode?.contains(trimmedQuery, ignoreCase = true) == true ||
                    row.matchedProduct?.contains(trimmedQuery, ignoreCase = true) == true ||
                    row.matchedName?.contains(trimmedQuery, ignoreCase = true) == true
            }
        }
    }
    val filteredKeys = remember(filtered) { filtered.mapTo(HashSet()) { it.key } }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        // The keys help, reachable in every state (empty, filtered
        // or populated): one ? at the row's right end, like
        // Settings' Keys row.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.weight(1f))
            KeysHelpButton()
        }
        if (loadedKeys.isNotEmpty()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.wiiu_keys_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Select all/none act on the rows the filter currently
            // shows, so a search can pick out one game's keys.
            TextButton(
                onClick = { selected = selected + filteredKeys },
                enabled = filtered.isNotEmpty(),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.wiiu_select_all))
            }
            TextButton(
                onClick = { selected = selected - filteredKeys },
                enabled = selected.any { it in filteredKeys },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.wiiu_select_none))
            }
            TextButton(
                onClick = { confirmDelete = true },
                enabled = selected.isNotEmpty() && !busy,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    stringResource(R.string.wiiu_delete_selected, selected.size),
                    color = if (selected.isEmpty() || busy) {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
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

        // `keys == null` is the not-loaded-yet state: until the
        // first load lands there is nothing true to show, least
        // of all "no keys match your search".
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
                // An unreadable database is not an empty one: while
                // the store could not load, say so instead of
                // claiming no keys are stored (and do not send the
                // user to add keys over it).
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
                                    text = matchLine(row),
                                    style = MaterialTheme.typography.bodySmall,
                                )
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
                        // The delete runs in the app-level view
                        // model (it survives leaving this screen);
                        // the selection clears only when it lands.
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

// The keys help: one ? button opening the bulleted pop-up, in the
// one place both key screens share (button, state and dialog
// together, like FormatHeader). Settings' Keys row and this
// screen's header row both use it, in every state.
@Composable
internal fun KeysHelpButton() {
    var showHelp by remember { mutableStateOf(false) }
    HelpButton(
        contentDescription = stringResource(R.string.wiiu_keys_help_description),
        onClick = { showHelp = true },
    )
    if (showHelp) {
        HelpDialog(
            title = stringResource(R.string.wiiu_keys_screen_title),
            help = listOf(
                stringResource(R.string.wiiu_keys_help_disc),
                stringResource(R.string.wiiu_keys_help_title),
            ),
            onDismiss = { showHelp = false },
        )
    }
}

@Composable
private fun matchLine(row: WiiuKey): String {
    val roleText = when (row.role) {
        KeyRole.Disc -> stringResource(R.string.wiiu_match_disc)
        KeyRole.Title -> stringResource(R.string.wiiu_match_title)
        null -> return stringResource(R.string.wiiu_not_matched)
    }
    // A title key is identified by the title it unlocked: its name
    // when the probe learned one, else the title ID it is stored with.
    val suffix = when (row.role) {
        KeyRole.Title -> row.matchedName ?: row.titleId ?: ""
        else -> listOfNotNull(row.matchedProduct, row.matchedName).joinToString(" ")
    }
    return if (suffix.isEmpty()) roleText else "$roleText · $suffix"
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
