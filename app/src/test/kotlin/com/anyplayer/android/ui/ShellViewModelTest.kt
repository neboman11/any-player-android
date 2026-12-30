package com.anyplayer.android.ui

import androidx.lifecycle.viewModelScope
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.sync.AppStartup
import com.anyplayer.android.data.sync.StartupStatus
import com.anyplayer.android.playback.ActiveBreak
import com.anyplayer.android.playback.PlayerState
import com.anyplayer.android.ui.shell.ShellViewModel
import com.anyplayer.android.ui.settings.FakeSync
import com.anyplayer.android.ui.shell.SpotifyRedirectHolder
import com.anyplayer.android.ui.shell.SyncNotices
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShellViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private var viewModel: ShellViewModel? = null
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { viewModel?.viewModelScope?.cancel(); Dispatchers.resetMain() }

    @Test fun callbackStaysPendingForShellAndSettingsUntilEachConsumesItOnce() = runTest(dispatcher) {
        val holder = SpotifyRedirectHolder()
        val startup = object : AppStartup {
            override val status = MutableStateFlow(StartupStatus())
            override fun start() = Unit
            override fun retry() = Unit
        }
        val vm = ShellViewModel(RecordingEngine(), startup, holder, SyncNotices(FakeSync())).also { viewModel = it }
        val callback = "anyplayer://spotify-callback?code=code&state=state"
        val opened = mutableListOf<String>()
        val handled = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.spotifySettingsRequests.toList(opened) }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { holder.redirects.toList(handled) }
        holder.publish(callback)
        assertEquals(listOf(callback), opened)
        assertEquals(listOf(callback), handled)
        // Opening Settings and handling the callback are consumed independently, each exactly once.
        vm.spotifySettingsOpened(callback)
        assertEquals(callback, holder.redirects.first())
        assertTrue(holder.consume(callback))
        assertFalse(holder.consume(callback))
        // A ViewModel subscribing later (new Settings destination) and the shell see nothing pending.
        val late = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { holder.redirects.toList(late) }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.spotifySettingsRequests.toList(late) }
        assertTrue(late.isEmpty())
        // publish represents a newly delivered Intent, not Activity restoration. Restoration is
        // covered with a fresh holder in SpotifyIntegrationTest, at the Activity boundary.
        holder.publish(callback)
        assertEquals(listOf(callback, callback), late)
    }

    /** The shell collects anew after a rotation, after leaving Settings and in a new activity. */
    @Test fun everyPlaylistQuestionIsAnnouncedOnce() = runTest(dispatcher) {
        val sync = FakeSync()
        val notices = SyncNotices(sync)
        val told = mutableListOf<String>()
        fun collect() = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { notices.messages.toList(told) }
        val first = collect()
        assertTrue(told.isEmpty())
        sync.askAboutPlaylists()
        assertEquals(1, told.size)
        assertTrue(told.single(), "paused" in told.single() && "Settings" in told.single())
        sync.state.value = sync.state.value.copy(status = "Something else")
        first.cancel(); collect()
        assertEquals("the same question", 1, told.size)
        sync.dismissConflict(sync.state.value.playlistQuestion!!)
        assertEquals("cancelled", 1, told.size)
        sync.askAboutPlaylists(); sync.askAboutPlaylists()
        assertEquals("other questions", 3, told.size)
        sync.askAboutEverything()
        assertEquals("Connect has its own dialog", 3, told.size)
    }

    @Test fun newestCallbackIsRetainedAndAStaleClaimCannotTakeIt() = runTest(dispatcher) {
        val holder = SpotifyRedirectHolder()
        holder.publish("first")
        holder.publish("latest")
        assertFalse(holder.consume("first"))
        assertEquals("latest", holder.redirects.first())
        assertEquals("latest", holder.settingsRequests.first())
        holder.settingsOpened("first")
        assertEquals("latest", holder.settingsRequests.first())
    }

    @Test fun miniPlayerAndStartupBannerFollowTheirOwnStateAndRetryUsesCoordinator() = runTest(dispatcher) {
        var retries = 0
        val startup = object : AppStartup {
            override val status = MutableStateFlow(StartupStatus())
            override fun start() = Unit
            override fun retry() { retries++ }
        }
        val engine = RecordingEngine()
        val vm = ShellViewModel(engine, startup, SpotifyRedirectHolder(), SyncNotices(FakeSync())).also { viewModel = it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.miniPlayer.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.startupBanner.collect() }
        runCurrent()
        assertFalse(vm.miniPlayer.value.visible)
        engine.queue.value = QueueState(listOf(QueueEntry(1, track("song", "Track title"))), listOf(0), 0)
        engine.player.value = PlayerState(status = PlaybackStateType.PLAYING)
        startup.status.value = StartupStatus(false, "Startup complete with warnings", listOf("Offline"))
        runCurrent()
        assertEquals("Track title", vm.miniPlayer.value.title)
        assertTrue(vm.miniPlayer.value.playing)
        assertTrue(vm.startupBanner.value.visible)
        vm.retryStartup()
        assertEquals(1, retries)
        engine.player.value = engine.player.value.copy(activeBreak = ActiveBreak("break", 1000))
        runCurrent()
        assertEquals("AnyPlayer DJ", vm.miniPlayer.value.title)
    }
}
