package com.anyplayer.android.data.playlists

import com.anyplayer.android.core.model.CustomPlaylist
import com.anyplayer.android.core.model.PlaylistType
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.SongLink
import com.anyplayer.android.core.model.UnionPlaylistSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Tracks to hand to the playback engine (`setQueue(tracks, startIndex)`). */
data class PlaybackSelection(val tracks: List<Track>, val startIndex: Int, val links: Set<Int> = emptySet())

/**
 * Custom STANDARD/UNION playlists (legacy CustomPlaylistEngine semantics, without any playback
 * dependency). Every mutation is one transaction, serialized per playlist.
 */
interface PlaylistRepository {
    /** Ordered by updatedAt DESC. */
    val customPlaylists: Flow<List<CustomPlaylist>>

    fun observePlaylist(id: String): Flow<CustomPlaylist?>
    /**
     * STANDARD: stored tracks with their entries, so that an action on a shown row can name exactly that one.
     * UNION: cached materialization (empty until materialized).
     */
    fun observeRows(id: String): Flow<List<PlaylistRow>>
    fun observeTracks(id: String): Flow<List<Track>> = observeRows(id).map { rows -> rows.map { it.track } }
    fun observeUnionSources(id: String): Flow<List<UnionPlaylistSource>>
    fun observeLinks(id: String): Flow<List<SongLink>>
    suspend fun linkSongs(playlistId: String, first: SongKey, second: SongKey): Boolean
    suspend fun unlinkSong(playlistId: String, song: SongKey)

    suspend fun create(name: String, type: PlaylistType): CustomPlaylist
    suspend fun rename(id: String, name: String)
    suspend fun delete(id: String)
    suspend fun setDistinct(id: String, distinct: Boolean)

    suspend fun addTrack(playlistId: String, track: Track)
    /** Whether the playlist still has [entry], and it can be told from equal ones. */
    fun observeHasEntry(playlistId: String, entry: PlaylistEntry): Flow<Boolean>
    /** Removes exactly [entry]; false when it is gone or cannot be told from equal ones. */
    suspend fun removeEntry(playlistId: String, entry: PlaylistEntry): Boolean
    suspend fun reorderTracks(playlistId: String, orderedTrackIds: List<String>)

    suspend fun replaceUnionSources(unionId: String, sources: List<Pair<SourceType, String>>)
    /** Materializes a UNION playlist (parallel source fetch, order kept); updates cache + trackCount. */
    suspend fun materializeUnion(unionId: String, forceRefresh: Boolean = false, onProgress: (String) -> Unit = {}): List<Track>

    /** Tracks for "Play" (distinct applied when enabled); UNION materialized once. */
    suspend fun playbackSelection(id: String, fromIndex: Int? = null): PlaybackSelection
}
