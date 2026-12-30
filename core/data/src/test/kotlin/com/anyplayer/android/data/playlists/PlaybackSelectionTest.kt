package com.anyplayer.android.data.playlists

import com.anyplayer.android.core.model.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackSelectionTest {
    private fun song(id: String) = Track(id, id, "Artist", source = SourceType.PLEX)
    private val a = song("a")
    private val b = song("b")
    private val x = song("x")
    private val pair = listOf(SongLink(a.songKey(), b.songKey()))

    @Test fun arrangesPairAndMapsTappedFollower() {
        val result = playbackSelection(listOf(b, x, a), false, pair, 0)
        assertEquals(listOf("x", "a", "b"), result.tracks.map { it.id })
        assertEquals(setOf(1), result.links)
        assertEquals(2, result.startIndex)
    }

    @Test fun nullIndexStartsAtZero() {
        assertEquals(0, playbackSelection(listOf(b, x, a), false, pair, null).startIndex)
    }

    @Test fun distinctRemovesDuplicatesBeforePairing() {
        val result = playbackSelection(listOf(b, x, a, a), true, pair, 3)
        assertEquals(listOf("x", "a", "b"), result.tracks.map { it.id })
        assertEquals(setOf(1), result.links)
        assertEquals(1, result.startIndex)
    }

    @Test fun noLinksPreservesExistingSelection() {
        val tracks = listOf(b, x, a)
        assertEquals(PlaybackSelection(tracks, 1), playbackSelection(tracks, false, emptyList(), 1))
        assertEquals(PlaybackSelection(tracks, 0), playbackSelection(tracks, false, emptyList(), 99))
    }

    @Test fun withoutLinksTheTracksAreNeitherReadNorCopied() {
        val tracks = object : AbstractList<Track>() {
            var reads = 0
            override val size = 5_000
            override fun get(index: Int): Track { reads++; return song("$index") }
        }
        val result = playbackSelection(tracks, false, emptyList(), 4_000)
        assertSame(tracks, result.tracks)
        assertEquals(4_000, result.startIndex)
        assertTrue("${tracks.reads} reads", tracks.reads <= 1)
    }
}
