package com.anyplayer.android.ui

import androidx.lifecycle.viewModelScope
import com.anyplayer.android.core.model.*
import com.anyplayer.android.dj.PreparationStatus
import com.anyplayer.android.playback.ActiveBreak
import com.anyplayer.android.playback.PlayerState
import com.anyplayer.android.playback.backend.ItemKey
import com.anyplayer.android.ui.nowplaying.*
import com.anyplayer.android.ui.settings.FakeDj
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private var viewModel: NowPlayingViewModel? = null
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { viewModel?.viewModelScope?.cancel(); Dispatchers.resetMain() }

    @Test fun duplicateTrackIdsKeepUidIdentityAndDjInsertionUsesPlayOrder() = runTest(dispatcher) {
        val repeated = track("same")
        val engine = RecordingEngine().apply {
            queue.value = QueueState(
                entries = listOf(QueueEntry(10, track("current")), QueueEntry(11, repeated), QueueEntry(12, repeated), QueueEntry(13, track("last"))),
                order = listOf(0, 2, 1, 3), cursor = 0, contentVersion = 1,
            )
        }
        val dj = FakeDj().apply {
            showEntriesInQueue.value = true
            songsAway.value = 1
            preparationStatus.value = PreparationStatus.READY
        }
        val vm = NowPlayingViewModel(engine, dj, dispatcher).also { viewModel = it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        val upcoming = vm.state.value.queue.upcoming
        assertEquals(listOf(12L, null, 11L, 13L), upcoming.map { it.uid })
        assertEquals(upcoming.size, upcoming.map { it.key }.toSet().size)
        assertEquals("AnyPlayer DJ", upcoming[1].title)
        assertEquals(PreparationStatus.READY, upcoming[1].djStatus)
        assertEquals(emptyList<String>(), upcoming[1].labels)

        // A ready break shows how it will play and how long its voice is.
        dj.breakShape.value = com.anyplayer.android.dj.BreakShape(short = true, overPrevious = true, overNext = true, voiceMs = 7_400)
        runCurrent()
        val labelled = vm.state.value.queue.upcoming[1]
        assertEquals(listOf("Short fill", "Overlaps previous song", "Overlaps next song"), labelled.labels)
        assertEquals("0:07", labelled.durationText)
        dj.breakShape.value = com.anyplayer.android.dj.BreakShape(short = false, overPrevious = false, overNext = false, voiceMs = 31_000)
        runCurrent()
        assertEquals(listOf("Long fill"), vm.state.value.queue.upcoming[1].labels)
        vm.playEntry(11)
        assertEquals(11L, engine.playedUid)

        // Player-only changes must not rebuild every queue row.
        val before = vm.state.value.queue
        engine.player.value = PlayerState(volume = 31)
        runCurrent()
        assertSame(before, vm.state.value.queue)
        engine.queue.value = engine.queue.value.copy(cursor = 2)
        runCurrent()
        assertEquals(listOf(10L, 12L), vm.state.value.queue.history.map { it.uid })
    }

    @Test fun rowsFollowAQueueWhoseLinksAloneChange() = runTest(dispatcher) {
        val tracks = listOf("x", "a", "b").map { track(it) }
        fun QueueState.linked(vararg links: Int) = QueueOps.replace(this, tracks, 0, kotlin.random.Random(0), links = links.toSet())
        val engine = RecordingEngine().apply { queue.value = QueueState().linked() }
        val vm = NowPlayingViewModel(engine, FakeDj(), dispatcher).also { viewModel = it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        fun titles() = vm.state.value.queue.upcoming.map { it.title }
        assertEquals(listOf("a", "b"), titles())
        engine.queue.value = engine.queue.value.linked(1); runCurrent()
        assertEquals(listOf("a → b"), titles())
        engine.queue.value = engine.queue.value.linked(0); runCurrent()
        assertEquals(listOf("then: a", "b"), titles())
        engine.queue.value = engine.queue.value.linked(); runCurrent()
        assertEquals(listOf("a", "b"), titles())
    }

    @Test fun cursorMoveInsideBlockReusesRows() = runTest(dispatcher) {
        val engine = RecordingEngine().apply {
            queue.value = QueueState(
                entries = listOf(
                    QueueEntry(1, track("x")),
                    QueueEntry(2, track("a", title = "A").copy(imageUrl = "art-a"), linkedToNext = true),
                    QueueEntry(3, track("b", title = "B").copy(imageUrl = "art-b"), linkedToNext = true),
                    QueueEntry(4, track("c", title = "C")),
                    QueueEntry(5, track("d", title = "D"), linkedToNext = true),
                    QueueEntry(6, track("e", title = "E")),
                ),
                order = (0..5).toList(), cursor = 1, contentVersion = 1,
            )
        }
        val vm = NowPlayingViewModel(engine, FakeDj(), dispatcher).also { viewModel = it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        val first = vm.state.value
        assertEquals("A" to "art-a", first.title to first.imageUrl)
        assertEquals(listOf("then: B → C", "D → E"), first.queue.upcoming.map { it.title })

        engine.queue.value = engine.queue.value.copy(cursor = 2)
        runCurrent()
        val second = vm.state.value
        // The header follows the playing song, not its block.
        assertEquals("B" to "art-b", second.title to second.imageUrl)
        assertEquals(listOf("then: C", "D → E"), second.queue.upcoming.map { it.title })
        assertSame(first.queue.upcoming[1], second.queue.upcoming[1])
        assertSame(first.queue.history.single(), second.queue.history.single())
    }

    @Test fun breakPresentationAndGuardComeFromPlayerState() = runTest(dispatcher) {
        val engine = RecordingEngine().apply {
            queue.value = QueueState(listOf(QueueEntry(1, track())), listOf(0), 0)
            player.value = PlayerState(activeBreak = ActiveBreak("break", 4000), disabledReason = "Playback disabled", error = "Network error")
        }
        val vm = NowPlayingViewModel(engine, FakeDj(), dispatcher).also { viewModel = it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        assertEquals("AnyPlayer DJ", vm.state.value.title)
        assertEquals(4000L, vm.state.value.durationMs)
        assertTrue(vm.state.value.canSeek)
        assertEquals("Playback disabled", vm.state.value.disabledReason)
        assertEquals("Network error", vm.state.value.error)
        assertFalse(vm.state.value.queue.isEmpty) // A single current song is still a loaded queue.
    }

    @Test fun vocalStartEditorPrefillsLoadsDetectedTimingAndSavesOverride() = runTest(dispatcher) {
        val song = track("song", title = "Song").copy(url = "https://media.example/song.flac")
        val engine = RecordingEngine().apply { queue.value = QueueState(listOf(QueueEntry(1, song)), listOf(0), 0) }
        val dj = FakeDj().apply {
            enabled.value = true
            timing = com.anyplayer.android.dj.IntroInfo("plex:song", false, 9_000, analyzedOnsetMs = 9_000)
        }
        val vm = NowPlayingViewModel(engine, dj, dispatcher).also { viewModel = it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        val intro = vm.state.value.cleanIntro!!
        assertNull(intro.manualOnsetMs)

        vm.openVocalStart(intro)
        // No override yet: start from the playback position (the fake engine reports 123 ms).
        assertEquals(VocalStartUi(song, 123, manual = false), vm.vocalStart.value)
        runCurrent()
        assertEquals(9_000L, vm.vocalStart.value!!.detectedMs)
        assertFalse(vm.vocalStart.value!!.detecting)

        vm.saveVocalStart("1:75")
        assertNotNull("an invalid time keeps the editor open", vm.vocalStart.value)
        vm.saveVocalStart("0:21.5")
        assertNull(vm.vocalStart.value)
        runCurrent()
        assertEquals(21_500L, vm.state.value.cleanIntro!!.manualOnsetMs)

        vm.openVocalStart(vm.state.value.cleanIntro!!)
        assertEquals(21_500L, vm.vocalStart.value!!.initialMs)
        assertTrue(vm.vocalStart.value!!.manual)
        vm.clearVocalStart()
        runCurrent()
        assertNull(vm.vocalStart.value)
        assertNull(vm.state.value.cleanIntro!!.manualOnsetMs)
    }

    @Test fun vocalStartParsesMinutesSecondsAndFractions() {
        assertEquals(21_500L, parseVocalStart("0:21.5"))
        assertEquals(21_500L, parseVocalStart(" 21.5 "))
        assertEquals(95_000L, parseVocalStart("95"))
        assertEquals(62_050L, parseVocalStart("1:02.05"))
        assertEquals(1_800_000L, parseVocalStart("30:00"))
        assertNull(parseVocalStart("30:00.1"))
        assertNull(parseVocalStart("1:60"))
        assertNull(parseVocalStart("1:5:00"))
        assertNull(parseVocalStart("-3"))
        assertNull(parseVocalStart(""))
        assertEquals("0:21.5", formatVocalStart(21_500))
        assertEquals("1:02.1", formatVocalStart(62_050))
        assertEquals("1:00.0", formatVocalStart(59_960))
    }

    @Test fun emptyQueueNeverShowsSyntheticDjOnlyQueue() {
        assertTrue(QueueUiBuilder.build(QueueState(), DjQueueHint(true, 0, PreparationStatus.READY)).isEmpty)
    }

    @Test fun aDragBelongsToTheSongOrBreakItBeganOn() = runTest(dispatcher) {
        val engine = RecordingEngine()
        val vm = NowPlayingViewModel(engine, FakeDj(), dispatcher).also { viewModel = it }
        val song = ItemKey.Song(1); val next = ItemKey.Song(2); val dj = ItemKey.Break("dj")
        val drag = SliderDragState()
        for ((from, to) in listOf(song to next, song to dj, dj to next)) {
            drag.onValueChange(9_000f, from)
            assertEquals(9_000f, drag.displayValue(100f, from))
            assertEquals("the live position of what plays now", 200f, drag.displayValue(200f, to))
            // The finger still moves, also after going back to the first song.
            drag.onValueChange(9_500f, to)
            drag.onValueChange(9_600f, from)
            assertEquals(300f, drag.displayValue(300f, from))
            drag.onValueChangeFinished { vm.seekTo(it.toLong(), from) }
            assertTrue(engine.seeks.isEmpty())
            assertEquals(400f, drag.displayValue(400f, to))
        }
        // The next drag works as ever, and names what it began on, for a change the screen has not shown yet.
        drag.onValueChange(2_000f, next)
        drag.onValueChangeFinished { vm.seekTo(it.toLong(), next) }
        assertEquals(listOf(2_000L) to listOf(next), engine.seeks to engine.soughtItems)
    }

    @Test fun theShownPositionNamesItsSongOrBreak() = runTest(dispatcher) {
        val engine = RecordingEngine()
        val vm = NowPlayingViewModel(engine, FakeDj(), dispatcher).also { viewModel = it }
        backgroundScope.launch { vm.state.collect {} }
        engine.player.value = PlayerState(currentUid = 7, durationMs = 1_000); runCurrent()
        assertEquals(ItemKey.Song(7), vm.state.value.item)
        engine.player.value = engine.player.value.copy(activeBreak = ActiveBreak("dj", 5_000)); runCurrent()
        assertEquals(ItemKey.Break("dj"), vm.state.value.item)
    }

    @Test fun sliderDragsCommitOnlyOnceOnFinishToEngine() = runTest(dispatcher) {
        val engine = RecordingEngine()
        val vm = NowPlayingViewModel(engine, FakeDj(), dispatcher).also { viewModel = it }
        val seek = SliderDragState()
        seek.onValueChange(1200f)
        seek.onValueChange(2500f)
        assertTrue(engine.seeks.isEmpty())
        assertEquals(2500f, seek.displayValue(100f))
        seek.onValueChangeFinished { vm.seekTo(it.toLong()) }
        seek.onValueChangeFinished { vm.seekTo(it.toLong()) }
        assertEquals(listOf(2500L), engine.seeks)
        assertEquals(3000f, seek.displayValue(3000f))
        val volume = SliderDragState()
        volume.onValueChange(20f)
        volume.onValueChange(45f)
        assertTrue(engine.volumes.isEmpty())
        volume.onValueChangeFinished { vm.setVolume(it.toInt()) }
        assertEquals(listOf(45), engine.volumes)
    }
}
