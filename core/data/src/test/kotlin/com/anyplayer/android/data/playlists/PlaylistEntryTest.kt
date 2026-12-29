package com.anyplayer.android.data.playlists

import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.SourceType
import org.junit.Assert.*
import org.junit.Test

class PlaylistEntryTest {
    /** [id] is the row's id in the database. */
    private fun row(song: String, addedAt: Long = 1, id: String = "$song$addedAt") = EntryRow(id, SongKey(SourceType.PLEX, song), addedAt)
    private fun playlistEntry(rows: List<EntryRow>, index: Int) = playlistEntries(rows).getOrNull(index)
    /** A sync writes other row ids. */
    private fun List<EntryRow>.synced() = mapIndexed { i, row -> row.copy(id = "synced$i") }

    @Test fun chosenEntryIsFoundWhereverItMoves() {
        val chosen = playlistEntry(listOf(row("a"), row("b"), row("c")), 1)!!
        for (rows in listOf(listOf(row("b"), row("c")) to 0, listOf(row("x"), row("a"), row("c"), row("b")) to 3)) {
            assertEquals(rows.second, findEntry(rows.first, chosen))
            assertEquals(rows.second, findEntry(rows.first.synced(), chosen))
        }
        assertNull(findEntry(listOf(row("a"), row("c")), chosen))
        assertNull(playlistEntry(listOf(row("a")), 1))
    }
    @Test fun copiesAddedAtDifferentTimesAreToldApart() {
        val rows = listOf(row("a", 1), row("b"), row("a", 2))
        val second = playlistEntry(rows, 2)!!
        assertEquals(0, findEntry(listOf(row("a", 2), row("a", 1)).synced(), second))
        assertNull("the other copy must stay", findEntry(listOf(row("a", 1), row("b")).synced(), second))
        assertNull("an id that now names the other copy", findEntry(listOf(row("a", 1, id = "a2"), row("b")), second))
    }
    @Test fun equalCopiesAreKnownByTheirRowAndNeverGuessed() {
        val rows = listOf(row("a", id = "1"), row("b"), row("a", id = "2"))
        val entries = listOf(0, 2).map { playlistEntry(rows, it)!! }
        fun found(now: List<EntryRow>) = entries.map { findEntry(now, it) }
        assertEquals("reordered on this device", listOf(3, 1), found(listOf(row("x"), rows[2], rows[1], rows[0])))
        assertEquals("one was removed", listOf(null, 0), found(listOf(rows[2], rows[1])))
        assertEquals("after a sync nothing tells which is which", listOf(null, null), found(rows.synced()))
        assertEquals("also when only one is left", listOf(null, null), found(listOf(row("a")).synced()))
        val single = playlistEntry(listOf(row("a", id = "1")), 0)!!
        assertNull("an equal one was added elsewhere", findEntry(rows.synced(), single))
    }
}
