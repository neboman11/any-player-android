package com.anyplayer.android.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anyplayer.android.data.settings.FULL_BREAK_PERCENT_RANGE
import com.anyplayer.android.data.settings.TALK_OVER_MIN_SECONDS_RANGE
import com.anyplayer.android.data.settings.TALK_OVER_SONG_VOLUME_RANGE
import com.anyplayer.android.dj.VoiceCatalogState
import com.anyplayer.android.ui.nowplaying.formatVocalStart

@Composable
internal fun AiDjSettingsTab(viewModel: AiDjSettingsViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) { viewModel.enter(); onDispose { viewModel.leave() } }
    Text("AI DJ (Beta)", style = MaterialTheme.typography.titleMedium)
    Text("Every few songs, an AI DJ introduces what's coming up next. Your sync server writes and voices each introduction from background passages about the song.")
    FilterChip(state.enabled, { viewModel.setEnabled(!state.enabled) }, label = { Text("Enable AI DJ") })
    FilterChip(state.showEntries, { viewModel.setShowEntries(!state.showEntries) }, label = { Text("Show DJ entries in queue") })
    FilterChip(state.talkOverFades, { viewModel.setTalkOverFades(!state.talkOverFades) },
        label = { Text("Start During Fade-Outs") }, modifier = Modifier.testTag("dj_talk_over_fades"))
    FilterChip(state.blendIntros, { viewModel.setBlendIntros(!state.blendIntros) },
        label = { Text("Talk Over Instrumental Intros") }, modifier = Modifier.testTag("dj_blend_intros"))
    if (state.blendIntros) {
        Text("Song volume while DJ talks: ${state.talkOverSongVolume}%")
        Slider(value = state.talkOverSongVolume.toFloat(), onValueChange = viewModel::editTalkOverSongVolume,
            onValueChangeFinished = viewModel::commitTalkOverSongVolume,
            valueRange = TALK_OVER_SONG_VOLUME_RANGE.first.toFloat()..TALK_OVER_SONG_VOLUME_RANGE.last.toFloat(),
            steps = (TALK_OVER_SONG_VOLUME_RANGE.last - TALK_OVER_SONG_VOLUME_RANGE.first) / 5 - 1,
            modifier = Modifier.testTag("dj_talk_over_song_volume"))
        Text("Minimum talk-over length: ${state.talkOverMinSeconds} s")
        Slider(value = state.talkOverMinSeconds.toFloat(), onValueChange = viewModel::editTalkOverMinSeconds,
            onValueChangeFinished = viewModel::commitTalkOverMinSeconds,
            valueRange = TALK_OVER_MIN_SECONDS_RANGE.first.toFloat()..TALK_OVER_MIN_SECONDS_RANGE.last.toFloat(),
            steps = TALK_OVER_MIN_SECONDS_RANGE.last - TALK_OVER_MIN_SECONDS_RANGE.first - 1,
            modifier = Modifier.testTag("dj_talk_over_min_seconds"))
        Text("Full breaks instead of short fills: ${state.fullBreakPercent}%")
        Text("Intros shorter than the minimum only leave time to name the song. This is how often those play a full break instead.",
            style = MaterialTheme.typography.bodySmall)
        Slider(value = state.fullBreakPercent.toFloat(), onValueChange = viewModel::editFullBreakPercent,
            onValueChangeFinished = viewModel::commitFullBreakPercent,
            valueRange = FULL_BREAK_PERCENT_RANGE.first.toFloat()..FULL_BREAK_PERCENT_RANGE.last.toFloat(),
            steps = (FULL_BREAK_PERCENT_RANGE.last - FULL_BREAK_PERCENT_RANGE.first) / 5 - 1,
            modifier = Modifier.testTag("dj_full_break_percent"))
    }
    if (state.enabled) {
        VoicePicker(state.voices, viewModel::refreshVoices, viewModel::selectVoice)
        Text(voiceLevelLabel(state.voiceLevel))
        Slider(value = state.voiceLevel, onValueChange = viewModel::editVoiceLevel,
            onValueChangeFinished = viewModel::commitVoiceLevel, valueRange = viewModel.voiceLevelRange)
    }
    HorizontalDivider()
    Text("Always Play Intro Clean", style = MaterialTheme.typography.titleMedium)
    if (state.exclusions.isEmpty()) Text("No songs excluded. Use Clean Intro in Now Playing to add one.")
    state.exclusions.forEach { exclusion ->
        key(exclusion.trackKey) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${exclusion.title} — ${exclusion.artist}", modifier = Modifier.weight(1f))
                TextButton(onClick = { viewModel.removeExclusion(exclusion.trackKey) },
                    modifier = Modifier.testTag("dj_intro_remove_${exclusion.trackKey}")
                        .semantics { contentDescription = "Remove ${exclusion.title} by ${exclusion.artist}" }
                ) { Text("Remove") }
            }
        }
    }
    HorizontalDivider()
    Text("Manual Vocal Starts", style = MaterialTheme.typography.titleMedium)
    if (state.manualOnsets.isEmpty()) Text("None set. Use Vocal Start in Now Playing to add one.")
    state.manualOnsets.forEach { onset ->
        key(onset.trackKey) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${onset.title} — ${onset.artist} (${formatVocalStart(onset.vocalOnsetMs)})", modifier = Modifier.weight(1f))
                TextButton(onClick = { viewModel.clearManualOnset(onset.trackKey) },
                    modifier = Modifier.testTag("dj_onset_remove_${onset.trackKey}")
                        .semantics { contentDescription = "Remove vocal start for ${onset.title} by ${onset.artist}" }
                ) { Text("Remove") }
            }
        }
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
