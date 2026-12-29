package com.anyplayer.android.playback

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionError
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.BreakOverlay
import com.anyplayer.android.core.model.PendingBreak
import com.anyplayer.android.core.model.PlaybackStateType
import com.anyplayer.android.core.model.RepeatMode
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.db.entity.QueueEntryEntity
import com.anyplayer.android.data.db.entity.QueueMetaEntity
import com.anyplayer.android.data.store.SecurePrefs
import com.anyplayer.android.playback.persistence.LegacyPlaybackState
import com.anyplayer.android.testing.Audio
import com.anyplayer.android.testing.Device
import com.anyplayer.android.testing.Device.awaitUntil
import com.anyplayer.android.testing.Device.onMain
import com.anyplayer.android.testing.TestServer
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real session, decoder, encrypted preferences and on-disk Room; each method gets a fresh process. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class PlaybackIntegrationTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val notifications = Device.notificationPermission()

    @Inject lateinit var engineProvider: Provider<PlaybackEngine>
    @Inject lateinit var database: AppDatabase
    @Inject lateinit var exo: com.anyplayer.android.playback.backend.ExoBackend
    @Inject lateinit var secure: SecurePrefs

    private lateinit var server: TestServer
    private var browser: MediaBrowser? = null
    private val engine get() = engineProvider.get()

    @Before fun setUp() {
        hilt.inject()
        server = TestServer()
    }

    @After fun tearDown() = runBlocking {
        engine.pause()
        browser?.let { onMain { it.release() } }
        server.close()
    }

    @Test fun browserExposesPlayOrderPagingAndUidOrTrackLookup() = runBlocking {
        val songs = songs(4)
        seed(songs, order = listOf(3, 1, 4, 2), cursorUid = 4)
        playerPrefs().edit().putBoolean("shuffle", true).commit()
        engine.awaitRestored()
        val car = connect()
        val root = onMain { car.getLibraryRoot(null) }.get(30, TimeUnit.SECONDS)
        assertEquals("root", root.value!!.mediaId)
        assertEquals("Any Player", root.value!!.mediaMetadata.title.toString())
        assertEquals(true, root.value!!.mediaMetadata.isBrowsable)
        assertEquals(false, root.value!!.mediaMetadata.isPlayable)
        val first = onMain { car.getChildren("root", 0, 2, null) }.get(30, TimeUnit.SECONDS).value!!
        val second = onMain { car.getChildren("root", 1, 2, null) }.get(30, TimeUnit.SECONDS).value!!
        assertEquals(listOf("3", "1", "4", "2"), (first + second).map { it.mediaId })
        assertEquals(listOf(songs[2].title, songs[0].title), first.map { it.mediaMetadata.title.toString() })
        assertTrue(onMain { car.getChildren("root", 2, 2, null) }.get(30, TimeUnit.SECONDS).value!!.isEmpty())
        assertTrue(onMain { car.getChildren("missing-parent", 0, 2, null) }.get(30, TimeUnit.SECONDS).value!!.isEmpty())
        val byUid = onMain { car.getItem("4") }.get(30, TimeUnit.SECONDS).value!!
        val byTrack = onMain { car.getItem(songs[3].id) }.get(30, TimeUnit.SECONDS).value!!
        assertEquals("4", byUid.mediaId)
        assertEquals(byUid.mediaMetadata, byTrack.mediaMetadata)
        assertEquals(songs[3].artist, byTrack.mediaMetadata.artist.toString())
        assertEquals(SessionError.ERROR_BAD_VALUE, onMain { car.getItem("unknown") }.get(30, TimeUnit.SECONDS).resultCode)
    }

    @Test fun controllerTransportSeekPreviousModesAndVolumeReachEngineAndSession() = runBlocking {
        val songs = songs(3)
        queue(songs, 1)
        val car = connect()
        onMain { car.play() }
        playing(songs[1])
        awaitUntil(message = "session reports playing") { onMain { car.isPlaying && car.mediaMetadata.title.toString() == songs[1].title } }
        onMain { car.pause() }
        awaitUntil { !engine.player.value.playRequested && onMain { !car.playWhenReady } }
        onMain { car.seekTo(7_000) }
        awaitUntil(message = "paused seek") { engine.positionMs() in 6_800..7_200 && onMain { car.currentPosition in 6_800..7_200 } }
        onMain { car.seekToPrevious() }
        awaitUntil(message = "previous restarts after three seconds") { engine.positionMs() < 1_000 && onMain { car.currentPosition < 1_000 } }
        assertEquals(songs[1], engine.queue.value.current!!.track)
        onMain { car.seekTo(1_000) }
        awaitUntil { engine.positionMs() in 800..1_200 }
        onMain { car.seekToPrevious() }
        playing(songs[0])
        awaitUntil { onMain { car.mediaMetadata.title.toString() == songs[0].title } }
        onMain { car.seekToNext() }
        playing(songs[1])
        awaitUntil { onMain { car.mediaMetadata.title.toString() == songs[1].title } }
        onMain { car.shuffleModeEnabled = true; car.volume = 0.37f }
        awaitUntil { engine.queue.value.shuffle && engine.player.value.volume == 37 && onMain { car.shuffleModeEnabled && kotlin.math.abs(car.volume - 0.37f) < 0.01f } }
        assertEquals(songs[1], engine.queue.value.current!!.track)
        for ((session, mode) in listOf(Player.REPEAT_MODE_ONE to RepeatMode.ONE, Player.REPEAT_MODE_ALL to RepeatMode.ALL, Player.REPEAT_MODE_OFF to RepeatMode.OFF)) {
            onMain { car.repeatMode = session }
            awaitUntil { engine.queue.value.repeat == mode && onMain { car.repeatMode == session } }
        }
        onMain { car.shuffleModeEnabled = false; car.pause() }
        awaitUntil { !engine.queue.value.shuffle && !engine.player.value.playRequested && onMain { !car.isPlaying && !car.shuffleModeEnabled } }
        assertEquals(listOf(0, 1, 2), engine.queue.value.order)
    }

    @Test fun controllerCanReturnToEvictedTracksAndFollowQueueReplacement() = runBlocking {
        val url = server.audio("/audio/window.wav", 30_000)
        val tracks = List(105) { i -> Track("window-$i", "Window $i", "Integration Artist",
            source = SourceType.CUSTOM, durationMs = 30_000, url = url) }
        queue(tracks)
        val car = connect()
        awaitUntil { onMain { car.mediaMetadata.title.toString() == "Window 0" } }
        assertEquals(51, onMain { car.mediaItemCount })
        assertEquals(0, onMain { car.currentMediaItemIndex })
        assertEquals("Window 50", onMain { car.getMediaItemAt(50).mediaMetadata.title.toString() })
        engine.playEntry(engine.queue.value.entries[53].uid)
        awaitUntil {
            onMain { car.mediaMetadata.title.toString() == "Window 53" && car.mediaItemCount == 61 &&
                car.currentMediaItemIndex == 10 &&
                car.getMediaItemAt(0).mediaMetadata.title.toString() == "Window 43" &&
                car.getMediaItemAt(60).mediaMetadata.title.toString() == "Window 103" }
        }
        onMain { car.seekTo(11, 2_000) }
        awaitUntil(message = "indexed seek moves the engine to Window 54 at two seconds") {
            engine.queue.value.cursor == 54 && engine.positionMs() in 2_000..3_000 &&
                onMain { car.mediaMetadata.title.toString() == "Window 54" &&
                    car.currentMediaItemIndex == 10 &&
                    car.getMediaItemAt(0).mediaMetadata.title.toString() == "Window 44" &&
                    car.getMediaItemAt(60).mediaMetadata.title.toString() == "Window 104" }
        }
        engine.playEntry(engine.queue.value.entries.last().uid)
        awaitUntil { onMain { car.mediaMetadata.title.toString() == "Window 104" && car.mediaItemCount == 11 &&
            car.getMediaItemAt(0).mediaMetadata.title.toString() == "Window 94" } }
        engine.playEntry(engine.queue.value.entries.first().uid)
        awaitUntil { onMain { car.mediaMetadata.title.toString() == "Window 0" } }
        engine.setQueue(emptyList(), autoPlay = false)
        awaitUntil { onMain { car.mediaItemCount == 0 } }
        queue(listOf(tracks.last()))
        awaitUntil { onMain { car.mediaItemCount == 1 && car.mediaMetadata.title.toString() == "Window 104" } }
    }

    @Test fun setMediaItemsPreservesMatchingQueueButReplacesWithResolvedSubset() = runBlocking {
        val songs = songs(3)
        queue(songs, 1)
        engine.seekTo(4_000)
        awaitUntil { engine.positionMs() == 4_000L }
        val original = engine.queue.value
        val car = connect()
        onMain {
            car.setMediaItems(original.entries.reversed().map { MediaItem.Builder().setMediaId(it.uid.toString()).build() }, 0, 0)
            // Player commands share a per-controller queue; library calls do not.
            car.repeatMode = Player.REPEAT_MODE_ALL
        }
        awaitUntil(message = "queued player command follows setMediaItems") { engine.queue.value.repeat == RepeatMode.ALL }
        assertEquals(original.copy(repeat = RepeatMode.ALL), engine.queue.value)
        assertEquals(4_000L, engine.positionMs())
        onMain { car.setMediaItems(listOf(MediaItem.Builder().setMediaId(songs[2].id).build()), 0, 2_000) }
        awaitUntil(message = "resolved subset replaces queue") { engine.queue.value.entries.map { it.track } == listOf(songs[2]) }
        awaitUntil { engine.positionMs() == 2_000L && onMain { car.mediaItemCount == 1 && car.mediaMetadata.title.toString() == songs[2].title } }
        assertFalse(engine.player.value.playRequested)
    }

    @Test fun browsingToSecondSongLoadsWholePair() = runBlocking {
        val songs = songs(4)
        queue(songs, links = setOf(1))
        val car = connect()
        browseTo(car, engine.queue.value.entries[2].uid, 20_000)
        playing(songs[1])
        assertEquals(listOf(songs[1], songs[2]), engine.queue.value.entries.map { it.track })
        assertEquals(setOf(0), engine.queue.value.links)
        assertEquals(0, engine.queue.value.cursor)
        assertTrue("the second song's position was applied to the first", engine.positionMs() < 10_000)
        awaitUntil { onMain { car.mediaItemCount == 2 && car.currentMediaItemIndex == 0 && car.mediaMetadata.title.toString() == songs[1].title } }
    }

    @Test fun browsingToSecondSongOfPairOnlyQueueStartsAtFirst() = runBlocking {
        val songs = songs(2)
        queue(songs, 1, links = setOf(0))
        engine.seekTo(20_000)
        awaitUntil { engine.positionMs() == 20_000L }
        val uids = engine.queue.value.entries.map { it.uid }
        val car = connect()
        browseTo(car, uids[1], 20_000)
        playing(songs[0])
        assertEquals("the queue was replaced", uids, engine.queue.value.entries.map { it.uid })
        assertEquals(setOf(0), engine.queue.value.links)
        assertTrue("the second song's position was applied to the first", engine.positionMs() < 10_000)
        awaitUntil(message = "controller shows the whole pair") {
            onMain { car.mediaItemCount == 2 && car.currentMediaItemIndex == 0 && car.mediaMetadata.title.toString() == songs[0].title }
        }
        onMain { car.seekTo(29_000) }
        playing(songs[1])
        awaitUntil(message = "controller follows into the second song") {
            onMain { car.currentMediaItemIndex == 1 && car.mediaMetadata.title.toString() == songs[1].title }
        }
    }

    @Test fun controllerSeekInsideSecondSongDoesNotRestartPair() = runBlocking {
        val songs = songs(3)
        queue(songs, 1, links = setOf(0))
        val starts = CopyOnWriteArrayList<Long>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { engine.events.collect { if (it is EngineEvent.TrackStarted) starts += it.uid } }
        try {
            val car = connect()
            onMain { car.play() }
            playing(songs[1])
            awaitUntil { onMain { car.currentMediaItemIndex == 1 && car.isPlaying } }
            val second = engine.queue.value.current!!.uid
            for ((position, seek) in listOf<Pair<Long, (Long) -> Unit>>(
                20_000L to { ms -> car.seekTo(ms) },
                10_000L to { ms -> car.seekTo(1, ms) },
                0L to { ms -> car.seekTo(ms) },
            )) {
                onMain { seek(position) }
                awaitUntil(message = "seek to $position within the second song") {
                    engine.positionMs() in position..position + 3_000 && onMain { car.currentPosition in position..position + 3_000 }
                }
                playing(songs[1])
            }
            assertEquals("another song was started", setOf(second), starts.toSet())
            // Choosing the second song itself, rather than a point in it, starts the pair.
            onMain { car.seekToDefaultPosition(1) }
            playing(songs[0])
        } finally { collector.cancelAndJoin() }
    }

    @Test fun restoredQueueCursorAndPositionAreAvailableToCarBeforePlayback() = runBlocking {
        val songs = songs(3)
        seed(songs, order = listOf(3, 1, 2), cursorUid = 1)
        playerPrefs().edit().putBoolean("shuffle", true).putString("repeat", "ALL")
            .putInt("volume", 42).putLong("positionMs", 6_000).putBoolean("normalizationEnabled", true).commit()
        engine.awaitRestored()
        val car = connect()
        awaitUntil { onMain { car.mediaItemCount == 3 && car.currentMediaItem?.mediaId == "1" && car.currentPosition == 6_000L } }
        assertEquals(listOf("3", "1", "2"), onMain { (0 until car.mediaItemCount).map { car.getMediaItemAt(it).mediaId } })
        assertEquals(1, onMain { car.currentMediaItemIndex })
        assertEquals(Player.REPEAT_MODE_ALL, onMain { car.repeatMode })
        assertEquals(0.42f, onMain { car.volume }, 0.01f)
        assertTrue(onMain { car.shuffleModeEnabled })
        assertFalse(onMain { car.playWhenReady })
        assertTrue(engine.player.value.normalization)
        assertTrue("Cold restore/browse must not fetch audio", server.log.isEmpty())
        onMain { car.play() }
        playing(songs[0])
        assertTrue(engine.positionMs() >= 6_000)
        assertEquals(songs[0].title, onMain { car.mediaMetadata.title.toString() })
    }

    @Test fun exoAutomaticallyAdvancesThenStopsAtEndOfQueue() = runBlocking {
        val songs = songs(2, 2_000)
        queue(songs)
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        playing(songs[1])
        awaitUntil { onMain { car.mediaMetadata.title.toString() == songs[1].title } }
        awaitUntil(message = "queue end pauses") { !engine.player.value.playRequested && engine.player.value.status == PlaybackStateType.PAUSED }
        assertEquals(songs[1], engine.queue.value.current!!.track)
        assertTrue(engine.positionMs() >= 1_800)
        awaitUntil { onMain { !car.isPlaying && !car.playWhenReady } }
    }

    @Test fun exoDoesNotReadAudioBeyondTheNextSong() = runBlocking {
        val songs = songs(4, 3_000)
        queue(songs)
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        awaitUntil(message = "first song still playing with second song prefetched") {
            engine.queue.value.cursor == 0 && engine.positionMs() >= 1_000 &&
                server.requestsTo("/audio/playback-2.wav").isNotEmpty()
        }
        assertTrue("Third song fetched before playback advanced", server.requestsTo("/audio/playback-3.wav").isEmpty())
        assertTrue("Fourth song fetched before playback advanced", server.requestsTo("/audio/playback-4.wav").isEmpty())
        playing(songs[1])
        awaitUntil(message = "third song prefetched while second plays") {
            engine.queue.value.cursor == 1 && engine.positionMs() >= 1_000 &&
                server.requestsTo("/audio/playback-3.wav").isNotEmpty()
        }
        assertTrue("Fourth song fetched while second song played", server.requestsTo("/audio/playback-4.wav").isEmpty())
        playing(songs[2])
        playing(songs[3])
    }

    @Test fun skippingIntoTalkOverBreakKeepsVoiceOnTheSongClockWhileTheSongLoadsSlowly() = runBlocking {
        val songs = songs(3)
        // The skip lands before the target's prefetch finishes, so the target is still loading.
        server.route("GET", "/audio/playback-2.wav") { MockResponse().setHeadersDelay(3, TimeUnit.SECONDS)
            .setHeader("Content-Type", "audio/wav").setBody(okio.Buffer().write(Audio.silentWav(30_000))) }
        queue(songs)
        val target = engine.queue.value.entries[1].uid
        fun local(name: String, ms: Long) = java.io.File(Device.context.filesDir, name)
            .apply { writeBytes(Audio.silentWav(ms)) }.toURI().toString()
        val overlay = BreakOverlay(target, local("talkover-voice.wav", 8_000), 8_000, 50, 30)
        engine.setPendingBreak(PendingBreak(target, "talkover", local("talkover-lead.wav", 50), overlay))
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        awaitUntil { engine.positionMs() >= 500 }
        engine.next()
        playing(songs[1])
        var samples = 0
        while (true) {
            val (song, voice) = onMain { engine.positionMs() to exo.overlayVoicePositionMs }
            if (voice == null || song >= 6_000) break
            if (song >= 500) {
                samples++
                assertTrue("voice $voice ms drifted from song $song ms + lead", kotlin.math.abs(voice - (song + 50)) <= 400)
            }
            Thread.sleep(100)
        }
        assertTrue("voice stopped before the song reached 6 s", samples >= 40)
    }

    @Test fun breakVoiceStartsInThePreviousSongsFadeOutAndTheTargetKeepsItsTiming() = runBlocking {
        val songs = songs(3, 6_000)
        queue(songs)
        val (previous, target) = engine.queue.value.entries.let { it[0].uid to it[1].uid }
        fun local(name: String, ms: Long) = java.io.File(Device.context.filesDir, name)
            .apply { writeBytes(Audio.silentWav(ms)) }.toURI().toString()
        // A 3 s head start over the first song's last 3 s, then 50 ms of silence before the target.
        val overlay = BreakOverlay(target, local("fade-voice.wav", 8_000), 8_000, 3_050, 30, previous, 3_000)
        engine.setPendingBreak(PendingBreak(target, "fade", local("fade-lead.wav", 3_050), overlay))
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        var early = 0
        var preRolled = 0
        var onTarget = 0
        val deadline = android.os.SystemClock.elapsedRealtime() + 20_000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val (track, inBreak, song) = onMain {
                Triple(engine.queue.value.current?.track, engine.player.value.activeBreak != null, engine.positionMs())
            }
            val (voice, volume) = onMain { exo.overlayVoicePositionMs to exo.mainVolume }
            when {
                inBreak -> Unit
                track == songs[0] && song in 500..2_700 -> {
                    early++
                    assertNull("voice started at $voice ms before the head start (song $song ms)", voice)
                }
                track == songs[0] && song in 3_400..5_700 -> {
                    preRolled++
                    assertTrue("voice $voice ms not 3 s behind the fading song at $song ms",
                        voice != null && kotlin.math.abs(voice - (song - 3_000)) <= 400)
                    assertEquals("fade-out was ducked", 1f, volume!!, 0.01f)
                }
                track == songs[1] && song >= 300 -> {
                    if (voice == null || song >= 4_000) break
                    onTarget++
                    // Without the hand-off the silent item would replay the head start and put the voice 3 s ahead.
                    assertTrue("voice $voice ms drifted from target $song ms + 3.05 s", kotlin.math.abs(voice - (song + 3_050)) <= 400)
                    assertEquals("target not ducked under the voice", 0.3f, volume!!, 0.01f)
                }
            }
            Thread.sleep(100)
        }
        assertTrue("samples: early $early, head start $preRolled, target $onTarget", early >= 10 && preRolled >= 10 && onTarget >= 20)
    }

    @Test fun repeatOneReplaysRealAudioWithoutAdvancingQueue() = runBlocking {
        val songs = songs(2, 2_000)
        queue(songs)
        val starts = CopyOnWriteArrayList<Long>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { engine.events.collect { if (it is EngineEvent.TrackStarted) starts += it.uid } }
        try {
            val car = connect()
            onMain { car.repeatMode = Player.REPEAT_MODE_ONE; car.play() }
            playing(songs[0])
            awaitUntil(message = "first pass reaches end") { engine.positionMs() >= 1_300 }
            awaitUntil(message = "repeat-one decoder transition") { starts.size >= 2 && engine.positionMs() < 1_000 }
            assertEquals(setOf(engine.queue.value.current!!.uid), starts.toSet())
            assertEquals(songs[0], engine.queue.value.current!!.track)
            assertTrue(onMain { car.isPlaying })
            assertEquals(Player.REPEAT_MODE_ONE, onMain { car.repeatMode })
        } finally { collector.cancelAndJoin() }
    }

    @Test fun repeatAllWrapsFromLastTrackToFirst() = runBlocking {
        val songs = songs(2, 2_000)
        queue(songs, 1)
        val car = connect()
        onMain { car.repeatMode = Player.REPEAT_MODE_ALL; car.play() }
        playing(songs[1])
        playing(songs[0])
        awaitUntil { onMain { car.mediaMetadata.title.toString() == songs[0].title && car.isPlaying } }
        assertEquals(0, engine.queue.value.cursor)
        assertTrue(engine.player.value.playRequested)
    }

    @Test fun httpFailureIsRetriedBeforeSkippingToPlayableSuccessor() = runBlocking {
        val songs = songs(2)
        server.route("GET", "/audio/${songs[0].id}.wav") { MockResponse().setResponseCode(500) }
        queue(songs)
        val car = connect()
        onMain { car.play() }
        playing(songs[1])
        assertTrue("Initial request plus three backend retries", server.requestsTo("/audio/${songs[0].id}.wav").size >= 4)
        assertTrue(server.requestsTo("/audio/${songs[1].id}.wav").isNotEmpty())
        awaitUntil { onMain { car.isPlaying && car.mediaMetadata.title.toString() == songs[1].title } }
        assertNull(engine.player.value.error)
    }

    @Test fun missingUrlIsSkippedWithUserVisibleCantPlayError() = runBlocking {
        val songs = songs(2)
        val unavailable = songs[0].copy(url = null, title = "Missing stream")
        engine.awaitRestored()
        engine.setQueue(listOf(unavailable, songs[1]), autoPlay = false)
        awaitUntil { engine.queue.value.current?.track == songs[1] && engine.player.value.error == "Can't play \"Missing stream\"" }
        assertEquals("Can't play \"Missing stream\"", engine.player.value.error)
        val car = connect()
        onMain { car.play() }
        playing(songs[1])
        awaitUntil { onMain { car.mediaMetadata.title.toString() == songs[1].title } }
        // The skip notice is not a lasting error once the replacement plays.
        awaitUntil(message = "Can't play error cleared while the replacement plays") { engine.player.value.error == null }
        assertEquals(PlaybackStateType.PLAYING, engine.player.value.status)
        assertNull(onMain { car.playerError })
    }

    @Test fun playingPostsMediaNotificationWithCurrentTitle() = runBlocking {
        val songs = songs(1)
        queue(songs)
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        val manager = Device.context.getSystemService(NotificationManager::class.java)
        awaitUntil(message = "media session notification shows current title") {
            manager.activeNotifications.any {
                it.notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION) &&
                    it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == songs[0].title
            }
        }
        val notification = manager.activeNotifications.single {
            it.notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
        }.notification
        assertEquals(Notification.CATEGORY_TRANSPORT, notification.category)
        assertNotNull(notification.extras.getParcelable<android.os.Parcelable>(Notification.EXTRA_MEDIA_SESSION))
    }

    /** Writes are checked through read-only Room/prefs access; seeded restore is covered separately. */
    @Test fun enginePersistsQueueCursorAndPlaybackFlags() = runBlocking {
        val songs = songs(3)
        queue(songs)
        engine.setShuffle(true)
        awaitUntil { engine.queue.value.shuffle }
        engine.next()
        awaitUntil { engine.queue.value.current!!.track != songs[0] }
        engine.pause()
        awaitUntil { !engine.player.value.playRequested && engine.player.value.status == PlaybackStateType.PAUSED }
        engine.seekTo(5_000)
        engine.setVolume(31)
        engine.setRepeat(RepeatMode.ALL)
        engine.setNormalization(true)
        awaitUntil { engine.positionMs() == 5_000L && engine.player.value.volume == 31 && engine.player.value.normalization }
        val expected = engine.queue.value
        awaitUntil(message = "settings persisted") {
            playerPrefs().let {
                it.getLong("positionMs", -1) == 5_000L && it.getInt("volume", -1) == 31 &&
                    it.getBoolean("shuffle", false) && it.getString("repeat", null) == "ALL" &&
                    it.getBoolean("normalizationEnabled", false)
            }
        }
        // Poll suspend DAO from the test thread, never main; content is deliberately debounced.
        awaitUntil(message = "queue persisted") {
            runBlocking {
                database.queueDao().snapshot().let {
                    it.entries.map { row -> row.uid } == expected.entries.map { entry -> entry.uid } &&
                        it.entries.map { row -> AppJson.decodeFromString<Track>(row.trackJson) } == expected.entries.map { entry -> entry.track } &&
                        it.meta?.cursorUid == expected.current!!.uid &&
                        it.meta?.orderUids == expected.order.joinToString(",") { i -> expected.entries[i].uid.toString() }
                }
            }
        }
    }

    @Test fun encryptedLegacyPlaybackMigratesOrderFlagsAndRetiresStatus() = runBlocking {
        val songs = songs(3)
        val legacy = LegacyPlaybackState(queue = songs, orderedQueue = listOf(songs[2], songs[0], songs[1]),
            currentQueueIndex = 1, positionMs = 7_000, shuffle = true, repeatMode = RepeatMode.ONE, volume = 63,
            audioNormalizationEnabled = true, audioNormalizationStrictMode = true, showDjEntriesInQueue = true)
        val prefs = secure.open(SecurePrefs.PLAYBACK_STATE)
        assertTrue(prefs.edit().putString("status", AppJson.encodeToString(legacy)).commit())
        engine.awaitRestored()
        assertEquals(listOf(2, 0, 1), engine.queue.value.order)
        assertEquals(songs[1], engine.queue.value.current!!.track)
        assertEquals(2, engine.queue.value.cursor)
        assertEquals(7_000L, engine.positionMs())
        assertEquals(63, engine.player.value.volume)
        assertEquals(RepeatMode.ONE, engine.queue.value.repeat)
        assertTrue(engine.queue.value.shuffle)
        assertTrue(engine.player.value.normalization)
        assertFalse(prefs.contains("status"))
        val snapshot = database.queueDao().snapshot()
        assertEquals("3,1,2", snapshot.meta!!.orderUids)
        assertEquals(2L, snapshot.meta!!.cursorUid)
        assertEquals(songs, snapshot.entries.map { AppJson.decodeFromString<Track>(it.trackJson) })
        awaitUntil(message = "legacy playback flags persisted") {
            playerPrefs().let {
                it.getInt("volume", -1) == 63 && it.getLong("positionMs", -1) == 7_000L &&
                    it.getBoolean("shuffle", false) && it.getBoolean("normalizationEnabled", false) &&
                    it.getBoolean("normalizationStrict", false) && it.getBoolean("showDjEntriesInQueue", false) &&
                    it.getString("repeat", null) == "ONE"
            }
        }
        assertTrue("Migration must remain local", server.log.isEmpty())
    }

    @Test fun interruptedLegacyMigrationDoesNotOverwriteExistingRoomQueue() = runBlocking {
        val songs = songs(3)
        seed(listOf(songs[2]), cursorUid = 1)
        val prefs = secure.open(SecurePrefs.PLAYBACK_STATE)
        prefs.edit().putString("status", AppJson.encodeToString(LegacyPlaybackState(queue = songs, currentQueueIndex = 0, volume = 55))).commit()
        engine.awaitRestored()
        assertEquals(listOf(songs[2]), engine.queue.value.entries.map { it.track })
        assertEquals(55, engine.player.value.volume)
        assertFalse(prefs.contains("status"))
        assertEquals(1, database.queueDao().entries().size)
    }

    @Test fun trailingSilenceBeforeABreakIsSkippedWithoutBreakingTheVoiceTiming() = runBlocking {
        val songs = songs(3, 6_000)
        queue(songs)
        val (previous, target) = engine.queue.value.entries.let { it[0].uid to it[1].uid }
        fun local(name: String, ms: Long) = java.io.File(Device.context.filesDir, name)
            .apply { writeBytes(Audio.silentWav(ms)) }.toURI().toString()
        // The first song's last 2 s are silence: its music ends at 4 s, and the voice starts 2 s before that.
        val overlay = BreakOverlay(target, local("trim-voice.wav", 8_000), 8_000, 2_050, 30, previous, 2_000, trimMs = 2_000)
        engine.setPendingBreak(PendingBreak(target, "trim", local("trim-lead.wav", 2_050), overlay))
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        var early = 0
        var preRolled = 0
        var onTarget = 0
        var latestOnPrevious = 0L
        val deadline = android.os.SystemClock.elapsedRealtime() + 20_000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val (track, inBreak, song) = onMain {
                Triple(engine.queue.value.current?.track, engine.player.value.activeBreak != null, engine.positionMs())
            }
            val (voice, volume) = onMain { exo.overlayVoicePositionMs to exo.mainVolume }
            if (track == songs[0] && !inBreak) latestOnPrevious = maxOf(latestOnPrevious, song)
            when {
                inBreak -> Unit
                track == songs[0] && song in 500..1_700 -> {
                    early++
                    assertNull("voice started at $voice ms before the head start (song $song ms)", voice)
                }
                track == songs[0] && song in 2_400..3_700 -> {
                    preRolled++
                    assertTrue("voice $voice ms not 2 s behind the song at $song ms",
                        voice != null && kotlin.math.abs(voice - (song - 2_000)) <= 400)
                }
                track == songs[1] && song >= 300 -> {
                    if (voice == null || song >= 4_000) break
                    onTarget++
                    assertTrue("voice $voice ms drifted from target $song ms + 2.05 s", kotlin.math.abs(voice - (song + 2_050)) <= 400)
                    assertEquals("target not ducked under the voice", 0.3f, volume!!, 0.01f)
                }
            }
            Thread.sleep(100)
        }
        assertTrue("the silent last 2 s played: reached $latestOnPrevious ms", latestOnPrevious < 4_500)
        assertTrue("samples: early $early, head start $preRolled, target $onTarget", early >= 8 && preRolled >= 8 && onTarget >= 20)
    }

    /** The voice becomes playable about 1 s after its head start begins; none of its words may be skipped to catch up. */
    private suspend fun lateVoiceIsHeardFromItsFirstWord(slackMs: Long, id: String) {
        val songs = songs(3, 8_000)
        server.route("GET", "/audio/$id-voice.wav") { MockResponse().setHeadersDelay(6, TimeUnit.SECONDS)
            .setHeader("Content-Type", "audio/wav").setBody(okio.Buffer().write(Audio.silentWav(8_000))) }
        queue(songs)
        val (previous, target) = engine.queue.value.entries.let { it[0].uid to it[1].uid }
        val lead = java.io.File(Device.context.filesDir, "$id-lead.wav").apply { writeBytes(Audio.silentWav(3_050)) }.toURI().toString()
        val overlay = BreakOverlay(target, server.url("/audio/$id-voice.wav"), 8_000, 3_050, 30, previous, 3_000, slackMs = slackMs)
        engine.setPendingBreak(PendingBreak(target, id, lead, overlay))
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        var last = 0L
        var lastAt = android.os.SystemClock.elapsedRealtime()
        var heard = 0
        val trace = StringBuilder()
        val deadline = lastAt + 25_000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val (track, song, voice) = onMain {
                Triple(engine.queue.value.current?.track, engine.positionMs(), exo.overlayVoicePositionMs.takeIf { exo.overlayVoiceAudible })
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (voice != null) {
                trace.append("${track?.title}@$song voice $voice\n")
                assertTrue("voice jumped from $last to $voice ms in ${now - lastAt} ms:\n$trace", voice - last <= now - lastAt + 250)
                if (track == songs[1] && slackMs > 0) {
                    assertTrue("target waited for the late voice:\n$trace", voice <= song + 3_050 - 700)
                }
                if (voice > last) heard++
                last = voice
            } else if (last >= 7_500) break
            lastAt = now
            Thread.sleep(50)
        }
        assertTrue("voice was heard $heard times and ended at $last ms of 8000:\n$trace", heard >= 50 && last >= 7_500)
    }

    @Test fun aVoiceThatStartsLateKeepsItsFirstWordsWhenTheIntroHasRoom() = runBlocking {
        lateVoiceIsHeardFromItsFirstWord(slackMs = 3_000, "late-slack")
    }

    @Test fun aVoiceThatStartsLateKeepsItsFirstWordsEvenWithoutRoom() = runBlocking {
        lateVoiceIsHeardFromItsFirstWord(slackMs = 0, "late-tight")
    }

    /** Skips the first song [skipAtMs] in, with an 8 s voice due over its last 3 s; returns the song's delay and the voice's first position. */
    private suspend fun skipIntoTalkOver(skipAtMs: Long, id: String): Pair<Long, Long> {
        val songs = songs(3, 12_000)
        queue(songs)
        val (previous, target) = engine.queue.value.entries.let { it[0].uid to it[1].uid }
        fun local(name: String, ms: Long) = java.io.File(Device.context.filesDir, name)
            .apply { writeBytes(Audio.silentWav(ms)) }.toURI().toString()
        val overlay = BreakOverlay(target, local("$id-voice.wav", 8_000), 8_000, 3_050, 30, previous, 3_000, slackMs = 3_000)
        engine.setPendingBreak(PendingBreak(target, id, local("$id-lead.wav", 3_050), overlay))
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        awaitUntil { engine.positionMs() >= skipAtMs }
        engine.next()
        val skippedAt = android.os.SystemClock.elapsedRealtime()
        var firstVoice: Long? = null
        while (android.os.SystemClock.elapsedRealtime() - skippedAt < 10_000) {
            val (track, voice) = onMain { engine.queue.value.current?.track to exo.overlayVoicePositionMs }
            val leftSong = track == songs[1] || onMain { engine.player.value.activeBreak != null }
            if (leftSong && firstVoice == null) firstVoice = voice
            if (track == songs[1] && onMain { engine.positionMs() } > 0) {
                return android.os.SystemClock.elapsedRealtime() - skippedAt to checkNotNull(firstVoice)
            }
            Thread.sleep(20)
        }
        error("the next song never started")
    }

    @Test fun skippingBeforeTheHeadStartStartsTheNextSongRightAwayUnderTheVoice() = runBlocking {
        val (delay, voice) = skipIntoTalkOver(2_000, "skip-early")
        assertTrue("next song started after $delay ms", delay < 1_500)
        assertTrue("voice started at $voice ms", voice < 400)
    }

    @Test fun skippingDuringTheHeadStartRestartsTheVoiceWithTheNextSong() = runBlocking {
        val (delay, voice) = skipIntoTalkOver(11_000, "skip-during")
        assertTrue("next song started after $delay ms", delay < 1_500)
        assertTrue("voice carried on from $voice ms", voice < 400)
    }

    @Test fun skippingABreakDropsItsVoiceInsteadOfJumpingAhead() = runBlocking {
        val songs = songs(3)
        queue(songs)
        val target = engine.queue.value.entries[1].uid
        fun local(name: String, ms: Long) = java.io.File(Device.context.filesDir, name)
            .apply { writeBytes(Audio.silentWav(ms)) }.toURI().toString()
        val overlay = BreakOverlay(target, local("skip-voice.wav", 10_000), 10_000, 6_000, 30)
        engine.setPendingBreak(PendingBreak(target, "skip-break", local("skip-lead.wav", 6_000), overlay))
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        engine.next()
        awaitUntil { onMain { (exo.overlayVoicePositionMs ?: 0) > 500 } }
        engine.next()
        playing(songs[1])
        awaitUntil { engine.positionMs() > 500 }
        val (voice, volume) = onMain { exo.overlayVoicePositionMs to exo.mainVolume }
        assertNull("voice went on at $voice ms", voice)
        assertEquals(1f, volume!!, 0.01f)
    }

    @Test fun settingSecondSongOfWholeQueuePreparesThePairWithoutPlaying() = runBlocking {
        val songs = songs(2)
        queue(songs, startAt = 1, links = setOf(0))
        val car = connect()
        val uid = engine.queue.value.entries[1].uid
        onMain {
            car.setMediaItem(MediaItem.Builder().setMediaId(uid.toString()).build())
            car.prepare()
        }
        awaitUntil { engine.queue.value.current?.track == songs[0] }
        assertFalse(engine.player.value.playRequested)
        assertEquals(songs, engine.queue.value.entries.map { it.track })
        onMain { car.play() }
        playing(songs[0])
    }

    @Test fun indexedSeekToZeroStaysOnSecondSongButDefaultPositionStartsThePair() = runBlocking {
        val songs = songs(3)
        queue(songs, startAt = 1, links = setOf(0))
        val car = connect()
        engine.seekTo(5_000)
        awaitUntil { engine.positionMs() == 5_000L }
        onMain { car.seekTo(car.currentMediaItemIndex, 0) }
        awaitUntil { engine.positionMs() == 0L }
        assertEquals(songs[1], engine.queue.value.current?.track)
        onMain { car.seekToDefaultPosition(car.currentMediaItemIndex) }
        playing(songs[0])
    }

    @Test fun movingToAnotherCopyKeepsTheSoundRunning() = runBlocking {
        val (repeated, between, after) = songs(3, 12_000)
        queue(listOf(repeated, between, repeated, after))
        val car = connect()
        onMain { car.play() }
        playing(repeated)
        awaitUntil { engine.positionMs() > 1_500 }
        val seen = CopyOnWriteArrayList<Int>()
        val watch = launch(kotlinx.coroutines.Dispatchers.Default) { engine.queue.collect { seen += it.cursor } }
        var last = onMain { exo.positionMs() }
        val start = last
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            assertTrue(engine.moveToCopy(engine.queue.value.entryAt(2).uid, ChangeOrigin.SYNC))
        }
        assertEquals(2, engine.queue.value.cursor)
        while (last < start + 3_000) {
            kotlinx.coroutines.delay(20)
            val now = onMain { exo.positionMs() }
            assertTrue("went back from $last to $now", now >= last)
            assertEquals(PlaybackStateType.PLAYING, engine.player.value.status)
            last = now
        }
        // What follows the copy plays next, not what followed the first one.
        playing(after)
        watch.cancelAndJoin()
        assertEquals(listOf(0, 2, 3), seen.distinct())
    }

    @Test fun newDetailsReachTheSessionWithoutInterruptingTheSong() = runBlocking {
        val songs = songs(3)
        queue(songs)
        val car = connect()
        onMain { car.play() }
        playing(songs[0])
        awaitUntil { engine.positionMs() > 1_000 }
        val before = onMain { exo.positionMs() }
        val opened = server.log.count { it.path == "/audio/playback-1.wav" }
        val named = songs.mapIndexed { i, song -> song.copy(title = "Renamed ${i + 1}", imageUrl = "https://art.example/$i.png") }
        onMain { engine.updateTracks(named, ChangeOrigin.SYNC) }
        awaitUntil(message = "new title in the session") {
            onMain { car.mediaMetadata.title.toString() == "Renamed 1" && car.getMediaItemAt(1).mediaMetadata.title.toString() == "Renamed 2" }
        }
        assertEquals("https://art.example/0.png", onMain { car.mediaMetadata.artworkUri.toString() })
        assertTrue(onMain { exo.positionMs() } >= before)
        assertEquals(PlaybackStateType.PLAYING, engine.player.value.status)
        assertEquals("not opened again", opened, server.log.count { it.path == "/audio/playback-1.wav" })
    }

    @Test fun commandsForASongThePlayerHasLeftDoNotTouchTheNextOne() = runBlocking {
        val songs = songs(3, 4_000)
        queue(songs)
        // Audio needs the app's session, as the test itself is in the background.
        val car = connect()
        onMain { car.play() }
        playing(songs[1])
        val (first, second, third) = engine.queue.value.entries.map { com.anyplayer.android.playback.backend.ItemKey.Song(it.uid) }
        awaitUntil { onMain { exo.positionMs() } > 1_000 }
        val run = com.anyplayer.android.core.model.planRun(engine.queue.value, 0, null)!!
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            val before = exo.positionMs()
            exo.seekTo(first, 0)
            exo.setRepeatOne(first)
            // The engine's loads are numbered from one, and nothing was reloaded.
            for (load in 1L..5L) exo.moveToCopy(load, run, from = first, key = third)
            assertTrue(exo.positionMs() >= before)
        }
        playing(songs[2])
        assertEquals(2, engine.queue.value.cursor)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { exo.setRepeatOne(third) }
        kotlinx.coroutines.delay(5_500)
        assertEquals("the song it is for loops", PlaybackStateType.PLAYING, engine.player.value.status)
        assertNotEquals(second, third)
    }

    private fun songs(count: Int, durationMs: Long = 30_000) = (1..count).map { n ->
        Track("playback-$n", "Playback Song $n", "Integration Artist", album = "Integration Album", durationMs = durationMs,
            source = SourceType.CUSTOM, url = server.audio("/audio/playback-$n.wav", durationMs))
    }

    /** Paired queues load with a SYNC origin, which keeps the exact [startAt] even inside a pair. */
    private suspend fun queue(songs: List<Track>, startAt: Int = 0, links: Set<Int> = emptySet()) {
        engine.awaitRestored()
        engine.setQueue(songs, startAt, autoPlay = false, origin = if (links.isEmpty()) ChangeOrigin.USER else ChangeOrigin.SYNC, links = links)
        awaitUntil { engine.queue.value.entries.map { it.track } == songs && engine.queue.value.current?.track == songs[startAt] }
    }

    /** Chooses one item from the browse list, as Android Auto does. */
    private fun browseTo(car: MediaBrowser, uid: Long, positionMs: Long) = onMain {
        car.setMediaItem(MediaItem.Builder().setMediaId(uid.toString()).build(), positionMs)
        car.prepare()
        car.play()
    }

    private suspend fun seed(songs: List<Track>, order: List<Int> = songs.indices.map { it + 1 }, cursorUid: Long = 1) {
        database.queueDao().replace(songs.mapIndexed { i, song -> QueueEntryEntity(i + 1L, i, AppJson.encodeToString(song)) },
            QueueMetaEntity(orderUids = order.joinToString(","), cursorUid = cursorUid, contentVersion = 7))
    }

    private fun playerPrefs() = Device.context.getSharedPreferences("player_settings", Context.MODE_PRIVATE)
    private fun connect() = Device.connectBrowser().also { browser = it }
    private suspend fun playing(song: Track) = awaitUntil(message = "playing ${song.title}") {
        engine.queue.value.current?.track == song && engine.player.value.status == PlaybackStateType.PLAYING
    }
}
