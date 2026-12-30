package com.anyplayer.android.data.transfer

import androidx.room.withTransaction
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.db.entity.ColumnPreferenceEntity
import com.anyplayer.android.data.db.entity.SongLinkEntity
import com.anyplayer.android.data.playlists.*
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal data class PlaylistImportPlan(val data: AnyPlayerStateData, val summary: ImportSummary)

internal fun planPlaylistImport(
    incoming: AnyPlayerStateData,
    existingPlaylists: List<CustomPlaylist>,
    existingTracks: List<PlaylistTrack>,
    existingSources: List<UnionPlaylistSource>,
    policy: MergePolicy,
    suffix: String,
    validateCustomReferences: Boolean = true,
    existingLinks: List<PlaylistSongLink> = emptyList(),
    /** The addresses of the media servers this device is connected to. */
    servers: Collection<String> = emptyList(),
    generatedRowIds: Boolean = false,
): PlaylistImportPlan {
    val existing = existingPlaylists.associateBy { it.id }
    val warnings = mutableListOf<String>()
    val linksById = incoming.playlistLinks.groupBy({ it.playlistId }, { it.toSongLink() })
    val checkedLinks = if (linksById.isEmpty()) emptyMap() else {
        val originalById = incoming.customPlaylists.associateBy { it.id }
        linksById.mapValues { (id, links) ->
            val playlist = requireNotNull(originalById[id]) { "Malformed reference: song pair points to missing playlist $id" }
            val checked = SongLinks.check(links)
            repeat(checked.rejected.size) { warnings += "Skipped invalid song pair in playlist '${playlist.name}'" }
            checked.kept
        }
    }
    val localLinks = if (policy == MergePolicy.MERGE_KEEP_LOCAL) {
        existingLinks.groupBy({ it.playlistId }, { it.toSongLink() })
    } else emptyMap()
    val remap = HashMap<String, String>()
    val fileIds = incoming.customPlaylists.mapTo(HashSet()) { it.id }
    var added = 0
    var updated = 0
    val contents by lazy { PlaylistContents(incoming, checkedLinks) }
    val localContents by lazy { PlaylistContents(AnyPlayerStateData(existingPlaylists, existingTracks, existingSources), localLinks) }
    fun remapped(id: String) = "${id}_${suffix}_${UUID.nameUUIDFromBytes(id.toByteArray(Charsets.UTF_8))}"
    if (policy == MergePolicy.MERGE_KEEP_LOCAL) {
        val conflicts = incoming.customPlaylists.filter { playlist ->
            val local = existing[playlist.id] ?: return@filter false
            local.name != playlist.name || local.updatedAt != playlist.updatedAt ||
                checkedLinks[playlist.id].orEmpty() != localLinks[playlist.id]?.let { SongLinks.check(it).kept }.orEmpty()
        }.associateBy { it.id }
        val nextNumber = HashMap<String, Int>()
        for (id in conflicts.keys) remap[id] = remapped(id)
        // A union must refer to the exact imported source copy, not just any custom playlist.
        // Check dependencies first. Cycles use provisional ids and only move to a higher number on a mismatch.
        val visited = HashSet<String>()
        var changed = false
        fun choose(id: String) {
            val playlist = conflicts[id] ?: return
            if (!visited.add(id)) return
            contents.customSources(id).forEach(::choose)
            val original = remapped(id)
            var candidate = remap.getValue(id)
            var n = nextNumber[id] ?: 1
            while (candidate in fileIds ||
                existing[candidate]?.let { localContents.of(it) != contents.of(playlist, remap) } == true) {
                candidate = "${original}_${n++}"
            }
            if (remap.getValue(id) != candidate) {
                remap[id] = candidate
                nextNumber[id] = n
                changed = true
            }
        }
        do {
            visited.clear()
            changed = false
            conflicts.keys.forEach(::choose)
        } while (changed)
    }
    val playlists = incoming.customPlaylists.map { playlist ->
        val local = existing[playlist.id]
        val copy = remap[playlist.id]
        when {
            local == null -> { added++; playlist }
            policy != MergePolicy.MERGE_KEEP_LOCAL -> { updated++; playlist.copy(imageUrl = keptAddress(local.imageUrl, playlist.imageUrl, servers)) }
            copy != null -> { added++; playlist.copy(id = copy) }
            else -> playlist
        }
    }
    val oldTracks = existingTracks.associateBy { it.id }
    val oldSources = existingSources.associateBy { it.id }
    val localCounts = if (generatedRowIds) existingTracks.groupingBy { it.entryKey(it.playlistId) }.eachCount() else emptyMap()
    val incomingCounts = if (generatedRowIds) incoming.playlistTracks.groupingBy { it.entryKey(remap[it.playlistId] ?: it.playlistId) }.eachCount() else emptyMap()
    // Received addresses hold no credentials, so the addresses this device has stay, each with its own entry.
    val localRows = LocalRows(existingTracks)
    val sameRows = incoming.playlistTracks.sortedBy { it.position }
        .associateWithTo(java.util.IdentityHashMap()) { localRows.takeSame(remap[it.playlistId] ?: it.playlistId, it) }
    val tracks = incoming.playlistTracks.map { track ->
        val parent = remap[track.playlistId] ?: track.playlistId
        val local = sameRows[track] ?: localRows.takeAny(parent, track)
        val id = when {
            // Generated config ids describe positions among copies, not the identity of an ambiguous occurrence.
            generatedRowIds && track.entryKey(parent).let { (localCounts[it] ?: 0) > 1 || (incomingCounts[it] ?: 0) > 1 } -> UUID.randomUUID().toString()
            parent != track.playlistId || oldTracks[track.id]?.playlistId?.let { it != parent } == true -> remapped("${track.id}:$parent")
            else -> track.id
        }
        track.copy(id = id, playlistId = parent, url = local?.url ?: localRows.url(parent, track) ?: track.url,
            imageUrl = keptAddress(local?.imageUrl, track.imageUrl, servers))
    }
    val sources = incoming.unionPlaylistSources.map { source ->
        val parent = remap[source.unionPlaylistId] ?: source.unionPlaylistId
        val id = if (parent != source.unionPlaylistId || oldSources[source.id]?.unionPlaylistId?.let { it != parent } == true)
            remapped("${source.id}:$parent") else source.id
        source.copy(id = id, unionPlaylistId = parent,
            sourcePlaylistId = if (source.sourceType == SourceType.CUSTOM) remap[source.sourcePlaylistId] ?: source.sourcePlaylistId else source.sourcePlaylistId)
    }
    // Desktop/server payloads may carry colliding or gapped positions; legacy (REPLACE) tolerated
    // them, so keep each playlist's order (stable) and renumber 0..n-1 instead of aborting.
    val orderedTracks = tracks.groupBy { it.playlistId }.values.flatMap { rows -> rows.sortedBy { it.position }.mapIndexed { index, row -> row.copy(position = index) } }
    val orderedSources = sources.groupBy { it.unionPlaylistId }.values.flatMap { rows -> rows.sortedBy { it.position }.mapIndexed { index, row -> row.copy(position = index) } }
    val ids = playlists.mapTo(HashSet()) { it.id }
    tracks.forEach { require(it.playlistId in ids) { "Malformed reference: track ${it.id} points to missing playlist ${it.playlistId}" } }
    sources.forEach { require(it.unionPlaylistId in ids && (!validateCustomReferences || it.sourceType != SourceType.CUSTOM || it.sourcePlaylistId in ids)) { "Malformed union source reference: ${it.id}" } }
    val links = checkedLinks.flatMap { (originalId, links) ->
        val id = remap[originalId] ?: originalId
        links.map { PlaylistSongLink(id, it.first.source, it.first.id, it.second.source, it.second.id) }
    }
    val tracksAdded = tracks.count { it.id !in oldTracks }
    val sourcesAdded = sources.count { it.id !in oldSources }
    return PlaylistImportPlan(incoming.copy(customPlaylists = playlists, playlistTracks = orderedTracks, unionPlaylistSources = orderedSources, playlistLinks = links),
        ImportSummary(playlistsAdded = added, playlistsUpdated = updated, tracksAdded = tracksAdded,
            tracksUpdated = tracks.size - tracksAdded, unionSourcesAdded = sourcesAdded, unionSourcesUpdated = sources.size - sourcesAdded,
            warnings = warnings))
}

