package com.anyplayer.android.ui.playlists

import androidx.compose.runtime.Immutable
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.SongLink
import com.anyplayer.android.core.model.SongLinks
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.songKey

/** Pair marks and actions of a playlist's rows, by original index. */
@Immutable
data class PairsUi(
    val notes: Map<Int, List<String>> = emptyMap(),
    /** Songs that can be given a follower. */
    val canLink: Set<Int> = emptySet(),
    val linked: Set<Int> = emptySet(),
)

/** A song that can play right after another one. */
@Immutable
data class PairChoice(val song: SongKey, val title: String, val subtitle: String, val shortGap: Boolean)

object PairsUiBuilder {
    fun build(tracks: List<Track>, links: List<SongLink>): PairsUi {
        val next = SongLinks.occurrences(tracks, links)
        val previous = HashMap<Int, Int>(next.size)
        next.forEach { (first, second) -> previous[second] = first }
        val linked = next.keys + previous.keys
        val blocks = blocks(tracks, links)
        val lastSongs = if (blocks.size < 2) emptySet() else blocks.mapTo(HashSet()) { it.last().songKey() }
        return PairsUi(
            notes = linked.associateWith { index ->
                listOfNotNull(
                    previous[index]?.let { "after: ${tracks[it].title}" },
                    next[index]?.let { "then: ${tracks[it].title}" },
                )
            },
            canLink = tracks.indices.filterTo(HashSet()) { tracks[it].songKey() in lastSongs },
            linked = linked,
        )
    }

    /** Songs that can follow [first], in playlist order; empty if it already has a follower or is not in [tracks]. */
    fun choices(tracks: List<Track>, links: List<SongLink>, first: SongKey): List<PairChoice> {
        val blocks = blocks(tracks, links)
        val own = blocks.firstOrNull { it.last().songKey() == first } ?: return emptyList()
        return blocks.filter { it !== own }.map { block ->
            val song = block.first()
            PairChoice(
                song = song.songKey(),
                title = song.title,
                subtitle = song.artist.ifBlank { "—" },
                shortGap = (first.source == SourceType.SPOTIFY) != (song.source == SourceType.SPOTIFY),
            )
        }
    }

    /** Each song once, grouped into blocks. A new pair always joins the end of one block to the start of another. */
    private fun blocks(tracks: List<Track>, links: List<SongLink>): List<List<Track>> {
        val songs = tracks.distinctBy { it.songKey() }
        val arranged = SongLinks.arrange(songs, links)
        val blocks = ArrayList<MutableList<Track>>()
        arranged.order.forEachIndexed { position, index ->
            if (position - 1 !in arranged.links) blocks += ArrayList<Track>(1)
            blocks.last() += songs[index]
        }
        return blocks
    }
}
