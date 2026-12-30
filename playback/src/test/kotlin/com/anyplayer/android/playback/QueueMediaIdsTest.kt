package com.anyplayer.android.playback

import com.anyplayer.android.core.model.*
import com.anyplayer.android.playback.session.ItemSeek
import com.anyplayer.android.playback.session.QueueMediaIds
import com.anyplayer.android.playback.session.itemSeek
import com.anyplayer.android.playback.session.positionFor
import com.anyplayer.android.playback.session.withWholeBlocks
import org.junit.Assert.*
import org.junit.Test

class QueueMediaIdsTest {
    private val spotify = "4uLU6hMCjMI75M1A2tKUQC"
    private fun track(id: String) = Track(id, id, "Artist", source = SourceType.SPOTIFY)
    private val queue = QueueState(
        entries = listOf(QueueEntry(7, track("7")), QueueEntry(8, track("spotify:track:$spotify")), QueueEntry(9, track(spotify))),
        order = listOf(0, 1, 2), cursor = 0,
    )

    @Test fun `uids win, then the first entry whose track id matches across Spotify formats`() {
        val ids = QueueMediaIds(queue)
        assertEquals(9L, ids.resolve("9")?.uid)
        assertEquals(7L, ids.resolve("7")?.uid)
        assertEquals(8L, ids.resolve(spotify)?.uid)
        assertEquals(8L, ids.resolve("spotify:track:$spotify")?.uid)
    }

    @Test fun `non-canonical numbers are track ids, not uids`() {
        val ids = QueueMediaIds(queue)
        assertNull(ids.resolve("007"))
        assertNull(ids.resolve("+9"))
        assertNull(ids.resolve("missing"))
    }

    /** Songs named by [names], with uids from 1; a song in [linked] is paired with the next one. */
    private fun pairs(names: String, linked: String, order: List<Int> = names.indices.toList(), cursor: Int = 0) = QueueState(
        entries = names.mapIndexed { i, name -> QueueEntry(i + 1L, track("$name"), name in linked) },
        order = order, cursor = cursor, shuffle = order != names.indices.toList(),
    )
    private fun QueueState.select(names: String, startIndex: Int = 0) =
        withWholeBlocks(names.map { name -> entries.first { it.track.id == "$name" } }, startIndex)
    private fun names(entries: List<QueueEntry>) = entries.joinToString("") { it.track.id }

    @Test fun `tapping the second song of a pair selects the whole pair from its first song`() {
        val selection = pairs("xaby", linked = "a").select("b")
        assertEquals("ab", names(selection.entries))
        assertEquals(0, selection.startIndex)
        assertEquals(setOf(0), selection.links)
    }

    @Test fun `tapping an unpaired song selects only that song`() {
        val selection = pairs("xaby", linked = "a").select("y")
        assertEquals("y", names(selection.entries))
        assertEquals(0, selection.startIndex)
        assertEquals(emptySet<Int>(), selection.links)
    }

    @Test fun `several matches add each block once and start at the selected song's block`() {
        val queue = pairs("xabcyde", linked = "abd")
        val selection = queue.select("ycbe", startIndex = 3)
        assertEquals("yabcde", names(selection.entries))
        assertEquals(4, selection.startIndex)
        assertEquals(setOf(1, 2, 4), selection.links)
        assertEquals(1, queue.select("ycbe", startIndex = 2).startIndex)
    }

    @Test fun `blocks are found by play order in a shuffled queue`() {
        // Plays y, a, b, x.
        val selection = pairs("xaby", linked = "a", order = listOf(3, 1, 2, 0)).select("xb", startIndex = 1)
        assertEquals("xab", names(selection.entries))
        assertEquals(1, selection.startIndex)
        assertEquals(setOf(1), selection.links)
    }

    @Test fun `a queue without pairs keeps the matches as they are`() {
        val selection = pairs("xyz", linked = "").select("zxz", startIndex = 9)
        assertEquals("zxz", names(selection.entries))
        assertEquals(2, selection.startIndex)
        assertEquals(emptySet<Int>(), selection.links)
    }

    @Test fun `a start position applies only to the requested song`() {
        val queue = pairs("xaby", linked = "a")
        assertEquals(0L, queue.select("b").positionFor(queue.entries[2], 30_000))
        assertEquals(30_000L, queue.select("a").positionFor(queue.entries[1], 30_000))
        assertEquals(30_000L, queue.select("y").positionFor(queue.entries[3], 30_000))
    }

    @Test fun `seeking the current second song stays in it unless it starts over`() {
        val queue = pairs("xabycd", linked = "ac", cursor = 2)
        assertEquals(ItemSeek.SEEK, queue.itemSeek(3, 30_000, breakActive = false))
        assertEquals(ItemSeek.SEEK, queue.itemSeek(3, 0, breakActive = false))
        assertEquals(ItemSeek.PLAY_ENTRY, queue.itemSeek(3, null, breakActive = false))
    }

    @Test fun `seeking the current first song always seeks`() {
        val queue = pairs("xaby", linked = "a", cursor = 1)
        assertEquals(ItemSeek.SEEK, queue.itemSeek(2, 0, breakActive = false))
        assertEquals(ItemSeek.SEEK, queue.itemSeek(2, 30_000, breakActive = false))
    }

    @Test fun `seeking another song starts its block and keeps the position only for a first song`() {
        val queue = pairs("xabycd", linked = "ac", cursor = 2)
        assertEquals(ItemSeek.PLAY_ENTRY, queue.itemSeek(6, 30_000, breakActive = false))
        assertEquals(ItemSeek.PLAY_ENTRY_THEN_SEEK, queue.itemSeek(5, 30_000, breakActive = false))
        assertEquals(ItemSeek.PLAY_ENTRY_THEN_SEEK, queue.itemSeek(4, 0, breakActive = false))
    }

    @Test fun `during a break the current song counts as another song`() {
        assertEquals(ItemSeek.PLAY_ENTRY, pairs("xaby", linked = "a", cursor = 2).itemSeek(3, 30_000, breakActive = true))
        assertEquals(ItemSeek.PLAY_ENTRY_THEN_SEEK, pairs("xaby", linked = "a", cursor = 0).itemSeek(1, 30_000, breakActive = true))
    }

    @Test fun `block starts follow play order in a shuffled queue`() {
        // Plays a, b, x, y: x follows b here, but starts its own block.
        val queue = pairs("xaby", linked = "a", order = listOf(1, 2, 0, 3))
        assertEquals(ItemSeek.PLAY_ENTRY_THEN_SEEK, queue.itemSeek(1, 5_000, breakActive = false))
        assertEquals(ItemSeek.PLAY_ENTRY, queue.itemSeek(3, 5_000, breakActive = false))
    }
}
