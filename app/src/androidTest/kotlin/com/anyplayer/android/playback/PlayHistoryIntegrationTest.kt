package com.anyplayer.android.playback

import androidx.media3.session.MediaController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.RepeatMode
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.history.PlayHistory
import com.anyplayer.android.testing.Device
import com.anyplayer.android.testing.Device.awaitUntil
import com.anyplayer.android.testing.Device.onMain
import com.anyplayer.android.testing.TestServer
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Real decoder, Room and HTTP: what is played ends up on the sync server. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class PlayHistoryIntegrationTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val notifications = Device.notificationPermission()
    @Inject lateinit var engines: Provider<PlaybackEngine>
    @Inject lateinit var history: PlayHistory
    @Inject lateinit var settings: SyncSettingsStore
    @Inject lateinit var database: AppDatabase
    private lateinit var server: TestServer
    private var controller: MediaController? = null

    @Before fun setUp() { hilt.inject(); server = TestServer() }
    @After fun tearDown() { engines.get().pause(); controller?.let { onMain { it.release() } }; server.close() }

    @Test fun repeatedSkippedAndFinishedSongsReachTheServerAsPlayed() = runBlocking {
        server.json("POST", "/v1/plays") { """{"accepted":1}""" }
        settings.update { it.copy(serverTarget = server.baseUrl, authToken = "token") }
        fun song(id: String, ms: Long) = Track(id, "Song $id", "Artist $id", source = SourceType.CUSTOM, durationMs = ms,
            url = server.audio("/audio/$id.wav", ms), imageUrl = "${server.baseUrl}/art?X-Plex-Token=secret")
        val engine = engines.get()
        engine.awaitRestored()
        history.start()
        engine.setRepeat(RepeatMode.ONE)
        engine.setQueue(listOf(song("repeated", 4_000), song("skipped", 60_000), song("last", 4_000)), autoPlay = false)
        // Started through the media session: Android 15 refuses audio focus to a background process.
        val car = Device.connectController().also { controller = it }
        awaitUntil { engine.queue.value.entries.size == 3 }
        onMain { car.play() }
        fun uploaded() = server.requestsTo("/v1/plays", "POST").flatMap { AppJson.parseToJsonElement(it.body).jsonObject["plays"]!!.jsonArray }
            .associateBy { it.jsonObject["id"]!!.jsonPrimitive.content }.values.map { it.jsonObject }
        awaitUntil(message = "first repeat uploaded") { uploaded().size == 1 }
        engine.setRepeat(RepeatMode.OFF)
        awaitUntil(message = "skipped song playing") { engine.queue.value.current?.track?.id == "skipped" && engine.positionMs() > 500 }
        engine.next()
        awaitUntil(message = "last song uploaded") { uploaded().any { it["track_id"]!!.jsonPrimitive.content == "last" } }

        val plays = uploaded()
        assertEquals(listOf("repeated", "repeated", "last"), plays.map { it["track_id"]!!.jsonPrimitive.content })
        plays.forEach { play ->
            assertTrue("$play", play["listened_ms"]!!.jsonPrimitive.long in 2_500..4_000)
            assertFalse("$play", "image_url" in play)
        }
        awaitUntil(message = "outbox emptied") { runBlocking { database.playOutboxDao().finished(10).isEmpty() } }
    }
}
