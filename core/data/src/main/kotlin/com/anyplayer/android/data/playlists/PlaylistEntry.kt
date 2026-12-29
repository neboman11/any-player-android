package com.anyplayer.android.data.playlists

import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.Track

/**
 * One track of a STANDARD playlist, recognised again after other edits or a sync moved it. Row ids do not
 * survive a sync, so an entry is known by its song and the second it was added, as exported. [copies] entries
 * can share both; this is the one at index [copy] among them.
 */
data class PlaylistEntry(val song: SongKey, val addedAt: Long, val copy: Int, val copies: Int)

/** One song of a playlist as it is shown; combined playlists have no [entry] of their own to edit. */
data class PlaylistRow(val track: Track, val entry: PlaylistEntry? = null)

/** The entries of a playlist with these songs and times. */
internal fun playlistEntries(rows: List<Pair<SongKey, Long>>): List<PlaylistEntry> {
    val copies = rows.groupingBy { it }.eachCount()
    val seen = HashMap<Pair<SongKey, Long>, Int>()
    return rows.map { row ->
        val copy = seen[row] ?: 0
        seen[row] = copy + 1
        PlaylistEntry(row.first, row.second, copy, copies.getValue(row))
    }
}

/** Where [entry] is now; null when it is gone, or when one of several equal entries is and nobody can tell which. */
internal fun findEntry(rows: List<Pair<SongKey, Long>>, entry: PlaylistEntry): Int? {
    val row = entry.song to entry.addedAt
    val same = rows.indices.filter { rows[it] == row }
    return if (same.size < entry.copies) null else same.getOrNull(entry.copy)
}
