package com.anyplayer.android.sync

import androidx.lifecycle.viewModelScope

import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.settings.SyncPreferences
import com.anyplayer.android.data.transfer.MergePolicy
import com.anyplayer.android.playback.ChangeOrigin
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import org.junit.Assert.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultSyncEngineTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    @Before fun before() { server = MockWebServer(); server.start(); http = OkHttpClient() }
    @After fun after() {
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
        assertTrue(http.dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS))
        server.shutdown()
    }

    private fun preferences() = SyncPreferences(serverTarget = server.url("/").toString(), authToken = " Bearer secret ", syncPlaylists = false, syncProviderConfiguration = false, syncSettings = false)
    private inner class Fixture(
        scope: TestScope, preferences: SyncPreferences = preferences(), online: Boolean = false,
        playlistSource: com.anyplayer.android.data.playlists.PlaylistRepository? = null,
        /** False for a device whose first sync after the update to song pairs is still to come. */
        pairsRestored: Boolean = true,
        /** The same objects again stand for the app after a restart. */
        val base: FakeSyncBase = FakeSyncBase(), val config: FakeConfig = FakeConfig(),
    ) {
        /** Cancelled, this app is closed. */
        val scopeJob = Job(scope.backgroundScope.coroutineContext.job)
        val engine = FakeEngine()
        val settings = FakeSyncSettings(preferences)
        val playerSettings = FakePlayerSettings()
        val playlists = FakePlaylists()
        val network = MutableStateFlow(online)
        val backoffs = mutableListOf<Long>()
        val importStatus = SyncImportStatus()
        val imports = SyncImports(config, importStatus)
        val servers = mutableListOf<String>()
        val sync = DefaultSyncEngine(engine, settings, playerSettings, playlistSource ?: playlists, config, SyncClient(http),
            object : SyncNetwork { override val available = network }, scope.backgroundScope + scopeJob, StandardTestDispatcher(scope.testScheduler),
            { scope.testScheduler.currentTime }, { backoffs += it; it }, imports, base,
            config::inTransaction, { config.importReceipts[it] }, { config.importReceipts.clear(); config.importReceipts[it.target] = it },
            { config.beforeReceiptRemoval(); config.importReceipts.remove(it) },
            { target -> config.importReceipts.values.firstOrNull { it.target != target } },
            (playlistSource ?: playlists).customPlaylists, { servers })
        val target = syncBaseTarget(preferences)
        init { if (pairsRestored) runBlocking { base.markPairsRestored(target) } }
        suspend fun start() {
            server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
            sync.start()
            sync.state.first { it.status == "Sync pull complete." }
        }
    }
    /** Answers the question that is open now. */
    private val DefaultSyncEngine.openQuestion get() = checkNotNull(state.value.run { conflictQuestion ?: playlistQuestion })
    private fun DefaultSyncEngine.resolveConflict(useLocal: Boolean) = resolveConflict(openQuestion, useLocal)
    private fun DefaultSyncEngine.dismissConflict() = dismissConflict(openQuestion)

    @Test fun `playlist merge never collects Room Flow inside its transaction`() = runTest {
        val slow = object : com.anyplayer.android.data.playlists.PlaylistRepository by unused() {
            override val customPlaylists = flow<List<CustomPlaylist>> { awaitCancellation() }
        }
        val f = Fixture(this, preferences().copy(syncPlaylists = true), playlistSource = slow)
        server.enqueue(MockResponse().setBody("{\"version\":1,\"playlists\":[]}"))
        f.sync.start()
        f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
        assertEquals("Sync pull complete.", f.sync.state.value.status)
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals("/v1/snapshot", request().path)
    }

    @Test fun `editing persisted target cannot redirect automatic pushes without Connect`() = runTest {
        val f = Fixture(this)
        f.start(); request(); runCurrent()
        f.settings.update { it.copy(serverTarget = server.url("/unconfirmed").toString(), authToken = "unconfirmed") }
        server.enqueue(MockResponse().setBody("{}"))
        f.engine.setQueue(listOf(song)); runCurrent()
        val push = request()
        assertEquals("/v1/state/app-state", push.path)
        assertEquals("Bearer secret", push.getHeader("Authorization"))
    }

    @Test fun `healthy socket resets reconnect delay after each later drop`() = runTest {
        val f = Fixture(this, online = true)
        val connected = kotlinx.coroutines.channels.Channel<WebSocket>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        fun response() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { connected.trySend(webSocket) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        })
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        server.enqueue(response())
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        f.sync.start()
        repeat(2) {
            val socket = connected.receive()
            f.sync.state.first { it.realtimeConnected }
            advanceTimeBy(30_001); runCurrent()
            server.enqueue(response())
            server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
            socket.close(1000, "drop")
            f.sync.state.first { !it.realtimeConnected }
            runCurrent()
        }
        connected.receive()
        f.sync.state.first { it.realtimeConnected }
        assertEquals(listOf(1_000L, 1_000L), f.backoffs)
        f.network.value = false
        runCurrent()
    }

    @Test fun `short lived socket opens do not reset exponential backoff`() = runTest {
        val f = Fixture(this, online = true)
        val connected = kotlinx.coroutines.channels.Channel<WebSocket>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        fun response() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { connected.trySend(webSocket) }
        })
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        server.enqueue(response())
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        f.sync.start()
        repeat(3) {
            val socket = connected.receive()
            f.sync.state.first { it.realtimeConnected }
            server.enqueue(response())
            server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
            socket.close(1000, "immediate drop")
            f.sync.state.first { !it.realtimeConnected }
            runCurrent()
        }
        connected.receive()
        f.sync.state.first { it.realtimeConnected }
        assertEquals(listOf(1_000L, 2_000L, 4_000L), f.backoffs)
        f.network.value = false; runCurrent()
    }
    private suspend fun request() = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) ?: error("Expected sync request") }
    /** Let real OkHttp responses settle while advancing only the retry clock, never creating edits. */
    private suspend fun TestScope.awaitRequestCount(count: Int) = withContext(Dispatchers.Default) {
        withTimeout(5_000) {
            while (server.requestCount < count) {
                testScheduler.advanceTimeBy(2_001)
                testScheduler.runCurrent()
                delay(10)
            }
        }
    }
    private fun json(text: String) = AppJson.parseToJsonElement(text).jsonObject
    private fun appState(position: Long = 3_000, queue: List<Track> = listOf(song), current: Track = song): JsonObject = buildJsonObject {
        put("state", "playing"); put("volume", 50); put("shuffle", true); put("repeat_mode", "all"); put("position", position)
        put("current_track", AppJson.encodeToJsonElement(Track.serializer(), current))
        put("queue", JsonArray(queue.map { AppJson.encodeToJsonElement(Track.serializer(), it) }))
    }

    @Test fun `initial empty queue never pushes but later clearing does`() = runTest {
        val f = Fixture(this); f.start(); request(); runCurrent()
        f.engine.pause(); runCurrent(); advanceTimeBy(10_000); runCurrent()
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setBody("{}"))
        f.engine.setQueue(listOf(song)); runCurrent()
        val push = request()
        assertEquals("/v1/state/app-state", push.path)
        assertEquals("Bearer secret", push.getHeader("Authorization"))
        assertEquals("this-client", json(push.body.readUtf8()).string("client_id"))
        advanceTimeBy(2_001); runCurrent()
        server.enqueue(MockResponse().setBody("{}"))
        f.engine.setQueue(emptyList()); runCurrent()
        assertFalse(json(request().body.readUtf8())["data"]!!.jsonObject.containsKey("queue"))
    }

    @Test fun `SYNC and RESTORE changes never push even after echo window`() = runTest {
        val f = Fixture(this); f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
        f.start(); request(); runCurrent()
        f.engine.seekTo(8_000, ChangeOrigin.SYNC); f.engine.pause(ChangeOrigin.RESTORE)
        runCurrent(); advanceTimeBy(20_000); runCurrent()
        assertEquals(1, server.requestCount)
    }

    @Test fun `remote apply suppresses user echo for 3500 milliseconds`() = runTest {
        val f = Fixture(this); f.start(); request(); runCurrent()
        f.sync.applyAppState(appState())
        f.engine.setVolume(55); runCurrent(); advanceTimeBy(3_499); runCurrent()
        assertEquals(1, server.requestCount)
        advanceTimeBy(1); runCurrent()
        server.enqueue(MockResponse().setBody("{}"))
        f.engine.pause(); runCurrent()
        assertEquals("/v1/state/app-state", request().path)
    }

    @Test fun `apply preserves legacy command order and uses SYNC origin`() = runTest {
        val f = Fixture(this)
        f.sync.applyAppState(appState())
        assertEquals(listOf("volume:50", "shuffle:true", "repeat:ALL", "queue:false", "seek:3000", "play"), f.engine.calls)
        assertTrue(f.engine.origins.all { it == ChangeOrigin.SYNC })
        f.engine.calls.clear()
        f.sync.applyAppState(appState(position = 5_500))
        assertEquals(listOf("volume:50", "repeat:ALL", "play"), f.engine.calls)
        f.engine.calls.clear()
        f.sync.applyAppState(appState(position = 5_501))
        assertTrue("seek:5501" in f.engine.calls)
        assertFalse(f.engine.calls.any { it.startsWith("queue:") || it.startsWith("shuffle:") })
    }

    @Test fun `wire queue uses insertion order and unknown playback states stop`() = runTest {
        val f = Fixture(this)
        f.engine.setQueue(listOf(song, secondSong))
        f.engine.queue.value = f.engine.queue.value.copy(order = listOf(1, 0), cursor = 0, shuffle = true)
        val data = AppStateSyncPayload.capture(f.engine).toJson()
        assertEquals("stopped", data.string("state"))
        assertEquals(listOf("one", "two"), data["queue"]!!.jsonArray.map { it.jsonObject.string("id") })
        assertEquals("two", data["current_track"]!!.jsonObject.string("id"))
    }

    @Test fun `conflict detection respects each selected domain`() {
        val empty = SyncPreferences(syncAppState = false, syncPlaylists = false, syncProviderConfiguration = false, syncSettings = false)
        val samples = listOf(
            "app_state" to (appState() to empty.copy(syncAppState = true)),
            "playlists" to (JsonArray(listOf(JsonObject(emptyMap()))) to empty.copy(syncPlaylists = true)),
            "settings" to (json("{\"x\":true}") to empty.copy(syncSettings = true)),
            "provider_configuration" to (json("{\"plex\":{}}") to empty.copy(syncProviderConfiguration = true)),
        )
        for ((domain, pair) in samples) {
            val snapshot = buildJsonObject { put(domain, pair.first) }
            assertTrue(domain, DefaultSyncEngine.hasServerData(snapshot, pair.second))
            assertFalse(domain, DefaultSyncEngine.hasServerData(snapshot, empty))
        }
        assertFalse(DefaultSyncEngine.hasServerData(json("{\"app_state\":{\"current_track\":{},\"queue\":[]}}"), empty.copy(syncAppState = true)))
    }

    @Test fun `dismissing the connect conflict preserves local state and stops realtime and automatic pushes`() = runTest {
        val f = Fixture(this, online = true)
        val opened = CompletableDeferred<Unit>()
        server.enqueue(MockResponse().setBody(buildJsonObject { put("version", 2); put("app_state", appState()) }.toString()))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
        }))
        f.sync.connect()
        f.sync.state.first { it.conflictPending }
        assertEquals("Server already has synced data - choose which side to keep.", f.sync.state.value.status)
        opened.await()
        f.sync.state.first { it.realtimeConnected }
        f.sync.dismissConflict()
        assertEquals("Sync connect cancelled.", f.sync.state.value.status)
        assertTrue(f.engine.queue.value.entries.isEmpty())
        f.sync.state.first { !it.realtimeConnected }
        f.engine.setQueue(listOf(song)); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        assertEquals("/v1/ws", request().path)
        assertEquals("No reconnect or push after Cancel", 2, server.requestCount)
    }

    @Test fun `playlist overwrite requires confirmation and skips provider import too`() = runTest {
        val prefs = preferences().copy(syncAppState = false, syncPlaylists = true, syncProviderConfiguration = true)
        val f = Fixture(this, prefs)
        f.editLocalPlaylists("Local")
        server.enqueue(MockResponse().setBody("{\"version\":7,\"playlists\":[],\"provider_configuration\":{}}"))
        f.sync.pull()
        f.sync.state.first { it.status == "Sync cancelled: playlist overwrite requires confirmation." }
        assertTrue(f.config.imports.isEmpty())
        assertEquals(7L, f.sync.lastSyncVersion)
        server.enqueue(MockResponse().setBody("{\"version\":8,\"playlists\":[],\"provider_configuration\":{}}"))
        f.sync.resolveConflict(useLocal = false)
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(MergePolicy.REPLACE_ALL, f.config.imports.single().second)
        assertEquals("Only playlists were taken from version 8", 7L, f.sync.lastSyncVersion)
    }

    @Test fun `provider only import merges without deleting playlists and supports camelCase settings`() = runTest {
        val f = Fixture(this, preferences().copy(syncAppState = false, syncProviderConfiguration = true, syncSettings = true))
        server.enqueue(MockResponse().setBody("{\"version\":3,\"settings\":{\"audioNormalizationEnabled\":true,\"audioNormalizationStrictMode\":true},\"provider_configuration\":{}}"))
        f.sync.pull()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(MergePolicy.MERGE_KEEP_LOCAL, f.config.imports.single().second)
        assertTrue("normalization:true:true" in f.engine.calls)
        assertTrue(f.playerSettings.settings.value.normalizationEnabled)
        assertTrue(f.playerSettings.settings.value.normalizationStrict)
        assertEquals(3L, f.sync.lastSyncVersion)
    }

    @Test fun `since_version 304 is ignored and old own unknown events make no request`() = runTest {
        val f = Fixture(this, preferences().copy(syncSettings = true))
        f.start(); request()
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("app_state", 2, "this-client"))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("app_state", 1, "other"))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("unknown", 2, "other"))
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(304))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("settings", 2, "other"))
        assertEquals("/v1/snapshot?since_version=1", request().path)
        assertEquals(1L, f.sync.lastSyncVersion)
    }

    @Test fun `app state endpoint falls back to snapshot since version`() = runTest {
        val f = Fixture(this); f.start(); request()
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setBody(buildJsonObject { put("version", 4); put("app_state", appState()) }.toString()))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("app_state", 4, "other"))
        assertEquals("/v1/state/app-state", request().path)
        assertEquals("/v1/snapshot?since_version=1", request().path)
        assertEquals(song, f.engine.queue.value.current?.track)
        assertEquals(4L, f.sync.lastSyncVersion)
    }
    @Test fun `realtime domain updates never replay app state or unrelated domains`() = runTest {
        for (namespace in listOf("playlists", "settings", "provider_configuration")) {
            val prefs = preferences().copy(syncPlaylists = true, syncProviderConfiguration = true, syncSettings = true)
            val f = Fixture(this, prefs)
            f.editLocalPlaylists("Local")
            server.enqueue(MockResponse().setBody(buildJsonObject {
                put("version", 2); put("app_state", appState())
                put("settings", json("{\"audio_normalization_enabled\":true}"))
                put("playlists", JsonArray(emptyList()))
                put("provider_configuration", JsonObject(emptyMap()))
            }.toString()))
            f.sync.receiveUpdate(prefs, SyncUpdate(namespace, 2, "other"))
            assertTrue(f.engine.queue.value.entries.isEmpty())
            assertFalse(f.engine.calls.any { it.startsWith("seek:") || it == "play" })
            assertFalse(f.sync.state.value.status.contains("confirmation"))
            assertEquals(namespace == "settings", f.playerSettings.settings.value.normalizationEnabled)
            assertEquals(if (namespace == "provider_configuration") 1 else 0, f.config.imports.size)
            request()
        }
    }

    @Test fun `startup duration and anchor updates do not veto remote state`() = runTest {
        val f = Fixture(this)
        val fetchStarted = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                fetchStarted.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                return MockResponse().setBody(buildJsonObject { put("version", 9); put("app_state", appState()) }.toString())
            }
        }
        f.sync.start(); fetchStarted.await()
        f.engine.player.value = f.engine.player.value.copy(durationMs = 100_000, anchorElapsedRealtimeMs = 300)
        release.countDown()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(song, f.engine.queue.value.current?.track)
    }

    @Test fun `startup pull does not rewind local changes during fetch`() = runTest {
        val f = Fixture(this)
        val fetchStarted = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                fetchStarted.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                return MockResponse().setBody(buildJsonObject { put("version", 9); put("app_state", appState()) }.toString())
            }
        }
        f.sync.start(); fetchStarted.await()
        f.engine.setQueue(listOf(secondSong)); runCurrent()
        release.countDown()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(secondSong, f.engine.queue.value.current?.track)
        assertEquals(9L, f.sync.lastSyncVersion)
    }

    private fun remote(state: JsonObject, version: Long = 9) = MockResponse().setBody(buildJsonObject { put("version", version); put("app_state", state) }.toString())
    private fun pushedCurrentId(push: okhttp3.mockwebserver.RecordedRequest) =
        json(push.body.readUtf8())["data"]!!.jsonObject["current_track"]!!.jsonObject.string("id")

    @Test fun `transport changes merge without the queue until another write or a queue edit intervenes`() = runTest {
        val f = Fixture(this)
        f.start(); request(); runCurrent()
        fun stored(version: Long) = MockResponse().setBody("{\"version\":$version,\"namespace\":\"app_state\"}")
        suspend fun push(): Pair<String, JsonObject> = request().let { it.method!! to json(it.body.readUtf8()) }

        // Real PUT acknowledgements echo the state; version lookup must ignore nested fields.
        server.enqueue(MockResponse().setBody("""{"data":{"queue":[{"version":999}]},"version":5,"namespace":"app_state"}"""))
        f.engine.setQueue(listOf(song, secondSong)); runCurrent()
        val (firstMethod, first) = push()
        assertEquals("PUT", firstMethod)
        assertEquals(2, first.getValue("data").jsonObject.getValue("queue").jsonArray.size)

        server.enqueue(stored(6))
        f.engine.pause(); runCurrent()
        val (mergeMethod, merge) = push()
        assertEquals("PATCH", mergeMethod)
        assertEquals(5L, merge.number("expected_version"))
        val mergeData = merge.getValue("data").jsonObject
        assertFalse("queue" in mergeData)
        assertEquals("paused", mergeData.string("state"))
        assertEquals("one", mergeData.getValue("current_track").jsonObject.string("id"))
        assertEquals(appStateSignature(song, listOf(song, secondSong), false, "off"), f.base.values.value[SyncBase.APP_STATE to f.target])

        // Another client wrote in between: the merge conflicts and the full state replaces it.
        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(stored(9))
        f.engine.seekTo(1_000); runCurrent()
        assertEquals("PATCH", push().first)
        val (retryMethod, retry) = push()
        assertEquals("PUT", retryMethod)
        assertEquals(2, retry.getValue("data").jsonObject.getValue("queue").jsonArray.size)

        // A merged document may exceed the server's size cap even when the full replacement fits.
        server.enqueue(MockResponse().setResponseCode(413))
        server.enqueue(stored(10))
        f.engine.seekTo(1_500); runCurrent()
        assertEquals("PATCH", push().first)
        assertEquals("PUT", push().first)

        // A queue edit always sends the queue.
        server.enqueue(stored(11))
        f.engine.playNext(secondSong); runCurrent()
        val (editMethod, edit) = push()
        assertEquals("PUT", editMethod)
        assertEquals(3, edit.getValue("data").jsonObject.getValue("queue").jsonArray.size)

        // A server without PATCH gets one probe, then only full pushes.
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(stored(12))
        f.engine.play(); runCurrent()
        assertEquals("PATCH", push().first)
        assertEquals("PUT", push().first)
        server.enqueue(stored(13))
        f.engine.setVolume(40); runCurrent()
        assertEquals("PUT", push().first)
    }

    @Test fun `transport after detected server rollback sends the whole queue`() = runTest {
        val f = Fixture(this)
        f.start(); request()
        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.engine.setQueue(listOf(song, secondSong))
        assertEquals("PUT", request().method)
        f.base.values.first { (SyncBase.APP_STATE to f.target) in it }

        // The snapshot rolls back from 6 to 5, reusing the exact PUT acknowledgement version.
        // An app-state update is absent from this response, so local entries stay unchanged.
        f.base.recordVersion(f.target, 6)
        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.sync.pull()
        assertEquals("/v1/snapshot", request().path)
        f.sync.state.first { !it.inProgress }
        assertEquals(5L, f.sync.lastSyncVersion)

        server.enqueue(MockResponse().setBody("""{"version":6}"""))
        f.engine.seekTo(2_000); runCurrent(); advanceTimeBy(2_001)
        val write = request()
        assertEquals("PUT", write.method)
        assertEquals(2, json(write.body.readUtf8()).getValue("data").jsonObject.getValue("queue").jsonArray.size)
    }

    @Test fun `explicit keep local replaces a different queue at a reused server version`() = runTest {
        val f = Fixture(this)
        f.start(); request()
        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.engine.setQueue(listOf(song, secondSong), startIndex = 1)
        assertEquals("PUT", request().method)
        f.base.values.first { (SyncBase.APP_STATE to f.target) in it }

        server.enqueue(remote(appState(queue = listOf(song)), version = 5))
        f.sync.connect()
        assertEquals("/v1/snapshot", request().path)
        f.sync.state.first { it.conflictPending && !it.inProgress }
        // The choice is carried out only while the server can be read.
        server.enqueue(remote(appState(queue = listOf(song)), version = 5))
        server.enqueue(MockResponse().setBody("""{"version":6}"""))
        f.sync.resolveConflict(useLocal = true); runCurrent(); advanceTimeBy(2_001)
        assertEquals("/v1/snapshot", request().path)
        val write = request()
        assertEquals("PUT", write.method)
        assertEquals("two", pushedCurrentId(write))
        assertEquals("Pushed local data to server.", f.sync.state.first { !it.inProgress }.status)
    }

    @Test fun `blank Connect invalidates the previous targets queue proof`() = runTest {
        val f = Fixture(this)
        f.start(); request()
        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.engine.setQueue(listOf(song, secondSong))
        assertEquals("PUT", request().method)
        f.base.values.first { (SyncBase.APP_STATE to f.target) in it }

        f.settings.update { it.copy(serverTarget = "") }
        f.sync.connect(); runCurrent()
        f.sync.state.first { it.status == "Sync server target is not set." && !it.inProgress }
        server.enqueue(MockResponse().setBody("""{"version":6}"""))
        f.engine.seekTo(2_000); runCurrent(); advanceTimeBy(2_001)
        assertEquals("PUT", request().method)
    }

    @Test fun `failed Connect retries an interrupted patch against the restored account`() = runTest {
        val f = Fixture(this)
        f.start(); request()
        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.engine.setQueue(listOf(song, secondSong))
        assertEquals("PUT", request().method)
        f.base.values.first { (SyncBase.APP_STATE to f.target) in it }
        advanceTimeBy(2_001)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setBody("""{"version":6}"""))
        f.engine.seekTo(2_000)
        assertEquals("PATCH", request().method)
        f.settings.update { it.copy(serverTarget = "") }
        f.sync.connect()

        val replacement = request()
        assertEquals("PUT", replacement.method)
        val data = json(replacement.body.readUtf8()).getValue("data").jsonObject
        assertEquals(2_000L, data.number("position"))
        assertEquals(2, data.getValue("queue").jsonArray.size)
    }

    @Test fun `failed Connect also retries a write interrupted before choosing its HTTP method`() = runTest {
        val f = Fixture(this)
        f.start(); request()
        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.engine.setQueue(listOf(song, secondSong))
        assertEquals("PUT", request().method)
        f.base.values.first { (SyncBase.APP_STATE to f.target) in it }
        advanceTimeBy(2_001)

        f.settings.update { it.copy(serverTarget = "") }
        f.settings.beforeClientId = {
            f.settings.beforeClientId = {}
            f.sync.connect()
        }
        server.enqueue(MockResponse().setBody("""{"version":6}"""))
        f.engine.seekTo(2_000)
        val replacement = request()
        assertEquals("PUT", replacement.method)
        assertEquals(2_000L, json(replacement.body.readUtf8()).getValue("data").jsonObject.number("position"))
    }

    @Test fun `socket loss during an unanswered patch retries with the whole queue`() = runTest {
        val f = Fixture(this, online = true)
        val connected = CompletableDeferred<WebSocket>()
        server.enqueue(MockResponse().setBody("""{"version":1}"""))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { connected.complete(webSocket) }
        }))
        server.enqueue(MockResponse().setBody("""{"version":1}"""))
        f.sync.start()
        f.sync.state.first { it.realtimeConnected }
        repeat(3) { request() }

        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.engine.setQueue(listOf(song, secondSong))
        assertEquals("PUT", request().method)
        f.base.values.first { (SyncBase.APP_STATE to f.target) in it }
        advanceTimeBy(2_001)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setBody("""{"version":6}"""))
        f.engine.seekTo(2_000)
        assertEquals("PATCH", request().method)
        connected.await().close(1000, "restart")
        f.sync.state.first { !it.realtimeConnected }
        // Keep this case in the disconnected window, independent of virtual backoff timing.
        f.network.value = false
        runCurrent()
        // The old request has no response; the socket callback must cancel it rather than
        // wait for its HTTP timeout before replacing the server state.
        val write = request()
        assertEquals("PUT", write.method)
        assertEquals(2, json(write.body.readUtf8()).getValue("data").jsonObject.getValue("queue").jsonArray.size)
    }

    @Test fun `socket close invalidates queue proof during a realtime read`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        http = http.newBuilder().addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (chain.request().method == "GET" && chain.request().url.encodedPath == "/v1/state/app-state") {
                check(release.await(5, TimeUnit.SECONDS))
            }
            response
        }.build()
        val f = Fixture(this, online = true)
        val connected = CompletableDeferred<WebSocket>()
        server.enqueue(MockResponse().setBody("""{"version":1}"""))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { connected.complete(webSocket) }
        }))
        server.enqueue(MockResponse().setBody("""{"version":1}"""))
        f.sync.start()
        f.sync.state.first { it.realtimeConnected }
        repeat(3) { request() }

        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.engine.setQueue(listOf(song, secondSong))
        val sharedState = json(request().body.readUtf8()).getValue("data")
        f.base.values.first { (SyncBase.APP_STATE to f.target) in it }
        f.engine.queue.value = f.engine.queue.value.copy(cursor = 1)
        advanceTimeBy(2_001)

        // Reconciliation will push the changed local cursor as soon as the HTTP read completes.
        server.enqueue(MockResponse().setBody("""{"version":5,"data":$sharedState}"""))
        server.enqueue(MockResponse().setBody("""{"version":6}"""))
        val socket = connected.await()
        try {
            socket.send("""{"event_type":"state_updated","namespace":"app_state","version":5,"source_client_id":"other"}""")
            assertEquals("GET", request().method)
            socket.close(1000, "restarting")
            val disconnected = withContext(Dispatchers.Default) {
                withTimeoutOrNull(3_000) { f.sync.state.first { !it.realtimeConnected } }
            }
            assertNotNull("Socket loss must be observed before the pending HTTP read completes", disconnected)
        } finally {
            release.countDown()
        }
        val write = request()
        assertEquals("PUT", write.method)
        assertEquals("two", pushedCurrentId(write))
    }

    @Test fun `failed fallback does not reuse a rejected patch base`() = runTest {
        val f = Fixture(this)
        f.start(); request()
        server.enqueue(MockResponse().setBody("""{"version":5}"""))
        f.engine.setQueue(listOf(song, secondSong))
        assertEquals("PUT", request().method)
        f.base.values.first { (SyncBase.APP_STATE to f.target) in it }

        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(MockResponse().setResponseCode(503))
        f.engine.seekTo(1_000); runCurrent(); advanceTimeBy(2_001)
        assertEquals("PATCH", request().method)
        assertEquals("PUT", request().method)

        server.enqueue(MockResponse().setBody("""{"version":8}"""))
        f.engine.seekTo(2_000); runCurrent()
        awaitRequestCount(5)
        assertEquals("PUT", request().method)
    }

    @Test fun `successful write with truncated acknowledgement cannot seed a patch`() = runTest {
        server.enqueue(MockResponse().setBody("""{"version":5,"data":"${"x".repeat(4_096)}"}""")
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        val result = withContext(Dispatchers.IO) {
            SyncClient(http).pushVersioned(preferences(), "app-state", "this-client", appState())
        }
        assertEquals(WriteResult.Stored(null), result)
    }

    @Test fun `startup pushes playback changed since the last sync instead of rewinding to the unchanged server copy`() = runTest {
        val f = Fixture(this)
        // The server still holds what this device last pushed; playback moved on while it was unreachable.
        f.base.values.value = mapOf((SyncBase.APP_STATE to f.target) to appStateSignature(song, listOf(song), true, "all"))
        f.engine.setQueue(listOf(song, secondSong), startIndex = 1, origin = ChangeOrigin.RESTORE)
        server.enqueue(remote(appState()))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(secondSong, f.engine.queue.value.current?.track)
        assertEquals("/v1/snapshot", request().path)
        val push = request()
        assertEquals("/v1/state/app-state", push.path)
        assertEquals("two", pushedCurrentId(push))
    }

    @Test fun `startup applies server state another client changed even when local playback changed too`() = runTest {
        val f = Fixture(this)
        f.base.values.value = mapOf((SyncBase.APP_STATE to f.target) to appStateSignature(secondSong, listOf(secondSong), false, "off"))
        f.engine.setQueue(listOf(song, secondSong), startIndex = 1, origin = ChangeOrigin.RESTORE)
        server.enqueue(remote(appState()))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(song, f.engine.queue.value.current?.track)
        assertEquals(appStateSignature(song, listOf(song), true, "all"), f.base.values.value[SyncBase.APP_STATE to f.target])
    }

    @Test fun `startup never replaces playback already running locally`() = runTest {
        val f = Fixture(this)
        f.engine.setQueue(listOf(secondSong), origin = ChangeOrigin.RESTORE)
        f.engine.player.value = f.engine.player.value.copy(status = PlaybackStateType.PLAYING, playRequested = true)
        server.enqueue(remote(appState()))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(secondSong, f.engine.queue.value.current?.track)
        assertFalse("pause" in f.engine.calls)
        request()
        assertEquals("two", pushedCurrentId(request()))
    }

    @Test fun `realtime republish of the last synced state answers with unpushed local playback`() = runTest {
        val f = Fixture(this); f.start(); request(); runCurrent()
        server.enqueue(MockResponse().setBody("{}"))
        f.engine.setQueue(listOf(song)); runCurrent()
        request()
        f.base.values.first { it[SyncBase.APP_STATE to f.target] != null }
        advanceTimeBy(2_001); runCurrent()
        // Server unreachable: the next change is not stored remotely.
        server.enqueue(MockResponse().setResponseCode(503))
        f.engine.setQueue(listOf(song, secondSong), startIndex = 1); runCurrent()
        request()
        val stale = buildJsonObject {
            put("state", "paused"); put("shuffle", false); put("repeat_mode", "off")
            put("current_track", AppJson.encodeToJsonElement(Track.serializer(), song))
            put("queue", JsonArray(listOf(AppJson.encodeToJsonElement(Track.serializer(), song))))
        }
        server.enqueue(MockResponse().setBody(buildJsonObject { put("version", 5); put("data", stale) }.toString()))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("app_state", 5, "other"))
        assertEquals(secondSong, f.engine.queue.value.current?.track)
        assertFalse("pause" in f.engine.calls)
        assertEquals("/v1/state/app-state", request().path)
        val push = request()
        assertEquals("PUT", push.method)
        assertEquals("two", pushedCurrentId(push))
    }

    @Test fun `websocket filters malformed frames and fetches app state only for remote event`() = runTest {
        val f = Fixture(this, online = true)
        val socketReady = CompletableDeferred<WebSocket>()
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { socketReady.complete(webSocket) }
        }))
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        f.sync.start()
        val socket = socketReady.await()
        f.sync.state.first { it.realtimeConnected }
        server.enqueue(MockResponse().setBody(buildJsonObject { put("version", 2); put("data", appState()) }.toString()))
        socket.send("not json")
        socket.send("{\"event_type\":\"hello\",\"namespace\":\"app_state\",\"version\":2}")
        socket.send("{\"event_type\":\"state_updated\",\"namespace\":\"app_state\",\"version\":2,\"source_client_id\":\"this-client\"}")
        socket.send("{\"event_type\":\"state_updated\",\"namespace\":\"app_state\",\"version\":1}")
        socket.send("{\"event_type\":\"state_updated\",\"namespace\":\"app_state\",\"version\":2,\"source_client_id\":\"other\"}")
        f.engine.queue.first { it.current?.track == song }
        assertEquals("/v1/snapshot", request().path)
        assertEquals("/v1/ws", request().path)
        assertEquals("/v1/snapshot", request().path)
        assertEquals("/v1/state/app-state", request().path)
        assertEquals(4, server.requestCount)
    }

    @Test fun `realtime open stores playback started while sync was connecting instead of rewinding it`() = runTest {
        val f = Fixture(this, online = true)
        val releaseStartup = java.util.concurrent.CountDownLatch(1)
        val socketReady = CompletableDeferred<WebSocket>()
        val stored = java.util.concurrent.atomic.AtomicReference(JsonObject(emptyMap()))
        val snapshots = java.util.concurrent.atomic.AtomicInteger()
        // A server holding whatever app state was last stored, like the real one.
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.path == "/v1/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { socketReady.complete(webSocket) }
                })
                request.path == "/v1/state/app-state" && request.method == "PUT" -> {
                    stored.set(json(request.body.readUtf8())["data"]!!.jsonObject)
                    MockResponse().setBody("{}")
                }
                else -> {
                    if (snapshots.getAndIncrement() == 0) releaseStartup.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody(buildJsonObject { put("version", 1); put("app_state", stored.get()) }.toString())
                }
            }
        }
        f.sync.start(); runCurrent()
        // The car starts playback while the startup pull is still in flight, before any push is possible.
        f.engine.setQueue(listOf(song)); f.engine.play(ChangeOrigin.USER); runCurrent()
        releaseStartup.countDown()
        socketReady.await()
        f.sync.state.first { it.realtimeConnected }
        assertEquals(song, f.engine.queue.value.current?.track)
        assertEquals(song.id, stored.get()["current_track"]!!.jsonObject.string("id"))
    }

    @Test fun `realtime open never seeks live playback back to the position it last pushed`() = runTest {
        val f = Fixture(this, online = true)
        val stored = java.util.concurrent.atomic.AtomicReference(JsonObject(emptyMap()))
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.path == "/v1/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
                request.path == "/v1/state/app-state" && request.method == "PUT" -> {
                    // The song plays on for 20 s while the server takes its time over the write.
                    stored.set(JsonObject(json(request.body.readUtf8())["data"]!!.jsonObject + ("position" to JsonPrimitive(3_000))))
                    f.engine.player.value = f.engine.player.value.copy(anchorPositionMs = 23_000)
                    MockResponse().setBody("{}")
                }
                else -> MockResponse().setBody(buildJsonObject { put("version", 1); put("app_state", stored.get()) }.toString())
            }
        }
        f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
        f.engine.player.value = f.engine.player.value.copy(status = PlaybackStateType.PLAYING, playRequested = true)
        f.sync.start()
        f.sync.state.first { it.realtimeConnected }
        assertEquals(song.id, stored.get()["current_track"]!!.jsonObject.string("id"))
        assertEquals("seeked back while playing: ${f.engine.calls}", 23_000L, f.engine.positionMs())
    }

    @Test fun `remote conflict resolution confirms playlist overwrite`() = runTest {
        val f = Fixture(this, preferences().copy(syncPlaylists = true))
        f.editLocalPlaylists("Local")
        val remote = buildJsonObject { put("version", 4); put("app_state", appState()); put("playlists", JsonArray(emptyList())) }.toString()
        server.enqueue(MockResponse().setBody(remote))
        f.sync.connect()
        f.sync.state.first { it.conflictPending }
        server.enqueue(MockResponse().setBody(remote))
        f.sync.resolveConflict(false)
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(song, f.engine.queue.value.current?.track)
        assertEquals(MergePolicy.REPLACE_ALL, f.config.imports.single().second)
        assertFalse(f.sync.state.value.conflictPending)
    }

    @Test fun `local conflict resolution exports each selected domain`() = runTest {
        val f = Fixture(this, preferences().copy(syncSettings = true, syncPlaylists = true, syncProviderConfiguration = true))
        f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
        f.editLocalPlaylists("Phone")
        repeat(2) { server.enqueue(MockResponse().setBody("{\"version\":3,\"settings\":{\"existing\":true}}")) }
        f.sync.connect()
        f.sync.state.first { it.conflictPending }
        request()
        repeat(4) { server.enqueue(MockResponse().setBody("{}")) }
        f.sync.resolveConflict(true)
        f.sync.state.first { it.status == "Pushed local data to server." }
        assertEquals("/v1/snapshot", request().path)
        val requests = List(4) { request() }
        assertEquals(setOf("/v1/state/app-state", "/v1/state/settings", "/v1/state/playlists", "/v1/state/provider-configuration"), requests.map { it.path }.toSet())
        requests.forEach { assertEquals("this-client", json(it.body.readUtf8()).string("client_id")) }
    }

    @Test fun `offline realtime waits for connectivity and credentials restart only on connect`() = runTest {
        val f = Fixture(this)
        f.start(); request(); runCurrent()
        assertEquals(1, server.requestCount)
        val connected = kotlinx.coroutines.channels.Channel<WebSocket>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        fun socketResponse() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { connected.trySend(webSocket) }
        })
        server.enqueue(socketResponse())
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        f.network.value = true
        connected.receive()
        f.sync.state.first { it.realtimeConnected }
        assertEquals("/v1/ws", request().path)
        assertEquals("/v1/snapshot", request().path)
        f.settings.update { it.copy(authToken = "replacement") }
        runCurrent()
        assertEquals(3, server.requestCount)
        server.enqueue(MockResponse().setBody("{\"version\":2,\"app_state\":{}}"))
        server.enqueue(socketResponse())
        server.enqueue(MockResponse().setBody("{\"version\":2,\"app_state\":{}}"))
        f.sync.connect()
        connected.receive()
        f.sync.state.first { it.realtimeConnected }
        assertEquals("/v1/snapshot", request().path)
        assertEquals("Bearer replacement", request().getHeader("Authorization"))
        assertEquals("/v1/snapshot", request().path)
        f.network.value = false; runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals(6, server.requestCount)
    }

    @Test fun `discrete changes coalesce at least two seconds apart without periodic pushes`() = runTest {
        val f = Fixture(this)
        f.start(); request(); runCurrent()
        val pushTimes = kotlinx.coroutines.channels.Channel<Long>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                pushTimes.trySend(testScheduler.currentTime)
                return MockResponse().setBody("{}")
            }
        }
        f.engine.setQueue(listOf(song)); runCurrent()
        val firstTime = pushTimes.receive()
        f.engine.setVolume(25); f.engine.seekTo(12_345); f.engine.pause(); runCurrent()
        advanceTimeBy(1_999); runCurrent()
        assertEquals(2, server.requestCount)
        advanceTimeBy(2_001); runCurrent()
        val secondTime = pushTimes.receive()
        assertTrue(secondTime - firstTime >= 2_000)
        request()
        val payload = json(request().body.readUtf8())["data"]!!.jsonObject
        assertEquals(12_345L, payload.number("position"))
        assertEquals(25L, payload.number("volume"))
        assertEquals("paused", payload.string("state"))
        advanceTimeBy(120_000); runCurrent()
        assertEquals(3, server.requestCount)
    }

    private fun playlistsJson(name: String) = buildJsonArray {
        addJsonObject {
            putJsonObject("playlist") {
                put("id", "p1"); put("name", name); put("created_at", 1); put("updated_at", 1)
                put("track_count", 0); put("playlist_type", "standard")
            }
            putJsonArray("tracks") {}
            putJsonArray("union_sources") {}
        }
    }
    private fun playlistSnapshot(playlists: JsonElement, version: Long = 1) =
        MockResponse().setBody(buildJsonObject { put("version", version); put("playlists", playlists) }.toString())
    private fun playlistPreferences() = preferences().copy(syncAppState = false, syncPlaylists = true)
    /** Local playlists now export as [name]; a new list value stands in for Room's re-emission after the write. */
    private fun Fixture.editLocalPlaylists(name: String) {
        config.playlists = playlistsJson(name)
        playlists.customPlaylists.value = listOf(localPlaylist.copy(name = name))
    }
    private suspend fun Fixture.connectToEmptyServer() {
        val anyPlaylists = config.playlists.jsonArray.isNotEmpty()
        server.enqueue(MockResponse().setBody("{\"version\":1}"))
        if (anyPlaylists) server.enqueue(MockResponse().setBody("{}"))
        sync.connect()
        sync.state.first { it.status == "Connected. Pushed local data to server." }
        assertEquals("/v1/snapshot", request().path)
        if (anyPlaylists) assertEquals("/v1/state/playlists", request().path)
    }

    @Test fun `local playlist edits push coalesced at least two seconds after the previous push`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.editLocalPlaylists("Phone")
        f.connectToEmptyServer()
        runCurrent()
        val pushes = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.method == "GET") return playlistSnapshot(playlistsJson("Phone"), version = 2)
                pushes.trySend(request.path + " " + request.body.readUtf8())
                return MockResponse().setBody("{}")
            }
        }
        f.editLocalPlaylists("One"); runCurrent()
        f.editLocalPlaylists("Two"); runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertEquals("Throttled behind the Connect push", 2, server.requestCount)
        advanceTimeBy(1_001); runCurrent()
        val (path, body) = pushes.receive().split(" ", limit = 2)
        assertEquals("/v1/state/playlists", path)
        assertEquals(playlistsJson("Two"), json(body)["data"])
        f.base.values.first { it[SyncBase.PLAYLISTS to f.target] == playlistsSignature(playlistsJson("Two")) }
        // Room re-emits without an export change: the base filters it.
        f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Re-emitted"))
        advanceTimeBy(120_000); runCurrent()
        assertEquals(4, server.requestCount)
    }

    @Test fun `realtime playlist import is never echoed back`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.connectToEmptyServer()
        server.enqueue(playlistSnapshot(playlistsJson("Desktop"), version = 2))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 2, "other"))
        assertEquals("/v1/snapshot?since_version=0", request().path)
        assertEquals(MergePolicy.REPLACE_ALL, f.config.imports.single().second)
        f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Desktop"))
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertEquals(2, server.requestCount)
    }

    @Test fun `local normalization changes push the settings namespace and applied remote settings are not echoed`() = runTest {
        val f = Fixture(this, preferences().copy(syncAppState = false, syncSettings = true))
        server.enqueue(MockResponse().setBody("{\"version\":1,\"settings\":{\"audio_normalization_enabled\":true}}"))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        request()
        assertTrue(f.playerSettings.settings.value.normalizationEnabled)
        runCurrent(); advanceTimeBy(10_000); runCurrent()
        assertEquals("Applied remote settings are not pushed back", 1, server.requestCount)
        f.playerSettings.update { it.copy(aiDjEnabled = true) }
        runCurrent(); advanceTimeBy(10_000); runCurrent()
        assertEquals("Settings outside the namespace never push", 1, server.requestCount)
        server.enqueue(MockResponse().setBody("{}"))
        f.playerSettings.update { it.copy(normalizationEnabled = false) }; runCurrent()
        val push = request()
        assertEquals("/v1/state/settings", push.path)
        assertEquals(settingsJson(false, false), json(push.body.readUtf8())["data"])
    }

    /** Local playlists export as [local]; this device and the server last agreed on [base]. */
    private fun Fixture.syncedPlaylists(base: String, local: String) {
        this.base.values.value += (SyncBase.PLAYLISTS to target) to playlistsSignature(playlistsJson(base))
        editLocalPlaylists(local)
    }
    private fun Fixture.playlistBase() = base.values.value[SyncBase.PLAYLISTS to target]

    @Test fun `startup merge silently applies playlists only the server changed`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists(base = "Base", local = "Base")
        server.enqueue(playlistSnapshot(playlistsJson("Desktop")))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(listOf(MergePolicy.REPLACE_ALL), f.config.imports.map { it.second })
        assertEquals(playlistsJson("Desktop"), f.config.playlists)
        assertEquals(playlistsSignature(playlistsJson("Desktop")), f.playlistBase())
        f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Desktop"))
        runCurrent(); advanceTimeBy(10_000); runCurrent()
        assertEquals("The applied import is never pushed back", 1, server.requestCount)
    }

    @Test fun `startup merge pushes playlists only this device changed`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists(base = "Base", local = "Phone")
        server.enqueue(playlistSnapshot(playlistsJson("Base")))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals("/v1/snapshot", request().path)
        val push = request()
        assertEquals("/v1/state/playlists", push.path)
        assertEquals(playlistsJson("Phone"), json(push.body.readUtf8())["data"])
        assertTrue(f.config.imports.isEmpty())
        assertEquals(playlistsSignature(playlistsJson("Phone")), f.playlistBase())
    }

    @Test fun `startup merge with both sides changed still asks and holds automatic pushes until confirmed`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists(base = "Base", local = "Phone")
        server.enqueue(playlistSnapshot(playlistsJson("Desktop")))
        f.sync.start()
        f.sync.state.first { it.status == "Sync cancelled: playlist overwrite requires confirmation." }
        assertEquals("/v1/snapshot", request().path)
        assertTrue(f.config.imports.isEmpty())
        val first = f.sync.openQuestion
        repeat(2) { server.enqueue(playlistSnapshot(playlistsJson("Desktop"), version = 2)) }
        f.editLocalPlaylists("Phone again")
        runCurrent(); advanceTimeBy(10_000); runCurrent()
        // The question was about "Phone", so there is a new one about "Phone again".
        val second = f.sync.state.first { it.playlistQuestion != null && it.playlistQuestion != first }.playlistQuestion!!
        assertEquals("/v1/snapshot", request().path)
        runCurrent(); advanceTimeBy(10_000); runCurrent()
        assertEquals("No automatic push may bypass the pending confirmation", 2, server.requestCount)
        f.sync.resolveConflict(first, useLocal = false); runCurrent()
        assertEquals(second, f.sync.openQuestion)
        assertEquals(playlistsJson("Phone again"), f.config.playlists)
        f.sync.resolveConflict(second, useLocal = false)
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals("/v1/snapshot", request().path)
        assertEquals(playlistsJson("Desktop"), f.config.playlists)
        server.enqueue(playlistSnapshot(playlistsJson("Desktop"), version = 2))
        server.enqueue(MockResponse().setBody("{}"))
        f.editLocalPlaylists("After confirming"); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        assertEquals(playlistsJson("After confirming"), json(request().body.readUtf8())["data"])
    }

    @Test fun `realtime merge with both sides changed asks before either copy is replaced`() = runTest {
        for (useLocal in listOf(true, false)) {
            val store = PlaylistServer(playlistsJson("Desktop")).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            f.syncedPlaylists(base = "Base", local = "Phone")
            repeat(2) { f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", store.version, "other")) }
            assertTrue(f.sync.state.value.playlistConfirmationRequired)
            assertTrue(store.puts.isEmpty())
            assertTrue(f.config.imports.isEmpty())
            f.sync.resolveConflict(useLocal)
            f.sync.state.first { !it.playlistSyncPaused }
            assertEquals(playlistsJson(if (useLocal) "Phone" else "Desktop"), store.playlists)
            assertEquals(store.playlists, f.config.playlists)
            assertEquals(playlistsSignature(store.playlists), f.playlistBase())
        }
    }

    /** No pairs anywhere: the edit of another device must not vanish either, whatever brings it to light. */
    @Test fun editsOnBothSidesAlwaysAskWhateverTheOccasion() = runTest {
        for (occasion in listOf("notice", "upload check", "retry", "start", "reconnect")) {
            val store = PlaylistServer(playlistsJson("Base"))
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    if (request.path == "/v1/ws") MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}) else store.dispatch(request)
            }
            var f = Fixture(this, playlistPreferences())
            f.agreeOn("Base"); runCurrent()
            if (occasion == "retry") { store.refuse = true; f.editLocalPlaylists("Phone"); settleUntil { store.puts.isNotEmpty() }; store.refuse = false; store.puts.clear() }
            store.edit(playlistsJson("Desktop"))
            when (occasion) {
                "notice" -> { f.config.playlists = playlistsJson("Phone"); f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", store.version, "other")) }
                "upload check" -> f.editLocalPlaylists("Phone")
                "start" -> { f.scopeJob.cancelAndJoin(); f.config.playlists = playlistsJson("Phone"); f = f.restarted(this) }
                "reconnect" -> { f.config.playlists = playlistsJson("Phone"); f.network.value = true }
            }
            settleUntil { f.sync.state.value.playlistConfirmationRequired }
            // An upload that was under way before is refused by its version.
            if (occasion != "retry") assertTrue(occasion, store.puts.isEmpty())
            assertEquals(occasion, playlistsJson("Desktop"), store.playlists)
            assertEquals(occasion, playlistsJson("Phone"), f.config.playlists)
            f.network.value = false
            f.sync.resolveConflict(useLocal = true)
            settleUntil { !f.sync.state.value.playlistSyncPaused }
            assertEquals(occasion, playlistsJson("Phone"), store.playlists)
            // One-sided edits are silent again.
            f.editLocalPlaylists("Later")
            settleUntil { store.playlists == playlistsJson("Later") }
            assertFalse(occasion, f.sync.state.value.playlistConfirmationRequired)
            f.scopeJob.cancelAndJoin()
        }
    }

    @Test fun `realtime merge applies or pushes whichever side alone changed since the base`() = runTest {
        data class Case(val local: String, val remote: String, val imported: String?, val pushed: String?)
        val cases = listOf(Case("Base", "Desktop", imported = "Desktop", pushed = null), Case("Phone", "Base", imported = null, pushed = "Phone"),
            Case("Base", "Base", imported = null, pushed = null))
        for (case in cases) {
            val f = Fixture(this, playlistPreferences())
            f.syncedPlaylists(base = "Base", local = case.local)
            server.enqueue(playlistSnapshot(playlistsJson(case.remote), version = 2))
            if (case.pushed != null) server.enqueue(MockResponse().setBody("{}"))
            f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 2, "other"))
            assertEquals("/v1/snapshot?since_version=0", request().path)
            assertEquals(case.toString(), listOfNotNull(case.imported).map(::playlistsJson),
                f.config.imports.map { it.first.jsonObject.getValue("custom_playlists") })
            case.pushed?.let { assertEquals(case.toString(), playlistsJson(it), json(request().body.readUtf8())["data"]) }
            assertEquals(case.toString(), playlistsSignature(playlistsJson(case.imported ?: case.pushed ?: "Base")), f.playlistBase())
        }
        assertEquals(4, server.requestCount)
    }

    @Test fun `first sync without a base keeps the overwrite guard on startup and realtime`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.editLocalPlaylists("Phone")
        server.enqueue(playlistSnapshot(playlistsJson("Desktop")))
        f.sync.start()
        f.sync.state.first { it.status == "Sync cancelled: playlist overwrite requires confirmation." }
        assertEquals("/v1/snapshot", request().path)
        val question = f.sync.openQuestion
        server.enqueue(playlistSnapshot(playlistsJson("Desktop")))
        f.editLocalPlaylists("Phone edit")
        runCurrent(); advanceTimeBy(10_000); runCurrent()
        assertEquals("only read, to ask about the edited playlists", "/v1/snapshot", request().path)
        f.sync.state.first { it.playlistQuestion != null && it.playlistQuestion != question }
        server.enqueue(playlistSnapshot(playlistsJson("Desktop edit"), version = 2))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 2, "other"))
        assertEquals("/v1/snapshot?since_version=1", request().path)
        assertTrue(f.config.imports.isEmpty())
        assertNull(f.playlistBase())
        assertEquals(3, server.requestCount)
    }

    @Test fun `realtime overwrite guard exposes persistent paused status until resolved`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists("Phone", "Phone")
        server.enqueue(playlistSnapshot(playlistsJson("Phone")))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }; request()
        server.enqueue(playlistSnapshot(JsonArray(emptyList()), version = 2))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 2, "other"))
        assertEquals("Playlist sync paused: confirm in Settings", f.sync.state.value.status)
        assertTrue(f.sync.state.value.playlistConfirmationRequired)
        f.settings.update { it.copy(syncPlaylists = false) }
        server.enqueue(MockResponse().setBody("{\"version\":3}"))
        f.sync.pull()
        f.sync.state.first { !it.inProgress }
        runCurrent()
        assertTrue("Pause remains visible after unrelated successful sync", f.sync.state.value.playlistSyncPaused)
        assertEquals(playlistsJson("Phone"), f.config.playlists)
    }

    @Test fun `cancel clears overwrite confirmation without disabling confirmed realtime`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists("Phone", "Phone")
        server.enqueue(playlistSnapshot(playlistsJson("Phone")))
        f.sync.start(); f.sync.state.first { it.status == "Sync pull complete." }; request()
        server.enqueue(playlistSnapshot(JsonArray(emptyList()), version = 2))
        f.sync.pull()
        f.sync.state.first { it.playlistConfirmationRequired }
        f.sync.dismissConflict()
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertTrue("Cancel must not silently resume destructive pushes", f.sync.state.value.playlistSyncPaused)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        request()
        f.network.value = true; runCurrent()
        assertEquals("/v1/ws", request().path)
        f.network.value = false; runCurrent()
    }

    @Test fun `keep local playlist choice pushes only playlists and resumes sync`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists("Phone", "Phone")
        server.enqueue(playlistSnapshot(playlistsJson("Phone")))
        f.sync.start(); f.sync.state.first { it.status == "Sync pull complete." }; request()
        server.enqueue(playlistSnapshot(JsonArray(emptyList()), version = 2))
        f.sync.pull()
        f.sync.state.first { it.playlistConfirmationRequired }; request()
        server.enqueue(playlistSnapshot(JsonArray(emptyList()), version = 2))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.resolveConflict(true); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        val push = withContext(Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }
        assertEquals("/v1/state/playlists", push?.path)
        f.sync.state.first { !it.inProgress }
        assertEquals(playlistsJson("Phone"), json(push!!.body.readUtf8())["data"])
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertFalse(f.sync.state.value.playlistSyncPaused)
        assertTrue(f.config.imports.isEmpty())
    }

    @Test fun `unchanged empty server accepts first offline playlist without confirmation`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.base.set(SyncBase.PLAYLISTS, f.target, playlistsSignature(JsonArray(emptyList())))
        f.editLocalPlaylists("First offline playlist")
        server.enqueue(playlistSnapshot(JsonArray(emptyList())))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.start()
        f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertEquals("Sync pull complete.", f.sync.state.value.status)
        assertEquals("/v1/snapshot", request().path)
        assertEquals(playlistsJson("First offline playlist"), json(request().body.readUtf8())["data"])
    }

    @Test fun `reset server never silently deletes agreed local playlists`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists(base = "Phone", local = "Phone")
        server.enqueue(playlistSnapshot(JsonArray(emptyList())))
        f.sync.start()
        f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
        assertEquals("Sync cancelled: playlist overwrite requires confirmation.", f.sync.state.value.status)
        assertEquals(playlistsJson("Phone"), f.config.playlists)
        assertTrue(f.config.imports.isEmpty())
    }

    @Test fun `changing account on same server cannot reuse previous playlist base`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists(base = "Phone", local = "Phone")
        f.settings.update { it.copy(authToken = "other") }
        server.enqueue(playlistSnapshot(playlistsJson("Other account")))
        f.sync.start()
        f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
        assertEquals("Sync cancelled: playlist overwrite requires confirmation.", f.sync.state.value.status)
        assertEquals(playlistsJson("Phone"), f.config.playlists)
    }

    @Test fun `a backwards server version invalidates the playlist merge base`() = runTest {
        val f = Fixture(this, playlistPreferences())
        server.enqueue(playlistSnapshot(playlistsJson("Phone"), version = 12))
        f.sync.pull()
        f.sync.state.first { it.status == "Sync pull complete." }
        request()
        f.playlists.customPlaylists.value = listOf(localPlaylist)
        server.enqueue(playlistSnapshot(playlistsJson("Restored backup"), version = 2))
        f.sync.pull()
        f.sync.state.first { it.status == "Sync cancelled: playlist overwrite requires confirmation." }
        assertEquals(playlistsJson("Phone"), f.config.playlists)
        assertEquals("Future events belong to the restored server's version sequence", 2L, f.sync.lastSyncVersion)
    }

    @Test fun `runtime lower event fetches full snapshot and resets version cursor`() = runTest {
        val f = Fixture(this)
        server.enqueue(MockResponse().setBody("{\"version\":12,\"app_state\":${appState()}}"))
        f.sync.start(); f.sync.state.first { it.status == "Sync pull complete." }; request()
        val restored = JsonObject(appState(queue = listOf(secondSong)) + ("current_track" to AppJson.encodeToJsonElement(Track.serializer(), secondSong)))
        server.enqueue(MockResponse().setBody("{\"version\":2,\"app_state\":$restored}"))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("app_state", 2, "other"))
        assertEquals("A restored server starts a new version sequence", 2L, f.sync.lastSyncVersion)
        assertEquals("/v1/snapshot", request().path)
        assertEquals(listOf(secondSong), f.engine.queue.value.entries.map { it.track })
        assertEquals(2L, f.base.version(f.target))
    }

    @Test fun `socket Open detects rollback through unconditional snapshot`() = runTest {
        val f = Fixture(this)
        server.enqueue(MockResponse().setBody("{\"version\":12,\"app_state\":${appState()}}"))
        f.sync.start(); f.sync.state.first { it.status == "Sync pull complete." }; request()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        server.enqueue(MockResponse().setBody("{\"version\":2,\"app_state\":{}}"))
        f.network.value = true; runCurrent()
        assertEquals("/v1/ws", request().path)
        val snapshot = withContext(Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }
        assertEquals("/v1/snapshot", snapshot?.path)
        f.sync.state.first { it.realtimeConnected }
        f.network.value = false; runCurrent()
        assertEquals(2L, f.sync.lastSyncVersion)
        assertTrue(f.engine.queue.value.entries.isEmpty())
    }

    @Test fun `sync base target hashes normalized credentials and rejects URL only legacy bases`() = runTest {
        val prefs = playlistPreferences()
        val f = Fixture(this, prefs)
        val key = syncBaseTarget(prefs)
        assertFalse(key.contains("secret"))
        assertEquals(key, syncBaseTarget(prefs.copy(authToken = "secret", serverTarget = prefs.serverTarget.trimEnd('/'))))
        assertNotEquals(key, syncBaseTarget(prefs.copy(authToken = "other")))
        f.base.set(SyncBase.PLAYLISTS, server.url("/").toString().trimEnd('/'), playlistsSignature(playlistsJson("Phone")))
        f.editLocalPlaylists("Phone")
        server.enqueue(playlistSnapshot(playlistsJson("Desktop")))
        f.sync.start()
        f.sync.state.first { it.status == "Sync cancelled: playlist overwrite requires confirmation." }
        assertEquals(playlistsJson("Phone"), f.config.playlists)
    }

    @Test fun `matching legacy base preserves offline settings on first snapshot`() = runTest {
        val f = Fixture(this, preferences().copy(syncAppState = false, syncSettings = true))
        val legacy = server.url("/").toString().trimEnd('/')
        f.base.set(SyncBase.SETTINGS, legacy, settingsSignature(settingsJson(false, false)))
        f.playerSettings.update { it.copy(normalizationEnabled = true) }
        server.enqueue(MockResponse().setBody("{\"settings\":${settingsJson(false, false)}}"))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.start()
        f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
        assertTrue(f.playerSettings.settings.value.normalizationEnabled)
        assertEquals("/v1/snapshot", request().path)
        assertEquals(settingsJson(true, false), json(request().body.readUtf8())["data"])
        assertNull(f.base.get(SyncBase.SETTINGS, legacy))
    }

    @Test fun `changed legacy remote drops old agreement rather than adopting it`() = runTest {
        val f = Fixture(this, playlistPreferences())
        val legacy = server.url("/").toString().trimEnd('/')
        f.base.set(SyncBase.PLAYLISTS, legacy, playlistsSignature(playlistsJson("Old")))
        f.editLocalPlaylists("Phone")
        server.enqueue(playlistSnapshot(playlistsJson("Changed server")))
        f.sync.start()
        f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
        assertTrue(f.sync.state.value.playlistConfirmationRequired)
        assertNull("Mismatched legacy bases must be discarded once", f.base.get(SyncBase.PLAYLISTS, legacy))
        assertNull(f.base.get(SyncBase.PLAYLISTS, f.target))
        assertEquals(playlistsJson("Phone"), f.config.playlists)
    }

    private fun gappedPlaylists() = AppJson.parseToJsonElement("""[{
        "playlist":{"id":"p1","name":"Desktop","created_at":1,"updated_at":1,"track_count":1,"playlist_type":"standard"},
        "tracks":[{"id":1,"playlist_id":"p1","track_source":"custom","track_id":"t","position":9,"added_at":1,"title":"Track","artist":"Artist"}],
        "union_sources":[]} ]""")

    @Test fun `lossy playlist import does not reimport the unchanged remote`() = runTest {
        val f = Fixture(this, playlistPreferences())
        server.enqueue(playlistSnapshot(gappedPlaylists()))
        f.sync.pull()
        f.sync.state.first { it.status == "Sync pull complete." }
        request()
        assertEquals(0, f.config.playlists.jsonArray.single().jsonObject["tracks"]!!.jsonArray.single().jsonObject["position"]!!.jsonPrimitive.int)
        server.enqueue(playlistSnapshot(gappedPlaylists()))
        f.sync.pull()
        f.sync.state.first { it.inProgress }
        f.sync.state.first { !it.inProgress }
        assertEquals("An unchanged remote must not run REPLACE_ALL again", 1, f.config.imports.size)
    }

    @Test fun `local edit after lossy import pushes rather than reporting both sides changed`() = runTest {
        val f = Fixture(this, playlistPreferences())
        server.enqueue(playlistSnapshot(gappedPlaylists()))
        f.sync.pull()
        f.sync.state.first { it.status == "Sync pull complete." }
        request()
        f.editLocalPlaylists("Phone edit")
        server.enqueue(playlistSnapshot(gappedPlaylists()))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.start()
        f.sync.state.first { it.inProgress }
        f.sync.state.first { !it.inProgress }
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertEquals(playlistsJson("Phone edit"), f.config.playlists)
        assertEquals("/v1/snapshot", request().path)
        assertEquals(playlistsJson("Phone edit"), json(request().body.readUtf8())["data"])
    }

    @Test fun `retry reconciles missed remote playlist edits before pushing`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.editLocalPlaylists("Base"); f.connectToEmptyServer(); runCurrent()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(playlistSnapshot(playlistsJson("Desktop while offline"), version = 3))
        f.editLocalPlaylists("Phone while offline"); advanceTimeBy(2_001); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        awaitRequestCount(4)
        assertEquals("Retry must reconcile, not overwrite unseen server edits", "/v1/snapshot", request().path)
        f.sync.state.first { it.playlistConfirmationRequired }
        assertEquals(playlistsJson("Phone while offline"), f.config.playlists)
        assertEquals(4, server.requestCount)
    }

    @Test fun `socket Open reconciles both changed playlists instead of overwriting remote`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists("Base", "Base")
        server.enqueue(playlistSnapshot(playlistsJson("Base")))
        f.sync.start(); f.sync.state.first { it.status == "Sync pull complete." }; request()
        f.config.playlists = playlistsJson("Phone while offline")
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        server.enqueue(playlistSnapshot(playlistsJson("Desktop while offline"), version = 3))
        server.enqueue(MockResponse().setBody("{}"))
        f.network.value = true
        f.sync.state.first { it.realtimeConnected }
        assertTrue("Reconnect must preserve both edits for user decision", f.sync.state.value.playlistConfirmationRequired)
        assertEquals(playlistsJson("Phone while offline"), f.config.playlists)
        assertEquals("/v1/ws", request().path)
        assertEquals("/v1/snapshot", request().path)
        f.network.value = false; runCurrent()
    }

    @Test fun `settings retry confirms both changed settings instead of replacing either side`() = runTest {
        val f = Fixture(this, preferences().copy(syncAppState = false, syncSettings = true))
        server.enqueue(MockResponse().setBody("{\"version\":1,\"settings\":${settingsJson(false, false)}}"))
        f.sync.start(); f.sync.state.first { it.status == "Sync pull complete." }; request(); runCurrent()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("{\"version\":3,\"settings\":${settingsJson(false, true)}}"))
        f.playerSettings.update { it.copy(normalizationEnabled = true) }; runCurrent()
        assertEquals("/v1/state/settings", request().path)
        awaitRequestCount(3)
        assertEquals("/v1/snapshot", request().path)
        f.sync.state.first { it.conflictPending }
        assertTrue(f.playerSettings.settings.value.normalizationEnabled)
        assertFalse(f.playerSettings.settings.value.normalizationStrict)
    }

    @Test fun `failed playlist push retries without another edit`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.editLocalPlaylists("Base")
        f.connectToEmptyServer()
        runCurrent()
        server.enqueue(playlistSnapshot(playlistsJson("Base"), version = 2))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(playlistSnapshot(playlistsJson("Base"), version = 2))
        server.enqueue(MockResponse().setBody("{}"))
        f.editLocalPlaylists("Offline edit")
        advanceTimeBy(2_001); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        assertEquals("/v1/state/playlists", request().path)
        awaitRequestCount(6)
        assertEquals("Retry must reconcile first", "/v1/snapshot", request().path)
        assertEquals("Failed playlist push must be retried", 6, server.requestCount)
        assertEquals(playlistsJson("Offline edit"), json(request().body.readUtf8())["data"])
    }

    @Test fun `failed settings push retries without another normalization change`() = runTest {
        val f = Fixture(this, preferences().copy(syncAppState = false, syncSettings = true))
        server.enqueue(MockResponse().setBody("{\"settings\":{\"audio_normalization_enabled\":false,\"audio_normalization_strict_mode\":false}}"))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        request(); runCurrent()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("{\"settings\":${settingsJson(false, false)}}"))
        server.enqueue(MockResponse().setBody("{}"))
        f.playerSettings.update { it.copy(normalizationEnabled = true) }
        runCurrent()
        assertEquals("/v1/state/settings", request().path)
        awaitRequestCount(4)
        assertEquals("/v1/snapshot", request().path)
        assertEquals("Failed settings push must be retried", 4, server.requestCount)
        assertEquals(settingsJson(true, false), json(request().body.readUtf8())["data"])
    }

    @Test fun `startup settings merge preserves and pushes offline local normalization change`() = runTest {
        val f = Fixture(this, preferences().copy(syncAppState = false, syncSettings = true))
        f.base.set(SyncBase.SETTINGS, f.target, settingsSignature(settingsJson(false, false)))
        f.playerSettings.update { it.copy(normalizationEnabled = true) }
        server.enqueue(MockResponse().setBody("{\"settings\":{\"audio_normalization_enabled\":false,\"audio_normalization_strict_mode\":false}}"))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertTrue("Unpushed settings survive startup", f.playerSettings.settings.value.normalizationEnabled)
        assertEquals("/v1/snapshot", request().path)
        assertEquals(settingsJson(true, false), json(request().body.readUtf8())["data"])
    }

    @Test fun `socket open checks both domains for pending changes`() = runTest {
        val f = Fixture(this, playlistPreferences().copy(syncSettings = true))
        f.syncedPlaylists("Base", "Base")
        f.base.set(SyncBase.SETTINGS, f.target, settingsSignature(settingsJson(false, false)))
        server.enqueue(MockResponse().setBody(buildJsonObject {
            put("playlists", playlistsJson("Base")); put("settings", settingsJson(false, false))
        }.toString()))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        request(); runCurrent()
        // No Room signal: reconnect must independently check the current export.
        f.config.playlists = playlistsJson("Pending at reconnect")
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        server.enqueue(MockResponse().setBody("{\"version\":2,\"playlists\":${playlistsJson("Base")},\"settings\":${settingsJson(false, false)}}"))
        server.enqueue(MockResponse().setBody("{}"))
        f.network.value = true
        f.sync.state.first { it.realtimeConnected }
        assertEquals("/v1/ws", request().path)
        assertEquals("/v1/snapshot", request().path)
        runCurrent()
        assertEquals("/v1/state/playlists", request().path)
        f.network.value = false; runCurrent()
    }

    @Test fun `offline startup retries snapshot when online then opens realtime`() = runTest {
        val f = Fixture(this)
        server.enqueue(MockResponse().setResponseCode(503))
        f.sync.start()
        f.sync.state.first { it.status == "Sync server unavailable. Continued with local state." }
        assertEquals("/v1/snapshot", request().path)
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        server.enqueue(MockResponse().setBody("{\"version\":1,\"app_state\":{}}"))
        f.network.value = true
        runCurrent()
        val snapshot = withContext(Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }
        assertEquals("Online transition must retry the pending startup", "/v1/snapshot", snapshot?.path)
        assertEquals("/v1/ws", request().path)
        f.network.value = false; runCurrent()
    }

    @Test fun `failed Connect resumes prior confirmed target instead of disabling sync`() = runTest {
        val f = Fixture(this)
        f.start(); request(); runCurrent()
        f.settings.update { it.copy(serverTarget = server.url("/new").toString(), authToken = "new") }
        server.enqueue(MockResponse().setResponseCode(503))
        f.sync.connect()
        f.sync.state.first { it.status == "Sync server unavailable." }
        assertEquals("/new/v1/snapshot", request().path)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        f.network.value = true; runCurrent()
        val socket = withContext(Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }
        assertEquals("/v1/ws", socket?.path)
        assertEquals("Bearer secret", socket?.getHeader("Authorization"))
        f.network.value = false; runCurrent()
    }

    @Test fun `unavailable Connect does not confirm realtime or automatic settings pushes`() = runTest {
        val f = Fixture(this, preferences().copy(syncAppState = false, syncSettings = true), online = true)
        server.enqueue(MockResponse().setResponseCode(503))
        f.sync.connect()
        f.sync.state.first { it.status == "Sync server unavailable." }
        request()
        server.enqueue(MockResponse().setBody("{}"))
        f.playerSettings.update { it.copy(normalizationEnabled = true) }
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertNull("Unchecked target must remain disconnected", withContext(Dispatchers.IO) { server.takeRequest(200, TimeUnit.MILLISECONDS) })
        assertEquals("No websocket or PUT may follow an unchecked snapshot", 1, server.requestCount)
        assertFalse(f.sync.state.value.realtimeConnected)
    }

    @Test fun `invalid snapshot Connect never auto pushes over unchecked server data`() = runTest {
        val f = Fixture(this, preferences().copy(syncAppState = false, syncSettings = true))
        server.enqueue(MockResponse().setBody("not JSON"))
        f.sync.connect()
        f.sync.state.first { it.status == "Sync server unavailable." }
        request()
        server.enqueue(MockResponse().setBody("{}"))
        f.playerSettings.update { it.copy(normalizationEnabled = true) }
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertNull("Snapshot parse failure must not authorize settings PUT", withContext(Dispatchers.IO) { server.takeRequest(200, TimeUnit.MILLISECONDS) })
        assertEquals(1, server.requestCount)
    }

    @Test fun `identical playlists without a base establish agreement and allow later edits`() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.editLocalPlaylists("Already equal")
        server.enqueue(playlistSnapshot(playlistsJson("Already equal")))
        f.sync.start()
        f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
        assertEquals("Sync pull complete.", f.sync.state.value.status)
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertTrue(f.config.imports.isEmpty())
        assertEquals(playlistsSignature(playlistsJson("Already equal")), f.playlistBase())
        request()
        server.enqueue(playlistSnapshot(playlistsJson("Already equal")))
        server.enqueue(MockResponse().setBody("{}"))
        f.editLocalPlaylists("Later edit"); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        assertEquals(playlistsJson("Later edit"), json(request().body.readUtf8())["data"])
    }

    @Test fun `local edit during import is not overwritten or recorded as agreed`() = runTest {
        val f = Fixture(this, playlistPreferences())
        val importing = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        f.config.onImport = { importing.complete(Unit); proceed.await() }
        server.enqueue(playlistSnapshot(playlistsJson("Remote")))
        f.sync.pull()
        importing.await()
        val edit = backgroundScope.launch {
            f.config.transaction.withLock { f.config.playlists = playlistsJson("Racing local edit") }
        }
        runCurrent()
        proceed.complete(Unit)
        f.sync.state.first { it.status == "Sync pull complete." }
        edit.join()
        assertEquals(playlistsJson("Racing local edit"), f.config.playlists)
        assertEquals(playlistsSignature(playlistsJson("Remote")), f.base.get(SyncBase.PLAYLISTS, f.target)?.local)
    }

    private fun linked(first: Track, second: Track, index: Int = 0) = encodeQueueLinks(QueueState(entries = listOf(
        QueueEntry(1, first, linkedToNext = true), QueueEntry(2, second)))).map { JsonObject(it.jsonObject + ("index" to JsonPrimitive(index))) }
    /** What another device stores; [links] is left out by a client that does not know song pairs. */
    private fun pairedState(current: Track, queue: List<Track>, links: List<JsonElement>?) = buildJsonObject {
        put("state", "paused"); put("shuffle", false); put("repeat_mode", "off")
        put("current_track", AppJson.encodeToJsonElement(Track.serializer(), current))
        put("queue", JsonArray(queue.map { AppJson.encodeToJsonElement(Track.serializer(), it) }))
        links?.let { put("queue_links", JsonArray(it)) }
    }
    private val thirdSong = song.copy(id = "three", title = "Three")

    @Test fun emptyQueueLinksAreSentForUnpairedQueue() = runTest {
        val f = Fixture(this)
        assertFalse("queue_links" in AppStateSyncPayload.capture(f.engine).toJson())
        f.engine.setQueue(listOf(song, secondSong))
        val payload = AppStateSyncPayload.capture(f.engine)
        assertEquals(JsonArray(emptyList()), payload.toJson()["queue_links"])
        assertFalse("queue_links" in payload.toJson(includeQueue = false))
        f.engine.setQueue(listOf(song, secondSong), links = setOf(0))
        val paired = AppStateSyncPayload.capture(f.engine)
        assertEquals(JsonArray(linked(song, secondSong)), paired.toJson()["queue_links"])
        assertEquals(appStateSignature(song, listOf(song, secondSong), false, "off", listOf(0)), paired.signature())
    }

    @Test fun remoteQueueWithLinksIsAppliedAsBlocks() = runTest {
        val f = Fixture(this)
        val queue = listOf(song, secondSong, thirdSong)
        f.sync.applyAppState(pairedState(secondSong, queue, linked(song, secondSong)))
        assertEquals(setOf(0), f.engine.queue.value.links)
        assertEquals("A song later in a block is resumed, not restarted from the head", 1, f.engine.queue.value.cursor)
        // The current song is not in the queue: it goes first and the links move with their songs.
        f.sync.applyAppState(pairedState(thirdSong, listOf(song, secondSong), linked(song, secondSong)))
        assertEquals(listOf(thirdSong, song, secondSong), f.engine.queue.value.entries.map { it.track })
        assertEquals(setOf(1), f.engine.queue.value.links)
        assertEquals(thirdSong, f.engine.queue.value.current?.track)
    }

    @Test fun oldClientQueueWithSameTracksKeepsLocalLinks() = runTest {
        val f = Fixture(this); f.start(); request(); runCurrent()
        val queue = listOf(song, secondSong, thirdSong)
        server.enqueue(MockResponse().setBody("{}"))
        f.engine.setQueue(queue, autoPlay = false, links = setOf(0)); runCurrent()
        request()
        f.base.values.first { it[SyncBase.APP_STATE to f.target] != null }
        f.engine.calls.clear()
        suspend fun receive(version: Long, current: Track) {
            server.enqueue(MockResponse().setBody(buildJsonObject { put("version", version); put("data", pairedState(current, queue, null)) }.toString()))
            f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("app_state", version, "other"))
            assertEquals("/v1/state/app-state", request().path)
            assertEquals(setOf(0), f.engine.queue.value.links)
            assertEquals(current, f.engine.queue.value.current?.track)
        }
        receive(5, song)
        assertFalse(f.engine.calls.any { it.startsWith("queue:") })
        receive(6, song)
        receive(7, thirdSong)
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertEquals("Nothing is pushed back", 5, server.requestCount)
    }

    @Test fun emptyLinksForSameTracksRemovesLocalLinks() = runTest {
        val f = Fixture(this)
        val queue = listOf(song, secondSong)
        f.engine.setQueue(queue, links = setOf(0), origin = ChangeOrigin.RESTORE)
        f.sync.applyAppState(pairedState(song, queue, emptyList()))
        assertEquals(emptySet<Int>(), f.engine.queue.value.links)
        assertEquals(queue, f.engine.queue.value.entries.map { it.track })
    }

    @Test fun applyingLinkedQueueIsNotPushedBack() = runTest {
        val f = Fixture(this)
        val state = pairedState(secondSong, listOf(song, secondSong), linked(song, secondSong))
        server.enqueue(remote(state))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        request(); runCurrent()
        assertEquals(setOf(0), f.engine.queue.value.links)
        val signature = appStateSignature(secondSong, listOf(song, secondSong), false, "off", listOf(0))
        assertEquals(SyncSignatures(signature, signature), f.base.get(SyncBase.APP_STATE, f.target))
        f.engine.calls.clear()
        server.enqueue(MockResponse().setBody(buildJsonObject { put("version", 10); put("data", state) }.toString()))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("app_state", 10, "other"))
        assertFalse(f.engine.calls.any { it.startsWith("queue:") })
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertEquals(2, server.requestCount)
    }

    @Test fun reconnectToOldClientCopyOfPlayingPairDoesNotSeekBack() = assertReconnectDoesNotSeekBack { it }

    @Test fun reconnectToOldClientQueueWithoutItsCurrentSongDoesNotSeekBack() = assertReconnectDoesNotSeekBack { state ->
        JsonObject(state + ("queue" to JsonArray(state.getValue("queue").jsonArray.drop(1))))
    }

    /** [stored] turns what this device pushed into how an older app stores it, besides leaving out the links. */
    private fun assertReconnectDoesNotSeekBack(
        queue: List<Track> = listOf(song, secondSong, thirdSong), start: Int = 0, stored: (JsonObject) -> JsonObject,
    ) = runTest {
        val f = Fixture(this, online = true)
        val serverState = java.util.concurrent.atomic.AtomicReference(JsonObject(emptyMap()))
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.path == "/v1/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
                request.path == "/v1/state/app-state" && request.method == "PUT" -> {
                    serverState.set(stored(JsonObject(json(request.body.readUtf8())["data"]!!.jsonObject - "queue_links" + ("position" to JsonPrimitive(3_000)))))
                    f.engine.player.value = f.engine.player.value.copy(anchorPositionMs = 23_000)
                    MockResponse().setBody("{}")
                }
                else -> MockResponse().setBody(buildJsonObject { put("version", 1); put("app_state", serverState.get()) }.toString())
            }
        }
        f.engine.setQueue(queue, start, links = setOf(0, 1), origin = ChangeOrigin.RESTORE)
        f.engine.player.value = f.engine.player.value.copy(status = PlaybackStateType.PLAYING, playRequested = true)
        f.sync.start()
        f.sync.state.first { it.realtimeConnected }
        assertEquals(start, f.engine.queue.value.cursor)
        assertEquals("seeked back while playing: ${f.engine.calls}", 23_000L, f.engine.positionMs())
        assertEquals(setOf(0, 1), f.engine.queue.value.links)
    }

    private fun JsonObject.withIndex(index: JsonElement) = JsonObject(this + ("current_queue_index" to index))
    private val repeated = listOf(song, secondSong, song)

    @Test fun reconnectToOldClientCopyOfARepeatedSongDoesNotSeekBack() =
        assertReconnectDoesNotSeekBack(repeated, start = 2) { JsonObject(it - "current_queue_index") }

    @Test fun currentQueueIndexIsSentOnlyForARepeatedSong() = runTest {
        val f = Fixture(this)
        f.engine.setQueue(repeated, 2, origin = ChangeOrigin.RESTORE)
        val last = AppStateSyncPayload.capture(f.engine)
        assertEquals(JsonPrimitive(2), last.toJson()["current_queue_index"])
        assertEquals(JsonPrimitive(2), last.toJson(includeQueue = false)["current_queue_index"])
        // The index is that of the queue as sent, not of the play order.
        f.engine.queue.value = f.engine.queue.value.copy(shuffle = true, order = listOf(2, 0, 1), cursor = 1)
        assertEquals(JsonPrimitive(0), AppStateSyncPayload.capture(f.engine).toJson()["current_queue_index"])
        f.engine.setQueue(repeated, 1, origin = ChangeOrigin.RESTORE)
        val single = AppStateSyncPayload.capture(f.engine)
        assertFalse("current_queue_index" in single.toJson())
        assertEquals("an old index must not stay on the server", JsonNull, single.toJson(includeQueue = false)["current_queue_index"])
        f.engine.setQueue(emptyList(), origin = ChangeOrigin.RESTORE)
        assertFalse("current_queue_index" in AppStateSyncPayload.capture(f.engine).toJson())
    }

    @Test fun currentQueueIndexChangesOnlyTheSignatureOfARepeatedSong() = runTest {
        val f = Fixture(this)
        f.engine.setQueue(repeated, 1, origin = ChangeOrigin.RESTORE)
        assertEquals(appStateSignature(secondSong, repeated, false, "off"), AppStateSyncPayload.capture(f.engine).signature())
        val copies = listOf(0, 2).map {
            f.engine.setQueue(repeated, it, origin = ChangeOrigin.RESTORE)
            AppStateSyncPayload.capture(f.engine).signature()
        }
        assertNotEquals(copies[0], copies[1])
    }

    @Test fun remoteIndexSelectsTheCopyThatPlays() = runTest {
        val f = Fixture(this)
        val state = pairedState(song, repeated, linked(secondSong, song, index = 1))
        suspend fun cursorFor(index: JsonElement?): Int {
            f.engine.setQueue(emptyList(), origin = ChangeOrigin.RESTORE)
            f.sync.applyAppState(if (index == null) state else state.withIndex(index))
            return f.engine.queue.value.cursor
        }
        assertEquals(2, cursorFor(JsonPrimitive(2)))
        assertEquals(0, cursorFor(null))
        for (ignored in listOf(JsonPrimitive(1), JsonPrimitive(3), JsonPrimitive(-1), JsonPrimitive("2"), JsonPrimitive(2.0), JsonNull)) {
            assertEquals("$ignored", 0, cursorFor(ignored))
        }
    }

    @Test fun receiverOnAnotherCopyMovesWithoutInterruptingTheSong() = runTest {
        val f = Fixture(this)
        f.engine.setQueue(repeated, 0, origin = ChangeOrigin.RESTORE)
        f.engine.player.value = f.engine.player.value.copy(status = PlaybackStateType.PLAYING, playRequested = true, anchorPositionMs = 7_000)
        val state = JsonObject(pairedState(song, repeated, emptyList()) + mapOf("state" to JsonPrimitive("playing"), "position" to JsonPrimitive(8_000)))
            .withIndex(JsonPrimitive(2))
        server.enqueue(remote(state))
        f.engine.player.value = f.engine.player.value.copy(playRequested = false)
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        request(); runCurrent()
        assertEquals(2, f.engine.queue.value.cursor)
        assertFalse("${f.engine.calls}", f.engine.calls.drop(1).any { it.startsWith("queue:") || it.startsWith("seek:") })
        val agreed = f.base.get(SyncBase.APP_STATE, f.target)!!
        assertEquals(agreed.remote, agreed.local)
        f.engine.calls.clear()
        server.enqueue(MockResponse().setBody(buildJsonObject { put("version", 10); put("data", state) }.toString()))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("app_state", 10, "other"))
        assertFalse("${f.engine.calls}", f.engine.calls.any { it.startsWith("queue:") || it.startsWith("copy:") || it.startsWith("seek:") })
        assertEquals("/v1/state/app-state", request().path)
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertEquals("Nothing is pushed back", 2, server.requestCount)
    }

    @Test fun changesInTwoNamespacesReadTogetherAreBothApplied() = runTest {
        for (order in listOf(listOf("settings", "playlists"), listOf("playlists", "settings"), listOf("app_state", "playlists"),
            listOf("settings", "app_state"))) {
            val prefs = preferences().copy(syncPlaylists = true, syncSettings = true)
            val f = Fixture(this, prefs)
            f.syncedPlaylists("Base", "Base")
            f.base.set(SyncBase.SETTINGS, f.target, settingsSignature(settingsJson(false, false)))
            val document = java.util.concurrent.atomic.AtomicReference(buildJsonObject {
                put("version", 1); put("playlists", playlistsJson("Base")); put("settings", settingsJson(false, false))
            })
            val reads = java.util.concurrent.atomic.AtomicInteger()
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.method != "GET") return MockResponse().setBody("{}")
                    reads.incrementAndGet()
                    val stored = document.get()
                    val since = request.requestUrl!!.queryParameter("since_version")?.toLong()
                    return when {
                        since != null && stored.number("version")!! <= since -> MockResponse().setResponseCode(304)
                        request.path == "/v1/state/app-state" -> MockResponse().setBody(buildJsonObject {
                            put("version", stored["version"]!!); put("data", stored["app_state"]!!)
                        }.toString())
                        else -> MockResponse().setBody(stored.toString())
                    }
                }
            }
            f.sync.start(); f.sync.state.first { it.status == "Sync pull complete." }
            // Both changes are stored before the first event is handled, so its read already has version 3.
            document.set(buildJsonObject {
                put("version", 3); put("playlists", playlistsJson("Desktop")); put("settings", settingsJson(true, false)); put("app_state", appState())
            })
            order.forEachIndexed { i, namespace -> f.sync.receiveUpdate(prefs, SyncUpdate(namespace, 2L + i, "other")) }
            val applied = mapOf("settings" to f.playerSettings.settings.value.normalizationEnabled,
                "playlists" to ("Desktop" in f.config.playlists.toString()), "app_state" to f.engine.queue.value.entries.isNotEmpty())
            assertEquals(order.associateWith { true }, applied.filterKeys { it in order })
            assertEquals(3, reads.get())
            for (namespace in order) f.sync.receiveUpdate(prefs, SyncUpdate(namespace, 3, "other"))
            assertEquals("$order was handled already", 3, reads.get())
        }
    }

    private fun pair(first: String, second: String) = buildJsonObject {
        put("first_source", "jellyfin"); put("first_track_id", first); put("second_source", "jellyfin"); put("second_track_id", second)
    }
    private fun pairedPlaylists(name: String, vararg pairs: JsonObject) = JsonArray(playlistsJson(name).map {
        JsonObject(it.jsonObject + ("pairs" to JsonArray(pairs.toList())))
    })
    private val pairAB = pair("a", "b")
    /** The older app imported [remote] but dropped its pairs, and recorded both copies as in sync. */
    private suspend fun Fixture.syncedByOlderApp(remote: JsonElement = pairedPlaylists("Base", pairAB)) {
        base.set(SyncBase.PLAYLISTS, target, playlistsSignature(remote), playlistsSignature(playlistsJson("Base")))
        editLocalPlaylists("Base")
    }
    /** Sync is confirmed before playlists are selected, so an upload can come before any playlist pull. */
    private suspend fun Fixture.startWithoutPlaylists() {
        settings.update { it.copy(syncPlaylists = false) }
        server.enqueue(MockResponse().setBody("{\"version\":1}"))
        sync.start()
        sync.state.first { it.status == "Sync completed with no selected domains." && !it.inProgress }
        request()
        settings.update { it.copy(syncPlaylists = true) }
    }
    private suspend fun Fixture.pullPlaylists() {
        // Unconfined, to see every state: a pull can begin and end before a dispatched collector looks again.
        withContext(Dispatchers.Unconfined) {
            sync.pull()
            sync.state.first { it.inProgress }
            sync.state.first { !it.inProgress }
        }
    }

    @Test fun pairedRemoteChangeSeenBeforeRenameUploadsRequiresConfirmation() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists(base = "Base", local = "Phone rename")
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB), version = 2))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 2, "other"))
        assertEquals("/v1/snapshot?since_version=0", request().path)
        assertTrue(f.sync.state.value.playlistConfirmationRequired)
        assertEquals(1, server.requestCount)
    }

    @Test fun pairedRemoteChangeNotYetSeenBeforeRenameUploadsRequiresConfirmation() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.connectToEmptyServer(); runCurrent()
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB), version = 2))
        f.editLocalPlaylists("Phone rename")
        advanceTimeBy(2_001); runCurrent()
        val read = request()
        assertEquals("/v1/snapshot", read.path)
        f.sync.state.first { it.playlistConfirmationRequired }
        assertEquals(2, server.requestCount)

        // Even the explicit choice replaces only the copy the user was asked about.
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB), version = 2))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.resolveConflict(useLocal = true)
        f.sync.state.first { !it.playlistSyncPaused }
        assertEquals("/v1/snapshot", request().path)
        val overwrite = request()
        assertEquals("/v1/state/playlists", overwrite.path)
        assertEquals(2L, json(overwrite.body.readUtf8()).number("expected_version"))

        server.enqueue(playlistSnapshot(playlistsJson("Phone rename"), version = 3))
        server.enqueue(MockResponse().setBody("{}"))
        f.editLocalPlaylists("Another rename")
        advanceTimeBy(2_001); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        assertEquals(3L, json(request().body.readUtf8()).number("expected_version"))
    }

    @Test fun unpairedVersionConflictRefetchesWithBackoffAndAsks() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.editLocalPlaylists("Base")
        f.connectToEmptyServer(); runCurrent()
        server.enqueue(playlistSnapshot(playlistsJson("Base"), version = 2))
        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(playlistSnapshot(playlistsJson("Desktop edit"), version = 3))
        f.editLocalPlaylists("Phone")
        advanceTimeBy(2_001); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        val rejected = request()
        assertEquals(2L, json(rejected.body.readUtf8()).number("expected_version"))
        runCurrent()
        assertEquals(4, server.requestCount)
        advanceTimeBy(2_001); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        f.sync.state.first { it.playlistConfirmationRequired }
        advanceTimeBy(60_000); runCurrent()
        assertEquals("nothing is written before the answer", 5, server.requestCount)
        server.enqueue(playlistSnapshot(playlistsJson("Desktop edit"), version = 3))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.resolveConflict(useLocal = true)
        f.sync.state.first { !it.playlistSyncPaused }
        assertEquals("/v1/snapshot", request().path)
        val accepted = json(request().body.readUtf8())
        assertEquals(3L, accepted.number("expected_version"))
        assertEquals(playlistsJson("Phone"), accepted["data"])
        assertEquals(playlistsSignature(playlistsJson("Phone")), f.playlistBase())
    }

    /** A server that stores playlists and enforces `expected_version`, like the real one. */
    private inner class PlaylistServer(playlists: JsonElement) : okhttp3.mockwebserver.Dispatcher() {
        var version = 1L
        var playlists = playlists
        val puts = mutableListOf<JsonObject>()
        /** Runs once, right before the next `PUT` is handled. */
        var beforePut: (() -> Unit)? = null
        /** The next `PUT` is stored, but its response is lost. */
        var loseResponse = false
        var readable = true
        /** Uploads fail and change nothing. */
        var refuse = false
        var saysVersion = true
        @Synchronized override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
            if (request.method == "GET") return if (readable) playlistSnapshot(playlists, version) else MockResponse().setBody("not JSON")
            if (request.path != "/v1/state/playlists") { version++; return MockResponse().setBody("{}") }
            beforePut?.also { beforePut = null }?.invoke()
            val body = json(request.body.readUtf8())
            puts += body
            if (body.number("expected_version")?.let { it != version } == true) return MockResponse().setResponseCode(409)
            if (refuse) return MockResponse().setResponseCode(503)
            playlists = body.getValue("data"); version++
            return MockResponse().setResponseCode(if (loseResponse) 503 else 200).setBody(if (saysVersion) "{\"version\":$version}" else "{}").also { loseResponse = false }
        }
        fun edit(playlists: JsonElement) = synchronized(this) { this.playlists = playlists; version++ }
    }
    /** Lets requests, backoffs and pushes run until [done], then long enough to show that nothing more follows. */
    private suspend fun TestScope.settleUntil(done: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(10_000) { while (!done()) { testScheduler.advanceTimeBy(2_001); testScheduler.runCurrent(); delay(10) } }
        repeat(20) { testScheduler.advanceTimeBy(5_000); testScheduler.runCurrent(); delay(5) }
    }
    private suspend fun Fixture.agreeOn(name: String) {
        editLocalPlaylists(name)
        sync.start()
        sync.state.first { it.status == "Sync pull complete." && !it.inProgress }
    }

    @Test fun pairStoredBetweenReadAndUploadAsksInsteadOfBeingErased() = runTest {
        val store = PlaylistServer(playlistsJson("Base")).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.agreeOn("Base"); runCurrent()
        store.beforePut = { store.edit(pairedPlaylists("Base", pairAB)) }
        f.editLocalPlaylists("Phone rename")
        settleUntil { f.sync.state.value.playlistConfirmationRequired }
        assertEquals(listOf(1L), store.puts.map { it.number("expected_version") })
        assertEquals(pairedPlaylists("Base", pairAB), store.playlists)
        // Taking the server's copy ends the pause, and the next edit is uploaded.
        f.sync.resolveConflict(useLocal = false)
        f.sync.state.first { !it.playlistSyncPaused }
        f.config.playlists = pairedPlaylists("Later rename", pairAB)
        f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Later rename"))
        settleUntil { store.puts.size == 2 }
        assertEquals(pairedPlaylists("Later rename", pairAB), store.playlists)
        assertEquals(2, store.puts.size)
    }

    @Test fun twoDevicesEditingUnpairedPlaylistsAskOnceAndThenAgreeWithoutLooping() = runTest {
        for (useLocal in listOf(true, false)) {
            val store = PlaylistServer(playlistsJson("Base")).also { server.dispatcher = it }
            val devices = listOf(Fixture(this, playlistPreferences()), Fixture(this, playlistPreferences()))
            for (device in devices) device.agreeOn("Base")
            runCurrent()
            devices[0].editLocalPlaylists("Phone"); devices[1].editLocalPlaylists("Tablet")
            settleUntil { devices.any { it.sync.state.value.playlistConfirmationRequired } }
            val asked = devices.single { it.sync.state.value.playlistConfirmationRequired }
            assertNotEquals("the first edit is still there", asked.config.playlists, store.playlists)
            asked.sync.resolveConflict(useLocal)
            settleUntil { !asked.sync.state.value.playlistSyncPaused }
            repeat(3) {
                for (device in devices) {
                    device.sync.receiveUpdate(device.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
                    device.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "re-emitted $it"))
                }
                settleUntil { true }
            }
            assertEquals(devices[0].config.playlists, devices[1].config.playlists)
            assertEquals(store.playlists, devices[0].config.playlists)
            assertTrue("Each device writes once, plus one conflict at most: ${store.puts.size}", store.puts.size <= 3)
            assertTrue(devices.none { it.sync.state.value.playlistConfirmationRequired })
        }
    }

    @Test fun uploadStoredWithoutAResponseNeitherAsksNorRepeats() = runTest {
        val store = PlaylistServer(playlistsJson("Base")).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.agreeOn("Base"); runCurrent()
        store.loseResponse = true
        f.config.playlists = pairedPlaylists("Base", pairAB)
        f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Paired"))
        settleUntil { f.playlistBase() == playlistsSignature(pairedPlaylists("Base", pairAB)) }
        assertEquals(1, store.puts.size)
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
    }

    @Test fun connectToEmptyServerUploadsPlaylistsBeforeOtherDomainsMoveTheVersion() = runTest {
        val store = PlaylistServer(JsonArray(emptyList())).also { server.dispatcher = it }
        val f = Fixture(this, preferences().copy(syncPlaylists = true, syncSettings = true))
        f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
        f.editLocalPlaylists("Phone")
        f.sync.connect()
        f.sync.state.first { it.status.startsWith("Connected") }
        assertEquals("Connected. Pushed local data to server.", f.sync.state.value.status)
        assertEquals(playlistsJson("Phone"), store.playlists)
        assertEquals(1, store.puts.size)
    }

    @Test fun keepLocalOnConnectWaitsUntilDroppedPairsAreRestored() = runTest {
        val store = PlaylistServer(pairedPlaylists("Desktop", pairAB)).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        f.editLocalPlaylists("Phone")
        f.sync.connect()
        f.sync.state.first { it.conflictPending }
        store.readable = false
        f.sync.resolveConflict(useLocal = true)
        f.sync.state.first { it.status == CHOICE_WAITS }
        advanceTimeBy(20_000); runCurrent()
        assertTrue("Pairs this device never saw are not overwritten", store.puts.isEmpty())
        store.readable = true
        settleUntil { f.sync.state.value.status == "Pushed local data to server." }
        assertEquals(pairedPlaylists("Phone", pairAB), store.playlists)
        assertEquals(listOf(1L), store.puts.map { it.number("expected_version") })
    }

    @Test fun keepLocalReplacesMalformedServerPlaylists() = runTest {
        for (malformed in listOf(JsonPrimitive("broken"), buildJsonArray { add(1); addJsonObject { put("playlist", 7); put("pairs", "x") } })) {
            val store = PlaylistServer(malformed).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences(), pairsRestored = false)
            f.editLocalPlaylists("Phone")
            f.pullPlaylists()
            assertTrue(f.sync.state.value.playlistConfirmationRequired)
            f.sync.resolveConflict(useLocal = true)
            f.sync.state.first { it.status == "Pushed local data to server." }
            assertEquals(playlistsJson("Phone"), store.playlists)
        }
    }

    /** A paired conflict between "Phone" here and "Desktop" on [store], whose question is open. */
    private suspend fun TestScope.pairedConflict(store: PlaylistServer, base: FakeSyncBase = FakeSyncBase(), config: FakeConfig = FakeConfig()): Fixture {
        server.dispatcher = store
        val f = Fixture(this, playlistPreferences(), base = base, config = config)
        f.syncedPlaylists("Base", "Phone")
        f.sync.start()
        f.sync.state.first { it.playlistConfirmationRequired && !it.inProgress }
        return f
    }
    private fun desktopServer() = PlaylistServer(pairedPlaylists("Desktop", pairAB))
    private suspend fun Fixture.restarted(scope: TestScope, pairsRestored: Boolean = true) = Fixture(scope, playlistPreferences(), base = base, config = config, pairsRestored = pairsRestored).also {
        it.playlists.customPlaylists.value = listOf(localPlaylist)
        it.sync.start()
        it.sync.state.first { state -> !state.inProgress && state.status != "Sync idle" }
    }

    @Test fun answersAreRetriedUntilTheServerConfirmsThem() = runTest {
        for (useLocal in listOf(true, false)) for (stored in listOf(true, false)) {
            val store = desktopServer()
            val f = pairedConflict(store)
            if (useLocal && stored) store.loseResponse = true else store.readable = false
            f.sync.resolveConflict(useLocal)
            f.sync.state.first { !it.inProgress && it.status.startsWith(if (useLocal && stored) "Some local" else "Sync server unavailable. Your choice") }
            assertTrue("Still paused", f.sync.state.value.playlistSyncPaused)
            advanceTimeBy(1_000)
            store.readable = true
            settleUntil { !f.sync.state.value.playlistSyncPaused }
            assertFalse(f.sync.state.value.playlistConfirmationRequired)
            assertEquals(if (useLocal) playlistsJson("Phone") else pairedPlaylists("Desktop", pairAB), store.playlists)
            assertEquals(store.playlists, f.config.playlists)
            assertEquals(if (useLocal) 1 else 0, store.puts.size)
        }
    }

    @Test fun answersSurviveARestart() = runTest {
        for (useLocal in listOf(true, false)) {
            val store = desktopServer()
            val f = pairedConflict(store)
            store.readable = false
            f.sync.resolveConflict(useLocal)
            f.sync.state.first { it.status == CHOICE_WAITS }
            f.scopeJob.cancelAndJoin()
            store.readable = true
            val again = f.restarted(this)
            assertFalse(again.sync.state.value.playlistConfirmationRequired)
            settleUntil { again.playlistBase() == playlistsSignature(store.playlists) }
            assertEquals(if (useLocal) playlistsJson("Phone") else pairedPlaylists("Desktop", pairAB), store.playlists)
            assertEquals(store.playlists, again.config.playlists)
        }
    }

    @Test fun anUploadWithoutAResponseIsNoConflictAfterARestart() = runTest {
        for (edited in listOf(false, true)) {
            val store = desktopServer()
            val f = pairedConflict(store)
            store.loseResponse = true
            f.sync.resolveConflict(useLocal = true)
            f.sync.state.first { it.status.startsWith("Some local") }
            f.scopeJob.cancelAndJoin()
            if (edited) f.config.playlists = pairedPlaylists("Phone later", pairAB)
            val again = f.restarted(this)
            assertFalse("edited=$edited", again.sync.state.value.playlistConfirmationRequired || again.sync.state.value.playlistSyncPaused)
            assertEquals(again.config.playlists, store.playlists)
        }
    }

    @Test fun answersDoNotCoverPlaylistsTheUserHasNotSeen() = runTest {
        for (useLocal in listOf(true, false)) for (here in listOf(true, false)) {
            val store = desktopServer()
            val f = pairedConflict(store)
            if (here) f.config.playlists = playlistsJson("Phone later") else store.edit(pairedPlaylists("Desktop later", pairAB))
            val before = store.playlists to f.config.playlists
            f.sync.resolveConflict(useLocal)
            f.sync.state.first { it.playlistConfirmationRequired && !it.inProgress }
            assertEquals("Nothing is lost", before, store.playlists to f.config.playlists)
            assertTrue(store.puts.isEmpty())
            f.sync.resolveConflict(useLocal)
            f.sync.state.first { !it.playlistSyncPaused }
            assertEquals(if (useLocal) before.second else before.first, store.playlists)
        }
    }

    @Test fun anotherNamespaceDoesNotRaiseTheQuestionAgain() = runTest {
        val store = desktopServer()
        val f = pairedConflict(store)
        store.version = 7
        store.beforePut = { store.version = 9 }
        f.sync.resolveConflict(useLocal = true)
        settleUntil { !f.sync.state.value.playlistSyncPaused }
        assertEquals(listOf(7L, 9L), store.puts.map { it.number("expected_version") })
        assertEquals(playlistsJson("Phone"), store.playlists)
    }

    @Test fun aDismissedQuestionStaysAwayUntilPlaylistsChange() = runTest {
        val store = desktopServer()
        val f = pairedConflict(store)
        f.sync.dismissConflict(); runCurrent()
        f.sync.state.first { !it.playlistConfirmationRequired }
        val again = f.restarted(this)
        assertFalse(again.sync.state.value.playlistConfirmationRequired)
        assertTrue(again.sync.state.value.playlistSyncPaused)
        store.version++
        again.sync.receiveUpdate(again.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
        assertFalse("The same conflict", again.sync.state.value.playlistConfirmationRequired)
        again.pullPlaylists()
        assertTrue("Force Pull asks", again.sync.state.value.playlistConfirmationRequired)
        again.sync.dismissConflict(); runCurrent()
        store.edit(pairedPlaylists("Desktop later", pairAB))
        again.sync.receiveUpdate(again.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
        assertTrue("Another conflict", again.sync.state.value.playlistConfirmationRequired)
        assertTrue(store.puts.isEmpty())
    }

    @Test fun useServerForPlaylistsLeavesTheRestAlone() = runTest {
        val f = Fixture(this, preferences().copy(syncPlaylists = true, syncSettings = true, syncProviderConfiguration = true))
        f.syncedPlaylists("Base", "Phone")
        f.engine.setQueue(listOf(song, secondSong), origin = ChangeOrigin.RESTORE)
        val document = buildJsonObject {
            put("version", 2); put("playlists", pairedPlaylists("Desktop", pairAB)); put("app_state", appState(queue = listOf(song)))
            put("settings", settingsJson(true, true)); put("provider_configuration", buildJsonObject { putJsonObject("plex") { put("base_url", "https://plex") } })
        }
        repeat(2) { server.enqueue(MockResponse().setBody(document.toString())) }
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 2, "other"))
        assertTrue(f.sync.state.value.playlistConfirmationRequired)
        f.engine.calls.clear()
        f.sync.resolveConflict(useLocal = false)
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(pairedPlaylists("Desktop", pairAB), f.config.playlists)
        assertEquals("Nothing about the queue or the player", emptyList<String>(), f.engine.calls)
        assertEquals(JsonObject(emptyMap()), f.config.imports.single().first.jsonObject["provider_configs"])
        assertFalse(f.playerSettings.settings.value.normalizationEnabled)
    }

    @Test fun identicalLibrariesNeverAskOnConnect() = runTest {
        val store = PlaylistServer(pairedPlaylists("Same", pairAB)).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.config.playlists = pairedPlaylists("Same", pairAB)
        f.sync.connect()
        f.sync.state.first { it.status.startsWith("Connected") }
        assertFalse(f.sync.state.value.conflictPending)
        assertTrue(store.puts.isEmpty())
        assertEquals(playlistsSignature(store.playlists), f.playlistBase())
    }

    @Test fun removingTheLastPairsOnBothDevicesStillAsks() = runTest {
        val store = PlaylistServer(pairedPlaylists("Base", pairAB)).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.config.playlists = pairedPlaylists("Base", pairAB)
        f.playlists.customPlaylists.value = listOf(localPlaylist)
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }; runCurrent()
        store.edit(playlistsJson("Desktop"))
        f.editLocalPlaylists("Phone")
        settleUntil { f.sync.state.value.playlistConfirmationRequired }
        assertTrue(store.puts.isEmpty())
    }

    @Test fun aConnectChoiceIsHeldForEveryDomainUntilTheServerAnswers() = runTest {
        for (useLocal in listOf(true, false)) {
            val online = java.util.concurrent.atomic.AtomicBoolean(true)
            val writes = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val document = buildJsonObject { put("version", 3); put("app_state", appState(queue = listOf(secondSong))); put("playlists", pairedPlaylists("Desktop", pairAB)) }
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                    request.method != "GET" -> { writes += request.path!!; MockResponse().setBody("{\"version\":4}") }
                    online.get() -> MockResponse().setBody(document.toString())
                    else -> MockResponse().setResponseCode(503)
                }
            }
            val f = Fixture(this, preferences().copy(syncPlaylists = true))
            f.editLocalPlaylists("Phone")
            f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
            f.sync.connect()
            f.sync.state.first { it.conflictPending && !it.inProgress }
            online.set(false)
            f.sync.resolveConflict(useLocal)
            f.sync.state.first { it.status == CHOICE_WAITS }
            f.engine.play(); f.editLocalPlaylists("Phone")
            advanceTimeBy(5_000); runCurrent()
            assertTrue("Nothing bypasses the choice", writes.isEmpty())
            assertEquals(playlistsJson("Phone"), f.config.playlists)
            online.set(true)
            settleUntil { f.sync.state.value.status == if (useLocal) "Pushed local data to server." else "Sync pull complete." }
            if (useLocal) {
                assertEquals("/v1/state/playlists", writes.first())
                assertTrue("/v1/state/app-state" in writes)
            } else {
                assertEquals(pairedPlaylists("Desktop", pairAB), f.config.playlists)
                assertTrue(f.engine.queue.value.entries.any { it.track.id == "two" })
            }
        }
    }

    @Test fun aNoticeWhoseReadFailedIsTriedAgain() = runTest {
        val store = PlaylistServer(playlistsJson("Base")).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.agreeOn("Base"); runCurrent()
        store.edit(playlistsJson("Desktop"))
        store.readable = false
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
        assertEquals(1L, f.sync.lastSyncVersion)
        advanceTimeBy(7_000); runCurrent()
        assertEquals(playlistsJson("Base"), f.config.playlists)
        store.readable = true
        settleUntil { f.config.playlists == store.playlists }
        val reads = server.requestCount
        advanceTimeBy(200_000); runCurrent()
        assertEquals("and only until it worked", reads, server.requestCount)
    }

    @Test fun uploadToARolledBackServerAsks() = runTest {
        val store = PlaylistServer(playlistsJson("Base")).also { it.version = 9; server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.agreeOn("Base"); runCurrent()
        store.version = 3
        store.playlists = playlistsJson("Old backup")
        f.editLocalPlaylists("Phone")
        settleUntil { f.sync.state.value.playlistConfirmationRequired }
        assertTrue(store.puts.isEmpty())
    }

    // ------------------------------------------------- questions are answered once, by who has read them

    @Test fun aQuestionIsUsedUpOnceItIsAnsweredCancelledOrReplaced() = runTest {
        for (useLocal in listOf(true, false)) {
            val store = desktopServer()
            val f = pairedConflict(store)
            val read = f.sync.openQuestion
            // The server changes while the dialog is open, and the notice arrives.
            store.edit(pairedPlaylists("Desktop later", pairAB))
            f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
            val current = f.sync.openQuestion
            assertNotEquals(read, current)
            val before = store.playlists to f.config.playlists
            suspend fun nothingHappened(what: String) {
                settleUntil { true }
                assertEquals(what, before, store.playlists to f.config.playlists)
                assertTrue(what, store.puts.isEmpty())
            }
            f.sync.resolveConflict(read, useLocal); f.sync.dismissConflict(read)
            nothingHappened("replaced")
            assertEquals("the current question stays", current, f.sync.openQuestion)
            assertEquals("and was not dismissed", PlaylistChoice.OPEN, f.base.answers.getValue(f.target).choice)
            // Cancelled: a click that was already on its way comes too late, whatever it says.
            f.sync.dismissConflict(current); f.sync.resolveConflict(current, useLocal)
            nothingHappened("cancelled")
            assertEquals(PlaylistChoice.DISMISSED, f.base.answers.getValue(f.target).choice)
            f.pullPlaylists()
            val again = f.sync.openQuestion
            assertTrue(again !in listOf(read, current))
            f.sync.resolveConflict(current, useLocal)
            nothingHappened("an old id")
            // Answered: the opposite answer of a second click does not count.
            f.sync.resolveConflict(again, useLocal); f.sync.resolveConflict(again, !useLocal); f.sync.dismissConflict(again)
            settleUntil { !f.sync.state.value.playlistSyncPaused }
            assertEquals(if (useLocal) before.second else before.first, store.playlists)
            assertEquals(store.playlists, f.config.playlists)
            assertEquals(if (useLocal) 1 else 0, store.puts.size)
        }
    }

    @Test fun theConnectQuestionIsUsedUpToo() = runTest {
        for (first in listOf("cancel", "keep", "server")) {
            val store = desktopServer().also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            f.editLocalPlaylists("Phone")
            f.sync.connect()
            val question = f.sync.state.first { it.conflictPending && !it.inProgress }.conflictQuestion!!
            when (first) { "cancel" -> f.sync.dismissConflict(question); "keep" -> f.sync.resolveConflict(question, true); else -> f.sync.resolveConflict(question, false) }
            f.sync.resolveConflict(question, first != "keep")
            settleUntil { !f.sync.state.value.inProgress }
            assertEquals(first, if (first == "keep") 1 else 0, store.puts.size)
            assertEquals(first, if (first == "server") store.playlists else playlistsJson("Phone"), f.config.playlists)
            if (first != "cancel") continue
            f.sync.connect()
            val again = f.sync.state.first { it.conflictPending && !it.inProgress }.conflictQuestion!!
            settleUntil { true }
            assertNotEquals("Connect asks for it again", question, again)
            assertTrue(store.puts.isEmpty())
            assertEquals(playlistsJson("Phone"), f.config.playlists)
        }
    }

    // ------------------------------------------------- the app dies, or the database refuses

    private fun withUnknownSong(name: String) = JsonArray(playlistsJson(name).map { JsonObject(it.jsonObject + ("tracks" to buildJsonArray {
        addJsonObject {
            put("id", 1); put("playlist_id", it.jsonObject.getValue("playlist").jsonObject.string("id")!!); put("track_source", "tidal"); put("track_id", "t")
            put("position", 0); put("added_at", 1); put("title", "T"); put("artist", "A")
        }
    })) })

    /** Whatever was written when the app died, the next start never takes the old playlists for an edit and uploads them. */
    @Test fun aCrashAroundAnImportNeverUploads() = runTest {
        for (remote in listOf(pairedPlaylists("Desktop", pairAB), playlistsJson("Desktop"), withUnknownSong("Desktop")))
            for (asked in listOf(true, false)) for (committed in listOf(true, false)) {
                val name = "asked=$asked committed=$committed ${remote.toString().takeLast(60)}"
                val store = PlaylistServer(playlistsJson("Base")).also { server.dispatcher = it }
                val f = Fixture(this, playlistPreferences())
                f.agreeOn("Base"); runCurrent()
                if (asked) f.config.playlists = playlistsJson("Phone")
                store.edit(remote)
                var died = false
                fun die() {
                    if (committed) f.base.onSet = { died = true; error("killed") } else f.config.onCommit = { died = true; error("killed") }
                }
                if (asked) {
                    f.pullPlaylists()
                    die()
                    f.sync.resolveConflict(useLocal = false)
                    withContext(Dispatchers.Default) { withTimeout(5_000) { while (!died || f.sync.state.value.inProgress) delay(5) } }
                } else {
                    die()
                    f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
                }
                f.scopeJob.cancelAndJoin()
                f.base.onSet = {}; f.config.onCommit = {}
                val again = f.restarted(this)
                settleUntil { true }
                assertTrue(name, store.puts.isEmpty())
                assertEquals(name, remote, store.playlists)
                if (!committed) assertEquals("the answer still counts", playlistsSignature(remote), again.playlistBase())
                else if (remote != withUnknownSong("Desktop")) assertFalse(name, again.sync.state.value.playlistConfirmationRequired)
            }
    }

    @Test fun acceptedLossyImportSurvivesEveryWriteBoundary() = runTest {
        for (death in listOf("before transaction", "before Room commit", "after Room commit", "after agreement", "after Room commit and an edit")) {
            val store = PlaylistServer(playlistsJson("Base")).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            f.agreeOn("Base")
            f.config.playlists = playlistsJson("Phone")
            val remote = withUnknownSong("Desktop")
            store.edit(remote)
            f.pullPlaylists()
            when (death) {
                "before transaction" -> f.config.beforeTransaction = { error("process died before transaction") }
                "before Room commit" -> f.config.onCommit = { error("process died before commit") }
                "after agreement" -> f.config.beforeReceiptRemoval = { error("process died after the agreement") }
                else -> f.base.onSet = { error("process died before agreement") }
            }
            f.sync.resolveConflict(useLocal = false)
            settleUntil { !f.sync.state.value.inProgress }
            f.scopeJob.cancelAndJoin()
            val committed = death.startsWith("after")
            assertEquals(death, committed, f.target in f.config.importReceipts)
            f.config.beforeTransaction = {}; f.config.onCommit = {}; f.base.onSet = {}; f.config.beforeReceiptRemoval = {}
            val edited = death.endsWith("an edit")
            if (edited) f.config.playlists = playlistsJson("Phone") // Even an edit back to the exact pre-import copy is real.
            val again = f.restarted(this)
            settleUntil { true }
            if (edited) {
                assertEquals(death, playlistsJson("Phone"), again.config.playlists)
                assertTrue(death, again.sync.state.value.playlistConfirmationRequired || store.playlists == playlistsJson("Phone"))
            } else {
                assertTrue(death, store.puts.isEmpty())
                assertEquals(death, remote, store.playlists)
                assertEquals(death, playlistsSignature(remote), again.playlistBase())
                assertFalse(death, again.sync.state.value.playlistConfirmationRequired)
            }
            again.scopeJob.cancelAndJoin()
        }
    }

    /** Restored pairs are no edit either, even if the server also has songs this version cannot read. */
    @Test fun aCrashAfterRestoringPairsNeverUploads() = runTest {
        val remote = JsonArray(withUnknownSong("Base").map { JsonObject(it.jsonObject + ("pairs" to JsonArray(listOf(pairAB)))) })
        for (committed in listOf(true, false)) for (edited in listOf(false, true)) {
            val store = PlaylistServer(remote).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences(), pairsRestored = false)
            f.syncedByOlderApp(remote)
            if (edited) f.config.playlists = playlistsJson("Phone")
            if (committed) f.base.onSet = { error("killed") } else f.config.onCommit = { error("killed") }
            f.sync.start()
            f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
            f.scopeJob.cancelAndJoin()
            if (!edited) assertTrue(store.puts.isEmpty())
            f.base.onSet = {}; f.config.onCommit = {}
            val again = f.restarted(this, pairsRestored = false)
            settleUntil { true }
            assertTrue(again.config.playlists.toString().contains("pairs"))
            if (edited) assertEquals("a real edit is still sent, with the pairs", listOf(pairedPlaylists("Phone", pairAB)), store.puts.map { it["data"] })
            else { assertTrue("committed=$committed", store.puts.isEmpty()); assertEquals(remote, store.playlists) }
            assertTrue(f.target in f.base.restoredTargets.value && f.base.restores.isEmpty())
        }
    }

    /** Playlists that were never saved with their pairs are still the ones both sides agreed on. */
    @Test fun aRestoreThatWasNotSavedIsNoEdit() = runTest {
        val store = PlaylistServer(pairedPlaylists("Base", pairAB)).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        f.config.onCommit = { error("killed") }
        f.sync.start()
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (server.requestCount == 0) delay(5) } }
        settleUntil { !f.sync.state.value.inProgress }
        f.scopeJob.cancelAndJoin()
        assertEquals("rolled back", playlistsJson("Base"), f.config.playlists)
        store.edit(playlistsJson("Desktop"))
        f.config.onCommit = {}
        val again = f.restarted(this, pairsRestored = false)
        settleUntil { again.config.playlists == store.playlists }
        assertFalse(again.sync.state.value.playlistConfirmationRequired)
        assertTrue(store.puts.isEmpty())
    }

    // ------------------------------------------------- a server that lost data

    @Test fun aServerBehindTheLastAgreementMakesTheAppAsk() = runTest {
        for (how in listOf("upload", "upload without a version", "answer", "import")) {
            val store = PlaylistServer(playlistsJson("Base")).also { it.version = 5; server.dispatcher = it }
            store.saysVersion = how != "upload without a version"
            val f = Fixture(this, playlistPreferences())
            f.agreeOn("Base"); runCurrent()
            when (how) {
                "answer" -> {
                    store.edit(pairedPlaylists("Desktop", pairAB)); f.config.playlists = playlistsJson("Phone")
                    f.pullPlaylists()
                    store.version = 9
                    f.sync.resolveConflict(useLocal = false)
                }
                "import" -> { store.edit(pairedPlaylists("Desktop", pairAB)); store.version = 9; f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 9, "other")) }
                else -> { f.config.playlists = pairedPlaylists("Phone", pairAB); f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Phone")) }
            }
            settleUntil { f.playlistBase() == playlistsSignature(store.playlists) && f.config.playlists == store.playlists && f.config.playlists != playlistsJson("Base") }
            val mine = f.config.playlists
            // A backup from right before is put back.
            store.version = when (how) { "upload" -> 5; "upload without a version" -> 4; else -> 8 }
            store.playlists = playlistsJson("Base"); store.puts.clear()
            val again = f.restarted(this)
            assertTrue(how, again.sync.state.value.playlistConfirmationRequired)
            settleUntil { true }
            assertEquals("the pair is still here", mine, f.config.playlists)
            assertTrue(store.puts.isEmpty())
            assertEquals(playlistsJson("Base"), store.playlists)
        }
    }

    @Test fun startupUploadVersionCannotBeOverwrittenByItsSnapshot() = runTest {
        val store = PlaylistServer(playlistsJson("Base")).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists("Base", "Base")
        val edited = pairedPlaylists("Phone", pairAB)
        f.config.playlists = edited
        f.sync.start()
        f.sync.state.first { !it.inProgress && it.status == "Sync pull complete." }
        assertEquals(2L, store.version)
        assertEquals("the enclosing read was version 1", 2L, f.base.version(f.target))
        store.version = 1; store.playlists = playlistsJson("Base"); store.puts.clear()
        f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 1, "other"))
        assertTrue("a rollback notice can have the version of the snapshot before our upload", f.sync.state.value.playlistConfirmationRequired)
        assertEquals(edited, f.config.playlists)
        f.scopeJob.cancelAndJoin()
        val again = f.restarted(this)
        assertTrue(again.sync.state.value.playlistConfirmationRequired)
        assertEquals(edited, again.config.playlists)
        assertTrue(store.puts.isEmpty())
        val question = again.sync.openQuestion
        again.sync.dismissConflict(question)
        again.sync.resolveConflict(question, useLocal = false)
        settleUntil { true }
        assertEquals(edited, again.config.playlists)
        assertTrue(store.puts.isEmpty())
    }

    // ------------------------------------------------- failures are repeated

    @Test fun aRefusedImportIsTriedAgain() = runTest {
        for (redelivered in listOf(true, false)) for (asked in listOf(true, false)) {
            val store = PlaylistServer(playlistsJson("Base")).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            f.agreeOn("Base"); runCurrent()
            store.edit(pairedPlaylists("Desktop", pairAB))
            if (asked) f.config.playlists = playlistsJson("Phone")
            var failures = 1
            f.config.onImport = { if (failures-- > 0) error("database is locked") }
            val notice = SyncUpdate("playlists", store.version, "other")
            f.sync.receiveUpdate(f.settings.preferences.value, notice)
            if (asked) { f.sync.resolveConflict(useLocal = false); f.sync.state.first { !it.inProgress && !it.playlistConfirmationRequired } }
            assertEquals(if (asked) playlistsJson("Phone") else playlistsJson("Base"), f.config.playlists)
            if (redelivered) f.sync.receiveUpdate(f.settings.preferences.value, notice)
            else settleUntil { f.config.playlists == store.playlists }
            if (!asked || !redelivered) assertEquals(store.playlists, f.config.playlists)
            settleUntil { f.playlistBase() == playlistsSignature(store.playlists) }
            assertTrue(store.puts.isEmpty())
            val reads = server.requestCount
            advanceTimeBy(300_000); runCurrent()
            assertEquals("and only until it worked", reads, server.requestCount)
        }
    }

    /** Force Pull is the user's own request, so it goes on without a confirmed connection too. */
    @Test fun aForcePullIsRepeatedUntilItWorked() = runTest {
        for (trouble in listOf("fetch", "import", "upload")) {
            val store = PlaylistServer(if (trouble == "upload") playlistsJson("Base") else pairedPlaylists("Desktop", pairAB)).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            f.syncedPlaylists("Base", if (trouble == "upload") "Phone" else "Base")
            var refuse = true
            when (trouble) { "fetch" -> store.readable = false; "import" -> f.config.onImport = { if (refuse) error("database is locked") }; else -> store.refuse = true }
            f.pullPlaylists()
            val waiting = f.sync.state.value.status
            assertEquals(trouble, when (trouble) { "fetch" -> PULL_WAITS; "import" -> IMPORT_WAITS; else -> "Some local data failed to push to server." }, waiting)
            repeat(3) { settleUntil { true } }
            assertEquals("$trouble is still visible", waiting, f.sync.state.value.status)
            store.readable = true; store.refuse = false; refuse = false
            settleUntil { f.sync.state.value.status == "Sync pull complete." }
            assertEquals(trouble, store.playlists, f.config.playlists)
            assertEquals(playlistsSignature(store.playlists), f.playlistBase())
            val requests = server.requestCount
            advanceTimeBy(300_000); runCurrent()
            assertEquals("$trouble: only until it worked", requests, server.requestCount)
        }
    }

    @Test fun aRepeatedForcePullLeavesNewPlaybackAloneAndEndsWithConnect() = runTest {
        val document = java.util.concurrent.atomic.AtomicReference<String?>(null)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                document.get()?.let { MockResponse().setBody(it) } ?: MockResponse().setResponseCode(503)
        }
        val remote = buildJsonObject { put("version", 4); put("app_state", appState(queue = listOf(secondSong), current = secondSong)); put("settings", settingsJson(true, false)) }.toString()
        for (played in listOf(true, false)) {
            document.set(null)
            val f = Fixture(this, preferences().copy(syncSettings = true))
            f.sync.pull()
            f.sync.state.first { it.status == PULL_WAITS && !it.inProgress }
            if (played) { f.engine.setQueue(listOf(song)); runCurrent() }
            document.set(remote)
            settleUntil { f.sync.state.value.status == "Sync pull complete." }
            assertTrue(f.playerSettings.settings.value.normalizationEnabled)
            assertEquals(if (played) "one" else "two", f.engine.queue.value.current?.track?.id)
        }
        document.set(null)
        val f = Fixture(this, preferences().copy(syncSettings = true))
        f.sync.pull()
        f.sync.state.first { it.status == PULL_WAITS && !it.inProgress }
        f.sync.connect()
        f.sync.state.first { it.status == "Sync server unavailable." }
        document.set(remote)
        settleUntil { true }
        assertFalse("Connect took its place", f.playerSettings.settings.value.normalizationEnabled)
    }

    @Test fun aRetriedForcePullPresentsTheQuestionInSettings() = runTest {
        val store = desktopServer().also { it.readable = false; server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.syncedPlaylists("Base", "Phone")
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = com.anyplayer.android.ui.settings.GeneralSettingsViewModel(
            f.settings, f.playerSettings, f.sync, f.engine, unused(), f.config, unused(), f.importStatus)
        try {
            runCurrent()
            vm.requestPull()
            f.sync.state.first { it.status == PULL_WAITS && !it.inProgress }
            settleUntil { true } // Several failed attempts.
            assertNull(vm.state.value.overwriteQuestion)
            store.readable = true
            settleUntil { f.sync.state.value.playlistConfirmationRequired }
            val question = f.sync.openQuestion
            assertEquals(question, vm.state.value.overwriteQuestion)
            vm.cancelQuestion(question)
            vm.resolveConflict(question, useLocal = false)
            settleUntil { true }
            assertEquals(playlistsJson("Phone"), f.config.playlists)
            assertTrue(store.puts.isEmpty())
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    // ------------------------------------------------- Connect and dismissed questions

    @Test fun connectFollowsTheSameDecisions() = runTest {
        class Case(val name: String, val remote: JsonElement, val local: JsonElement, val dismissed: Boolean = false, val agreed: Boolean = true,
            val asks: Boolean = false, val paused: Boolean = false, val result: JsonElement? = null)
        val empty = JsonArray(emptyList())
        val phone = playlistsJson("Phone"); val desktop = pairedPlaylists("Desktop", pairAB); val base = playlistsJson("Base")
        for (case in listOf(
            Case("dismissed before", desktop, phone, dismissed = true, asks = true),
            Case("an emptied server", empty, base, asks = true),
            Case("an emptied server, edited here", empty, phone, asks = true),
            Case("both changed", desktop, phone, asks = true),
            Case("only this device changed", base, phone, result = phone),
            Case("only the server changed", desktop, base, result = desktop),
            Case("a new server", empty, phone, agreed = false, result = phone),
            Case("never agreed", desktop, phone, agreed = false, asks = true),
            Case("nothing here yet", desktop, empty, agreed = false, result = desktop),
            Case("equal", desktop, desktop, agreed = false, result = desktop),
        )) {
            val store = PlaylistServer(case.remote).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            if (case.agreed) f.syncedPlaylists("Base", "Base")
            f.config.playlists = case.local
            if (case.dismissed) f.base.setAnswer(f.target, PlaylistAnswer(playlistsSignature(case.local), playlistsSignature(case.remote), PlaylistChoice.DISMISSED))
            f.sync.connect()
            f.sync.state.first { !it.inProgress && it.status != "Sync idle" && (it.conflictPending || it.status.startsWith("Connected")) }
            settleUntil { true }
            assertEquals(case.name, case.asks, f.sync.state.value.conflictPending)
            assertEquals(case.name, case.paused, f.sync.state.value.playlistSyncPaused)
            assertEquals(case.name, case.result ?: case.remote, store.playlists)
            assertEquals(case.name, case.result ?: case.local, f.config.playlists)
        }
    }

    @Test fun aFirstConnectStillOwnsItsPlaylistDecisionAfterUnrelatedConflicts() = runTest {
        val store = PlaylistServer(JsonArray(emptyList())).also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.editLocalPlaylists("Phone")
        store.beforePut = { store.version++; store.beforePut = { store.version++ } }
        f.sync.connect()
        f.sync.state.first { !it.inProgress && it.status.startsWith("Connected") }
        settleUntil { store.puts.size >= 3 || f.sync.state.value.playlistConfirmationRequired }
        assertFalse(f.sync.state.value.conflictPending || f.sync.state.value.playlistConfirmationRequired)
        assertEquals(listOf(1L, 2L, 3L), store.puts.map { it.number("expected_version") })
        assertEquals(playlistsJson("Phone"), store.playlists)
    }

    @Test fun aPlaylistOnlyConnectQuestionEndsWhenTheCopiesBecomeEqual() = runTest {
        for (serverEdited in listOf(false, true)) {
            val store = desktopServer().also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            f.syncedPlaylists("Base", "Phone")
            f.sync.connect()
            f.sync.state.first { it.conflictPending }
            val question = f.sync.openQuestion
            f.editLocalPlaylists("Different")
            settleUntil { true }
            assertTrue(f.sync.state.value.conflictPending)
            assertTrue(store.puts.isEmpty())
            store.readable = false
            if (serverEdited) {
                store.edit(f.config.playlists)
                f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
            } else {
                f.config.playlists = store.playlists
                f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Desktop"))
            }
            settleUntil { true }
            assertTrue("the check failed; no permission to write", f.sync.state.value.conflictPending)
            assertTrue(store.puts.isEmpty())
            store.readable = true
            settleUntil { !f.sync.state.value.conflictPending }
            f.sync.resolveConflict(question, useLocal = true)
            settleUntil { true }
            assertTrue(store.puts.isEmpty())
            f.editLocalPlaylists("Later")
            settleUntil { store.puts.size == 1 }
            assertEquals(playlistsJson("Later"), store.playlists)
            f.scopeJob.cancelAndJoin()
        }
    }

    /** The server was reset, and nobody has answered yet what that means for the playlists. */
    @Test fun connectAfterARollbackDoesNotUploadUnasked() = runTest {
        val store = PlaylistServer(playlistsJson("Base")).also { it.version = 9; server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.agreeOn("Base"); runCurrent()
        store.version = 1; store.playlists = JsonArray(emptyList())
        f.pullPlaylists()
        assertTrue(f.sync.state.value.playlistConfirmationRequired)
        f.scopeJob.cancelAndJoin()
        val again = Fixture(this, playlistPreferences(), base = f.base, config = f.config)
        again.sync.connect()
        again.sync.state.first { it.conflictPending }
        assertTrue(store.puts.isEmpty())
        again.sync.resolveConflict(useLocal = true)
        settleUntil { store.puts.isNotEmpty() }
        assertEquals(playlistsJson("Base"), store.playlists)
    }

    @Test fun anEditAfterDismissingIsDecidedAgain() = runTest {
        for (restart in listOf(false, true)) for (dismissed in listOf(true, false)) {
            val store = desktopServer()
            var f = pairedConflict(store)
            val question = f.sync.openQuestion
            if (dismissed) { f.sync.dismissConflict(); settleUntil { f.base.answers[f.target] != null } }
            if (restart) f = f.restarted(this)
            val reads = server.requestCount
            f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "re-emitted without a change"))
            settleUntil { true }
            assertEquals("nothing new, so nothing is asked or read", reads, server.requestCount)
            assertEquals(!dismissed, f.sync.state.value.playlistConfirmationRequired)
            f.config.playlists = playlistsJson("Phone later")
            f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Phone later"))
            settleUntil { f.sync.state.value.playlistQuestion.let { it != null && (restart || it != question) } }
            assertTrue("asking never writes", store.puts.isEmpty())
            // The user makes this device equal by hand: no question is left.
            f.config.playlists = store.playlists
            f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Desktop"))
            settleUntil { !f.sync.state.value.playlistSyncPaused }
            assertFalse(f.sync.state.value.playlistConfirmationRequired)
            assertTrue(store.puts.isEmpty())
            f.config.playlists = pairedPlaylists("Next edit", pairAB)
            f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Next edit"))
            settleUntil { store.puts.size == 1 }
            assertEquals("and edits are uploaded again", f.config.playlists, store.playlists)
        }
    }

    /** Each domain of a Connect question is done on its own; playlists that changed since get a question of their own. */
    @Test fun aConnectAnswerIsCarriedOutPerDomain() = runTest {
        for (playlistsChanged in listOf(true, false)) for (settingsFail in listOf(true, false)) {
            val writes = java.util.concurrent.ConcurrentLinkedQueue<String>()
            var remotePlaylists: JsonElement = pairedPlaylists("Desktop", pairAB)
            var version = 3L
            var failing = settingsFail
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                @Synchronized override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.method == "GET") return MockResponse().setBody(buildJsonObject {
                        put("version", version); put("app_state", appState(queue = listOf(secondSong))); put("playlists", remotePlaylists); put("settings", settingsJson(false, true))
                    }.toString())
                    val body = json(request.body.readUtf8())
                    if (failing && request.path == "/v1/state/settings") return MockResponse().setResponseCode(503)
                    writes += request.path!!.removePrefix("/v1/state/")
                    if (request.path == "/v1/state/playlists") remotePlaylists = body.getValue("data")
                    return MockResponse().setBody("{\"version\":${++version}}")
                }
            }
            val f = Fixture(this, preferences().copy(syncPlaylists = true, syncSettings = true))
            f.editLocalPlaylists("Phone")
            f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
            f.sync.connect()
            f.sync.state.first { it.conflictPending && !it.inProgress }
            val later = pairedPlaylists("Desktop later", pairAB)
            if (playlistsChanged) { remotePlaylists = later; version++ }
            f.sync.resolveConflict(useLocal = true)
            settleUntil { "app-state" in writes }
            assertEquals(playlistsChanged, f.sync.state.value.playlistConfirmationRequired)
            assertEquals("never uploaded over playlists the user has not seen", !playlistsChanged, "playlists" in writes)
            if (playlistsChanged) assertEquals(later, remotePlaylists)
            if (settingsFail) {
                assertFalse("settings" in writes)
                val before = writes.count { it != "settings" }
                failing = false
                settleUntil { "settings" in writes }
                assertEquals("what is done is not done again", before, writes.count { it != "settings" })
            }
            assertEquals(1, writes.count { it == "settings" })
            assertEquals(if (playlistsChanged) "Playlist sync paused: confirm in Settings" else "Pushed local data to server.", f.sync.state.value.status)
            if (playlistsChanged) {
                f.sync.resolveConflict(useLocal = false)
                settleUntil { f.config.playlists == later }
                assertEquals("only the playlists", "one", f.engine.queue.value.current?.track?.id)
            }
        }
    }

    // ------------------------------------------------- a question stays in force until it is settled

    private fun named(name: String, paired: Boolean) = if (paired) pairedPlaylists(name, pairAB) else playlistsJson(name)
    private val Fixture.asks get() = sync.state.value.run { conflictPending || playlistConfirmationRequired }
    private suspend fun Fixture.notice(version: Long) = sync.receiveUpdate(settings.preferences.value, SyncUpdate("playlists", version, "other"))
    /** [settleUntil] with a shorter end, for the many combinations below. */
    private suspend fun TestScope.waitUntil(what: String, done: () -> Boolean) = withContext(Dispatchers.Default) {
        val end = System.nanoTime() + 10_000_000_000
        while (!done()) {
            if (System.nanoTime() > end) throw AssertionError("Never happened: $what")
            testScheduler.advanceTimeBy(501); testScheduler.runCurrent(); delay(2)
        }
        repeat(6) { testScheduler.advanceTimeBy(5_000); testScheduler.runCurrent(); delay(3) }
    }
    private fun withSocket(store: PlaylistServer) = object : okhttp3.mockwebserver.Dispatcher() {
        override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
            if (request.path == "/v1/ws") MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}) else store.dispatch(request)
    }

    /** How the question about the emptied server was left when the other device went on. */
    private enum class Left { OPEN, CANCELLED, KEEP_FAILED, KEEP_OVERTAKEN, SERVER_UNREAD, CONNECT_OPEN, CONNECT_CANCELLED, CONNECT_KEEP_FAILED }
    /** This device has "Base" as agreed and has not changed it; another one has emptied the server, and this one has asked. */
    private suspend fun TestScope.unsettled(store: PlaylistServer, left: Left, paired: Boolean): Fixture {
        server.dispatcher = withSocket(store)
        val f = Fixture(this, playlistPreferences())
        f.config.playlists = named("Base", paired)
        f.playlists.customPlaylists.value = listOf(localPlaylist)
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." && !it.inProgress }
        store.edit(JsonArray(emptyList()))
        if (left.name.startsWith("CONNECT")) {
            f.sync.connect()
            f.sync.state.first { it.conflictPending && !it.inProgress }
        } else f.notice(store.version)
        assertTrue("$left", f.asks)
        when (left) {
            Left.OPEN, Left.CONNECT_OPEN -> Unit
            Left.CANCELLED, Left.CONNECT_CANCELLED -> { f.sync.dismissConflict(); f.base.awaitAnswer(f.target) }
            Left.KEEP_FAILED, Left.CONNECT_KEEP_FAILED -> {
                store.refuse = true
                f.sync.resolveConflict(useLocal = true)
                f.sync.state.first { it.status.startsWith("Some local") }
            }
            Left.KEEP_OVERTAKEN -> {
                store.beforePut = { store.edit(named("Faster", paired)) }
                f.sync.resolveConflict(useLocal = true)
                f.sync.state.first { it.status.startsWith("Some local") || it.playlistConfirmationRequired }
            }
            Left.SERVER_UNREAD -> {
                store.readable = false
                f.sync.resolveConflict(useLocal = false)
                f.sync.state.first { it.status == CHOICE_WAITS }
            }
        }
        assertEquals("$left", named("Base", paired), f.config.playlists)
        return f
    }
    private suspend fun FakeSyncBase.awaitAnswer(target: String) = withContext(Dispatchers.Default) { withTimeout(5_000) { while (answers[target]?.choice != PlaylistChoice.DISMISSED) delay(2) } }
    /** The other device goes on, and whatever kept the server from answering has ended. */
    private fun PlaylistServer.goOn(playlists: JsonElement) = synchronized(this) { edit(playlists); refuse = false; readable = true }
    /** Gives the same answer until nothing is asked: a question on Connect can be about copies that have changed since. */
    private suspend fun TestScope.answer(f: Fixture, store: PlaylistServer, useLocal: Boolean?, name: String) {
        repeat(3) {
            if (!f.asks) return
            if (useLocal == null) { f.sync.dismissConflict(); f.base.awaitAnswer(f.target) } else f.sync.resolveConflict(useLocal)
            waitUntil("$name: the answer") { useLocal == null || f.asks || f.base.answers[f.target] == null && f.config.playlists == store.playlists }
        }
        assertFalse("$name: asked again and again", f.asks)
    }

    @Test fun anOpenQuestionStaysInForce() = staysInForce(Left.OPEN)
    @Test fun aCancelledQuestionStaysInForce() = staysInForce(Left.CANCELLED)
    @Test fun keepWithAFailedUploadStaysInForce() = staysInForce(Left.KEEP_FAILED)
    @Test fun keepOvertakenByAFasterDeviceStaysInForce() = staysInForce(Left.KEEP_OVERTAKEN)
    @Test fun useServerForOlderCopiesTakesNoNewerOnes() = staysInForce(Left.SERVER_UNREAD)
    @Test fun anOpenConnectQuestionStaysInForce() = staysInForce(Left.CONNECT_OPEN)
    @Test fun aCancelledConnectStaysInForce() = staysInForce(Left.CONNECT_CANCELLED)
    @Test fun keepOnConnectWithAFailedUploadStaysInForce() = staysInForce(Left.CONNECT_KEEP_FAILED)

    /** The other device goes on twice, whatever brings that to light; then the user answers. */
    private fun staysInForce(left: Left) = runTest(timeout = 2.minutes) {
        var turn = left.ordinal
        for (restart in listOf(false, true)) for (way in listOf("notice", "start", "reconnect", "upload check", "pull", "connect")) {
            if (way == "start" && !restart) continue
            // Cancel on Connect ends the connection until the app starts again.
            if (left == Left.CONNECT_CANCELLED && !restart && way in listOf("reconnect", "upload check")) continue
            // Neither does a start that could not read the server confirm one.
            if (left == Left.SERVER_UNREAD && restart && way == "upload check") continue
            val every = way == "notice" || way == "start"
            for (paired in if (every) listOf(false, true) else listOf(turn % 2 == 0)) for (useLocal in if (every) listOf(true, false, null) else listOf(listOf(true, false, null)[turn++ % 3])) {
                val name = "$left restart=$restart $way paired=$paired useLocal=$useLocal"
                val store = PlaylistServer(named("Base", paired))
                var f = unsettled(store, left, paired)
                if (restart) {
                    f.scopeJob.cancelAndJoin()
                    if (way == "start") store.goOn(named("Other 1", paired))
                    f = f.restarted(this)
                }
                if (way != "start") store.goOn(named("Other 1", paired))
                var mine = named("Base", paired)
                when (way) {
                    "notice" -> f.notice(store.version)
                    "reconnect" -> f.network.value = true
                    "pull" -> f.pullPlaylists()
                    "connect" -> f.sync.connect()
                    // An upload that still waits reads the server by itself; otherwise only an edit leads to one.
                    "upload check" -> if (!left.name.endsWith("FAILED") && left != Left.SERVER_UNREAD) {
                        mine = named("Edited", paired)
                        f.config.playlists = mine
                        f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Edited"))
                    }
                }
                waitUntil("$name: a question") { f.asks || f.config.playlists != mine }
                assertEquals(name, mine, f.config.playlists)
                assertEquals(name, named("Other 1", paired), store.playlists)
                // The same copies again are the same question.
                val question = f.sync.openQuestion
                store.version++
                f.notice(store.version)
                waitUntil(name) { true }
                assertEquals("$name: once", question, f.sync.openQuestion)
                // Another change, a new question.
                store.goOn(named("Other 2", paired))
                f.notice(store.version)
                waitUntil(name) { true }
                assertTrue("$name: second change", f.asks)
                assertEquals("$name: second change", mine, f.config.playlists)
                assertEquals("$name: second change", named("Other 2", paired), store.playlists)
                answer(f, store, useLocal, name)
                val theirs = named("Other 2", paired)
                assertEquals(name, if (useLocal == false) theirs else mine, f.config.playlists)
                assertEquals(name, if (useLocal == true) mine else theirs, store.playlists)
                // Once that is settled, another change just arrives; after Cancel it is a new question.
                if (restart) {
                    f.scopeJob.cancelAndJoin()
                    f = f.restarted(this)
                    // Cancel on Connect was about the copies of that moment, before the second change.
                    val other = way == "connect" && useLocal == null
                    assertEquals("$name: restarted", other, f.asks)
                    if (other) answer(f, store, null, name)
                }
                store.goOn(named("Later", paired))
                f.notice(store.version)
                assertEquals("$name: later", useLocal == null, f.asks)
                assertEquals("$name: later", if (useLocal == null) mine else named("Later", paired), f.config.playlists)
                f.scopeJob.cancelAndJoin()
            }
        }
    }

    /** The other device has put back what this one has, so there is nothing left to decide. */
    @Test fun aQuestionEndsWhenTheServerIsAsBefore() = runTest {
        for (left in Left.entries) for (restart in listOf(false, true)) {
            if (left == Left.CONNECT_OPEN && !restart) continue // aPlaylistOnlyConnectQuestionEndsWhenTheCopiesBecomeEqual
            val store = PlaylistServer(playlistsJson("Base"))
            var f = unsettled(store, left, paired = false)
            if (restart) { f.scopeJob.cancelAndJoin(); f = f.restarted(this) }
            store.goOn(playlistsJson("Base"))
            f.notice(store.version)
            waitUntil("$left") { !f.asks }
            store.edit(playlistsJson("Later"))
            f.notice(store.version)
            assertFalse("$left $restart", f.asks)
            assertEquals("$left $restart", playlistsJson("Later"), f.config.playlists)
            f.scopeJob.cancelAndJoin()
        }
    }

    /** As above, but this device could not read a song of the agreed playlists, so its copy never equals the server's. */
    @Test fun aQuestionAlsoEndsWithTheAgreedCopiesOfALossyImport() = runTest {
        for (left in listOf("open", "cancelled")) for (restart in listOf(false, true)) {
            val store = PlaylistServer(withUnknownSong("Base")).also { server.dispatcher = it }
            var f = Fixture(this, playlistPreferences())
            f.sync.start()
            f.sync.state.first { it.status == "Sync pull complete." && !it.inProgress }
            val mine = f.config.playlists
            assertNotEquals(store.playlists, mine)
            store.edit(JsonArray(emptyList()))
            f.notice(store.version)
            assertTrue(f.asks)
            if (left == "cancelled") { f.sync.dismissConflict(); f.base.awaitAnswer(f.target) }
            if (restart) f.scopeJob.cancelAndJoin()
            store.edit(withUnknownSong("Base"))
            if (restart) f = f.restarted(this) else f.notice(store.version)
            assertFalse("$left $restart", f.asks)
            assertEquals(mine, f.config.playlists)
            store.edit(playlistsJson("Later"))
            f.notice(store.version)
            assertFalse("$left $restart", f.asks)
            assertEquals("$left $restart", playlistsJson("Later"), f.config.playlists)
            f.scopeJob.cancelAndJoin()
        }
    }

    /** "Keep" was stored without a response. That settles it, even if the next upload fails again. */
    @Test fun anUploadThatHasArrivedSettlesTheQuestion() = runTest {
        val store = PlaylistServer(playlistsJson("Base"))
        val f = unsettled(store, Left.OPEN, paired = false)
        store.loseResponse = true
        f.sync.resolveConflict(useLocal = true)
        f.sync.state.first { it.status.startsWith("Some local") }
        f.scopeJob.cancelAndJoin()
        assertEquals(playlistsJson("Base"), store.playlists)
        store.refuse = true
        f.config.playlists = playlistsJson("Edited")
        val second = f.restarted(this)
        second.scopeJob.cancelAndJoin()
        f.config.playlists = playlistsJson("Base")
        store.goOn(playlistsJson("Later"))
        val third = f.restarted(this)
        assertFalse(third.asks)
        assertEquals(playlistsJson("Later"), third.config.playlists)
    }

    /** Cancel is pressed while the check that ends the question is under way. */
    @Test fun aCancelThatComesTooLateLeavesNothingBehind() = runTest {
        val store = PlaylistServer(playlistsJson("Base"))
        val f = unsettled(store, Left.OPEN, paired = false)
        store.edit(playlistsJson("Edited"))
        var cancelled = false
        f.config.beforeTransaction = { if (!cancelled) { cancelled = true; f.sync.dismissConflict() } }
        f.editLocalPlaylists("Edited")
        waitUntil("the same playlists") { f.playlistBase() == playlistsSignature(playlistsJson("Edited")) }
        assertTrue(cancelled)
        assertNull(f.base.answers[f.target])
        store.edit(playlistsJson("Later"))
        f.notice(store.version)
        assertFalse(f.asks)
        assertEquals(playlistsJson("Later"), f.config.playlists)
    }

    /** An open question does not tell that the server had playlists of this device. */
    @Test fun aFirstConnectStillFillsAnEmptyServerAfterAnOpenQuestion() = runTest {
        val store = desktopServer().also { server.dispatcher = it }
        val f = Fixture(this, playlistPreferences())
        f.config.playlists = playlistsJson("Phone")
        val asked = f.restarted(this)
        assertTrue(asked.asks)
        asked.scopeJob.cancelAndJoin()
        store.edit(JsonArray(emptyList()))
        val again = Fixture(this, playlistPreferences(), base = f.base, config = f.config)
        again.sync.connect()
        again.sync.state.first { !it.inProgress && (it.conflictPending || it.status.startsWith("Connected")) }
        assertFalse(again.asks)
        assertEquals(playlistsJson("Phone"), store.playlists)
        assertNull(f.base.answers[f.target])
    }

    /** The question about all data counts as well when it is about the playlists too. */
    @Test fun theAccountWideQuestionStaysInForceToo() = runTest(timeout = 2.minutes) {
        val prefs = playlistPreferences().copy(syncSettings = true)
        fun settings() = settingsJson(false, false)
        for (paired in listOf(false, true)) for (restart in listOf(false, true)) for (changed in listOf(false, true))
            for (before in listOf(null, PlaylistChoice.LOCAL, PlaylistChoice.SERVER)) for (reaction in listOf("open", "cancel", "keep", "server")) {
                if (!restart && (reaction == "cancel" || reaction == "open")) continue // Nothing goes on before the next start.
                if (restart && reaction in listOf("keep", "server")) continue
                val name = "paired=$paired restart=$restart changed=$changed before=$before $reaction"
                val base = named("Base", paired); val first = named("Other 1", paired); val second = named("Other 2", paired)
                val store = DocumentServer("playlists" to base, "settings" to settings()).also { server.dispatcher = it }
                var f = Fixture(this, prefs)
                f.config.playlists = base
                f.sync.start()
                f.sync.state.first { it.status == "Sync pull complete." && !it.inProgress }
                store.edit("playlists", first)
                // An answer that still waits is out of date once Connect asks.
                before?.let { f.base.setAnswer(f.target, PlaylistAnswer(playlistsSignature(base), playlistsSignature(first), it)) }
                f.sync.connect()
                f.sync.state.first { it.conflictPending && !it.inProgress }
                if (reaction == "cancel") { f.sync.dismissConflict(); f.base.awaitAnswer(f.target) }
                if (restart) f.scopeJob.cancelAndJoin()
                if (changed) store.edit("playlists", second)
                if (restart) f = Fixture(this, prefs, base = f.base, config = f.config).also {
                    it.sync.start()
                    it.sync.state.first { state -> !state.inProgress && state.status != "Sync idle" }
                } else f.sync.resolveConflict(useLocal = reaction == "keep")
                waitUntil(name) { restart || f.asks || f.base.answers[f.target] == null && f.config.playlists == store.stored("playlists") }
                val now = if (changed) second else first
                if (!restart && !changed) {
                    assertFalse(name, f.asks)
                    assertEquals(name, if (reaction == "keep") base else first, f.config.playlists)
                    assertEquals(name, f.config.playlists, store.stored("playlists"))
                } else {
                    assertEquals(name, base, f.config.playlists)
                    assertEquals(name, now, store.stored("playlists"))
                    assertEquals("$name: quiet only about what was cancelled", reaction != "cancel" || changed, f.asks)
                    assertTrue(name, f.sync.state.value.playlistSyncPaused)
                    if (!f.asks) {
                        if (paired) f.pullPlaylists() else { f.sync.connect(); f.sync.state.first { it.conflictPending && !it.inProgress } }
                        assertTrue("$name: Connect and Force Pull ask", f.asks)
                    }
                    f.sync.resolveConflict(useLocal = false)
                    waitUntil(name) { f.config.playlists == now }
                    assertFalse(name, f.asks)
                }
                f.scopeJob.cancelAndJoin()
            }
    }

    // ------------------------------------------------- a first Connect that is only partly possible

    /** A server with all namespaces, by their names in the document. */
    private inner class DocumentServer(vararg stored: Pair<String, JsonElement>) : okhttp3.mockwebserver.Dispatcher() {
        val data = java.util.concurrent.ConcurrentHashMap(stored.toMap())
        @Volatile var version = 1L
        /** Uploads of these fail with [refusal]. */
        @Volatile var refused = emptySet<String>()
        @Volatile var refusal = 413
        val writes = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun stored(namespace: String) = data.getValue(namespace)
        @Synchronized override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
            val namespace = request.path!!.removePrefix("/v1/state/").replace('-', '_')
            return when {
                request.path == "/v1/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
                request.method == "PATCH" -> MockResponse().setResponseCode(405)
                request.method == "PUT" -> {
                    writes += namespace
                    if (namespace in refused) { if (refusal == 409) version++; return MockResponse().setResponseCode(refusal) }
                    val body = json(request.body.readUtf8())
                    if (body.number("expected_version")?.let { it != version } == true) return MockResponse().setResponseCode(409)
                    data[namespace] = body.getValue("data")
                    MockResponse().setBody("{\"version\":${++version}}")
                }
                namespace == "app_state" -> MockResponse().setBody(buildJsonObject { put("version", version); put("data", data[namespace] ?: JsonNull) }.toString())
                else -> MockResponse().setBody(buildJsonObject { put("version", version); data.forEach { (name, value) -> put(name, value) } }.toString())
            }
        }
        @Synchronized fun edit(namespace: String, value: JsonElement) { data[namespace] = value; version++ }
    }
    private fun allDomains() = preferences().copy(syncPlaylists = true, syncSettings = true, syncProviderConfiguration = true)
    private fun JsonElement.songs() = jsonObject["queue"]!!.jsonArray.map { it.jsonObject.string("id") }

    @Test fun aRefusedFirstPlaylistUploadDoesNotHoldBackTheOtherDomains() = runTest {
        for (online in listOf(false, true)) {
            val store = DocumentServer().also { it.refused = setOf("playlists"); server.dispatcher = it }
            val f = Fixture(this, allDomains(), online = online)
            f.editLocalPlaylists("Phone")
            f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
            f.sync.connect()
            f.sync.state.first { it.status == "Connected, but some local data failed to push." }
            settleUntil { store.writes.containsAll(listOf("app_state", "settings", "provider_configuration")) }
            assertEquals(listOf("one"), store.stored("app_state").songs())
            // It stays that way while the server goes on refusing, in both directions.
            f.engine.setQueue(listOf(song, secondSong))
            f.playerSettings.update { it.copy(normalizationEnabled = true) }
            settleUntil { store.stored("settings") == settingsJson(true, false) && store.stored("app_state").songs() == listOf("one", "two") }
            store.edit("settings", settingsJson(true, true))
            f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("settings", store.version, "other"))
            assertTrue(f.playerSettings.settings.value.normalizationStrict)
            assertTrue("it is tried again", store.writes.count { it == "playlists" } > 1)
            assertNull(store.data["playlists"])
            assertEquals(playlistsJson("Phone"), f.config.playlists)
            f.editLocalPlaylists("Phone later")
            store.refused = emptySet()
            settleUntil { store.data["playlists"] != null }
            assertEquals(playlistsJson("Phone later"), store.stored("playlists"))
            assertFalse(f.sync.state.value.run { conflictPending || playlistConfirmationRequired })
            f.editLocalPlaylists("Next")
            settleUntil { store.stored("playlists") == playlistsJson("Next") }
            f.network.value = false; f.scopeJob.cancelAndJoin()
        }
    }

    /** Another device writes at the same moment: nothing else may move the version the playlists wait for. */
    @Test fun aVersionConflictOfTheFirstPlaylistUploadStillHoldsTheOtherDomains() = runTest {
        val store = DocumentServer().also { it.refused = setOf("playlists"); it.refusal = 409; server.dispatcher = it }
        val f = Fixture(this, allDomains())
        f.editLocalPlaylists("Phone")
        f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
        f.sync.connect()
        settleUntil { store.writes.size > 2 }
        assertEquals(setOf("playlists"), store.writes.toSet())
        store.refused = emptySet()
        settleUntil { store.writes.containsAll(listOf("app_state", "settings")) }
        assertEquals(playlistsJson("Phone"), store.stored("playlists"))
        assertFalse(f.sync.state.value.conflictPending)
    }

    /** Several other devices may fill the account while the first upload is refused. */
    @Test fun aRefusedFirstPlaylistUploadStillAsksWhenTheServerGetsPlaylists() = runTest {
        val store = DocumentServer().also { it.refused = setOf("playlists"); server.dispatcher = it }
        val f = Fixture(this, allDomains())
        f.editLocalPlaylists("Phone")
        f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
        f.sync.connect()
        settleUntil { store.data["app_state"] != null }
        store.edit("playlists", playlistsJson("Desktop"))
        store.refused = emptySet()
        settleUntil { f.sync.state.value.conflictPending }
        assertEquals(playlistsJson("Desktop"), store.stored("playlists"))
        assertEquals(playlistsJson("Phone"), f.config.playlists)
        f.sync.resolveConflict(useLocal = false)
        settleUntil { f.config.playlists == playlistsJson("Desktop") }
        assertEquals("only the playlists were asked about", listOf("one"), f.engine.queue.value.entries.map { it.track.id })
    }

    @Test fun switchingPlaylistsOffEndsTheConnectRetry() = runTest {
        for (others in listOf(true, false)) for (refusal in listOf(413, 409)) {
            val store = DocumentServer().also { it.refused = setOf("playlists"); it.refusal = refusal; server.dispatcher = it }
            val f = Fixture(this, if (others) allDomains() else playlistPreferences())
            f.editLocalPlaylists("Phone")
            f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
            f.sync.connect()
            f.sync.state.first { it.status == "Connected, but some local data failed to push." }
            f.settings.update { it.copy(syncPlaylists = false) }
            store.refused = emptySet()
            f.editLocalPlaylists("Private")
            settleUntil { true }
            assertNull("others=$others refusal=$refusal", store.data["playlists"])
            assertEquals(others, store.data["app_state"] != null)
            f.settings.update { it.copy(syncPlaylists = true) }
            f.editLocalPlaylists("Shared")
            settleUntil { true }
            assertEquals(playlistsJson("Shared"), f.config.playlists)
            f.scopeJob.cancelAndJoin()
        }
    }

    /** The switch can move while the playlists are on their way. */
    @Test fun domainsSwitchedOffDuringThePlaylistUploadAreNotSent() = runTest {
        for (retry in listOf(false, true)) {
            val store = DocumentServer()
            val f = Fixture(this, allDomains())
            var attempts = 0
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.path == "/v1/state/playlists" && request.method == "PUT") {
                        if (retry && attempts++ == 0) return MockResponse().setResponseCode(409)
                        runBlocking { f.settings.update { it.copy(syncSettings = false, syncProviderConfiguration = false) } }
                    }
                    return store.dispatch(request)
                }
            }
            f.editLocalPlaylists("Phone")
            f.engine.setQueue(listOf(song), origin = ChangeOrigin.RESTORE)
            f.sync.connect()
            settleUntil { store.data["app_state"] != null }
            assertEquals("retry=$retry", listOf("playlists", "app_state"), store.writes)
            assertEquals("Connected. Pushed local data to server.", f.sync.state.value.status)
            f.scopeJob.cancelAndJoin()
        }
    }

    // ------------------------------------------------- Connect with the same data on both sides

    private val media = buildJsonObject { put("spotify", JsonNull); putJsonObject("jellyfin") { put("base_url", "https://jf.example") }; putJsonObject("plex") { put("base_url", "https://plex.example/base") } }
    private fun sameData() = arrayOf("app_state" to appState(queue = listOf(song, secondSong)), "playlists" to pairedPlaylists("Same", pairAB),
        "settings" to settingsJson(true, false), "provider_configuration" to media)
    private fun Fixture.holdSameData() {
        config.playlists = pairedPlaylists("Same", pairAB); config.providers = media
        playerSettings.update { it.copy(normalizationEnabled = true) }
        engine.setQueue(listOf(song, secondSong), origin = ChangeOrigin.RESTORE)
        engine.setShuffle(true, ChangeOrigin.RESTORE); engine.setRepeat(RepeatMode.ALL, ChangeOrigin.RESTORE)
    }

    @Test fun connectWithTheSameDataOnBothSidesAsksNothing() = runTest {
        for (withoutPlaylists in listOf(false, true)) {
            val store = DocumentServer(*sameData()).also { server.dispatcher = it }
            val f = Fixture(this, allDomains().copy(syncPlaylists = !withoutPlaylists))
            f.holdSameData()
            repeat(2) {
                f.sync.connect()
                f.sync.state.first { !it.inProgress && it.status.startsWith("Conn") }
                assertFalse(f.sync.state.value.conflictPending)
                settleUntil { true }
            }
            assertTrue("nothing to send: ${store.writes}", store.writes.isEmpty())
            assertEquals(if (withoutPlaylists) null else playlistsSignature(store.stored("playlists")), f.playlistBase())
            assertEquals(settingsSignature(store.stored("settings")), f.base.get(SyncBase.SETTINGS, f.target)?.remote)
            assertEquals(remoteSignature(store.stored("app_state").jsonObject), f.base.get(SyncBase.APP_STATE, f.target)?.local)
            // The agreement holds: edits on either side go through without a question.
            f.engine.setQueue(listOf(secondSong)); f.playerSettings.update { it.copy(normalizationEnabled = false) }
            settleUntil { store.stored("app_state").songs() == listOf("two") && store.stored("settings") == settingsJson(false, false) }
            f.scopeJob.cancelAndJoin()
        }
    }

    /** [count]: how many songs this device or the server has counted in the combined playlist. */
    private fun counted(count: Int, name: String = "Mix", type: String = "union") = JsonArray(playlistsJson(name).map { entry ->
        JsonObject(entry.jsonObject + ("playlist" to JsonObject(entry.jsonObject.getValue("playlist").jsonObject + mapOf("track_count" to JsonPrimitive(count), "playlist_type" to JsonPrimitive(type)))))
    })

    @Test fun songCountsOfCombinedPlaylistsAloneAreNoDifference() = runTest {
        for (occasion in listOf("notice", "upload check", "start", "reconnect", "pull", "connect", "connect with other domains", "open question")) for (agreed in listOf(true, false)) {
            val name = "$occasion agreed=$agreed"
            val connects = occasion.startsWith("connect") || occasion == "open question"
            val store = DocumentServer("playlists" to counted(3)).also { server.dispatcher = it }
            val f = Fixture(this, if (occasion == "connect with other domains") allDomains() else playlistPreferences())
            if (occasion == "connect with other domains") { f.holdSameData(); for ((domain, value) in sameData()) if (domain != "playlists") store.data[domain] = value }
            f.config.playlists = counted(3); f.playlists.customPlaylists.value = listOf(localPlaylist)
            if (!connects) { f.sync.start(); f.sync.state.first { it.status == "Sync pull complete." && !it.inProgress } } else if (agreed)
                f.base.set(SyncBase.PLAYLISTS, f.target, playlistsSignature(counted(3)))
            if (!agreed) f.base.clear(f.target)
            if (occasion == "open question") {
                f.config.playlists = playlistsJson("Phone")
                store.edit("playlists", counted(5))
                f.sync.connect(); f.sync.state.first { it.conflictPending && !it.inProgress }
                f.config.playlists = counted(8)
                f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
            } else {
                f.config.playlists = counted(8); store.edit("playlists", counted(5))
                when (occasion) {
                    "notice" -> f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", store.version, "other"))
                    "upload check" -> if (agreed) f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "counted")) else f.sync.pull()
                    "start" -> { f.scopeJob.cancelAndJoin(); f.restarted(this).also { settleUntil { true }; assertFalse(name, it.sync.state.value.playlistSyncPaused) } }
                    "reconnect" -> f.network.value = true
                    "pull" -> f.sync.pull()
                    else -> f.sync.connect()
                }
            }
            settleUntil { f.playlistBase() == playlistsSignature(counted(5)) }
            f.network.value = false
            assertFalse(name, f.sync.state.value.run { playlistSyncPaused || conflictPending || playlistConfirmationRequired })
            assertTrue("$name: ${store.writes}", store.writes.isEmpty())
            assertEquals(name, counted(8), f.config.playlists)
            assertEquals("each side with its own count", playlistsSignature(counted(8)), f.base.get(SyncBase.PLAYLISTS, f.target)?.local)
            f.scopeJob.cancelAndJoin()
        }
    }

    @Test fun songCountsChangeNothingWhenAnythingElseDiffers() = runTest {
        class Case(val name: String, val local: JsonElement, val remote: JsonElement, val asks: Boolean, val result: JsonElement? = null)
        for (case in listOf(
            Case("count and a name on both sides", counted(8, "Phone"), counted(5, "Desktop"), asks = true),
            Case("a count here, a name there", counted(8), counted(5, "Desktop"), asks = true),
            Case("only the server changed", counted(3), counted(5, "Desktop"), asks = false, result = counted(5, "Desktop")),
            Case("only this device changed", counted(8, "Phone"), counted(3), asks = false, result = counted(8, "Phone")),
            Case("another kind of playlist", counted(8, type = "standard"), counted(5, type = "standard"), asks = true),
        )) {
            val store = PlaylistServer(case.remote).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            f.base.set(SyncBase.PLAYLISTS, f.target, playlistsSignature(counted(3, type = if ("kind" in case.name) "standard" else "union")))
            f.config.playlists = case.local
            f.sync.receiveUpdate(f.settings.preferences.value, SyncUpdate("playlists", 1, "other"))
            assertEquals(case.name, case.asks, f.sync.state.value.playlistConfirmationRequired)
            assertEquals(case.name, case.result ?: case.remote, store.playlists)
            assertEquals(case.name, case.result ?: case.local, f.config.playlists)
        }
    }

    @Test fun connectAsksWhenACustomSongHasMovedOnOneSide() = runTest {
        fun file(url: String?) = song.copy(source = SourceType.CUSTOM, url = url)
        class Case(val local: Track, val remote: Track, val asks: Boolean)
        val here = file("https://listener:invented@nas.example/one.mp3")
        for (case in listOf(Case(here, here.copy(url = "https://nas.example/one.mp3"), asks = false), Case(here, here.copy(url = "https://nas.example/moved.mp3"), asks = true),
            Case(here, here.copy(url = "https://other.example/one.mp3"), asks = true), Case(here, here.copy(url = null), asks = false),
            Case(song.copy(url = "https://jf.example/a"), song.copy(url = "https://jf.lan/a"), asks = false))) for (current in listOf(true, false)) for (synced in listOf(true, false)) {
            val name = "${case.local.url} ${case.remote.url} current=$current synced=$synced"
            val queue = { track: Track -> if (current) listOf(track, secondSong) else listOf(secondSong, track) }
            val store = DocumentServer(*sameData()).also { it.data["app_state"] = appState(queue = queue(case.remote), current = queue(case.remote)[0]); server.dispatcher = it }
            val f = Fixture(this, allDomains().copy(syncAppState = synced))
            f.holdSameData()
            f.engine.setQueue(queue(case.local), origin = ChangeOrigin.RESTORE)
            f.engine.setShuffle(true, ChangeOrigin.RESTORE)
            f.sync.connect()
            f.sync.state.first { !it.inProgress && (it.conflictPending || it.status.startsWith("Conn")) }
            assertEquals(name, case.asks && synced, f.sync.state.value.conflictPending)
            assertTrue(name, store.writes.isEmpty())
            if (case.asks && synced) {
                f.sync.resolveConflict(useLocal = false)
                settleUntil { f.engine.queue.value.entries.any { it.track.url == case.remote.url } }
            }
            f.scopeJob.cancelAndJoin()
        }
    }

    @Test fun connectStillAsksWhenOneSyncedDomainDiffersAndIgnoresTheOthers() = runTest {
        val different = mapOf("app_state" to appState(queue = listOf(song)), "playlists" to playlistsJson("Desktop"), "settings" to settingsJson(true, true),
            "provider_configuration" to buildJsonObject { putJsonObject("plex") { put("base_url", "https://other.example") } })
        fun SyncPreferences.without(domain: String) = when (domain) {
            "app_state" -> copy(syncAppState = false); "playlists" -> copy(syncPlaylists = false)
            "settings" -> copy(syncSettings = false); else -> copy(syncProviderConfiguration = false)
        }
        for ((domain, value) in different) for (synced in listOf(true, false)) for (missing in listOf(false, true)) {
            val name = "$domain synced=$synced missing=$missing"
            val store = DocumentServer(*sameData()).also { if (missing) it.data -= domain else it.data[domain] = value; server.dispatcher = it }
            val f = Fixture(this, if (synced) allDomains() else allDomains().without(domain))
            f.holdSameData()
            f.sync.connect()
            f.sync.state.first { !it.inProgress && (it.conflictPending || it.status.startsWith("Conn")) }
            assertEquals(name, synced, f.sync.state.value.conflictPending)
            assertTrue(name, store.writes.isEmpty())
            settleUntil { true }
            assertTrue("$name: ${store.writes}", store.writes.isEmpty())
            assertEquals(name, if (missing) null else value, store.data[domain])
            f.scopeJob.cancelAndJoin()
        }
    }

    // ------------------------------------------------- an import that belongs to another account

    /** What a dying app does not write any more; it does not go on to try it again either. */
    private fun Fixture.agreementsFail() {
        var died = false
        base.onSet = { if (died) awaitCancellation(); died = true; error("process died before agreement") }
    }

    /** Lets the import that is under way commit, and ends the app before it can record the agreement. */
    private suspend fun Fixture.dieAfterTheImport() {
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (sync.state.value.inProgress || target !in config.importReceipts) delay(5) } }
        scopeJob.cancelAndJoin(); base.onSet = {}
    }

    /** The app died between the import from one account and its agreement, and the user went on with another account. */
    @Test fun anImportReceiptOfAnotherAccountNeverSkipsAQuestion() = runTest {
        for (diedOnA in listOf(true, false)) for (usedB in listOf("agreed", "died after its import", "died after its import twice")) {
            val a = PlaylistServer(playlistsJson("Base")); val b = PlaylistServer(playlistsJson("Tablet"))
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    (if (request.getHeader("Authorization") == "Bearer invented-b") b else a).dispatch(request)
            }
            val f = Fixture(this, playlistPreferences())
            f.agreeOn("Base"); runCurrent()
            if (diedOnA) {
                f.config.playlists = playlistsJson("Phone")
                a.edit(playlistsJson("Desktop"))
                f.sync.pull()
                f.sync.state.first { it.playlistConfirmationRequired && !it.inProgress }
                f.agreementsFail()
                f.sync.resolveConflict(useLocal = false)
                f.dieAfterTheImport()
                assertEquals(setOf(f.target), f.config.importReceipts.keys)
            } else f.scopeJob.cancelAndJoin()
            val onA = a.playlists

            val onB = Fixture(this, playlistPreferences().copy(authToken = "invented-b"), base = f.base, config = f.config)
            onB.sync.connect()
            onB.sync.state.first { it.conflictPending }
            if (usedB != "agreed") onB.agreementsFail()
            onB.sync.resolveConflict(useLocal = false)
            if (usedB != "agreed") onB.dieAfterTheImport() else {
                settleUntil { onB.playlistBase() == playlistsSignature(playlistsJson("Tablet")) }
                onB.scopeJob.cancelAndJoin()
            }
            assertEquals(playlistsJson("Tablet"), onB.config.playlists)

            var back = Fixture(this, playlistPreferences(), base = f.base, config = f.config)
            repeat(if (usedB.endsWith("twice")) 2 else 1) {
                back.scopeJob.cancelAndJoin()
                back = f.restarted(this)
                settleUntil { true }
                assertTrue("$usedB diedOnA=$diedOnA", back.sync.state.value.playlistConfirmationRequired)
            }
            assertTrue(usedB, a.puts.isEmpty())
            assertEquals(usedB, onA, a.playlists)
            assertEquals(usedB, playlistsJson("Tablet"), back.config.playlists)
            back.scopeJob.cancelAndJoin()
        }
    }

    /** A receipt still does its work for its own account, also when the other one was only looked at. */
    @Test fun anImportReceiptStillCountsForItsOwnAccount() = runTest {
        val a = PlaylistServer(withUnknownSong("Desktop")); val b = PlaylistServer(playlistsJson("Tablet"))
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                (if (request.getHeader("Authorization") == "Bearer invented-b") b else a).dispatch(request)
        }
        val f = Fixture(this, playlistPreferences())
        f.agreementsFail()
        f.sync.start()
        f.dieAfterTheImport()
        val onB = Fixture(this, playlistPreferences().copy(authToken = "invented-b"), base = f.base, config = f.config)
        onB.sync.start()
        onB.sync.state.first { it.playlistConfirmationRequired }
        onB.scopeJob.cancelAndJoin()
        val back = f.restarted(this)
        settleUntil { true }
        assertFalse(back.sync.state.value.playlistConfirmationRequired)
        assertTrue(a.puts.isEmpty() && b.puts.isEmpty())
        assertEquals(playlistsSignature(a.playlists), back.playlistBase())
    }

    // ------------------------------------------------- the received queue

    @Test fun everyCopyInTheQueueKeepsItsOwnAddresses() = runTest {
        val f = Fixture(this)
        f.servers += "http://plex:32400"
        fun copy(n: Int) = plexSong.copy(url = "http://plex:32400/$n.mp3?X-Plex-Token=$token", imageUrl = "http://plex:32400/library/metadata/$n/thumb/1?X-Plex-Token=$token")
        fun List<Track>.sent() = map { it.withoutCredentials() }
        val queue = listOf(copy(1), song, copy(2), copy(3))
        f.engine.setQueue(queue, origin = ChangeOrigin.RESTORE)
        f.engine.calls.clear()
        f.sync.applyAppState(appState(queue = queue.sent(), current = copy(1).withoutCredentials()))
        assertEquals("nothing is new", queue, f.engine.queue.value.entries.map { it.track })
        assertTrue(f.engine.calls.none { it.startsWith("queue") || it == "details" })
        // Addresses of the sender's network, new details, and a picture only the sender has.
        val named = song.copy(title = "Renamed", imageUrl = "https://i.scdn.co/image/1", album = "Album")
        val received = listOf(copy(1).copy(imageUrl = null), named, copy(2).copy(imageUrl = "http://192.168.1.9:32400/library/metadata/2/thumb/1"), copy(3).copy(url = null))
        f.sync.applyAppState(appState(queue = received.sent(), current = copy(1).withoutCredentials()))
        assertEquals(listOf(copy(1), named, copy(2), copy(3)), f.engine.queue.value.entries.map { it.track })
        assertTrue("shown without loading anything", f.engine.calls.none { it.startsWith("queue") } && "details" in f.engine.calls)
        // An older sender knows less than this device.
        f.sync.applyAppState(appState(queue = received.map { it.copy(album = null) }.sent(), current = copy(1).withoutCredentials()))
        assertEquals("Album", f.engine.queue.value.entries[1].track.album)
        // Another queue: the first copy is gone.
        f.sync.applyAppState(appState(queue = listOf(song, copy(2), copy(3)).sent(), current = song))
        assertEquals(listOf(copy(2), copy(3)).map { it.imageUrl to it.url }, f.engine.queue.value.entries.drop(1).map { it.track.imageUrl to it.track.url })
    }

    @Test fun aSongWithAnAddressOfItsOwnFollowsItToANewOne() = runTest {
        val f = Fixture(this)
        val first = song.copy(source = SourceType.CUSTOM, url = "https://listener:invented@nas.example/one.mp3")
        f.engine.setQueue(listOf(first), origin = ChangeOrigin.RESTORE)
        val uid = f.engine.queue.value.current?.uid
        suspend fun receive(url: String) { f.sync.applyAppState(appState(queue = listOf(first.copy(url = url)), current = first.copy(url = url))) }
        fun url() = f.engine.queue.value.current?.track?.url
        receive("https://nas.example/one.mp3")
        assertEquals("only cleaned", first.url, url())
        for (moved in listOf("https://nas.example/moved.mp3", "https://other.example/one.mp3")) {
            receive(moved); receive(moved)
            assertEquals("without the login of the old one", moved, url())
        }
        assertEquals("the song plays on", uid, f.engine.queue.value.current?.uid)
    }

    @Test fun aPositionInACopyThePlayerIsNotAtIsIgnored() = runTest {
        for (refused in listOf(true, false)) {
            val f = Fixture(this)
            f.engine.setQueue(listOf(song, secondSong, song), origin = ChangeOrigin.RESTORE)
            f.engine.refusesCopies = refused
            f.sync.applyAppState(JsonObject(appState(queue = listOf(song, secondSong, song)) + mapOf("current_queue_index" to JsonPrimitive(2), "position" to JsonPrimitive(60_000))))
            assertEquals(if (refused) 0 else 2, f.engine.queue.value.cursor)
            assertEquals(!refused, f.engine.calls.any { it.startsWith("seek") })
        }
    }

    @Test fun pairEditIsPushed() = runTest {
        val f = Fixture(this, playlistPreferences())
        f.editLocalPlaylists("Base"); f.connectToEmptyServer(); runCurrent()
        server.enqueue(playlistSnapshot(playlistsJson("Base"), version = 2))
        server.enqueue(MockResponse().setBody("{}"))
        f.config.playlists = pairedPlaylists("Base", pairAB)
        f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Paired"))
        advanceTimeBy(2_001); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        assertEquals(pairedPlaylists("Base", pairAB), json(request().body.readUtf8())["data"])
    }

    @Test fun updatedDeviceRestoresDroppedPairs() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals(pairedPlaylists("Base", pairAB), f.config.playlists)
        assertTrue(f.config.imports.isEmpty())
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertTrue(f.base.pairsRestored(f.target))
        // Room re-emits after the restore.
        f.playlists.customPlaylists.value = listOf(localPlaylist.copy(name = "Restored"))
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertEquals("Nothing is pushed", 1, server.requestCount)
    }

    @Test fun updatedDeviceWithLocalEditsRestoresPairsAndPushesBoth() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        f.editLocalPlaylists("Renamed offline")
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        server.enqueue(MockResponse().setBody("{}"))
        f.sync.start()
        f.sync.state.first { it.status == "Sync pull complete." }
        assertEquals("/v1/snapshot", request().path)
        val push = request()
        assertEquals("/v1/state/playlists", push.path)
        assertEquals(pairedPlaylists("Renamed offline", pairAB), json(push.body.readUtf8())["data"])
        assertEquals(playlistsSignature(pairedPlaylists("Renamed offline", pairAB)), f.playlistBase())
        assertEquals(2, server.requestCount)
    }

    @Test fun updatedDeviceWithEditsOnBothSidesStillAsks() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        f.editLocalPlaylists("Phone")
        server.enqueue(playlistSnapshot(pairedPlaylists("Desktop", pairAB)))
        f.sync.start()
        f.sync.state.first { it.playlistConfirmationRequired }
        assertEquals(pairedPlaylists("Phone", pairAB), f.config.playlists)
        assertTrue(f.config.imports.isEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test fun restoreRunsOnceSoUnpairingSticks() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.pullPlaylists(); request()
        assertEquals(pairedPlaylists("Base", pairAB), f.config.playlists)
        f.config.playlists = playlistsJson("Base")
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        server.enqueue(MockResponse().setBody("{}"))
        f.pullPlaylists(); request()
        assertEquals(playlistsJson("Base"), f.config.playlists)
        assertEquals("The unpaired playlist is uploaded", playlistsJson("Base"), json(request().body.readUtf8())["data"])
    }

    @Test fun restoreKeepsPairsTheUserAlreadyMade() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        f.config.playlists = pairedPlaylists("Base", pair("b", "c"))
        val both = pairedPlaylists("Base", pairAB, pair("b", "c"))
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        server.enqueue(MockResponse().setBody("{}"))
        f.pullPlaylists(); request()
        assertEquals(both, f.config.playlists)
        assertEquals("The restored pair is not lost on the server", both, json(request().body.readUtf8())["data"])
    }

    @Test fun firstUploadAfterUpdateRestoresBeforePushing() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.startWithoutPlaylists()
        assertFalse(f.base.pairsRestored(f.target))
        f.syncedByOlderApp()
        val available = java.util.concurrent.atomic.AtomicBoolean(false)
        val uploads = kotlinx.coroutines.channels.Channel<JsonElement?>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.method == "PUT" -> { uploads.trySend(json(request.body.readUtf8())["data"]); MockResponse().setBody("{}") }
                available.get() -> playlistSnapshot(pairedPlaylists("Base", pairAB))
                else -> MockResponse().setResponseCode(503)
            }
        }
        f.editLocalPlaylists("Edited"); runCurrent()
        // The first attempt and two retries.
        awaitRequestCount(4)
        assertTrue("Nothing is pushed without a snapshot", uploads.tryReceive().isFailure)
        assertFalse(f.base.pairsRestored(f.target))
        assertEquals(playlistsJson("Edited"), f.config.playlists)

        available.set(true)
        val upload = async { uploads.receive() }
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { while (!upload.isCompleted) { testScheduler.advanceTimeBy(2_001); testScheduler.runCurrent(); delay(10) } }
        }
        assertEquals(pairedPlaylists("Edited", pairAB), upload.await())
        assertTrue(f.base.pairsRestored(f.target))
    }

    @Test fun restoreRunsForEachAccountOnTheSameServer() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        val accountA = f.settings.preferences.value
        f.settings.update { it.copy(authToken = "account B") }
        server.enqueue(playlistSnapshot(JsonArray(emptyList())))
        f.pullPlaylists(); request()
        assertTrue(f.base.pairsRestored(syncBaseTarget(f.settings.preferences.value)))
        assertFalse(f.base.pairsRestored(f.target))

        f.settings.update { accountA }
        f.startWithoutPlaylists()
        f.syncedByOlderApp()
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        server.enqueue(MockResponse().setBody("{}"))
        f.editLocalPlaylists("Edited"); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        val push = request()
        assertEquals("/v1/state/playlists", push.path)
        assertEquals("Bearer secret", push.getHeader("Authorization"))
        assertEquals(pairedPlaylists("Edited", pairAB), json(push.body.readUtf8())["data"])
    }

    @Test fun uploadExportedBeforeTheRestoreIsNotSent() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.startWithoutPlaylists()
        f.syncedByOlderApp()
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        server.enqueue(MockResponse().setBody("{}"))
        f.editLocalPlaylists("Edited"); runCurrent()
        assertEquals("/v1/snapshot", request().path)
        assertEquals(pairedPlaylists("Edited", pairAB), json(request().body.readUtf8())["data"])
    }

    @Test fun failedRestoreIsNotMarkedAndRunsAgain() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        val before = f.base.get(SyncBase.PLAYLISTS, f.target)
        f.config.onImportPairs = { error("disk full") }
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.pullPlaylists()
        assertFalse(f.base.pairsRestored(f.target))
        assertEquals(before, f.base.get(SyncBase.PLAYLISTS, f.target))
        assertEquals(playlistsJson("Base"), f.config.playlists)
        f.config.onImportPairs = {}
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.pullPlaylists()
        assertEquals(pairedPlaylists("Base", pairAB), f.config.playlists)
        assertTrue(f.base.pairsRestored(f.target))
        assertEquals("Never pushed", 2, server.requestCount)
    }

    @Test fun lostConnectionDuringRestoreDoesNotUndoMarkedPairs() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.startWithoutPlaylists(); runCurrent()
        f.syncedByOlderApp()
        val restored = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        f.config.onCommit = { restored.complete(Unit); proceed.await() }
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.network.value = true
        restored.await()
        f.network.value = false; runCurrent()
        proceed.complete(Unit)
        f.base.restoredTargets.first { f.target in it }
        assertEquals(pairedPlaylists("Base", pairAB), f.config.playlists)
    }

    @Test fun failedCommitLeavesPairsUnmarkedAndTheNextSyncRestoresThem() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        f.config.onCommit = { error("disk full") }
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.pullPlaylists()
        assertEquals("Rolled back", playlistsJson("Base"), f.config.playlists)
        assertFalse(f.base.pairsRestored(f.target))
        f.config.onCommit = {}
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.pullPlaylists()
        assertEquals(pairedPlaylists("Base", pairAB), f.config.playlists)
        assertTrue(f.base.pairsRestored(f.target))
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertEquals("Nothing is uploaded", 2, server.requestCount)
    }

    @Test fun repeatedRestoreAfterCrashBeforeTheMarkChangesNothing() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        f.base.onMarkPairsRestored = { error("process killed") }
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.pullPlaylists()
        assertEquals("Committed", pairedPlaylists("Base", pairAB), f.config.playlists)
        assertFalse(f.base.pairsRestored(f.target))
        val agreed = f.base.get(SyncBase.PLAYLISTS, f.target)
        f.base.onMarkPairsRestored = {}
        server.enqueue(playlistSnapshot(pairedPlaylists("Base", pairAB)))
        f.pullPlaylists()
        assertEquals(pairedPlaylists("Base", pairAB), f.config.playlists)
        assertEquals(agreed, f.base.get(SyncBase.PLAYLISTS, f.target))
        assertTrue(f.base.pairsRestored(f.target))
        assertFalse(f.sync.state.value.playlistConfirmationRequired)
        assertEquals("Nothing is uploaded", 2, server.requestCount)
    }

    @Test fun failedImportAfterRestoreKeepsRestoredPairs() = runTest {
        val f = Fixture(this, playlistPreferences(), pairsRestored = false)
        f.syncedByOlderApp()
        f.config.onImport = { error("disk full") }
        server.enqueue(playlistSnapshot(pairedPlaylists("Desktop", pairAB)))
        f.pullPlaylists()
        assertTrue(f.base.pairsRestored(f.target))
        assertEquals("Marked, so the pairs must have been kept", pairedPlaylists("Base", pairAB), f.config.playlists)
        assertEquals(playlistsSignature(f.config.playlists), f.base.get(SyncBase.PLAYLISTS, f.target)?.local)
        assertEquals(1, server.requestCount)
    }

    // ---- credentials

    private val token = "FAKE-PLEX-TOKEN"
    private val plexSong = Track("7", "Seven", "Artist", source = SourceType.PLEX, url = "http://user:pw@plex:32400/library/parts/7/s.mp3?X-Plex-Token=FAKE-PLEX-TOKEN",
        imageUrl = "http://plex:32400/library/metadata/7/thumb/1?X-Plex-Token=FAKE-PLEX-TOKEN")
    private fun withToken(playlists: JsonElement) = JsonArray(playlists.jsonArray.map { entry ->
        JsonObject(entry.jsonObject + ("playlist" to JsonObject(entry.jsonObject.getValue("playlist").jsonObject +
            ("image_url" to JsonPrimitive("http://plex:32400/playlists/1/composite/2?X-Plex-Token=$token")))))
    })

    @Test fun noSyncRequestCarriesACredential() = runTest {
        val bodies = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val version = java.util.concurrent.atomic.AtomicLong(1)
        var stored: JsonElement? = null
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                bodies += "${request.method} ${request.path} ${request.headers} $body"
                if (request.method == "GET") return playlistSnapshot(stored ?: JsonArray(emptyList()), version.get())
                if (request.path == "/v1/state/playlists") stored = json(body)["data"]
                return MockResponse().setBody("{\"version\":${version.incrementAndGet()}}")
            }
        }
        for (paired in listOf(true, false)) {
            bodies.clear(); stored = null
            val f = Fixture(this, preferences().copy(syncPlaylists = true, syncSettings = true, syncProviderConfiguration = true))
            f.config.playlists = withToken(if (paired) pairedPlaylists("Phone", pairAB) else playlistsJson("Phone"))
            f.engine.setQueue(listOf(plexSong, song), links = if (paired) setOf(0) else emptySet(), origin = ChangeOrigin.RESTORE)
            f.sync.connect()
            f.sync.state.first { it.status == "Connected. Pushed local data to server." }
            // A full upload, a small one without the queue, and playlists edited later.
            advanceTimeBy(3_000)
            f.engine.seekTo(5_000); runCurrent()
            f.config.playlists = withToken(playlistsJson("Later")); f.playlists.customPlaylists.value = listOf(localPlaylist)
            settleUntil { bodies.any { it.startsWith("PATCH") } && bodies.any { "Later" in it } }
            assertTrue(bodies.any { it.startsWith("PUT /v1/state/app-state") && "library/parts/7/s.mp3" in it })
            for (body in bodies) assertFalse(body, token in body || "user:pw" in body)
        }
    }

    @Test fun aReceivedQueueKeepsWorkingLocalAddressesAndDropsForeignTokens() = runTest {
        val f = Fixture(this)
        f.engine.setQueue(listOf(plexSong, song), origin = ChangeOrigin.RESTORE)
        f.engine.calls.clear()
        f.sync.applyAppState(appState(queue = listOf(plexSong.withoutCredentials().copy(title = "Seven (remastered)"), song), current = plexSong.withoutCredentials()))
        assertFalse("The playing song is not loaded again", f.engine.calls.any { it.startsWith("queue") })
        assertEquals("only its details are new", plexSong.copy(title = "Seven (remastered)"), f.engine.queue.value.current?.track)
        // Another queue takes over what this device knows about its songs, and no token of the sender.
        val foreign = secondSong.copy(source = SourceType.PLEX, url = "http://other/2.mp3?X-Plex-Token=$token")
        f.sync.applyAppState(appState(queue = listOf(foreign, plexSong.withoutCredentials()), current = foreign))
        assertEquals(listOf("http://other/2.mp3", plexSong.url), f.engine.queue.value.entries.map { it.track.url })
        assertEquals(plexSong.imageUrl, f.engine.queue.value.entries[1].track.imageUrl)
    }

    @Test fun agreementsOfVersionsThatSignedTokensStillHold() = runTest {
        fun signedBefore(playlists: JsonElement) = playlistsSignature(playlists, withCredentials = true)
        data class Case(val name: String, val local: JsonElement, val remote: JsonElement, val result: JsonElement, val uploads: Int)
        val base = withToken(playlistsJson("Base"))
        val desktop = withToken(playlistsJson("Desktop")); val phone = withToken(playlistsJson("Phone"))
        for (case in listOf(Case("nothing changed", base, base, base, 0), Case("the server changed", base, desktop, desktop, 0),
            Case("this device changed", phone, base, phone, 1))) {
            val store = PlaylistServer(case.remote).also { server.dispatcher = it }
            val f = Fixture(this, playlistPreferences())
            f.base.set(SyncBase.PLAYLISTS, f.target, signedBefore(base), signedBefore(base))
            f.config.playlists = case.local
            f.sync.start()
            f.sync.state.first { !it.inProgress && it.status != "Sync idle" }
            assertEquals(case.name, "Sync pull complete.", f.sync.state.value.status)
            assertEquals(case.name, case.result.withoutCredentials(), f.config.playlists.withoutCredentials())
            assertEquals(case.name, case.uploads, store.puts.size)
            assertFalse(case.name, token in store.puts.toString())
            assertEquals(case.name, playlistsSignature(case.result), f.playlistBase())
        }
    }

    @Test fun indicesCountEntriesThisVersionCannotRead() {
        val data = buildJsonObject {
            put("current_track", AppJson.encodeToJsonElement(Track.serializer(), song))
            putJsonArray("queue") {
                add(AppJson.encodeToJsonElement(Track.serializer(), song))
                addJsonObject { put("id", "new"); put("source", "tidal") }
                add(AppJson.encodeToJsonElement(Track.serializer(), song))
                add(AppJson.encodeToJsonElement(Track.serializer(), secondSong))
                add(AppJson.encodeToJsonElement(Track.serializer(), song))
            }
            put("current_queue_index", 2)
            putJsonArray("queue_links") { addJsonObject {
                put("index", 2); put("first_source", "jellyfin"); put("first_track_id", "one"); put("second_source", "jellyfin"); put("second_track_id", "two")
            } }
        }
        val remote = RemoteQueue(data)
        assertEquals(listOf("one", "one", "two", "one"), remote.tracks.map { it.id })
        assertEquals(1, remote.currentIndex)
        assertEquals(setOf(1), remote.links)
        assertNull("An unreadable entry is no copy", RemoteQueue(JsonObject(data + ("current_queue_index" to JsonPrimitive(1)))).currentIndex)
    }

    @Test fun `playlist signature ignores exporter formatting but not content`() {
        val phone = json("""{"p":[
            {"playlist":{"id":"a","name":"A","description":null,"created_at":1,"updated_at":2,"track_count":2,"playlist_type":"standard","is_distinct":false},
             "tracks":[{"id":1,"playlist_id":"a","track_source":"jellyfin","track_id":"t1","position":0,"added_at":1,"title":"One","artist":"X","album":null},
                       {"id":2,"playlist_id":"a","track_source":"jellyfin","track_id":"t2","position":1,"added_at":1,"title":"Two","artist":"X","album":null}],
             "union_sources":[]},
            {"playlist":{"id":"b","name":"B","created_at":1,"updated_at":1,"track_count":0,"playlist_type":"union","is_distinct":false},"tracks":[],
             "union_sources":[{"id":3,"union_playlist_id":"b","source_type":"plex","source_playlist_id":"s","position":0,"added_at":1}]}]}""")["p"]
        val desktop = json("""{"p":[
            {"playlist":{"is_distinct":false,"playlist_type":"union","track_count":0,"updated_at":1,"created_at":1,"name":"B","id":"b"},
             "union_sources":[{"id":9,"union_playlist_id":"b","source_type":"plex","source_playlist_id":"s","position":0,"added_at":1}]},
            {"playlist":{"id":"a","name":"A","created_at":1,"updated_at":2,"track_count":2,"playlist_type":"standard","is_distinct":false},
             "tracks":[{"id":7,"playlist_id":"a","track_source":"jellyfin","track_id":"t2","position":1,"added_at":1,"title":"Two","artist":"X"},
                       {"id":8,"playlist_id":"a","track_source":"jellyfin","track_id":"t1","position":0,"added_at":1,"title":"One","artist":"X"}]}]}""")["p"]
        assertEquals(playlistsSignature(phone), playlistsSignature(desktop))
        assertNotEquals(playlistsSignature(phone), playlistsSignature(JsonArray(phone!!.jsonArray.take(1))))
        assertNotEquals(playlistsSignature(phone), playlistsSignature(AppJson.parseToJsonElement(phone.toString().replace("\"Two\"", "\"Renamed\""))))
        assertEquals(playlistsSignature(JsonArray(emptyList())), playlistsSignature(null))
    }
}
