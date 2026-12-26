package com.anyplayer.android.dj

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.auth.StoredConnection
import com.anyplayer.android.playback.backend.StreamHeaders
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
    private lateinit var repository: IntroRepository
    private val track = Track("song/a+b", "Song", "Artist", source = SourceType.JELLYFIN)

    @Before fun setup() {
        server.start()
        repository = IntroRepository(OkHttpClient(), FakeSync(server.url("/").toString()), connections,
            StreamHeaders(connections, { "device-id" }, { "1.2" }, { "Pixel" }), DjDiagnostics())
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
            Triple("https://JELLYFIN.example:8443/audio", "\"https://JELLYFIN.example:8443/audio\"", jellyfin),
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
