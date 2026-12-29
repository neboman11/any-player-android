package com.anyplayer.android.data.playlists

import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.db.entity.*

internal fun CustomPlaylistEntity.toModel() = CustomPlaylist(id, name, description, imageUrl, createdAt, updatedAt, trackCount, playlistType, isDistinct)
internal fun CustomPlaylist.toEntity() = CustomPlaylistEntity(id, name, description, imageUrl, createdAt, updatedAt, trackCount, playlistType, isDistinct)
internal fun PlaylistTrackEntity.toModel() = PlaylistTrack(id, playlistId, trackSource, trackId, position, addedAt, title, artist, album, durationMs, imageUrl, url)
internal fun PlaylistTrack.toEntity() = PlaylistTrackEntity(id, playlistId, trackSource, trackId, position, addedAt, title, artist, album, durationMs, imageUrl, url)
internal fun PlaylistTrackEntity.toTrack() = Track(trackId, title, artist, album, durationMs, trackSource, url, imageUrl, enriched = true)
internal fun UnionPlaylistSourceEntity.toModel() = UnionPlaylistSource(id, unionPlaylistId, sourceType, sourcePlaylistId, position, addedAt)
internal fun UnionPlaylistSource.toEntity() = UnionPlaylistSourceEntity(id, unionPlaylistId, sourceType, sourcePlaylistId, position, addedAt)
internal fun SongLinkEntity.toModel() = SongLink(SongKey(firstSource, firstTrackId), SongKey(secondSource, secondTrackId))
internal fun SongLink.toEntity(playlistId: String) = SongLinkEntity(playlistId, first.source, first.id, second.source, second.id)

internal fun playbackSelection(tracks: List<Track>, distinct: Boolean, links: List<SongLink>, fromIndex: Int?): PlaybackSelection {
    val kept = if (distinct) Dedupe.deduplicateTracks(tracks).tracks else tracks
    val resolvedLinks = if (distinct && links.isNotEmpty()) SongLinks.forDistinct(tracks, kept, links) else links
    val tapped = fromIndex?.let(tracks::getOrNull)
    val keptIndex = if (tapped == null) 0 else if (distinct) {
        val key = Dedupe.key(tapped.title, tapped.artist)
        kept.indexOfFirst { Dedupe.key(it.title, it.artist) == key }.coerceAtLeast(0)
    } else fromIndex
    if (resolvedLinks.isEmpty()) return PlaybackSelection(kept, keptIndex)
    val arranged = SongLinks.arrange(kept, resolvedLinks)
    val start = if (tapped == null) 0 else arranged.order.indexOf(keptIndex).coerceAtLeast(0)
    return PlaybackSelection(arranged.order.map(kept::get), start, arranged.links)
}
