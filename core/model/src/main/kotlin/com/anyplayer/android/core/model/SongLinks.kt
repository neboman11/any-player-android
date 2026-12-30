package com.anyplayer.android.core.model

import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
data class SongKey(val source: SourceType, val id: String)

private fun SongKey.canonical(): SongKey =
    if (source == SourceType.SPOTIFY) copy(id = normalizeSpotifyTrackId(id)) else this

fun Track.songKey(): SongKey = SongKey(source, id).canonical()

@Serializable
data class SongLink(val first: SongKey, val second: SongKey)

private fun SongLink.canonical(): SongLink = SongLink(first.canonical(), second.canonical())

data class CheckedLinks(val kept: List<SongLink>, val rejected: List<SongLink>)

/** [order]: indices into the input tracks. [links]: positions in [order] linked to the next position. */
data class ArrangedTracks(val order: List<Int>, val links: Set<Int>)

object SongLinks {
    val ORDER: Comparator<SongLink> = compareBy(
        { it.first.source.name.lowercase(Locale.ROOT) }, { it.first.id },
        { it.second.source.name.lowercase(Locale.ROOT) }, { it.second.id },
    )

    private class Validator {
        private val outgoing = HashSet<SongKey>()
        private val incoming = HashSet<SongKey>()
        private val startByEnd = HashMap<SongKey, SongKey>()
        private val endByStart = HashMap<SongKey, SongKey>()
        private val accepted = HashSet<SongLink>()

        fun accept(link: SongLink): Boolean {
            if (link in accepted) return true
            if (link.first == link.second || link.first in outgoing || link.second in incoming) return false
            val start = startByEnd[link.first] ?: link.first
            if (start == link.second) return false
            val end = endByStart[link.second] ?: link.second
            startByEnd.remove(link.first)
            endByStart.remove(link.second)
            startByEnd[end] = start
            endByStart[start] = end
            outgoing.add(link.first)
            incoming.add(link.second)
            accepted.add(link)
            return true
        }
    }

    fun check(links: List<SongLink>): CheckedLinks {
        val validator = Validator()
        val kept = mutableListOf<SongLink>()
        val rejected = mutableListOf<SongLink>()
        for (link in links.map { it.canonical() }.distinct().sortedWith(ORDER)) {
            if (validator.accept(link)) kept.add(link) else rejected.add(link)
        }
        return CheckedLinks(kept, rejected)
    }

    /** Adds only missing links that do not displace any stored link. */
    fun compatibleMissing(existing: List<SongLink>, candidates: List<SongLink>): List<SongLink> {
        val known = existing.mapTo(HashSet()) { it.canonical() }
        val validator = Validator()
        known.forEach { validator.accept(it) }
        return candidates.map { it.canonical() }.distinct().sortedWith(ORDER)
            .filter { it !in known && validator.accept(it) }
    }

    fun active(links: List<SongLink>, tracks: List<Track>): List<SongLink> {
        val keys = tracks.mapTo(HashSet()) { it.songKey() }
        return links.map { it.canonical() }.filter { it.first in keys && it.second in keys }.distinct()
    }

    fun occurrences(tracks: List<Track>, links: List<SongLink>): Map<Int, Int> {
        val indices = HashMap<SongKey, MutableList<Int>>()
        tracks.forEachIndexed { index, track -> indices.getOrPut(track.songKey()) { mutableListOf() }.add(index) }
        val result = HashMap<Int, Int>()
        val activeLinks = links.map { it.canonical() }.filter { it.first in indices && it.second in indices }
        for (link in check(activeLinks).kept) {
            val first = indices[link.first] ?: continue
            val second = indices[link.second] ?: continue
            for (i in 0 until minOf(first.size, second.size)) result[first[i]] = second[i]
        }
        return result
    }

    fun arrange(tracks: List<Track>, links: List<SongLink>): ArrangedTracks {
        val next = occurrences(tracks, links)
        val followers = next.values.toHashSet()
        val order = ArrayList<Int>(tracks.size)
        val linked = mutableSetOf<Int>()
        for (index in tracks.indices) {
            if (index in followers) continue
            var current = index
            while (true) {
                order.add(current)
                current = next[current] ?: break
                linked.add(order.lastIndex)
            }
        }
        return ArrangedTracks(order, linked)
    }

    fun forDistinct(all: List<Track>, kept: List<Track>, links: List<SongLink>): List<SongLink> {
        val keptByDedupe = HashMap<String, SongKey>()
        for (track in kept) keptByDedupe.putIfAbsent(Dedupe.key(track.title, track.artist), track.songKey())
        val mapped = HashMap<SongKey, SongKey>()
        for (track in all) {
            val target = keptByDedupe[Dedupe.key(track.title, track.artist)] ?: continue
            mapped.putIfAbsent(track.songKey(), target)
        }
        return check(links.map { it.canonical() }.mapNotNull { link ->
            val first = mapped[link.first] ?: return@mapNotNull null
            val second = mapped[link.second] ?: return@mapNotNull null
            SongLink(first, second)
        }).kept
    }

    fun add(links: List<SongLink>, tracks: List<Track>, link: SongLink): List<SongLink>? {
        val canonicalLinks = links.map { it.canonical() }
        val canonicalLink = link.canonical()
        val visible = active(canonicalLinks, tracks)
        val validator = Validator()
        val kept = mutableSetOf<SongLink>()
        for (existing in visible.distinct().sortedWith(ORDER)) {
            if (validator.accept(existing)) kept.add(existing)
        }
        if (!validator.accept(canonicalLink)) return null
        kept.add(canonicalLink)
        val visibleSet = visible.toHashSet()
        for (ignored in canonicalLinks.asSequence().filterNot { it in visibleSet }.distinct().sortedWith(ORDER)) {
            if (validator.accept(ignored)) kept.add(ignored)
        }
        return kept.sortedWith(ORDER)
    }
}
