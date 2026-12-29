package com.anyplayer.android.ui.playlists

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anyplayer.android.ui.components.SourceBadge
import com.anyplayer.android.ui.components.TrackSearchField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val SHORT_GAP = "These songs use different players, so there may be a short gap between them"

/** Searchable picker of the song that always plays right after [songTitle]. */
@Composable
fun PairSongDialog(
    songTitle: String,
    choices: List<PairChoice>,
    onPick: (PairChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    // Null until the first search is done; after that the last matches stay until the next ones are found.
    var matches by remember { mutableStateOf<List<PairChoice>?>(null) }
    LaunchedEffect(choices, search) {
        val needle = search.trim()
        matches = withContext(Dispatchers.Default) {
            choices.filter { it.title.contains(needle, ignoreCase = true) || it.subtitle.contains(needle, ignoreCase = true) }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    // Part of the list, so that a short screen keeps room for the choices.
                    Text("Play right after \"$songTitle\"", maxLines = 3, overflow = TextOverflow.Ellipsis,
                        color = AlertDialogDefaults.titleContentColor, style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.semantics { heading() })
                }
                if (choices.isEmpty()) {
                    item { Text("No other song in this playlist can play after this one.") }
                } else {
                    item { TrackSearchField(value = search, onValueChange = { search = it }) }
                    if (matches?.isEmpty() == true) item { Text("No tracks match your search") }
                    items(matches.orEmpty(), key = { "${it.song.source}:${it.song.id}" }) { choice ->
                        ChoiceRow(choice) {
                            onPick(choice)
                            onDismiss()
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ChoiceRow(choice: PairChoice, onClick: () -> Unit) {
    ListItem(
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(choice.title, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                SourceBadge(choice.song.source)
            }
        },
        supportingContent = {
            Column {
                Text(choice.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (choice.shortGap) Text(SHORT_GAP, style = MaterialTheme.typography.bodySmall)
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}
