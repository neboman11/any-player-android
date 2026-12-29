package com.anyplayer.android.ui.components

import androidx.lifecycle.SavedStateHandle
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.playlists.PlaylistRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Filter + sort state of a [TrackTable], persisted in [SavedStateHandle] under [keyPrefix].
 * Rows are built on [computeDispatcher]; see [table] for what each input change recomputes.
 */
class TrackTableController(
    private val savedStateHandle: SavedStateHandle,
    private val keyPrefix: String,
    tracks: Flow<List<PlaylistRow>>,
    scope: CoroutineScope,
    computeDispatcher: CoroutineDispatcher,
) {
    private val filterKey = "${keyPrefix}_filter"
    private val sortColumnKey = "${keyPrefix}_sort_column"
    private val sortAscendingKey = "${keyPrefix}_sort_ascending"

    /** Read synchronously by the filter text field. */
    val filter: StateFlow<String> = savedStateHandle.getStateFlow(filterKey, "")

    private val sort: Flow<TrackSort> = combine(
        savedStateHandle.getStateFlow<String?>(sortColumnKey, null),
        savedStateHandle.getStateFlow(sortAscendingKey, true),
    ) { column, ascending ->
        TrackSort(column?.let { name -> TrackSortColumn.entries.firstOrNull { it.name == name } }, ascending)
    }

    private class Built(val tracks: List<Track>, val rows: List<TrackRowUi>)
    private class Sorted(val built: Built, val sort: TrackSort, val order: List<Int>?)

    /** Rows are built once per track list and sorted once per sort; a filter keystroke only selects. */
    val table: StateFlow<TrackTableUi> = combine(
        tracks.map { list -> Built(list.map { it.track }, list.mapIndexed { i, row -> TrackTables.rowFor(i, row.track, row.entry) }) },
        sort.distinctUntilChanged(),
    ) { built, s -> Sorted(built, s, TrackTables.sortedOrder(built.tracks, s)) }
        .combine(filter) { sorted, f ->
            TrackTableUi(sorted.sort, TrackTables.select(sorted.built.rows, sorted.order, f), sorted.built.tracks.size)
        }
        .flowOn(computeDispatcher)
        .stateIn(scope, SharingStarted.Eagerly, TrackTableUi())

    fun setFilter(value: String) {
        savedStateHandle[filterKey] = value
    }

    fun toggleSort(column: TrackSortColumn) {
        val current = TrackSort(
            savedStateHandle.get<String?>(sortColumnKey)?.let { name -> TrackSortColumn.entries.firstOrNull { it.name == name } },
            savedStateHandle.get<Boolean>(sortAscendingKey) ?: true,
        )
        val next = current.cycle(column)
        savedStateHandle[sortColumnKey] = next.column?.name
        savedStateHandle[sortAscendingKey] = next.ascending
    }
}
