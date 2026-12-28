package com.anyplayer.android.ui.year

import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.anyplayer.android.data.settings.SyncSettingsStore
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import java.time.Month
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Offers the review once each December; opening or dismissing it hides the offer until next year. */
@HiltViewModel
class YourYearPromptViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val syncSettings: SyncSettingsStore,
) : ViewModel() {
    private val mutableYear = MutableStateFlow<Int?>(null)
    /** The year to offer, or null for no prompt. */
    val year = mutableYear.asStateFlow()

    init {
        viewModelScope.launch {
            val today = LocalDate.now()
            if (today.month != Month.DECEMBER) return@launch
            val seen = withContext(Dispatchers.IO) { preferences().getInt(SEEN_YEAR, 0) }
            if (seen >= today.year) return@launch
            syncSettings.awaitLoaded()
            syncSettings.preferences.first { it.serverTarget.isNotBlank() }
            mutableYear.value = today.year
        }
    }

    fun seen() {
        val year = mutableYear.value ?: return
        mutableYear.value = null
        viewModelScope.launch(Dispatchers.IO) { preferences().edit().putInt(SEEN_YEAR, year).apply() }
    }

    private fun preferences() = context.getSharedPreferences("your_year", Context.MODE_PRIVATE)
    private companion object { const val SEEN_YEAR = "prompt_seen_year" }
}

@Composable
internal fun YourYearPrompt(onOpen: () -> Unit, modifier: Modifier = Modifier, viewModel: YourYearPromptViewModel = hiltViewModel()) {
    val year by viewModel.year.collectAsStateWithLifecycle()
    if (year == null) return
    Surface(
        onClick = { viewModel.seen(); onOpen() },
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Your $year is ready. Take a look", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            IconButton(onClick = viewModel::seen) { Icon(Icons.Filled.Close, contentDescription = "Dismiss") }
        }
    }
}
