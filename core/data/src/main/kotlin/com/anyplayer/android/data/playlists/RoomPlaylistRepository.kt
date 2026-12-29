package com.anyplayer.android.data.playlists

import androidx.room.withTransaction
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.catalog.CatalogRepository
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.db.entity.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

@Singleton
class RoomPlaylistRepository @Inject constructor(
    private val db: AppDatabase,
    private val catalog: CatalogRepository,
) : PlaylistRepository, PlaylistSourceEditor {
    private val dao = db.customPlaylistDao()
    private val cache = db.unionCacheDao()
    // Per-playlist serialization of database writes only; provider fetches never run under a lock.
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val fetches = Semaphore(4)
    private suspend fun <T> locked(id: String, block: suspend () -> T): T = locks.getOrPut(id) { Mutex() }.withLock { block() }

    // Room re-queries on any write to an observed table; drop identical playlist rows before mapping.
    override val customPlaylists = dao.observeAll().distinctUntilChanged().map { rows -> rows.map { it.toModel() } }
    override fun observePlaylist(id: String) = dao.observe(id).distinctUntilChanged().map { it?.toModel() }
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeTracks(id: String): Flow<List<Track>> = dao.observe(id).map { it?.playlistType }.distinctUntilChanged().flatMapLatest { type ->
        when (type) {
            PlaylistType.STANDARD -> dao.observeTracks(id).distinctUntilChanged().map { rows -> rows.map { it.toTrack() } }
            PlaylistType.UNION -> observeUnionTracks(id)
            null -> flowOf(emptyList())
        }
    }.flowOn(Dispatchers.Default)
    override fun observeUnionSources(id: String) = dao.observeSources(id).map { rows -> rows.map { it.toModel() } }
    override fun observeLinks(id: String) = dao.observeLinks(id).map { rows -> rows.map { it.toModel() }.sortedWith(SongLinks.ORDER) }

    override suspend fun linkSongs(playlistId: String, first: SongKey, second: SongKey): Boolean = locked(playlistId) {
        db.withTransaction {
            val playlist = dao.get(playlistId) ?: return@withTransaction false
            val tracks = if (playlist.playlistType == PlaylistType.UNION) {
                cache.tracks("u:$playlistId").map { AppJson.decodeFromString<Track>(it.trackJson) }
            } else dao.tracks(playlistId).map { it.toTrack() }
            val keys = tracks.mapTo(HashSet()) { it.songKey() }
            val candidate = SongLink(first.normalized(), second.normalized())
            if (candidate.first !in keys || candidate.second !in keys) return@withTransaction false
            val updated = SongLinks.add(dao.links(playlistId).map { it.toModel() }, tracks, candidate)
                ?: return@withTransaction false
            dao.replaceLinks(playlistId, updated.map { it.toEntity(playlistId) })
            dao.touch(playlistId, Instant.now().toString())
            true
        }
    }

    override suspend fun unlinkSong(playlistId: String, song: SongKey) = locked(playlistId) {
        db.withTransaction {
            val key = song.normalized()
            if (dao.deleteLinksForSong(playlistId, key.source, key.id) > 0) {
                dao.touch(playlistId, Instant.now().toString())
            }
        }
    }

    private fun SongKey.normalized() =
        if (source == SourceType.SPOTIFY) copy(id = normalizeSpotifyTrackId(id)) else this

    private fun observeUnionTracks(id: String): Flow<List<Track>> = flow {
        // Room invalidates the shared table on unrelated writes. Keep only a digest of
        // the ordered JSON so unchanged emissions neither reparse nor retain the rows.
        val digest = MessageDigest.getInstance("SHA-256")
        var previous: ByteArray? = null
        cache.observe("u:$id").collect { rows ->
            for (row in rows) {
                digest.update(row.trackJson.toByteArray())
                digest.update(0) // Literal NUL cannot occur in the encoded JSON.
            }
            val current = digest.digest()
            if (previous?.contentEquals(current) != true) {
                previous = current
                emit(rows.map { AppJson.decodeFromString<Track>(it.trackJson) })
            }
        }
    }

    override suspend fun create(name: String, type: PlaylistType): CustomPlaylist {
        val now = Instant.now().toString()
        val playlist = CustomPlaylist(UUID.randomUUID().toString(), name.ifBlank { "Untitled Playlist" }, createdAt = now, updatedAt = now, trackCount = 0, playlistType = type)
        dao.upsert(playlist.toEntity())
        return playlist
    }
    override suspend fun rename(id: String, name: String) = locked(id) {
        dao.rename(id, name.takeUnless { it.isBlank() }.orEmpty(), Instant.now().toString())
    }
    override suspend fun delete(id: String) = locked(id) { dao.delete(id) }
    override suspend fun setDistinct(id: String, distinct: Boolean) = locked(id) { dao.setDistinct(id, distinct, Instant.now().toString()) }
    override suspend fun addTrack(playlistId: String, track: Track) = locked(playlistId) {
        val now = Instant.now().toString()
        dao.append(PlaylistTrackEntity(UUID.randomUUID().toString(), playlistId, track.source, track.id, 0, now, track.title, track.artist, track.album, track.durationMs, track.imageUrl, track.url), now)
    }
    override suspend fun entryAt(playlistId: String, index: Int, song: SongKey): PlaylistEntry? =
        playlistEntry(dao.tracks(playlistId).identities(), index)?.takeIf { it.song == song.normalized() }
    override fun observeHasEntry(playlistId: String, entry: PlaylistEntry): Flow<Boolean> =
        dao.observeTracks(playlistId).map { findEntry(it.identities(), entry) != null }.distinctUntilChanged().flowOn(Dispatchers.Default)
    override suspend fun removeEntry(playlistId: String, entry: PlaylistEntry): Boolean = locked(playlistId) {
        db.withTransaction {
            val index = findEntry(dao.tracks(playlistId).identities(), entry) ?: return@withTransaction false
            dao.removeAt(playlistId, index, Instant.now().toString())
            true
        }
    }
    /** Imported files are not checked for readable times; entries without one still count as copies. */
    private fun List<PlaylistTrackEntity>.identities() = map { row ->
        row.toTrack().songKey() to runCatching { Instant.parse(row.addedAt).epochSecond }.getOrDefault(0)
    }
    override suspend fun reorderTracks(playlistId: String, orderedTrackIds: List<String>) = locked(playlistId) { dao.reorder(playlistId, orderedTrackIds, Instant.now().toString()) }

    override suspend fun replaceUnionSources(unionId: String, sources: List<Pair<SourceType, String>>) = editSources(unionId) {
        val now = Instant.now().toString()
        sources.mapIndexed { position, (source, id) -> UnionPlaylistSourceEntity(UUID.randomUUID().toString(), unionId, source, normalizePlaylistId(source, id), position, now) }
    }

    override suspend fun addUnionSource(unionId: String, source: SourceType, sourcePlaylistId: String) = editSources(unionId) { rows ->
        rows + UnionPlaylistSourceEntity(UUID.randomUUID().toString(), unionId, source, normalizePlaylistId(source, sourcePlaylistId),
            dao.nextSourcePosition(unionId), Instant.now().toString())
    }

    override suspend fun removeUnionSource(unionId: String, sourceId: String) = editSources(unionId) { rows ->
        rows.filterNot { it.id == sourceId }.mapIndexed { index, row -> row.copy(position = index) }
    }

    override suspend fun reorderUnionSources(unionId: String, orderedSourceIds: List<String>) = editSources(unionId) { rows ->
        val byId = rows.associateBy { it.id }
        val requested = orderedSourceIds.distinct().mapNotNull(byId::get)
        val requestedIds = requested.mapTo(HashSet()) { it.id }
        (requested + rows.filter { it.id !in requestedIds }).mapIndexed { index, row -> row.copy(position = index) }
    }

    /**
     * Legacy order: the source edit is committed first (dropping the stale `u:` cache and bumping
     * updatedAt), then the union is re-materialized without holding any lock. Cancelling the caller
     * mid-fetch therefore never loses the edit; the next Open/Play materializes it.
     */
    private suspend fun editSources(id: String, edit: suspend (List<UnionPlaylistSourceEntity>) -> List<UnionPlaylistSourceEntity>) {
        withContext(Dispatchers.IO) {
            val saved = locked(id) {
                db.withTransaction {
                    if (dao.get(id)?.playlistType != PlaylistType.UNION) return@withTransaction false
                    dao.replaceSources(id, edit(dao.sources(id)))
                    dao.touch(id, Instant.now().toString())
                    true
                }
            }
            if (saved) materializeUnion(id)
        }
    }

    override suspend fun materializeUnion(unionId: String, forceRefresh: Boolean, onProgress: (String) -> Unit): List<Track> =
        withContext(Dispatchers.IO) { materializeCurrentSources(unionId, forceRefresh, onProgress) }

    private suspend fun materializeCurrentSources(unionId: String, forceRefresh: Boolean, onProgress: (String) -> Unit): List<Track> {
        var force = forceRefresh
        while (true) {
            if (dao.get(unionId)?.playlistType != PlaylistType.UNION) return emptyList()
            val sources = dao.sources(unionId)
            val tracks = fetchSources(sources, force, 1, onProgress)
            onProgress("Finalizing...")
            // Save only if no source edit landed while providers were being fetched; otherwise the
            // result belongs to an older source list and is fetched again for the current one.
            val saved = locked(unionId) {
                db.withTransaction {
                    if (dao.get(unionId)?.playlistType != PlaylistType.UNION || dao.sources(unionId) != sources) return@withTransaction false
                    cache.replace(CachedTrackOwnerEntity("u:$unionId", System.currentTimeMillis(), tracks.size),
                        tracks.mapIndexed { index, track -> CachedTrackEntity("u:$unionId", index, AppJson.encodeToString(track)) })
                    dao.materialized(unionId, tracks.size)
                    true
                }
            }
            if (saved) return tracks
            force = false
        }
    }

    private suspend fun fetchSources(rows: List<UnionPlaylistSourceEntity>, force: Boolean, nesting: Int, progress: (String) -> Unit): List<Track> = coroutineScope {
        rows.mapIndexed { index, source -> async {
            val label = when (source.sourceType) {
                SourceType.CUSTOM -> "custom playlist"
                SourceType.SPOTIFY -> "Spotify"
                SourceType.JELLYFIN -> "Jellyfin"
                SourceType.PLEX -> "Plex"
                SourceType.ALL -> "all"
            }
            progress("Processing source ${index + 1}/${rows.size} from $label...")
            try {
                when (source.sourceType) {
                    SourceType.CUSTOM -> {
                        if (nesting > 0 && dao.get(source.sourcePlaylistId)?.playlistType == PlaylistType.UNION)
                            fetchSources(dao.sources(source.sourcePlaylistId), force, nesting - 1) {}
                        else dao.tracks(source.sourcePlaylistId).map { it.toTrack() }
                    }
                    SourceType.ALL -> emptyList()
                    else -> fetches.withPermit { catalog.tracks(source.sourceType, normalizePlaylistId(source.sourceType, source.sourcePlaylistId), force) }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { emptyList() }
        } }.awaitAll().flatten().distinctBy { it.source to it.id }.map { it.copy(enriched = it.enriched ?: true) }
    }

    override suspend fun playbackSelection(id: String, fromIndex: Int?): PlaybackSelection = withContext(Dispatchers.Default) {
        val initial = dao.get(id) ?: return@withContext PlaybackSelection(emptyList(), 0)
        // Union source edits can clear the cache after refresh; keep the materialized tracks.
        val unionTracks = if (initial.playlistType == PlaylistType.UNION) materializeUnion(id) else null
        db.withTransaction {
            val playlist = dao.get(id) ?: return@withTransaction PlaybackSelection(emptyList(), 0)
            val tracks = unionTracks ?: dao.tracks(id).map { it.toTrack() }
            playbackSelection(tracks, playlist.isDistinct, dao.links(id).map { it.toModel() }, fromIndex)
        }
    }
}
