package com.anyplayer.android.data.playlists

import com.anyplayer.android.core.model.SongKey

/**
 * One track of a STANDARD playlist, recognised again after other edits or a sync moved it. Row ids do not
 * survive a sync, so an entry is known by its song and the second it was added, as exported. [copies] entries
 * can share both; this is the one at index [copy] among them.
 */
data class PlaylistEntry(val song: SongKey, val addedAt: Long, val copy: Int, val copies: Int)

/** The entry at [index] of a playlist with these songs and times; null when there is none. */
internal fun playlistEntry(rows: List<Pair<SongKey, Long>>, index: Int): PlaylistEntry? {
    val row = rows.getOrNull(index) ?: return null
    val same = rows.indices.filter { rows[it] == row }
    return PlaylistEntry(row.first, row.second, same.indexOf(index), same.size)
}

/** Where [entry] is now; null when it is gone, or when one of several equal entries is and nobody can tell which. */
internal fun findEntry(rows: List<Pair<SongKey, Long>>, entry: PlaylistEntry): Int? {
    val row = entry.song to entry.addedAt
    val same = rows.indices.filter { rows[it] == row }
    return if (same.size < entry.copies) null else same.getOrNull(entry.copy)
}