/** The entries this device has, to be found again among imported ones. Every entry is given out once. */
private class LocalRows(rows: List<PlaylistTrack>) {
    private val bySong = rows.sortedBy { it.position }.groupByTo(HashMap()) { it.playlistId to it.songKey() }
    private val urls = bySong.mapValues { (_, rows) -> rows.firstNotNullOfOrNull { it.url } }

    /** The entry of this song that was added in the same second. */
    fun takeSame(playlistId: String, track: PlaylistTrack): PlaylistTrack? = take(playlistId, track) { it.addedSecond() == track.addedSecond() }
    /** What is left of this song after every [takeSame]: older files can have other times. */
    fun takeAny(playlistId: String, track: PlaylistTrack): PlaylistTrack? = take(playlistId, track) { true }
    /** A stream belongs to the song, so a new copy can play from the address of another one. */
    fun url(playlistId: String, track: PlaylistTrack): String? = urls[playlistId to track.songKey()]

    private inline fun take(playlistId: String, track: PlaylistTrack, matches: (PlaylistTrack) -> Boolean): PlaylistTrack? {
        val rows = bySong[playlistId to track.songKey()] ?: return null
        val index = rows.indexOfFirst(matches)
        return if (index < 0) null else rows.removeAt(index)
    }
}

/** What a user can change in a playlist, to tell whether an imported copy still is as it was imported. */
private class PlaylistContents(data: AnyPlayerStateData, private val links: Map<String, List<SongLink>>) {
    private val tracks = data.playlistTracks.sortedBy { it.position }.groupBy({ it.playlistId }, { it.songKey() to it.addedSecond() })
    private val sources = data.unionPlaylistSources.sortedBy { it.position }.groupBy({ it.unionPlaylistId }) { it.sourceType to it.sourcePlaylistId }
    fun customSources(id: String) = sources[id].orEmpty().asSequence().filter { it.first == SourceType.CUSTOM }.map { it.second }
    fun of(playlist: CustomPlaylist, remap: Map<String, String> = emptyMap()): List<Any?> =
        listOf(playlist.name, playlist.description, playlist.playlistType, playlist.isDistinct, tracks[playlist.id].orEmpty(),
            sources[playlist.id].orEmpty().map { (type, id) -> type to if (type == SourceType.CUSTOM) remap[id] ?: id else id },
            links[playlist.id].orEmpty().toSet())
}

