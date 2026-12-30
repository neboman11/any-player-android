package com.anyplayer.android.data

import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.auth.StoredConnection
import com.anyplayer.android.data.net.HttpFailure
import com.anyplayer.android.data.providers.*
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ProviderStreamLookupTest {
    private class Cache : SongCache {
        val rows = HashMap<String, SongCache.Entry>()
        override suspend fun get(owner: String) = rows[owner]
        override suspend fun put(tracks: Map<String, Track>, nowMs: Long) { tracks.forEach { (key, track) -> rows[key] = SongCache.Entry(track, nowMs) } }
        override suspend fun remove(owners: List<String>) { rows -= owners.toSet() }
    }
    /** Has the songs in [library]. With [strict] one unknown id fails the whole list, as some servers do. */
    private class Server(override val source: SourceType) : ProviderClient {
        val library = mutableSetOf<String>()
        val requests = mutableListOf<List<String>>()
        var strict = false
        var failure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun tracksById(conn: StoredConnection, ids: List<String>): List<Track> {
            requests += ids
            gate?.await()
            failure?.let { throw it }
            if (strict && ids.any { it !in library }) throw HttpFailure(404, "HTTP 404")
            return ids.filter { it in library }.map { Track(it, "T", "A", source = source, url = "${conn.serverUrl}/$it?token=${conn.token}") }
        }
        override suspend fun validate(conn: StoredConnection) = error("unused")
        override suspend fun playlists(conn: StoredConnection) = error("unused")
        override suspend fun playlistTracks(conn: StoredConnection, playlistId: String) = error("unused")
        override suspend fun search(conn: StoredConnection, query: String, type: SearchType, limit: Int) = error("unused")
    }
    private val plex = Server(SourceType.PLEX).apply { library += (1..120).map { "$it" } }
    private val connections = FakeConnections(StoredConnection(SourceType.PLEX, "http://plex", token = "t"))
    private val cache = Cache()
    private var now = 1_000L
    private val lookup = ProviderStreamLookup(cache, connections, { plex.takeIf { p -> p.source == it } }) { now }
    private fun key(id: String) = SongKey(SourceType.PLEX, id)

    @Test fun songsArePreparedInBatchesAndKept() = runTest {
        assertEquals(setOf(key("gone")), lookup.prepare((1..120).map { key("$it") } + key("gone") + key("1")))
        assertEquals(listOf(50, 50, 21), plex.requests.map { it.size })
        assertEquals("http://plex/7?token=t", lookup.url(key("7")))
        assertEquals(emptySet<SongKey>(), lookup.prepare(listOf(key("7"), key("8"))))
        assertEquals("nothing is asked twice", 3, plex.requests.size)
    }
    @Test fun serverThatRefusesListsIsAskedSongBySong() = runTest {
        plex.strict = true
        assertEquals(setOf(key("gone")), lookup.prepare(listOf(key("1"), key("gone"), key("2"))))
        assertEquals("http://plex/2?token=t", lookup.url(key("2")))
        assertNull(lookup.url(key("gone")))
    }
    @Test fun oldAddressesAreCheckedAgainButStillPlayOffline() = runTest {
        lookup.url(key("1"))
        now += 6 * 60 * 60 * 1000L
        plex.failure = IOException("offline")
        assertEquals("http://plex/1?token=t", lookup.url(key("1")))
        assertEquals("a server that fails says nothing about the song", emptySet<SongKey>(), lookup.prepare(listOf(key("1"), key("2"))))
        plex.failure = null
        plex.library -= "1"
        assertEquals(setOf(key("1")), lookup.prepare(listOf(key("1"))))
        assertNull(lookup.url(key("1")))
        assertTrue(cache.rows.isEmpty())
    }
    /** The player asks when it opens the song; meanwhile the user can sign in elsewhere, as another user, or again. */
    @Test fun anAddressOfAReplacedConnectionIsNeverReturned() = runTest {
        for (next in listOf(StoredConnection(SourceType.PLEX, "http://plex", token = "other"), StoredConnection(SourceType.PLEX, "http://new", token = "t")))
            for (fails in listOf(false, true)) {
                cache.rows.clear(); plex.failure = null
                connections.update(SourceType.PLEX) { StoredConnection(SourceType.PLEX, "http://plex", token = "t") }
                val gate = CompletableDeferred<Unit>().also { plex.gate = it }
                val url = async { lookup.url(key("7")) }
                runCurrent()
                connections.update(SourceType.PLEX) { next }
                plex.gate = null
                if (fails) plex.failure = IOException("signed out")
                gate.complete(Unit)
                if (fails) { plex.failure = null }
                assertEquals("${next.serverUrl}/7?token=${next.token}", url.await())
            }
        val gate = CompletableDeferred<Unit>().also { plex.gate = it }
        val url = async { runCatching { lookup.url(key("8")) } }
        runCurrent()
        connections.update(SourceType.PLEX) { null }
        gate.complete(Unit)
        assertTrue(url.await().exceptionOrNull() is IOException)
    }
    @Test fun everyChangeOfAConnectionIsNoticed() = runTest {
        val seen = mutableListOf<Any>()
        val job = launch { lookup.connectionChanges.collect { seen += it } }
        runCurrent()
        for (change in listOf<(StoredConnection) -> StoredConnection>({ it.copy(token = "again") }, { it.copy(serverUrl = "http://new") }, { it.copy(playlistPageSize = 7) })) {
            connections.update(SourceType.PLEX) { change(it!!) }; runCurrent()
        }
        assertEquals("the page size says nothing about songs", 3, seen.size)
        job.cancel()
    }
    @Test fun addressesOfOtherServersAreLookedUpOnlyWhileConnected() = runTest {
        val song = Track("7", "T", "A", source = SourceType.PLEX, url = "http://plex/7.mp3?X-Plex-Token=earlier")
        assertTrue(lookup.needsLookup(song))
        assertFalse(lookup.needsLookup(song.copy(url = "http://plex/7.mp3?X-Plex-Token=t")))
        connections.update(SourceType.PLEX) { null }
        assertFalse(lookup.needsLookup(song))
    }
    @Test fun failuresAreReportedAsIoErrors() = runTest {
        for (failure in listOf(IOException("offline"), IllegalStateException("No users"))) {
            plex.failure = failure
            try { lookup.url(key("1")); fail("expected an error") } catch (_: IOException) { }
        }
        connections.update(SourceType.PLEX) { null }
        try { lookup.url(key("1")); fail("expected an error") } catch (_: IOException) { }
        assertEquals(emptySet<SongKey>(), lookup.prepare(listOf(key("1"))))
    }
    @Test fun anotherServerOrTokenNeverGetsKeptAddresses() = runTest {
        lookup.url(key("1"))
        connections.update(SourceType.PLEX) { it!!.copy(token = "new") }
        assertEquals("http://plex/1?token=new", lookup.url(key("1")))
        connections.update(SourceType.PLEX) { it!!.copy(serverUrl = "http://other") }
        assertEquals("http://other/1?token=new", lookup.url(key("1")))
    }
    @Test fun answersOfAReplacedConnectionSayNothing() = runTest {
        plex.library -= "1"
        plex.gate = CompletableDeferred()
        val ahead = async { lookup.prepare(listOf(key("1"))) }
        runCurrent()
        val before = lookup.connectionKey(SourceType.PLEX)
        connections.update(SourceType.PLEX) { it!!.copy(token = "new") }
        plex.gate!!.complete(Unit)
        assertEquals(emptySet<SongKey>(), ahead.await())
        assertNotEquals("bytes and addresses are kept per account", before, lookup.connectionKey(SourceType.PLEX))
        assertFalse("new" in lookup.connectionKey(SourceType.PLEX))
        plex.gate = null
        assertEquals("the new connection is asked itself", setOf(key("1")), lookup.prepare(listOf(key("1"))))
    }
    @Test fun idsThatCouldChangeTheRequestAreNotSent() = runTest {
        val odd = listOf("../playlists", "1/2", "1,2", "a?b", "", "%2e")
        assertEquals(odd.map(::key).toSet(), lookup.prepare(odd.map(::key)))
        assertTrue(plex.requests.isEmpty())
    }
    @Test fun onlyConnectedPlexAndJellyfinCanBeAsked() = runTest {
        assertTrue(lookup.canLookUp(SourceType.PLEX))
        for (source in SourceType.entries - SourceType.PLEX) assertFalse("$source", lookup.canLookUp(source))
        connections.update(SourceType.PLEX) { it!!.copy(token = null) }
        assertFalse("a synced server address without a token", lookup.canLookUp(SourceType.PLEX))
        connections.isLoaded = false
        assertTrue("not known yet", lookup.canLookUp(SourceType.JELLYFIN))
        assertFalse(lookup.canLookUp(SourceType.SPOTIFY))
    }
    @Test fun playerAndLookAheadShareOneRequest() = runTest {
        plex.gate = CompletableDeferred()
        val ahead = async { lookup.prepare(listOf(key("1"), key("2"))) }
        val player = async { lookup.url(key("1")) }
        runCurrent()
        plex.gate!!.complete(Unit)
        assertEquals("http://plex/1?token=t", player.await())
        ahead.await()
        assertEquals(1, plex.requests.size)
    }
}
