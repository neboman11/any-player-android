package com.anyplayer.android.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anyplayer.android.dj.VoiceCatalogState

@Composable
internal fun AiDjSettingsTab(viewModel: AiDjSettingsViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) { viewModel.enter(); onDispose { viewModel.leave() } }
    Text("AI DJ (Beta)", style = MaterialTheme.typography.titleMedium)
    Text("Every few songs, an AI DJ introduces what's coming up next. Your sync server writes and voices each introduction from background passages about the song.")
    FilterChip(state.enabled, { viewModel.setEnabled(!state.enabled) }, label = { Text("Enable AI DJ") })
    FilterChip(state.showEntries, { viewModel.setShowEntries(!state.showEntries) }, label = { Text("Show DJ entries in queue") })
    if (state.enabled) {
        VoicePicker(state.voices, viewModel::refreshVoices, viewModel::selectVoice)
        Text(voiceLevelLabel(state.voiceLevel))
        Slider(value = state.voiceLevel, onValueChange = viewModel::editVoiceLevel,
            onValueChangeFinished = viewModel::commitVoiceLevel, valueRange = viewModel.voiceLevelRange)
    }
    HorizontalDivider()
    Text("AI DJ Logs", style = MaterialTheme.typography.titleMedium)
    Text("Recent AI DJ logs from this app session. Entries may include track titles.")
    FilterChip(state.debug, { viewModel.setDebug(!state.debug) }, label = { Text("Enable debug logging") })
    val clipboard = LocalClipboardManager.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = viewModel::clearLogs, enabled = state.logs.isNotEmpty()) { Text("Clear logs") }
        OutlinedButton(onClick = { clipboard.setText(AnnotatedString(viewModel.copyLogs())) }, enabled = state.logs.isNotEmpty()) { Text("Copy logs") }
    }
    if (state.logs.isEmpty()) Text("No AI DJ logs yet.")
    else SelectionContainer {
        LazyColumn(Modifier.fillMaxWidth().height(240.dp)) {
            items(state.logs) { entry ->
                Text("${entry.timestamp} ${entry.tag}: ${entry.message}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun VoicePicker(catalog: VoiceCatalogState, refresh: () -> Unit, select: (String) -> Unit) {
    Text("AI DJ speech voice", style = MaterialTheme.typography.titleSmall)
    OutlinedButton(onClick = refresh, enabled = !catalog.loading) { Text("Refresh voices") }
    if (catalog.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    catalog.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (catalog.items.isEmpty() && !catalog.loading) Text(if (catalog.error != null)
        "Voice catalog unavailable. Configure and authenticate the sync server, then refresh."
        else "The sync server has no AI DJ voices available.")
    catalog.items.forEach { option -> FilterChip(catalog.selectedId == option.id, { select(option.id) }, label = { Text(option.name) }) }
    val selected = catalog.items.firstOrNull { it.id == catalog.selectedId }
        ?: catalog.items.firstOrNull { it.id == catalog.defaultId }?.takeIf { catalog.selectedId == null }
    Text("Selected voice: ${selected?.name ?: if (catalog.selectedId == null) "Server default" else "Unavailable"}")
}
