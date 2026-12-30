package com.anyplayer.android.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared track list: optional filter field, sortable header and a lazy list keyed by the
 * original index. [notes] are link marks per original index; [extraActions] join a row's [actions]
 * in menu order. [leadingContent] adds screen-specific items above the table in the same list.
 */
@Composable
fun TrackTable(
    table: TrackTableUi,
    actions: List<TrackRowAction>,
    onAction: (TrackRowAction, TrackRowUi) -> Unit,
    onSortClick: (TrackSortColumn) -> Unit,
    modifier: Modifier = Modifier,
    filter: String? = null,
    onFilterChange: (String) -> Unit = {},
    emptyText: String? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = ScreenPadding, vertical = 8.dp),
    notes: Map<Int, List<String>> = emptyMap(),
    extraActions: (TrackRowUi) -> List<TrackRowAction> = { emptyList() },
    leadingContent: LazyListScope.() -> Unit = {},
) {
    LazyColumn(
        state = rememberLazyListState(),
        modifier = modifier,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        leadingContent()
        if (table.totalCount == 0 && emptyText != null) {
            item(key = "track_table_empty", contentType = "empty") {
                Text(emptyText, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 12.dp))
            }
            return@LazyColumn
        }
        if (filter != null) {
            item(key = "track_table_filter", contentType = "filter") {
                TrackSearchField(value = filter, onValueChange = onFilterChange)
            }
        }
        item(key = "track_table_header", contentType = "header") {
            TrackSortHeader(sort = table.sort, onSortClick = onSortClick)
        }
        items(table.rows, key = { it.originalIndex }, contentType = { "track" }) { row ->
            val extra = extraActions(row)
            TrackRow(
                row = row,
                notes = notes[row.originalIndex].orEmpty(),
                actions = if (extra.isEmpty()) actions else (actions + extra).sorted(),
                onAction = onAction,
            )
        }
    }
}

@Composable
internal fun TrackSearchField(value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text("Search tracks") },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = if (value.isNotEmpty()) {
            {
                IconButton(onClick = { onValueChange("") }) {
                    Icon(Icons.Filled.Clear, contentDescription = "Clear search")
                }
            }
        } else {
            null
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun TrackSortHeader(sort: TrackSort, onSortClick: (TrackSortColumn) -> Unit) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TrackSortColumn.entries.forEach { column ->
                val active = sort.column == column
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onSortClick(column) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = column.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    if (active) {
                        Icon(
                            imageVector = if (sort.ascending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                            contentDescription = if (sort.ascending) "Sorted ascending" else "Sorted descending",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
        HorizontalDivider()
    }
}

@Composable
private fun TrackRow(
    row: TrackRowUi,
    notes: List<String>,
    actions: List<TrackRowAction>,
    onAction: (TrackRowAction, TrackRowUi) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(row.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                row.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            notes.forEach { note -> LinkNote(note) }
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.durationText, style = MaterialTheme.typography.labelMedium)
            SourceBadge(row.track.source)
        }
        if (actions.isNotEmpty()) {
            // Rows are keyed by position: an open menu closes when another song takes this one.
            key(row.track.source, row.track.id) {
                RowActionMenu(actions = actions, onAction = { onAction(it, row) })
            }
        }
    }
}

@Composable
private fun LinkNote(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(
            Icons.Filled.Link,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(with(LocalDensity.current) { 14.sp.toDp() }),
        )
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
