package com.anyplayer.android.data.playlists

import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.Track

/**
 * One track of a STANDARD playlist, recognised again after other edits or a sync moved it. A sync can replace the
 * [rowId], so an entry is also known by its song and the second it was added, as exported. [copies] entries share
 * both; those get new row ids with every import.
 */
data class PlaylistEntry(val song: SongKey, val addedAt: Long, val rowId: String, val copies: Int)

/** What [PlaylistEntry] is made of. */
internal data class EntryRow(val id: String, val song: SongKey, val addedAt: Long)

/** One song of a playlist as it is shown; combined playlists have no [entry] of their own to edit. */
data class PlaylistRow(val track: Track, val entry: PlaylistEntry? = null)

/** The entries of a playlist with these [rows]. */
internal fun playlistEntries(rows: List<EntryRow>): List<PlaylistEntry> {
    val copies = rows.groupingBy { it.song to it.addedAt }.eachCount()
    return rows.map { PlaylistEntry(it.song, it.addedAt, it.id, copies.getValue(it.song to it.addedAt)) }
}

/** Where [entry] is now; null when it is gone, or when it is one of several equal entries and nobody can tell which. */
internal fun findEntry(rows: List<EntryRow>, entry: PlaylistEntry): Int? {
    val same = rows.indices.filter { rows[it].song == entry.song && rows[it].addedAt == entry.addedAt }
    return same.firstOrNull { rows[it].id == entry.rowId } ?: same.singleOrNull()?.takeIf { entry.copies == 1 }
}
