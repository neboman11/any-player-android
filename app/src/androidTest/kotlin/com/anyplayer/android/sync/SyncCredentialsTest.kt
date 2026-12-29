package com.anyplayer.android.sync

import androidx.media3.session.MediaController
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anyplayer.android.MainActivity
import com.anyplayer.android.core.model.PlaylistType
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.songKey
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.auth.StoredConnection
import com.anyplayer.android.data.playlists.PlaylistRepository
import com.anyplayer.android.data.settings.PlayerSettingsStore
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.data.sync.SyncEngine
import com.anyplayer.android.dj.DjController
import com.anyplayer.android.history.PlayHistory
import com.anyplayer.android.playback.PlaybackEngine
import com.anyplayer.android.testing.Device
import com.anyplayer.android.testing.Device.awaitUntil
import com.anyplayer.android.testing.Device.onMain
import com.anyplayer.android.testing.Recorded
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The whole app with a sync server that records every request it gets. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class SyncCredentialsTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val notifications = Device.notificationPermission()
    @Inject lateinit var sync: Provider<SyncEngine>
    @Inject lateinit var engine: Provider<PlaybackEngine>
    @Inject lateinit var dj: Provider<DjController>
    @Inject lateinit var history: PlayHistory
    @Inject lateinit var syncSettings: SyncSettingsStore
    @Inject lateinit var playerSettings: PlayerSettingsStore
    @Inject lateinit var connections: ConnectionStore
    @Inject lateinit var playlists: PlaylistRepository
    private lateinit var server: FakeSyncServer
    private var app: ActivityScenario<MainActivity>? = null
    private var controller: MediaController? = null

    @Before fun setUp() { hilt.inject(); server = FakeSyncServer() }
    @After fun tearDown() {
        engine.get().pause()
        controller?.let { onMain { it.release() } }
        app?.close()
        server.shutdown()
    }

    private fun holdsCredential(request: Recorded) =
        listOf(TOKEN, PASSWORD).any { it in request.url.toString() || it in request.body || it in request.headers.toString() }

    @Test fun onlyTheAiDjsIntroRequestCarriesACredential() = runBlocking {
        val music = server.server
        fun song(n: Int) = Track("$n", "Song $n", "Artist", durationMs = 4_000, source = SourceType.PLEX,
            url = music.audio("/plex/parts/$n.wav", 4_000).replace("://", "://me:$PASSWORD@") + "?X-Plex-Token=$TOKEN",
            imageUrl = music.url("/plex/library/metadata/$n/thumb/1?X-Plex-Token=$TOKEN"))
        val songs = (1..3).map(::song)
        music.json("POST", "/v1/plays") { """{"accepted":1}""" }
        music.json("GET", "/v1/dj-") { "[]" }
        music.json("POST", "/v1/dj-intros/lookup") { """{"track_key":"plex:1","excluded":false}""" }
        connections.update(SourceType.PLEX) { StoredConnection(SourceType.PLEX, music.url("/plex").replace("://", "://me:$PASSWORD@"), token = TOKEN) }
        syncSettings.update { it.copy(serverTarget = server.target, authToken = "sync-token", syncAppState = true, syncPlaylists = true,
            syncProviderConfiguration = true, syncSettings = true) }
        val playlist = playlists.create("Plex mix", PlaylistType.STANDARD)
        songs.forEach { playlists.addTrack(playlist.id, it) }
        playlists.linkSongs(playlist.id, songs[0].songKey(), SongKey(SourceType.PLEX, "2"))
        val player = engine.get()
        player.awaitRestored()
        history.start()
        app = ActivityScenario.launch(MainActivity::class.java)
        player.setQueue(songs, links = setOf(0), autoPlay = false)
        awaitUntil { player.queue.value.entries.size == 3 }
        sync.get().connect()
        awaitUntil(timeoutMs = 60_000, message = "connected") { sync.get().state.value.realtimeConnected }
        controller = Device.connectController()
        onMain { controller!!.play() }
        // Playing to the end sends the queue, positions without the queue, plays and later playlist edits.
        awaitUntil(message = "plays uploaded") { music.requestsTo("/v1/plays", "POST").isNotEmpty() }
        playlists.rename(playlist.id, "Renamed")
        awaitUntil(message = "playlist uploaded again") { music.requestsTo("/v1/state/playlists").any { "Renamed" in it.body } }
        assertFalse("off by default", playerSettings.settings.value.aiDjEnabled)
        dj.get().introTiming(songs[0])
        fun toSync() = music.log.filter { it.path.startsWith("/v1/") }
        assertTrue(toSync().map { it.path }.containsAll(listOf("/v1/snapshot", "/v1/state/app-state", "/v1/state/playlists",
            "/v1/state/settings", "/v1/state/provider-configuration", "/v1/plays", INTRO_LOOKUP)))
        assertEquals("While the AI DJ is off, no request carries a credential", emptyList<String>(), toSync().filter(::holdsCredential).map { it.path })

        dj.get().setEnabled(true)
        awaitUntil { playerSettings.settings.value.aiDjEnabled }
        dj.get().introTiming(songs[0])
        // The one exception: the server fetches the song's audio itself to find where the vocals start.
        assertEquals(setOf(INTRO_LOOKUP), toSync().filter(::holdsCredential).map { it.path }.toSet())
    }

    private companion object {
        const val TOKEN = "FAKE-PLEX-TOKEN"
        const val PASSWORD = "FAKE-PASSWORD"
        const val INTRO_LOOKUP = "/v1/dj-intros/lookup"
    }
}
