package com.anyplayer.android.ui.playlists

import androidx.compose.runtime.Immutable
import com.anyplayer.android.core.model.Dedupe
import com.anyplayer.android.data.playlists.PlaylistRow
import com.anyplayer.android.ui.components.TrackRowUi
import com.anyplayer.android.ui.components.TrackTables

/** One duplicate group: the kept (first) occurrence and the later ones, by original index. */
@Immutable
data class DuplicateGroupUi(val key: String, val kept: TrackRowUi, val duplicates: List<TrackRowUi>)

object DuplicateGroups {
    fun build(rows: List<PlaylistRow>): List<DuplicateGroupUi> =
        Dedupe.deduplicateTracks(rows.map { it.track }).duplicateGroups.mapNotNull { group ->
            val kept = rows.getOrNull(group.firstOccurrenceIndex) ?: return@mapNotNull null
            DuplicateGroupUi(
                key = group.key,
                kept = TrackTables.rowFor(group.firstOccurrenceIndex, kept.track, kept.entry),
                duplicates = group.occurrences.mapNotNull { occurrence ->
                    rows.getOrNull(occurrence.index)?.let { TrackTables.rowFor(occurrence.index, it.track, it.entry) }
                },
            )
        }
}
