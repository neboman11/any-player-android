package com.anyplayer.android.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anyplayer.android.core.model.PlaylistType
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.songKey
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.db.entity.SongLinkEntity
import com.anyplayer.android.data.playlists.PlaylistRepository
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.data.sync.SyncEngine
import com.anyplayer.android.testing.Device
import com.anyplayer.android.testing.Device.awaitUntil
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Room's own change notices drive the uploads here, unlike in the JVM tests. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class PairSyncTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val notifications = Device.notificationPermission()

    @Inject lateinit var sync: Provider<SyncEngine>
    @Inject lateinit var syncSettings: SyncSettingsStore
    @Inject lateinit var playlists: PlaylistRepository
    @Inject lateinit var database: AppDatabase
    private lateinit var server: FakeSyncServer

    @Before fun setUp() { hilt.inject(); server = FakeSyncServer() }
    @After fun tearDown() = server.shutdown()

    @Test fun aChangeInTheLinksTableAloneIsUploaded() = runBlocking {
        syncSettings.update {
            it.copy(serverTarget = server.target, authToken = "test-token", syncAppState = false, syncPlaylists = true,
                syncProviderConfiguration = false, syncSettings = false)
        }
        val tracks = listOf("a", "b").map { Track(it, it, "Artist", source = SourceType.PLEX) }
        val playlist = playlists.create("Pairs", PlaylistType.STANDARD)
        tracks.forEach { playlists.addTrack(playlist.id, it) }
        sync.get().connect()
        withTimeout(60_000) { sync.get().state.first { it.status == "Connected. Pushed local data to server." } }
        fun pairs() = server.namespaces["playlists"]?.jsonArray?.singleOrNull()?.jsonObject?.get("pairs")?.jsonArray?.size ?: 0
        // Opening the realtime connection checks for uploads too; that has to be over first.
        withTimeout(60_000) { sync.get().state.first { it.realtimeConnected } }
        kotlinx.coroutines.delay(6_000)
        assertEquals(0, pairs())
        // Written directly: the repository also touches the playlist's own row.
        val (a, b) = tracks.map { it.songKey() }
        database.customPlaylistDao().insertLinks(listOf(SongLinkEntity(playlist.id, a.source, a.id, b.source, b.id)))
        awaitUntil(message = "pair uploaded") { pairs() == 1 }
        database.customPlaylistDao().clearLinks(playlist.id)
        awaitUntil(message = "removal uploaded") { pairs() == 0 }
    }
}
