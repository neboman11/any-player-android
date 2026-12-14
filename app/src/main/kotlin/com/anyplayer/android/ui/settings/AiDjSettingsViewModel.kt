package com.anyplayer.android.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anyplayer.android.dj.*
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt
import com.anyplayer.android.data.settings.TALK_OVER_SONG_VOLUME_RANGE

data class AiDjSettingsState(
    val enabled: Boolean = false,
    val showEntries: Boolean = false,
    val blendIntros: Boolean = true,
    val talkOverSongVolume: Int = 30,
    val exclusions: List<IntroExclusion> = emptyList(),
    val voices: VoiceCatalogState = VoiceCatalogState(),
    val voiceLevel: Float = 1f,
    val logs: List<DjLogEntry> = emptyList(),
    val debug: Boolean = false,
)

@HiltViewModel
class AiDjSettingsViewModel @Inject constructor(private val dj: DjController) : ViewModel() {
    private val mutableState = MutableStateFlow(AiDjSettingsState())
    val state = mutableState.asStateFlow()
    val voiceLevelRange = dj.voiceLevelRange
    private var dragging = false
    private var draggingSongVolume = false
    private var entered = false
    private var refreshed = false
    init {
        viewModelScope.launch {
            dj.enabled.collect { value ->
                if (entered && value && !refreshed) { refreshed = true; dj.refreshVoices() }
                mutableState.update { it.copy(enabled = value) }
            }
        }
        observe(dj.showEntriesInQueue) { old, value -> old.copy(showEntries = value) }
        observe(dj.blendIntros) { old, value -> old.copy(blendIntros = value) }
        observe(dj.talkOverSongVolume) { old, value -> if (draggingSongVolume) old else old.copy(talkOverSongVolume = value) }
        observe(dj.exclusions) { old, value -> old.copy(exclusions = value) }
        observe(dj.voiceCatalog) { old, value -> old.copy(voices = value) }
        observe(dj.voiceLevel) { old, value -> if (dragging) old else old.copy(voiceLevel = value) }
        observe(dj.logs) { old, value -> old.copy(logs = value.asReversed()) }
        observe(dj.debugLogging) { old, value -> old.copy(debug = value) }
    }
    private fun <T> observe(flow: StateFlow<T>, reduce: (AiDjSettingsState, T) -> AiDjSettingsState) {
        viewModelScope.launch { flow.collect { value -> mutableState.update { reduce(it, value) } } }
    }
    fun enter() {
        if (entered) return
        entered = true
        refreshed = false
        dj.refreshExclusions()
        if (dj.enabled.value) { refreshed = true; dj.refreshVoices() }
    }
    fun leave() { entered = false }
    fun setEnabled(value: Boolean) = dj.setEnabled(value)
    fun setShowEntries(value: Boolean) = dj.setShowEntriesInQueue(value)
    fun setBlendIntros(value: Boolean) = dj.setBlendIntros(value)
    fun editTalkOverSongVolume(value: Float) {
        if (!value.isFinite()) return
        draggingSongVolume = true
        mutableState.update { it.copy(talkOverSongVolume = value.roundToInt().coerceIn(TALK_OVER_SONG_VOLUME_RANGE)) }
    }
    fun commitTalkOverSongVolume() {
        if (!draggingSongVolume) return
        dj.setTalkOverSongVolume(state.value.talkOverSongVolume)
        draggingSongVolume = false
    }
    fun removeExclusion(trackKey: String) = dj.removeExclusion(trackKey)
    fun refreshVoices() = dj.refreshVoices()
    fun selectVoice(id: String) = dj.selectVoice(id)
    fun editVoiceLevel(value: Float) {
        if (!value.isFinite()) return
        dragging = true
        mutableState.update { it.copy(voiceLevel = value.coerceIn(voiceLevelRange)) }
    }
    fun commitVoiceLevel() {
        if (!dragging) return
        dj.setVoiceLevel(state.value.voiceLevel)
        dragging = false
    }
    fun clearLogs() = dj.clearLogs()
    fun setDebug(value: Boolean) = dj.setDebugLogging(value)
    fun copyLogs(): String = state.value.logs.joinToString("\n") { "${it.timestamp} ${it.tag}: ${it.message}" }
}

internal fun voiceLevelLabel(gain: Float): String = String.format(Locale.getDefault(), "Voice level: %+.1f dB", 20 * log10(gain.toDouble()))
