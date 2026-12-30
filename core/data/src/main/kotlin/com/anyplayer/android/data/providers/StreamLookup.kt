package com.anyplayer.android.data.providers

import androidx.room.withTransaction
import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.needsLookup
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.auth.StoredConnection
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.db.dao.providerSongKey
import com.anyplayer.android.data.db.entity.CachedTrackEntity
import com.anyplayer.android.data.db.entity.CachedTrackOwnerEntity
import com.anyplayer.android.data.net.HttpFailure
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString

/**
 * Finds the stream URL of a Plex or Jellyfin song by its id. Songs that came from another device have none
 * that works here, because sync data and exports leave URLs or their tokens out. URLs found here carry
 * credentials: they are kept in the local track cache only.
 */
interface StreamLookup {
    /** Whether the server of [source] can be asked. */
    fun canLookUp(source: SourceType): Boolean

    /** Whether [track] needs a new address on this device: see [com.anyplayer.android.core.model.needsLookup]. */
    fun needsLookup(track: Track): Boolean

    /**
     * Names the server and account [source] is connected to, without giving either away; changes with them, also
     * when only the token does. Waits for the connections to load, so only for loading threads.
     */
    fun connectionKey(source: SourceType): String

    /** Emits at once, and again after every change of a [connectionKey]. */
    val connectionChanges: Flow<Any>

    /**
     * Looks up [songs] before they play and returns those the server no longer has. Never throws for a server
     * that fails, and says nothing about songs whose server was replaced meanwhile.
     */
    suspend fun prepare(songs: List<SongKey>): Set<SongKey>

    /**
     * The URL of [song] on the server connected when this returns, or null when that server no longer has it. Throws
     * [IOException] when the server cannot be asked.
     */
    suspend fun url(song: SongKey): String?
}

/** Tracks found by id, by an [owner] key that also names the connection they were found with. */
internal interface SongCache {
    class Entry(val track: Track, val updatedAtMs: Long)
    suspend fun get(owner: String): Entry?
    suspend fun put(tracks: Map<String, Track>, nowMs: Long)
    suspend fun remove(owners: List<String>)
}

internal class RoomSongCache(private val db: AppDatabase) : SongCache {
    private val dao = db.catalogCacheDao()
    override suspend fun get(owner: String): SongCache.Entry? {
        val row = dao.tracks(owner).firstOrNull() ?: return null
        return SongCache.Entry(AppJson.decodeFromString(row.trackJson), dao.owner(owner)?.updatedAtMs ?: 0)
    }
    override suspend fun put(tracks: Map<String, Track>, nowMs: Long) = db.withTransaction {
        for ((owner, track) in tracks) {
            dao.replaceTracks(CachedTrackOwnerEntity(owner, nowMs, 1), listOf(CachedTrackEntity(owner, 0, AppJson.encodeToString(track))))
        }
    }
    override suspend fun remove(owners: List<String>) = db.withTransaction {
        for (owner in owners) { dao.deleteTracks(owner); dao.deleteOwner(owner) }
    }
}

