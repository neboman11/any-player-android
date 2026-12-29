package com.anyplayer.android.playback.spotify

import com.anyplayer.android.core.model.BackendKind
import com.anyplayer.android.core.model.PlanItem
import com.anyplayer.android.core.model.QueueEntry
import com.anyplayer.android.core.model.Run
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.playback.backend.BackendEvent
import com.anyplayer.android.playback.backend.ItemKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What happens at the end of the song after which the run ends. Every row is one state of the device when the
 * song should be over; the run may only end once the device really stopped or was paused there.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpotifyEndTest {
    private enum class Outcome { ENDED, PAUSED_BY_USER, STILL_PLAYING }

    private class Env(val test: TestScope, val backend: SpotifyBackend, val api: FakeSpotifyPlayerApi, val events: MutableList<BackendEvent>) {
        val ended get() = events.any { it is BackendEvent.RunEnded }
        val errors get() = events.filterIsInstance<BackendEvent.Error>()
        val pauses get() = api.calls.count { it == "pause" }
        val outcome get() = when {
            ended -> Outcome.ENDED
            events.filterIsInstance<BackendEvent.PlayingChanged>().last().let { !it.isPlaying && it.byPlayer } -> Outcome.PAUSED_BY_USER
            else -> Outcome.STILL_PLAYING
        }
        fun advance(ms: Long) { test.advanceTimeBy(ms); test.runCurrent() }
        suspend fun device() = run { api.unreachable = false; api.available = true; api.playbackState()!! }
    }

    private fun id(n: Int) = "trk" + n.toString().padStart(19, '0')
    private fun entry(n: Int) = QueueEntry(n.toLong(), Track(id(n), "t$n", "a", durationMs = SONG, source = SourceType.SPOTIFY))
    private fun run(vararg songs: Int) = Run(BackendKind.SPOTIFY, songs.mapIndexed { i, n -> PlanItem.Song(entry(n), i) })

    /** One 10 s song plays. With [followed] another one follows it on the device, but not in the run any more. */
    private suspend fun TestScope.playing(followed: Boolean): Env {
        val clock = { testScheduler.currentTime }
        val api = FakeSpotifyPlayerApi(clock).apply { defaultDurationMs = SONG }
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val backend = SpotifyBackend(api, SpotifyDeviceResolver(api, FakeSpotifyAppLauncher(), FakeSpotifyDevicePreferenceStore(), clock), scope, clock)
        val events = mutableListOf<BackendEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { backend.events.collect { events += it } }
        val env = Env(this, backend, api, events)
        val songs = if (followed) run(1, 2) else run(1)
        backend.load(1, songs, 0, 0, playWhenReady = true)
        env.advance(3_000)
        if (followed) backend.updateUpcoming(1, run(1), ItemKey.Song(1))
        return env
    }
    private fun list(followed: Boolean) = if (followed) listOf(id(1), id(2)) else listOf(id(1))

    private class Row(val name: String, val followed: Boolean, val outcome: Outcome, val device: suspend Env.() -> Unit)

    @Test
    fun theDeviceDecidesWhetherTheRunIsOver() = runTest {
        val rows = listOf(
            Row("stops by itself", false, Outcome.ENDED) { advance(7_100); assertEquals(0, pauses) },
            Row("stops and stays at the end", false, Outcome.ENDED) {
                advance(6_900); api.setPlaying(list(false), 0, SONG - 100, isPlaying = false); advance(200)
                assertEquals(0, pauses)
            },
            Row("the user paused half a second before the end", false, Outcome.PAUSED_BY_USER) {
                advance(6_500); api.externalPause(); advance(20_000)
                assertEquals(9_500L, api.progressNow())
            },
            Row("the user paused half a second before a stop point", true, Outcome.PAUSED_BY_USER) {
                advance(6_500); api.externalPause(); advance(20_000)
                assertEquals(9_500L, api.progressNow())
            },
            Row("Autoplay goes on", false, Outcome.ENDED) {
                api.autoplay = "autoplay"; advance(7_100)
                assertFalse(device().isPlaying)
            },
            Row("the next song is kept out", true, Outcome.ENDED) {
                advance(6_600); assertFalse("not cut early", ended); advance(200)
                assertEquals(id(1), api.currentTrack()); assertFalse(device().isPlaying)
            },
            Row("a new load just before the end", false, Outcome.STILL_PLAYING) {
                advance(6_990); backend.load(2, run(3), 0, 0, playWhenReady = true); advance(4_000)
                assertEquals(id(3), api.currentTrack()); assertTrue(device().isPlaying)
            },
            Row("a seek just before the end", false, Outcome.STILL_PLAYING) {
                advance(6_990); api.setPlaying(list(false), 0, 2_000); advance(6_000)
                assertEquals(0, pauses)
            },
        )
        for (row in rows) {
            val e = playing(row.followed)
            row.device(e)
            assertEquals(row.name, row.outcome, e.outcome)
            assertTrue(row.name, e.errors.isEmpty())
            e.backend.stop()
        }
    }

    @Test
    fun aDeviceThatIsBehindFinishesTheSong() = runTest {
        for (followed in listOf(false, true)) for (behind in listOf(80L, 300L, 700L, 950L, 2_500L)) {
            val e = playing(followed)
            e.advance(6_000)
            e.api.setPlaying(list(followed), 0, 9_000 - behind)
            val left = 1_000 + behind - if (followed) 300 else 0
            e.advance(left - 60)
            assertFalse("followed=$followed behind=$behind", e.ended)
            assertEquals("the song is not cut", 0, e.pauses)
            // A seek of more than a second is noticed at the next poll or check, which can take a moment.
            e.advance(360)
            assertTrue("followed=$followed behind=$behind", e.ended)
            if (followed) assertEquals("nothing of the next song", id(1), e.api.currentTrack())
            e.backend.stop()
        }
    }

    @Test
    fun aMissingReportNeverEndsTheRunWhileTheDevicePlays() = runTest {
        for (offline in listOf(true, false)) {
            val e = playing(followed = false)
            e.advance(6_500)
            e.api.autoplay = "autoplay"
            if (offline) e.api.unreachable = true else e.api.available = false
            e.advance(3_000)
            if (offline) {
                assertFalse("nobody knows whether it stopped", e.ended)
                e.api.unreachable = false
                e.advance(2_000)
            }
            assertTrue(e.ended)
            assertFalse("offline=$offline: two players at once", e.device().isPlaying)
            assertTrue(e.errors.isEmpty())
            e.backend.stop()
        }
    }

    @Test
    fun aRefusedPauseWithoutAReportMeansNothingPlays() = runTest {
        val e = playing(followed = false)
        e.advance(6_990)
        e.api.available = false
        e.api.failures["pause"] = 1
        e.advance(1_100)
        assertTrue(e.ended)
        assertTrue(e.errors.isEmpty())
    }

    @Test
    fun aSongPickedOnTheDeviceIsSilencedBeforeAnotherPlayerStarts() = runTest {
        val e = playing(followed = false)
        e.api.setPlaying(list(false), 0, 1_000)
        e.api.playForeign("picked")
        e.advance(4_100)
        assertTrue(e.ended)
        assertTrue("it plays on until something else is to play", e.device().isPlaying)
        e.backend.stop()
        assertFalse(e.device().isPlaying)
    }

    private companion object { const val SONG = 10_000L }
}
