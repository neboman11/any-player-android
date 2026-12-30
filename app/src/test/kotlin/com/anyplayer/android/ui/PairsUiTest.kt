package com.anyplayer.android.ui

import com.anyplayer.android.core.model.*
import com.anyplayer.android.ui.playlists.PairsUi
import com.anyplayer.android.ui.playlists.PairsUiBuilder
import org.junit.Assert.*
import org.junit.Test

class PairsUiTest {
    private fun song(id: String, source: SourceType = SourceType.PLEX) = Track(id, id.uppercase(), "$id artist", source = source)
    private fun link(first: Track, second: Track) = SongLink(first.songKey(), second.songKey())
    private fun titles(tracks: List<Track>, links: List<SongLink>, first: Track) =
        PairsUiBuilder.choices(tracks, links, first.songKey()).map { it.title }

    private val a = song("a")
    private val b = song("b")
    private val c = song("c")
    private val d = song("d")

    @Test fun notesForChain() {
        val ui = PairsUiBuilder.build(listOf(c, a, d, b), listOf(link(a, b), link(b, c)))
        assertEquals(
            mapOf(1 to listOf("then: B"), 3 to listOf("after: A", "then: C"), 0 to listOf("after: B")),
            ui.notes,
        )
        assertEquals(setOf(0, 1, 3), ui.linked)
        assertEquals("only songs without a follower", setOf(0, 2), ui.canLink)
    }

    @Test fun unpairedPlaylistHasNoMarks() {
        assertEquals(PairsUi(canLink = setOf(0, 1)), PairsUiBuilder.build(listOf(a, b), emptyList()))
    }

    @Test fun notesFollowNthCopy() {
        // A B A B A: the third A has no partner, plays alone and has no mark.
        val ui = PairsUiBuilder.build(listOf(a, b, a, b, a, c), listOf(link(a, b)))
        assertEquals(
            mapOf(0 to listOf("then: B"), 1 to listOf("after: A"), 2 to listOf("then: B"), 3 to listOf("after: A")),
            ui.notes,
        )
        assertEquals(setOf(0, 1, 2, 3), ui.linked)
        assertEquals("the leftover A already has a follower in this playlist", setOf(1, 3, 5), ui.canLink)
    }

    @Test fun hiddenLinkShowsNoNoteAndCanBeReplaced() {
        val hidden = listOf(link(a, d), link(d, b))
        val ui = PairsUiBuilder.build(listOf(a, b, c), hidden)
        assertEquals(emptyMap<Int, List<String>>(), ui.notes)
        assertEquals(emptySet<Int>(), ui.linked)
        assertEquals(setOf(0, 1, 2), ui.canLink)
        assertEquals(listOf("B", "C"), titles(listOf(a, b, c), hidden, a))
        assertEquals("a loop through a missing song does not count", listOf("A", "C"), titles(listOf(a, b, c), hidden, b))
    }

    @Test fun choicesExcludeSelfFollowersAndLoops() {
        val tracks = listOf(d, a, b, c, d, song("e"), a)
        val links = listOf(link(a, b), link(b, c))
        assertEquals("C may not lead back to A", listOf("D", "E"), titles(tracks, links, c))
        assertEquals("B and C follow already; copies appear once", listOf("A", "E"), titles(tracks, links, d))
        assertEquals("A already has a follower", emptyList<String>(), titles(tracks, links, a))
        assertEquals("not in the playlist", emptyList<String>(), titles(tracks, links, song("gone")))
    }

    /** The picker must offer exactly what the shared link rules accept. */
    @Test fun choicesAndCanLinkMatchTheLinkRules() {
        val tracks = listOf(a, b, c, d, a, song("e"), c)
        val songs = tracks.distinctBy { it.songKey() }
        for (links in listOf(emptyList(), listOf(link(a, b)), listOf(link(d, a), link(a, c)), listOf(link(a, b), link(b, c), link(c, d)))) {
            val canLink = PairsUiBuilder.build(tracks, links).canLink
            tracks.forEachIndexed { index, first ->
                val accepted = if (links.any { it.first == first.songKey() }) emptyList() else {
                    songs.map { it.songKey() }.filter { SongLinks.add(links, tracks, SongLink(first.songKey(), it)) != null }
                }
                assertEquals("$links after ${first.id}", accepted, PairsUiBuilder.choices(tracks, links, first.songKey()).map { it.song })
                assertEquals("$links canLink ${first.id}", accepted.isNotEmpty(), index in canLink)
            }
        }
    }

    @Test fun nothingToPairWithoutASecondSong() {
        assertEquals(PairsUi(), PairsUiBuilder.build(listOf(a, a), emptyList()))
        assertEquals("one closed chain leaves no choice", emptySet<Int>(), PairsUiBuilder.build(listOf(a, b), listOf(link(a, b))).canLink)
    }

    @Test fun shortGapOnlyBetweenSpotifyAndOthers() {
        val spotify = song("s", SourceType.SPOTIFY)
        val spotifyUri = song("spotify:track:t", SourceType.SPOTIFY)
        val jellyfin = song("j", SourceType.JELLYFIN)
        val tracks = listOf(a, spotify, spotifyUri, jellyfin)
        fun gaps(first: Track) = PairsUiBuilder.choices(tracks, emptyList(), first.songKey()).associate { it.song.id to it.shortGap }
        assertEquals(mapOf("a" to true, "t" to false, "j" to true), gaps(spotify))
        assertEquals(mapOf("s" to true, "t" to true, "j" to false), gaps(a))
    }
}
