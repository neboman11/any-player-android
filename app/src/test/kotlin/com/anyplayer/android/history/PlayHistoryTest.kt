package com.anyplayer.android.history

import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.db.dao.PlayOutboxDao
import com.anyplayer.android.data.db.entity.PlayOutboxEntity
import com.anyplayer.android.data.settings.SyncPreferences
import com.anyplayer.android.playback.ActiveBreak
import com.anyplayer.android.playback.PlayerState
import com.anyplayer.android.sync.SyncNetwork
import com.anyplayer.android.ui.RecordingEngine
import com.anyplayer.android.ui.settings.FakeSyncSettings
import com.anyplayer.android.ui.track
import javax.inject.Provider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class PlayHistoryTest {
    private class Outbox : PlayOutboxDao {
        val rows = MutableStateFlow<Map<String, PlayOutboxEntity>>(emptyMap())
        override suspend fun save(play: PlayOutboxEntity) { rows.update { it + (play.id to play) } }
        override suspend fun finishAll() { rows.update { all -> all.mapValues { it.value.copy(finished = true) } } }
        override fun observeFinishedCount() = rows.map { all -> all.values.count { it.finished } }.distinctUntilChanged()
        override suspend fun finished(limit: Int) = rows.value.values.filter { it.finished }.sortedBy { it.id }.take(limit)
        override suspend fun delete(ids: List<String>) { rows.update { it - ids.toSet() } }
        override suspend fun clear() { rows.value = emptyMap() }
    }

    private val server = MockWebServer()
    private val outbox = Outbox()
    private val settings = FakeSyncSettings()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Before fun setUp() { server.start() }
    @After fun tearDown() { scope.cancel(); server.shutdown() }

    private fun row(id: String, finished: Boolean = true) =
        PlayOutboxEntity(id, SourceType.PLEX, "t-$id", "Title", "Artist", null, 200_000, null, 0, 60_000, 0, 60_000, finished)
    private fun history(engine: RecordingEngine = RecordingEngine(), scope: CoroutineScope = this.scope,
        dispatcher: CoroutineDispatcher = Dispatchers.Default, now: () -> Long = { 0 }) =
        PlayHistory(Provider { engine }, { outbox }, PlaysClient(OkHttpClient()), settings,
            object : SyncNetwork { override val available = flowOf(true) }, scope, dispatcher, now, now)
    private fun configure() { settings.preferences.value = SyncPreferences(serverTarget = server.url("/").toString(), authToken = "secret") }
    private suspend fun awaitEmpty() { withTimeout(10_000) { outbox.rows.first { it.isEmpty() } } }

    @Test fun `plays left open by a killed process upload in the shared format`() = runBlocking {
        configure(); outbox.save(row("a", finished = false))
        server.enqueue(MockResponse().setBody("""{"accepted":1}"""))
        history().start(); awaitEmpty()
        val request = server.takeRequest()
        assertEquals("POST /v1/plays HTTP/1.1", request.requestLine)
        assertEquals("Bearer secret", request.getHeader("Authorization"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("test", body["client_id"]!!.jsonPrimitive.content)
        val play = body["plays"]!!.jsonArray.single().jsonObject
        assertEquals("plex", play["source"]!!.jsonPrimitive.content)
        assertEquals("t-a", play["track_id"]!!.jsonPrimitive.content)
        assertEquals("1970-01-01T00:01:00Z", play["ended_at"]!!.jsonPrimitive.content)
        assertEquals(60_000, play["listened_ms"]!!.jsonPrimitive.int)
    }

    @Test fun `plays stored by older versions leave without credentials`() = runBlocking {
        configure()
        outbox.save(row("a").copy(imageUrl = "http://me:FAKE-PASSWORD@plex:32400/library/metadata/7/thumb/1?X-Plex-Token=FAKE-PLEX-TOKEN"))
        outbox.save(row("b").copy(imageUrl = "http://plex:99999/thumb?X-Plex-Token=FAKE-PLEX-TOKEN"))
        outbox.save(row("c").copy(imageUrl = "content://media/audio/1?tag=2&token=FAKE-TOKEN"))
        outbox.save(row("d").copy(imageUrl = "content://user:FAKE-PASSWORD@media/audio/2"))
        server.enqueue(MockResponse().setBody("""{"accepted":4}"""))
        history().start(); awaitEmpty()
        val body = server.takeRequest().body.readUtf8()
        assertFalse(body, "FAKE" in body)
        val pictures = Json.parseToJsonElement(body).jsonObject["plays"]!!.jsonArray.map { it.jsonObject["image_url"]?.jsonPrimitive?.contentOrNull }
        assertEquals(listOf("http://plex:32400/library/metadata/7/thumb/1", null, "content://media/audio/1?tag=2", null), pictures)
    }

    @Test fun `only the refused play is dropped and the rest upload`() = runBlocking {
        configure(); listOf("a", "b", "c").forEach { outbox.save(row(it)) }
        val stored = java.util.concurrent.ConcurrentLinkedQueue<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val ids = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["plays"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
                if ("b" in ids) return MockResponse().setResponseCode(400).setBody("""{"error":{"code":"bad_request","message":"no"}}""")
                stored += ids
                return MockResponse().setBody("""{"accepted":${ids.size}}""")
            }
        }
        history().start(); awaitEmpty()
        assertEquals(setOf("a", "c"), stored.toSet())
    }

    @Test fun `errors that are not the server's own verdict keep the plays`() = runBlocking {
        configure(); outbox.save(row("a"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("<html>nginx</html>"))
        history().start()
        assertNotNull(server.takeRequest(10, java.util.concurrent.TimeUnit.SECONDS))
        delay(200)
        assertEquals(setOf("a"), outbox.rows.value.keys)
    }

    @Test fun `plays wait for a sync server to be set`() = runBlocking {
        outbox.save(row("a")); history().start(); delay(200)
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setBody("""{"accepted":1}""")); configure(); awaitEmpty()
    }

    @Test fun `a song is saved once it counts and a DJ break does not add to it`() = runTest {
        val engine = RecordingEngine()
        val songs = QueueOps.replace(QueueState(), listOf(track("a"), track("b")), 0, kotlin.random.Random(1), false, false)
        engine.queue.value = songs
        val uid = songs.current!!.uid
        history(engine, backgroundScope, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }.start()
        engine.player.value = PlayerState(PlaybackStateType.PLAYING, currentUid = uid, durationMs = 60_000)
        runCurrent(); advanceTimeBy(29_000); runCurrent()
        assertTrue(outbox.rows.value.isEmpty())
        advanceTimeBy(2_000); runCurrent()
        assertFalse(outbox.rows.value.values.single().finished)
        engine.player.value = engine.player.value.copy(activeBreak = ActiveBreak("x", 20_000)); runCurrent()
        advanceTimeBy(20_000)
        engine.queue.value = songs.copy(cursor = 1)
        engine.player.value = PlayerState(PlaybackStateType.PLAYING, currentUid = engine.queue.value.current!!.uid, durationMs = 60_000); runCurrent()
        val play = outbox.rows.value.values.single()
        assertTrue(play.finished)
        assertEquals("a", play.trackId)
        assertEquals(31_000L, play.listenedMs)
    }
}
