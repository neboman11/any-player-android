package com.anyplayer.android.data.playlists

import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.SourceType
import org.junit.Assert.*
import org.junit.Test

class PlaylistEntryTest {
    private fun playlistEntry(rows: List<Pair<SongKey, Long>>, index: Int) = playlistEntries(rows).getOrNull(index)
    private fun row(id: String, addedAt: Long = 1) = SongKey(SourceType.PLEX, id) to addedAt

    @Test fun chosenEntryIsFoundWhereverItMoves() {
        val chosen = playlistEntry(listOf(row("a"), row("b"), row("c")), 1)!!
        assertEquals(0, findEntry(listOf(row("b"), row("c")), chosen))
        assertEquals(3, findEntry(listOf(row("x"), row("a"), row("c"), row("b")), chosen))
        assertNull(findEntry(listOf(row("a"), row("c")), chosen))
        assertNull(playlistEntry(listOf(row("a")), 1))
    }
    @Test fun copiesAddedAtDifferentTimesAreToldApart() {
        val rows = listOf(row("a", 1), row("b"), row("a", 2))
        val second = playlistEntry(rows, 2)!!
        assertEquals(0, findEntry(listOf(row("a", 2), row("a", 1)), second))
        assertNull("the other copy must stay", findEntry(listOf(row("a", 1), row("b")), second))
    }
    @Test fun equalCopiesAreCountedAndNotGuessed() {
        val rows = listOf(row("a"), row("b"), row("a"))
        val (first, second) = listOf(0, 2).map { playlistEntry(rows, it)!! }
        val moved = listOf(row("x"), row("a"), row("a"))
        assertEquals(listOf(1, 2), listOf(first, second).map { findEntry(moved, it) })
        assertEquals("one of them is gone, and nothing tells which", listOf(null, null), listOf(first, second).map { findEntry(listOf(row("a")), it) })
    }
}