@Singleton
class ProviderStreamLookup internal constructor(
    private val cache: SongCache,
    private val connections: ConnectionStore,
    private val client: (SourceType) -> ProviderClient?,
    private val now: () -> Long,
) : StreamLookup {
    @Inject constructor(db: AppDatabase, connections: ConnectionStore, providers: ProviderRegistry) :
        this(RoomSongCache(db), connections, providers::get, System::currentTimeMillis)

    // One request at a time per server: the player and the look-ahead often want the same song.
    private val locks = SOURCES.associateWith { Mutex() }

    override fun canLookUp(source: SourceType): Boolean =
        source in SOURCES && (!connections.isLoaded || connections.connections.value[source]?.usable() == true)

    override fun needsLookup(track: Track): Boolean =
        connections.connections.value[track.source]?.takeIf { it.usable() }.let { conn ->
            if (conn == null) track.needsLookup() else track.needsLookup(conn.serverUrl.orEmpty(), conn.token.orEmpty())
        }

    override fun connectionKey(source: SourceType): String =
        (if (connections.isLoaded) connections.connections.value else runBlocking { connections.awaitLoaded() })[source]?.let(::key).orEmpty()

    override val connectionChanges: Flow<Any> =
        connections.connections.map { all -> SOURCES.map { all[it]?.let(::key) } }.distinctUntilChanged()

    override suspend fun prepare(songs: List<SongKey>): Set<SongKey> {
        val missing = HashSet<SongKey>()
        for ((source, keys) in songs.distinct().groupBy { it.source }) {
            try {
                val conn = connection(source)
                locks.getValue(source).withLock {
                    val wanted = keys.filter { cached(conn, it)?.isFresh() != true }
                    val gone = wanted.chunked(BATCH).flatMap { batch -> batch - fetch(conn, batch).keys }
                    if (gone.isNotEmpty() && key(connection(source)) == key(conn)) missing += gone
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Asked again, and reported, when the song plays. */ }
        }
        return missing
    }

    override suspend fun url(song: SongKey): String? {
        while (true) {
            val conn = connection(song.source)
            val answer = runCatching { url(conn, song) }
            currentCoroutineContext().ensureActive()
            // What an earlier connection said, be it an address or a failure, does not count for this one.
            if (key(connection(song.source)) == key(conn)) return answer.getOrThrow()
        }
    }

    private suspend fun url(conn: StoredConnection, song: SongKey): String? {
        cached(conn, song)?.takeIf { it.isFresh() }?.let { return it.track.url }
        return locks.getValue(song.source).withLock {
            val known = cached(conn, song)
            if (known?.isFresh() == true) return@withLock known.track.url
            try { fetch(conn, listOf(song))[song] } catch (e: Exception) {
                if (e is CancellationException) throw e
                known?.track?.url ?: throw IOException("Could not look up a ${song.source.name.lowercase()} song", e)
            }
        }
    }

    private suspend fun connection(source: SourceType): StoredConnection =
        connections.awaitLoaded()[source]?.takeIf { source in SOURCES && it.usable() } ?: throw IOException("${source.name.lowercase()} is not connected")

    /** Asks the server for [songs] and keeps the answers. Songs without an entry are not there any more. */
    private suspend fun fetch(conn: StoredConnection, songs: List<SongKey>): Map<SongKey, String> {
        val wanted = songs.associateBy { it.id }
        // Ids can come from other devices; nothing else than a plain id may become part of a request.
        val tracks = byId(conn, songs.map { it.id }.filter(PLAIN_ID::matches))
            .filter { it.id in wanted && !it.url.isNullOrBlank() }
        cache.put(tracks.associateBy { owner(conn, wanted.getValue(it.id)) }, now())
        val found = tracks.associate { wanted.getValue(it.id) to it.url!! }
        val gone = songs - found.keys
        if (gone.isNotEmpty()) cache.remove(gone.map { owner(conn, it) })
        return found
    }

    /** Servers may refuse a list because of one unknown song, so then each song is asked for alone. */
    private suspend fun byId(conn: StoredConnection, ids: List<String>): List<Track> {
        if (ids.isEmpty()) return emptyList()
        return try {
            checkNotNull(client(conn.source)).tracksById(conn, ids)
        } catch (e: HttpFailure) {
            if (e.status != 400 && e.status != 404) throw e
            if (ids.size == 1) emptyList() else ids.flatMap { byId(conn, listOf(it)) }
        }
    }

    private suspend fun cached(conn: StoredConnection, song: SongKey) = cache.get(owner(conn, song))
    private fun SongCache.Entry.isFresh() = now() - updatedAtMs in 0 until MAX_AGE_MS
    private fun StoredConnection.usable() = !serverUrl.isNullOrBlank() && !token.isNullOrBlank()

    /** URLs belong to one server, account and token, so another connection never sees them. */
    private fun owner(conn: StoredConnection, song: SongKey): String = providerSongKey(song.source, key(conn), song.id)

    private fun key(conn: StoredConnection): String = MessageDigest.getInstance("SHA-256")
        .digest("${conn.serverUrl}\n${conn.token}".toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    private companion object {
        val SOURCES = setOf(SourceType.PLEX, SourceType.JELLYFIN)
        val PLAIN_ID = Regex("[A-Za-z0-9_-]+")
        const val BATCH = 50
        /** As for cached playlists; an older URL is only used while the server cannot be asked. */
        const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
    }
}