/** Files are not checked for readable times. */
private fun second(time: String): Any = runCatching { Instant.parse(time).epochSecond }.getOrDefault(time)
private fun PlaylistTrack.addedSecond() = second(addedAt)
private fun PlaylistTrack.entryKey(parent: String) = Triple(parent, songKey(), addedSecond())

internal fun PlaylistSongLink.toSongLink() = SongLink(SongKey(firstSource, firstTrackId), SongKey(secondSource, secondTrackId))

private fun PlaylistTrack.songKey() = SongKey(trackSource,
    if (trackSource == SourceType.SPOTIFY) normalizeSpotifyTrackId(trackId) else trackId)

/** Storage boundary permits JVM testing of the same importer used by Room, state files and sync. */
internal interface PlaylistTransferStore {
    suspend fun <T> transaction(block: suspend () -> T): T
    suspend fun snapshot(): AnyPlayerStateData
    suspend fun apply(data: AnyPlayerStateData, replaceAll: Boolean)
    /** Adds compatible missing links without replacing other rows. */
    suspend fun addLinks(playlistId: String, links: List<SongLink>)
}

internal class RoomPlaylistTransferStore(private val db: AppDatabase) : PlaylistTransferStore {
    override suspend fun <T> transaction(block: suspend () -> T): T = db.withTransaction { block() }
    override suspend fun snapshot(): AnyPlayerStateData {
        val dao = db.customPlaylistDao()
        return AnyPlayerStateData(dao.getAll().map { it.toModel() }, dao.allTracks().map { it.toModel() }, dao.allSources().map { it.toModel() },
            dao.columns().associate { it.key to ColumnPreferences(it.key, it.visible, it.position) },
            playlistLinks = dao.allLinks().map { PlaylistSongLink(it.playlistId, it.firstSource, it.firstTrackId, it.secondSource, it.secondTrackId) })
    }
    override suspend fun apply(data: AnyPlayerStateData, replaceAll: Boolean) {
        val dao = db.customPlaylistDao()
        val incomingIds = data.customPlaylists.mapTo(HashSet()) { it.id }
        // Retained playlists are overwritten in place below; only local-only ones are deleted.
        if (replaceAll) dao.getAll().filter { it.id !in incomingIds }.forEach { dao.delete(it.id) }
        val incomingSources = data.unionPlaylistSources.groupBy { it.unionPlaylistId }
        val incomingLinks = data.playlistLinks.groupBy({ it.playlistId }, {
            SongLinkEntity(it.playlistId, it.firstSource, it.firstTrackId, it.secondSource, it.secondTrackId)
        })
        data.customPlaylists.forEach { playlist ->
            // Legacy kept union materializations across imports; drop one only when it no longer
            // describes the imported union (type or ordered source list changed).
            val keepCache = playlist.playlistType == PlaylistType.UNION && dao.get(playlist.id)?.playlistType == PlaylistType.UNION &&
                dao.sources(playlist.id).map { it.sourceType to it.sourcePlaylistId } ==
                incomingSources[playlist.id].orEmpty().sortedBy { it.position }.map { it.sourceType to it.sourcePlaylistId }
            dao.upsert(playlist.toEntity())
            dao.clearTracks(playlist.id)
            dao.clearSources(playlist.id)
            dao.replaceLinks(playlist.id, incomingLinks[playlist.id].orEmpty())
            if (!keepCache) {
                dao.clearCachedTracks("u:${playlist.id}")
                dao.clearCachedOwner("u:${playlist.id}")
                dao.clearLegacyCache("union_playlist_tracks_${playlist.id}")
            }
        }
        dao.insertTracks(data.playlistTracks.map { it.toEntity() })
        dao.insertSources(data.unionPlaylistSources.map { it.toEntity() })
        dao.putColumns(data.columnPreferences.values.map { ColumnPreferenceEntity(it.key, it.visible, it.position) })
    }
    override suspend fun addLinks(playlistId: String, links: List<SongLink>) =
        db.customPlaylistDao().insertLinks(links.map { it.toEntity(playlistId) })
}

