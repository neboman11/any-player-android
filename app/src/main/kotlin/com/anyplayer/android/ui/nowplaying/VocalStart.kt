package com.anyplayer.android.ui.nowplaying

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.dj.MAX_MANUAL_ONSET_MS
import java.util.Locale

/** The open "Vocal Start" dialog for [track]; [detectedMs] arrives once the server's timing loads. */
@Immutable
data class VocalStartUi(
    val track: Track,
    val initialMs: Long,
    val manual: Boolean,
    val detectedMs: Long? = null,
    val detecting: Boolean = true,
)

private val VOCAL_START = Regex("""(?:(\d{1,2}):)?(\d{1,4})(?:\.(\d{1,3}))?""")

/** Parses `m:ss`, `m:ss.s`, `ss` or `ss.s` (up to 30 minutes) to milliseconds; null if invalid. */
internal fun parseVocalStart(text: String): Long? {
    val match = VOCAL_START.matchEntire(text.trim()) ?: return null
    val (minutesText, secondsText, fraction) = match.destructured
    val seconds = secondsText.toLong()
    if (minutesText.isNotEmpty() && (secondsText.length > 2 || seconds >= 60)) return null
    val ms = ((minutesText.toLongOrNull() ?: 0) * 60 + seconds) * 1000 + fraction.padEnd(3, '0').toLong()
    return ms.takeIf { it <= MAX_MANUAL_ONSET_MS }
}

/** Formats a vocal start as `m:ss.s`. */
internal fun formatVocalStart(ms: Long): String {
    val tenths = (ms.coerceAtLeast(0) + 50) / 100
    return String.format(Locale.ROOT, "%d:%02d.%d", tenths / 600, tenths / 10 % 60, tenths % 10)
}

@Composable
internal fun VocalStartDialog(ui: VocalStartUi, onSave: (String) -> Unit, onClear: () -> Unit, onDismiss: () -> Unit) {
    var text by remember(ui.track, ui.initialMs) { mutableStateOf(formatVocalStart(ui.initialMs)) }
    val valid = parseVocalStart(text) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Vocal Start") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${ui.track.title} — ${ui.track.artist}")
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Vocals start at (m:ss.s)") },
                    isError = !valid,
                    singleLine = true,
                    modifier = Modifier.testTag("vocal_start_field"),
                )
                Text(when {
                    ui.detectedMs != null -> "Detected: ${formatVocalStart(ui.detectedMs)}"
                    ui.detecting -> "Detecting vocals…"
                    else -> "No detected timing"
                })
                ui.detectedMs?.let { detected ->
                    TextButton(onClick = { text = formatVocalStart(detected) }) { Text("Use Detected") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }, enabled = valid, modifier = Modifier.testTag("vocal_start_save")) {
                Text("Save")
            }
        },
        dismissButton = {
            Row {
                if (ui.manual) TextButton(onClick = onClear, modifier = Modifier.testTag("vocal_start_clear")) { Text("Clear") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
