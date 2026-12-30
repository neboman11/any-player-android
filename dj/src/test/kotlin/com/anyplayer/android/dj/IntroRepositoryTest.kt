package com.anyplayer.android.dj

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.needsLookup
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.auth.StoredConnection
import com.anyplayer.android.data.providers.StreamLookup
import com.anyplayer.android.data.settings.PlayerSettings
import com.anyplayer.android.data.settings.PlayerSettingsStore
import com.anyplayer.android.playback.backend.StreamHeaders
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class IntroRepositoryTest {
    private val server = MockWebServer()
    private val connections = object : ConnectionStore {
        override val connections = MutableStateFlow(mapOf(SourceType.JELLYFIN to StoredConnection(
            SourceType.JELLYFIN, serverUrl = "https://jellyfin.example:8443/base", token = "jelly-token",
        )))
        override suspend fun awaitLoaded() = connections.value
        override suspend fun update(source: SourceType, transform: (StoredConnection?) -> StoredConnection?) = error("Not used")
    }
    /** The connected server's address for a song, or a server that cannot be asked. */
    private val streams = object : StreamLookup {
        var url: String? = null
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var asked = kotlinx.coroutines.CompletableDeferred<Unit>()
        override fun needsLookup(track: Track) = track.needsLookup()
        override val connectionChanges = kotlinx.coroutines.flow.emptyFlow<Any>()
        override fun canLookUp(source: SourceType) = true
        override fun connectionKey(source: SourceType) = ""
        override suspend fun prepare(songs: List<SongKey>) = emptySet<SongKey>()
        override suspend fun url(song: SongKey): String {
            asked.complete(Unit); gate?.await()
            return url ?: throw IOException("offline")
        }
    }
    private val player = object : PlayerSettingsStore {
        override val settings = MutableStateFlow(PlayerSettings(aiDjEnabled = true))
        override suspend fun awaitLoaded() = settings.value
        override fun update(transform: (PlayerSettings) -> PlayerSettings) { settings.value = transform(settings.value) }
    }
    private lateinit var repository: IntroRepository
    private lateinit var sync: FakeSync
    private val track = Track("song/a+b", "Song", "Artist", source = SourceType.JELLYFIN)

    @Before fun setup() {
        server.start()
        setUpRepository()
    }
    private fun setUpRepository() {
        sync = FakeSync(server.url("/").toString())
        player.update { it.copy(aiDjEnabled = true) }
        streams.asked = kotlinx.coroutines.CompletableDeferred()
        repository = IntroRepository(OkHttpClient(), sync, connections,
            StreamHeaders(connections, { "device-id" }, { "1.2" }, { "Pixel" }), streams, player, DjDiagnostics())
    }
    @After fun close() = server.shutdown()

    @Test fun `track keys use wire source names and preserve provider IDs`() {
        assertEquals("jellyfin:song/a+b", introTrackKey(track))
        assertEquals("plex:song/a+b", introTrackKey(track.copy(source = SourceType.PLEX)))
        assertEquals("custom:song/a+b", introTrackKey(track.copy(source = SourceType.CUSTOM)))
    }

    @Test fun `lookup shares the player's streaming headers only for a matching origin`() = runBlocking {
        val response = """{"track_key":"jellyfin:song/a+b","excluded":false,"vocal_onset_ms":4200,"outro_ms":6500,"tail_silence_ms":2100}"""
        val jellyfin = """{"X-Emby-Token":"jelly-token","Authorization":"MediaBrowser Token=\"jelly-token\", Client=\"Any Player\", Device=\"Pixel\", DeviceId=\"device-id\", Version=\"1.2\""}"""
        val requests = listOf(
            Triple("https://JELLYFIN.example:8443/base/audio", "\"https://JELLYFIN.example:8443/base/audio\"", jellyfin),
            Triple("https://jellyfin.example:8443/audio", "\"https://jellyfin.example:8443/audio\"", "{}"),
            Triple("https://jellyfin.example:8444/audio", "\"https://jellyfin.example:8444/audio\"", "{}"),
            Triple("http://jellyfin.example:8443/audio", "\"http://jellyfin.example:8443/audio\"", "{}"),
            Triple("https://jellyfin.example.evil:8443/audio", "\"https://jellyfin.example.evil:8443/audio\"", "{}"),
            Triple("http://plex.example:32400/part?X-Plex-Token=plex-token", "\"http://plex.example:32400/part?X-Plex-Token=plex-token\"", "{}"),
            Triple("file:///audio", "null", "{}"),
        )
        for ((url, expectedUrl, headers) in requests) {
            server.enqueue(MockResponse().setBody(response))
            assertEquals(IntroInfo("jellyfin:song/a+b", false, 4200, outroMs = 6500, tailSilenceMs = 2100),
                repository.lookup(track.copy(url = url)))
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals("/v1/dj-intros/lookup", request.path)
            assertEquals("Bearer token", request.getHeader("Authorization"))
            // Only the sync server sends X-Emby-Token, on its separate audio fetch.
            assertNull(request.getHeader("X-Emby-Token"))
            assertEquals(AppJson.parseToJsonElement("""{"track_key":"jellyfin:song/a+b","title":"Song","artist":"Artist","url":$expectedUrl,"headers":$headers}"""),
                AppJson.parseToJsonElement(request.body.readUtf8()))
        }
    }

    @Test fun `a song from another device is analysed through this device's own connection`() = runBlocking {
        val synced = Track("7", "Song", "Artist", source = SourceType.PLEX, url = "http://192.168.1.5:32400/library/parts/7/song.mp3")
        suspend fun sent(song: Track): JsonObject {
            server.enqueue(MockResponse().setBody("""{"track_key":"plex:7","excluded":false}"""))
            assertNotNull(repository.lookup(song))
            return AppJson.parseToJsonElement(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        }
        streams.url = "https://plex.example/library/parts/7/song.mp3?X-Plex-Token=own"
        for (song in listOf(synced, synced.copy(url = null))) assertEquals(JsonPrimitive(streams.url), sent(song)["url"])
        // Without an answer from Plex the sync server can still know the song.
        streams.url = null
        assertEquals(JsonNull, sent(synced)["url"])
    }

    @Test fun `the login of a proxy in front of Plex is not for the sync server`() = runBlocking {
        val old = Track("7", "Song", "Artist", source = SourceType.PLEX, url = "https://listener:invented@plex.example/library/parts/7/a%20b.mp3?X-Plex-Token=own")
        server.enqueue(MockResponse().setBody("""{"track_key":"plex:7","excluded":false}"""))
        repository.lookup(old)
        val sent = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
        assertFalse(sent, "invented" in sent)
        assertEquals(JsonPrimitive("https://plex.example/library/parts/7/a%20b.mp3?X-Plex-Token=own"), AppJson.parseToJsonElement(sent).jsonObject["url"])
    }

    /** Nothing may leave the device once the user switched the AI DJ off, or chose another sync server. */
    @Test fun `a lookup that is under way ends without sending credentials`() = runBlocking {
        val switchOff = { player.update { it.copy(aiDjEnabled = false) } }
        val otherServer = { runBlocking { sync.update { it.copy(serverTarget = "https://other.example") } } }
        val otherAccount = { runBlocking { sync.update { it.copy(authToken = "other") } } }
        for ((name, change) in listOf("off" to switchOff, "server" to otherServer, "account" to otherAccount)) for (backAgain in listOf(false, true)) {
            setUpRepository()
            streams.url = "https://jellyfin.example:8443/base/audio"
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>().also { streams.gate = it }
            val lookup = async(kotlinx.coroutines.Dispatchers.Default) { repository.lookup(track) }
            streams.asked.await()
            change()
            if (backAgain) { kotlinx.coroutines.delay(100); player.update { it.copy(aiDjEnabled = true) } }
            gate.complete(Unit)
            assertNull(name, lookup.await())
            assertNull(name, server.takeRequest(200, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun `switching the AI DJ off also ends a request that waits for its answer`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
        val lookup = async(kotlinx.coroutines.Dispatchers.Default) { repository.lookup(track.copy(url = "https://jellyfin.example:8443/base/audio")) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        player.update { it.copy(aiDjEnabled = false) }
        assertNull(kotlinx.coroutines.withTimeout(5_000) { lookup.await() })
    }

    @Test fun `no address or credential is sent while the AI DJ is off`() = runBlocking {
        player.update { it.copy(aiDjEnabled = false) }
        for (song in listOf(track.copy(url = "https://jellyfin.example:8443/audio"),
            track.copy(source = SourceType.PLEX, url = "http://plex.example:32400/part?X-Plex-Token=plex-token"))) {
            server.enqueue(MockResponse().setBody("""{"track_key":"x","excluded":false}"""))
            repository.lookup(song)
            val body = AppJson.parseToJsonElement(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
            assertEquals(JsonNull, body["url"])
            assertEquals(JsonObject(emptyMap()), body["headers"])
        }
    }

    @Test fun `blacklist endpoints round trip track metadata and encode the key query`() = runBlocking {
        val excluded = """{"track_key":"jellyfin:song/a+b","title":"Song","artist":"Artist"}"""
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setBody("[$excluded]"))
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(repository.exclude(track))
        assertEquals(listOf(IntroExclusion("jellyfin:song/a+b", "Song", "Artist")), repository.exclusions())
        assertTrue(repository.include("jellyfin:song/a+b"))
        val put = server.takeRequest(2, TimeUnit.SECONDS)!!
        val get = server.takeRequest(2, TimeUnit.SECONDS)!!
        val delete = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(listOf("PUT", "GET", "DELETE"), listOf(put.method, get.method, delete.method))
        for (request in listOf(put, get, delete)) {
            assertEquals("/v1/dj-intros/exclusions", request.requestUrl?.encodedPath)
            assertEquals("Bearer token", request.getHeader("Authorization"))
        }
        assertEquals(AppJson.parseToJsonElement(excluded), AppJson.parseToJsonElement(put.body.readUtf8()))
        assertEquals("jellyfin:song/a+b", delete.requestUrl?.queryParameter("track_key"))
    }

    @Test fun `manual vocal starts round trip and lookups report the override and the analysis`() = runBlocking {
        val onset = """{"track_key":"jellyfin:song/a+b","title":"Song","artist":"Artist","vocal_onset_ms":21500}"""
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setBody("[$onset]"))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setBody(
            """{"track_key":"jellyfin:song/a+b","excluded":false,"vocal_onset_ms":21500,"manual":true,"analyzed_onset_ms":9000}"""))
        val manual = ManualOnset("jellyfin:song/a+b", "Song", "Artist", 21_500)
        assertTrue(repository.setManualOnset(manual))
        assertEquals(listOf(manual), repository.manualOnsets())
        assertTrue(repository.clearManualOnset("jellyfin:song/a+b"))
        assertEquals(IntroInfo("jellyfin:song/a+b", false, 21_500, manual = true, analyzedOnsetMs = 9_000), repository.lookup(track))
        val put = server.takeRequest(2, TimeUnit.SECONDS)!!
        val get = server.takeRequest(2, TimeUnit.SECONDS)!!
        val delete = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(listOf("PUT", "GET", "DELETE"), listOf(put.method, get.method, delete.method))
        for (request in listOf(put, get, delete)) assertEquals("/v1/dj-intros/onsets", request.requestUrl?.encodedPath)
        assertEquals(AppJson.parseToJsonElement(onset), AppJson.parseToJsonElement(put.body.readUtf8()))
        assertEquals("jellyfin:song/a+b", delete.requestUrl?.queryParameter("track_key"))
    }

    @Test fun `HTTP failure or unknown onset cannot produce a timing`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("""{"track_key":"jellyfin:song/a+b","excluded":true,"vocal_onset_ms":null}"""))
        assertNull(repository.lookup(track))
        assertEquals(IntroInfo("jellyfin:song/a+b", true, null), repository.lookup(track))
    }
}