@Singleton
class PlaylistImporter internal constructor(private val store: PlaylistTransferStore) {
    @Inject constructor(db: AppDatabase) : this(RoomPlaylistTransferStore(db))

    /** Consistent snapshot; callers encode/encrypt/write after the transaction has ended. */
    internal suspend fun snapshot(): AnyPlayerStateData = store.transaction { store.snapshot() }

    internal suspend fun import(data: AnyPlayerStateData, policy: MergePolicy, dryRun: Boolean, suffix: String, validateCustomReferences: Boolean = true,
        servers: Collection<String> = emptyList(), generatedRowIds: Boolean = false): ImportSummary = store.transaction {
        val existing = store.snapshot()
        val plan = planPlaylistImport(data, existing.customPlaylists, existing.playlistTracks, existing.unionPlaylistSources,
            policy, suffix, validateCustomReferences, existingLinks = existing.playlistLinks, servers = servers, generatedRowIds = generatedRowIds)
        if (!dryRun) store.apply(plan.data, policy == MergePolicy.REPLACE_ALL)
        plan.summary
    }

    /** [links] by playlist id; see [ConfigFiles.importMissingPairs]. */
    internal suspend fun importMissingLinks(links: Map<String, List<SongLink>>) = store.transaction {
        val local = store.snapshot()
        val localLinks = local.playlistLinks.groupBy({ it.playlistId }, { it.toSongLink() })
        for (playlist in local.customPlaylists) {
            val incoming = links[playlist.id] ?: continue
            val candidates = if (playlist.playlistType != PlaylistType.STANDARD) incoming else
                SongLinks.active(incoming, local.playlistTracks.filter { it.playlistId == playlist.id }.map { it.toEntity().toTrack() })
            val kept = SongLinks.compatibleMissing(localLinks[playlist.id].orEmpty(), candidates)
            if (kept.isNotEmpty()) store.addLinks(playlist.id, kept)
        }
    }
}
