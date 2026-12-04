package com.anyplayer.android.dj

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class VoiceCatalogTest {
    private val server = MockWebServer()
    private lateinit var catalog: VoiceCatalog
    @Before fun setup() {
        server.start()
        catalog = VoiceCatalog(OkHttpClient(), FakeSync(server.url("/").toString()), DjDiagnostics())
    }
    @After fun close() { server.shutdown() }

    @Test fun `server catalog lists voices and keeps the selection`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"default_id":"b","voices":[
            {"id":"a","name":"Amy","version":"1","size_bytes":10,"sha256":"${"0".repeat(64)}"},
            {"id":"b","name":"Ben","version":"2","size_bytes":20,"sha256":"${"1".repeat(64)}"}]}"""))
        catalog.select("a")
        catalog.refresh()
        val state = catalog.catalog.value
        assertEquals(listOf(DjVoice("a", "Amy"), DjVoice("b", "Ben")), state.items)
        assertEquals("b", state.defaultId)
        assertEquals("a", state.selectedId)
        assertFalse(state.loading); assertNull(state.error)
        assertEquals("/v1/dj-voice-models", server.takeRequest().path)
    }

    @Test fun `invalid catalogs are rejected`() = runBlocking {
        for (body in listOf("""{"voices":[{"id":"../x","name":"Bad"}]}""", """{"voices":[{"id":"a","name":" "}]}""",
            """{"voices":[{"id":"a","name":"A"},{"id":"a","name":"B"}]}""", """{"default_id":"z","voices":[{"id":"a","name":"A"}]}""",
            "not json")) {
            server.enqueue(MockResponse().setBody(body))
            catalog.refresh()
            assertEquals(body, "Invalid AI DJ voice catalog.", catalog.catalog.value.error)
        }
    }

    @Test fun `auth failure uses exact user facing error`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        catalog.refresh()
        assertEquals("Sync server rejected the auth token. Check the Sync Auth Token setting.", catalog.catalog.value.error)
    }
}
