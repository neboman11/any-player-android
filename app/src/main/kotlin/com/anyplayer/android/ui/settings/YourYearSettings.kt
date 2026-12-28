package com.anyplayer.android.ui.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.settings.SyncPreferences
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.history.PlaysClient
import com.anyplayer.android.ui.components.ConfirmDialog
import com.anyplayer.android.ui.year.yearErrorMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class YourYearSettingsState(
    val configured: Boolean = false,
    /** Null until the server has answered. */
    val paused: Boolean? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

@HiltViewModel
class YourYearSettingsViewModel @Inject constructor(
    private val syncSettings: SyncSettingsStore,
    private val client: PlaysClient,
    private val database: AppDatabase,
) : ViewModel() {
    private val mutableState = MutableStateFlow(YourYearSettingsState())
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            syncSettings.awaitLoaded()
            syncSettings.preferences.distinctUntilChanged { a, b -> a.serverTarget == b.serverTarget && a.authToken == b.authToken }
                .collectLatest { preferences ->
                    mutableState.value = YourYearSettingsState(configured = preferences.serverTarget.isNotBlank())
                    if (preferences.serverTarget.isBlank()) return@collectLatest
                    try {
                        val paused = client.paused(preferences)
                        mutableState.update { it.copy(paused = paused) }
                    } catch (e: IOException) {
                        mutableState.update { it.copy(message = yearErrorMessage(e)) }
                    }
                }
        }
    }

    fun setPaused(paused: Boolean) = run { preferences ->
        val stored = client.setPaused(preferences, paused)
        mutableState.update { it.copy(paused = stored) }
        null
    }

    fun clear() = run { preferences ->
        client.clear(preferences)
        withContext(Dispatchers.IO) { database.playOutboxDao().clear() }
        "Listening history cleared."
    }

    private fun run(action: suspend (SyncPreferences) -> String?) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            val message = try { action(syncSettings.preferences.value) } catch (e: IOException) { yearErrorMessage(e) }
            mutableState.update { it.copy(busy = false, message = message) }
        }
    }
}

@Composable
internal fun YourYearSettings(onOpen: () -> Unit, viewModel: YourYearSettingsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    Text("Your Year", style = MaterialTheme.typography.titleMedium)
    if (!state.configured) {
        Text("Your listening history is stored on your sync server. Set a sync server above to see your year.")
        return
    }
    Text("Songs you play on any device are saved on your sync server. It looks up genres by sending artist names to MusicBrainz and Last.fm.",
        style = MaterialTheme.typography.bodySmall)
    Button(onClick = onOpen) { Text("Open Your Year") }
    val paused = state.paused
    Row(
        Modifier.fillMaxWidth().toggleable(value = paused == true, enabled = paused != null && !state.busy, role = Role.Switch,
            onValueChange = viewModel::setPaused),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Pause listening history on all devices", Modifier.weight(1f))
        Switch(checked = paused == true, onCheckedChange = null, enabled = paused != null && !state.busy)
    }
    OutlinedButton(onClick = { confirmClear = true }, enabled = !state.busy) { Text("Clear listening history") }
    state.message?.let { Text(it) }
    if (confirmClear) ConfirmDialog("Clear listening history?",
        "This permanently deletes every play saved from all your devices. It can't be undone.",
        "Clear", onConfirm = viewModel::clear, onDismiss = { confirmClear = false })
}
