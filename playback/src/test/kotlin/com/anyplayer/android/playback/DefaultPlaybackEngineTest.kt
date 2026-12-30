package com.anyplayer.android.playback

import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.auth.AuthRepository
import com.anyplayer.android.data.providers.StreamLookup
import com.anyplayer.android.data.settings.*
import com.anyplayer.android.playback.backend.*
import com.anyplayer.android.playback.persistence.PlaybackPersistence
import com.anyplayer.android.playback.spotify.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultPlaybackEngineTest {
    private fun song(id: String, source: SourceType = SourceType.CUSTOM) = Track(id, id, "Artist", durationMs = 10_000, source = source,
        url = if (source == SourceType.SPOTIFY) null else "http://localhost/$id.wav")
    private class Store : PlayerSettingsStore {
        override val settings = MutableStateFlow(PlayerSettings())
        override suspend fun awaitLoaded() = settings.value
        override fun update(transform: (PlayerSettings) -> PlayerSettings) { settings.value = transform(settings.value) }
    }
    private class Persistence(var saved: QueueState = QueueState()) : PlaybackPersistence {
        var contents = 0; var cursors = 0
        override suspend fun restore() = saved
        override suspend fun writeContent(queue: QueueState) { saved = queue; contents++ }
        override suspend fun writeCursor(queue: QueueState) { cursors++ }
    }
    private class Auth : AuthRepository {
        override val profiles = MutableStateFlow(emptyMap<SourceType, ProviderConnectionProfile>())
        var connected = true
        var unavailable: SourceType? = null
        override fun isSourceConnected(source: SourceType?) = connected && (unavailable == null || source != unavailable)
        override suspend fun connectJellyfin(serverUrl: String, apiKey: String, pageSize: Int): ProviderConnectionProfile = error("unused")
        override suspend fun connectPlex(serverUrl: String, token: String, pageSize: Int): ProviderConnectionProfile = error("unused")
        override suspend fun beginSpotifyAuth(): String = error("unused")
        override suspend fun completeSpotifyAuth(redirectUri: String): ProviderConnectionProfile = error("unused")
        override suspend fun disconnect(source: SourceType) = Unit
        override suspend fun updatePageSize(source: SourceType, pageSize: Int) = false
        override suspend fun restore() = emptyList<ProviderConnectionProfile>()
    }
    private class Backend(override val kind: BackendKind) : PlaybackBackend, BackendPreparer {
        override val events = MutableSharedFlow<BackendEvent>(extraBufferCapacity = 64)
        var id = -1L; var run: Run? = null; var loads = 0; var stops = 0; var pauses = 0; var plays = 0; var updates = 0
        var position = 0L; var repeatKey: ItemKey? = null; val repeat get() = repeatKey != null; var pauseGate: CompletableDeferred<Unit>? = null; var volume = 100; var block: CompletableDeferred<Unit>? = null
        var prepares = 0; val loadedFirst = mutableListOf<String>()
        val songs get() = run?.items.orEmpty().filterIsInstance<PlanItem.Song>().map { it.entry.track.id }
        override suspend fun prepare(): Boolean { prepares++; return true }
        private fun PlanItem.itemKey(): ItemKey = when (this) { is PlanItem.Song -> ItemKey.Song(entry.uid); is PlanItem.Break -> ItemKey.Break(breakId) }
        override suspend fun load(loadId: Long, run: Run, startIndex: Int, positionMs: Long, playWhenReady: Boolean) {
            loads++; block?.await(); id = loadId; this.run = run; position = positionMs; songs.firstOrNull()?.let(loadedFirst::add)
            events.emit(BackendEvent.ItemStarted(id, run.items[startIndex].itemKey()))
            events.emit(BackendEvent.PlayingChanged(id, playWhenReady, false, false))
        }
        override suspend fun updateUpcoming(loadId: Long, run: Run, currentKey: ItemKey) { updates++; this.run = run }
        val copies = mutableListOf<Pair<ItemKey, ItemKey>>()
        var refusesCopies = false
        override suspend fun moveToCopy(loadId: Long, run: Run, from: ItemKey, key: ItemKey): Boolean {
            if (refusesCopies) return false
            copies += from to key; this.run = run
            return true
        }
        override suspend fun seekToItem(key: ItemKey, positionMs: Long) { position = positionMs }
        override suspend fun play() { plays++; events.emit(BackendEvent.PlayingChanged(id, true, false, false)) }
        override suspend fun pause() { pauses++; pauseGate?.await(); events.emit(BackendEvent.PlayingChanged(id, false, false, false)) }
        val seeks = mutableListOf<Pair<ItemKey, Long>>()
        override suspend fun seekTo(key: ItemKey, ms: Long) { seeks += key to ms; position = ms }
        override suspend fun setVolume(effectivePercent: Int) { volume = effectivePercent }
        override suspend fun setRepeatOne(key: ItemKey?) { repeatKey = key }
        override suspend fun stop(): Boolean { stops++; return true }
        override fun positionMs() = position
        override fun durationMs() = 10_000L
    }
    /** A server that has every song but [gone]; [answer] holds back its answers and [offline] makes it fail. */
    private class Streams : StreamLookup {
        val available = mutableSetOf(SourceType.PLEX, SourceType.JELLYFIN)
        val gone = mutableSetOf<String>()
        var offline = false
        var answer: CompletableDeferred<Unit>? = null
        val requests = mutableListOf<List<String>>()
        override fun canLookUp(source: SourceType) = source in available
        override fun connectionKey(source: SourceType) = ""
        override fun needsLookup(track: Track) = track.needsLookup()
        override val connectionChanges = MutableStateFlow(0)
        override suspend fun prepare(songs: List<SongKey>): Set<SongKey> {
            requests += songs.map { it.id }
            val missing = songs.filterTo(HashSet()) { it.id in gone }
            answer?.await()
            return if (offline) emptySet() else missing
        }
        override suspend fun url(song: SongKey): String? = error("only the player asks for one URL")
    }
    private class Fixture(val test: TestScope, saved: QueueState = QueueState(), spotify: Boolean = true, realSpotify: PlaybackBackend? = null) {
        val exo = Backend(BackendKind.EXO); val remote = Backend(BackendKind.SPOTIFY)
        val streams = Streams()
        val auth = Auth(); val store = Store(); val persistence = Persistence(saved)
        val changes = mutableListOf<EngineChange>(); val events = mutableListOf<EngineEvent>()
        val engine = DefaultPlaybackEngine(if (spotify) mapOf(BackendKind.EXO to exo, BackendKind.SPOTIFY to (realSpotify ?: remote)) else mapOf(BackendKind.EXO to exo),
            auth, persistence, store, test.backgroundScope, { test.testScheduler.currentTime }, {}, streams)
        init {
            test.backgroundScope.launch(UnconfinedTestDispatcher(test.testScheduler)) { engine.changes.toList(changes) }
            test.backgroundScope.launch(UnconfinedTestDispatcher(test.testScheduler)) { engine.events.toList(events) }
        }
    }
    private val Fixture.current get() = engine.queue.value.current?.track?.id
    private val spotifySong = song("1234567890123456789012", SourceType.SPOTIFY)
    private fun unplayable(id: String) = song(id).copy(url = null)

    /** Plays [tracks] (uids from 1), by default a, b, c with a linked to b. */
    private fun TestScope.pair(
        tracks: List<Track> = listOf(song("a"), song("b"), song("c")),
        repeat: RepeatMode = RepeatMode.OFF,
        links: Set<Int> = setOf(0),
    ): Fixture {
        val f = Fixture(this); runCurrent()
        f.engine.setRepeat(repeat)
        f.engine.setQueue(tracks, links = links); runCurrent()
        return f
    }
    private suspend fun TestScope.startItem(f: Fixture, uid: Long) {
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Song(uid))); runCurrent()
    }
    private suspend fun TestScope.endRun(backend: Backend) {
        backend.events.emit(BackendEvent.RunEnded(backend.id)); runCurrent()
    }
    private suspend fun TestScope.fail(backend: Backend, uid: Long) {
        backend.events.emit(BackendEvent.Error(backend.id, ItemKey.Song(uid), "Server offline")); runCurrent()
    }

    @Test fun staleLoadEventsNeverRewindCursor() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"), song("c"))); runCurrent()
        val old = f.exo.id
        f.engine.next(); runCurrent()
        f.exo.events.emit(BackendEvent.ItemStarted(old, ItemKey.Song(1)))
        f.exo.events.emit(BackendEvent.RunEnded(old)); runCurrent()
        assertEquals("b", f.engine.queue.value.current?.track?.id)
    }
    @Test fun concurrentNextAndRunEndedAdvanceOnlyOnce() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"), song("c"))); runCurrent()
        val old = f.exo.id
        f.engine.next(); f.exo.events.emit(BackendEvent.RunEnded(old)); runCurrent()
        assertEquals("b", f.engine.queue.value.current?.track?.id)
    }
    @Test fun playerPauseIsAdoptedAndNotOverriddenByQueueEdit() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        f.exo.events.emit(BackendEvent.PlayingChanged(f.exo.id, false, false, true)); runCurrent()
        f.engine.playNext(song("c")); runCurrent()
        assertFalse(f.engine.player.value.playRequested)
        assertEquals(PlaybackStateType.PAUSED, f.engine.player.value.status)
        assertEquals(0, f.exo.plays)
    }
    @Test fun breakPlaysOnAdvanceButJumpDropsIt() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        val target = f.engine.queue.value.entryAt(1).uid
        f.engine.setPendingBreak(PendingBreak(target, "dj", "file:///dj.wav")); runCurrent()
        f.engine.next(); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        assertEquals("a", f.engine.queue.value.current?.track?.id)
        assertTrue(f.events.contains(EngineEvent.BreakStarted("dj")))
        f.engine.next(); runCurrent()
        assertEquals("b", f.engine.queue.value.current?.track?.id)
        assertTrue(f.events.contains(EngineEvent.BreakEnded("dj")))
        f.engine.previous(); runCurrent()
        f.engine.setPendingBreak(PendingBreak(target, "jump", "file:///dj.wav")); runCurrent()
        f.engine.playEntry(target); runCurrent()
        assertNull(f.engine.player.value.activeBreak)
        assertTrue(f.events.contains(EngineEvent.BreakDropped("jump")))
    }
    @Test fun previousDuringBreakRestartsPrecedingSong() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        f.engine.setPendingBreak(PendingBreak(2, "dj", "file:///dj.wav")); runCurrent()
        f.engine.next(); runCurrent(); f.engine.previous(); runCurrent()
        assertEquals("a", f.engine.queue.value.current?.track?.id)
        assertNull(f.engine.player.value.activeBreak)
        assertEquals(0, f.engine.positionMs())
        assertTrue(f.events.contains(EngineEvent.BreakEnded("dj")))
        assertFalse(f.events.contains(EngineEvent.BreakDropped("dj")))
    }
    @Test fun gateBlocksAllPlayOriginsAndPausesOnce() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a", SourceType.JELLYFIN))); runCurrent()
        f.auth.connected = false
        f.auth.profiles.value = mapOf(SourceType.JELLYFIN to ProviderConnectionProfile(SourceType.JELLYFIN, connected = false, hasToken = false)); runCurrent()
        assertFalse(f.engine.player.value.playRequested)
        assertEquals(1, f.exo.pauses)
        f.engine.play(ChangeOrigin.SYNC); f.engine.togglePlayPause(); f.engine.play(); runCurrent()
        assertFalse(f.engine.player.value.playRequested)
        assertEquals(1, f.exo.pauses)
        assertEquals("Playback disabled: jellyfin is not configured/authenticated. Reconnect it in Settings. Next/Previous still works.", f.engine.player.value.disabledReason)
    }
    @Test fun repeatAllWrapsAcrossBackendRunsWithoutDroppingPlayIntent() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setRepeat(RepeatMode.ALL)
        f.engine.setQueue(listOf(song("a"), song("1234567890123456789012", SourceType.SPOTIFY))); runCurrent()
        f.exo.events.emit(BackendEvent.RunEnded(f.exo.id)); runCurrent()
        assertEquals(SourceType.SPOTIFY, f.engine.queue.value.current?.track?.source)
        assertTrue(f.engine.player.value.playRequested)
        assertEquals(1, f.exo.stops)
        f.remote.events.emit(BackendEvent.RunEnded(f.remote.id)); runCurrent()
        assertEquals("a", f.engine.queue.value.current?.track?.id)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun unplayableEntriesSkippedInsideRunAndAtStart() = runTest {
        val f = Fixture(this); runCurrent()
        val bad = song("bad").copy(url = null)
        f.engine.setQueue(listOf(bad, song("a"), bad, song("b"))); runCurrent()
        assertEquals("a", f.engine.queue.value.current?.track?.id)
        assertEquals(listOf("a", "b"), f.exo.run?.items?.filterIsInstance<PlanItem.Song>()?.map { it.entry.track.id })
        f.engine.next(); runCurrent(); assertEquals("b", f.engine.queue.value.current?.track?.id)
    }
    @Test fun naturalTransitionsEmitUserChangesAndCommandsKeepOrigins() = runTest {
        val f = Fixture(this); runCurrent()
        assertTrue(f.changes.any { it.origin == ChangeOrigin.RESTORE })
        f.engine.setQueue(listOf(song("a"), song("b")), autoPlay = false, origin = ChangeOrigin.SYNC); runCurrent()
        assertTrue(f.changes.any { it.origin == ChangeOrigin.SYNC && it.contentChanged })
        f.engine.play(); runCurrent(); f.changes.clear()
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Song(2))); runCurrent()
        f.exo.events.emit(BackendEvent.PositionDiscontinuity(f.exo.id, 1500, 10_000)); runCurrent()
        assertTrue(f.changes.isNotEmpty())
        assertTrue(f.changes.all { it.origin == ChangeOrigin.USER })
    }
    @Test fun restoreDoesNotLoadBackendAndPositionAppliedOnFirstPlay() = runTest {
        val saved = QueueOps.replace(QueueState(), listOf(song("a"), song("b")), 1, kotlin.random.Random(0))
        val f = Fixture(this, saved); f.store.settings.value = PlayerSettings(positionMs = 2500); runCurrent()
        f.engine.awaitRestored()
        assertEquals("b", f.engine.queue.value.current?.track?.id)
        assertEquals(0, f.exo.loads); assertFalse(f.engine.player.value.playRequested)
        f.engine.play(); runCurrent()
        assertEquals(2500L, f.exo.position)
    }
    @Test fun noMidRequestCancellationLatestIntentAppliedAfterLoad() = runTest {
        val f = Fixture(this); runCurrent()
        val blocked = CompletableDeferred<Unit>(); f.exo.block = blocked
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        f.engine.next(); runCurrent()
        assertEquals(1, f.exo.loads)
        blocked.complete(Unit); runCurrent()
        assertEquals("b", f.engine.queue.value.current?.track?.id)
        assertEquals(2, f.exo.loads)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun missingSpotifyBindingSurfacesError() = runTest {
        val f = Fixture(this, spotify = false); runCurrent()
        f.engine.setQueue(listOf(song("1234567890123456789012", SourceType.SPOTIFY))); runCurrent()
        assertEquals(PlaybackStateType.ERROR, f.engine.player.value.status)
        assertEquals("Spotify playback is not available in this build", f.engine.player.value.error)
    }
    @Test fun contentPersistenceDebouncesAndCursorDoesNotRewriteContent() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        f.engine.playNext(song("c")); runCurrent()
        advanceTimeBy(500); runCurrent(); assertEquals(1, f.persistence.contents)
        f.engine.next(); runCurrent(); advanceTimeBy(500); runCurrent()
        assertEquals(1, f.persistence.contents)
        assertTrue(f.persistence.cursors > 0)
    }
    @Test fun naturalItemStartedSlidesUpcomingWithoutReload() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue((1..75).map { song("$it") }); runCurrent()
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Song(2))); runCurrent()
        assertEquals(1, f.exo.loads)
        assertEquals(51L, (f.exo.run!!.items.last() as PlanItem.Song).entry.uid)
        assertTrue(f.exo.updates > 0)
    }
    @Test fun exhaustedExoItemSkipsToNextSong() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        f.exo.events.emit(BackendEvent.Error(f.exo.id, ItemKey.Song(1), "Decoder failed")); runCurrent()
        assertEquals("b", f.engine.queue.value.current?.track?.id)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun nextAtEndWithoutRepeatDoesNotRestartOrPauseSong() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"))); runCurrent()
        f.engine.seekTo(2000); runCurrent()
        f.engine.next(); runCurrent()
        assertEquals(1, f.exo.loads)
        assertTrue(f.engine.player.value.playRequested)
        assertEquals(2000L, f.engine.positionMs())
    }
    @Test fun completedRunKeepsEndPositionAndStopsIntent() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"))); runCurrent()
        f.exo.position = 10_000
        f.exo.events.emit(BackendEvent.RunEnded(f.exo.id)); runCurrent()
        assertEquals(1, f.exo.loads)
        assertEquals(10_000L, f.engine.positionMs())
        assertFalse(f.engine.player.value.playRequested)
    }
    @Test fun repeatOneIsResetBeforeNextBackendLoad() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setRepeat(RepeatMode.ONE)
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        assertTrue(f.exo.repeat)
        f.engine.setRepeat(RepeatMode.OFF); f.engine.next(); runCurrent()
        assertFalse(f.exo.repeat)
    }
    @Test fun replacedAndClearedBreaksEmitDropped() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        f.engine.setPendingBreak(PendingBreak(2, "old", "file:///old.wav")); runCurrent()
        f.engine.setPendingBreak(PendingBreak(2, "new", "file:///new.wav")); runCurrent()
        f.engine.setPendingBreak(null); runCurrent()
        assertEquals(1, f.events.count { it == EngineEvent.BreakDropped("old") })
        assertEquals(1, f.events.count { it == EngineEvent.BreakDropped("new") })
    }
    @Test fun skippedSelectionWarnsUntilReplacementPlaysThenClears() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("bad").copy(url = null), song("a")), autoPlay = false); runCurrent()
        assertEquals("Can't play \"bad\"", f.engine.player.value.error)
        assertEquals(PlaybackStateType.PAUSED, f.engine.player.value.status)
        f.exo.block = CompletableDeferred()
        f.engine.play(); runCurrent()
        assertEquals(PlaybackStateType.BUFFERING, f.engine.player.value.status)
        assertEquals("Can't play \"bad\"", f.engine.player.value.error)
        f.exo.block!!.complete(Unit); runCurrent()
        assertEquals("a", f.engine.queue.value.current?.track?.id)
        assertEquals(PlaybackStateType.PLAYING, f.engine.player.value.status)
        assertNull(f.engine.player.value.error)
    }
    @Test fun inRunSkipLeavesNoErrorOnceReplacementPlays() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("bad").copy(url = null), song("b"), song("c"))); runCurrent()
        assertNull(f.engine.player.value.error)
        fun uid(id: String) = f.engine.queue.value.entries.first { it.track.id == id }.uid
        // Gapless transition: the replacement is already playing.
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Song(uid("b")))); runCurrent()
        assertEquals("b", f.engine.queue.value.current?.track?.id)
        assertEquals(PlaybackStateType.PLAYING, f.engine.player.value.status)
        assertNull(f.engine.player.value.error)
        // A transition that rebuffers shows the notice only until the replacement plays.
        f.engine.setQueue(listOf(song("a"), song("bad").copy(url = null), song("b"))); runCurrent()
        f.exo.events.emit(BackendEvent.PlayingChanged(f.exo.id, false, true, false)); runCurrent()
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Song(uid("b")))); runCurrent()
        assertEquals("Can't play \"bad\"", f.engine.player.value.error)
        f.exo.events.emit(BackendEvent.PlayingChanged(f.exo.id, true, false, false)); runCurrent()
        assertEquals(PlaybackStateType.PLAYING, f.engine.player.value.status)
        assertNull(f.engine.player.value.error)
    }
    @Test fun nothingPlayableStaysAPersistentError() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("bad").copy(url = null))); runCurrent()
        assertEquals("Nothing playable in the queue", f.engine.player.value.error)
        assertEquals(PlaybackStateType.ERROR, f.engine.player.value.status)
        f.engine.play(); runCurrent()
        assertEquals("Nothing playable in the queue", f.engine.player.value.error)
        assertEquals(PlaybackStateType.ERROR, f.engine.player.value.status)
    }
    @Test fun clearingPendingWhileCoordinatorPreparesDoesNotCancelActiveBreak() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        f.engine.setPendingBreak(PendingBreak(2, "dj", "file:///dj.wav")); runCurrent()
        f.engine.next(); runCurrent()
        f.engine.setPendingBreak(null); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        assertEquals("a", f.engine.queue.value.current?.track?.id)
        assertFalse(f.events.contains(EngineEvent.BreakDropped("dj")))
    }
    @Test fun terminalErrorSurvivesBackendPauseAcknowledgement() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"))); runCurrent()
        f.exo.events.emit(BackendEvent.Error(f.exo.id, ItemKey.Song(1), "Decoder failed")); runCurrent()
        assertEquals(PlaybackStateType.ERROR, f.engine.player.value.status)
        assertFalse(f.engine.player.value.playRequested)
        assertEquals("Decoder failed", f.engine.player.value.error)
    }
    @Test fun playNextStackSurvivesSameItemStartedAcknowledgement() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"))); runCurrent()
        f.engine.playNext(song("first")); runCurrent()
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Song(1))); runCurrent()
        f.engine.playNext(song("second")); runCurrent()
        assertEquals(listOf("first", "second", "b"), f.engine.queue.value.upcoming().map { it.track.id })
    }
    @Test fun previousSkipsUnplayableEntriesBackwards() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("bad").copy(url = null), song("b")), startIndex = 2); runCurrent()
        f.engine.previous(); runCurrent()
        assertEquals("a", f.engine.queue.value.current?.track?.id)
    }
    @Test fun previousAtStartSeeksWithoutResumingPausedQueue() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a")), autoPlay = false); runCurrent()
        f.engine.previous(); runCurrent()
        assertFalse(f.engine.player.value.playRequested)
        assertEquals(0, f.exo.loads)
    }
    @Test fun slowSyncCollectorDoesNotLoseMutationChanges() = runTest {
        val f = Fixture(this); runCurrent()
        val observed = mutableListOf<EngineChange>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            f.engine.changes.collect { observed += it; delay(1) }
        }
        repeat(300) { f.engine.setVolume(it % 101) }
        runCurrent(); advanceTimeBy(1000); runCurrent()
        assertTrue("Only ${observed.size} of 300 mutations reached slow collector", observed.size >= 300)
    }
    @Test fun nativeExoTransitionAfterPairDoesNotSkipNewSuccessor() = runTest {
        val f = pair()
        startItem(f, 2)
        f.engine.playNext(song("x")); runCurrent()
        startItem(f, 3) // Native player was already leaving for c when the edit arrived.
        assertEquals("x", f.current)
        assertEquals(listOf("c"), f.engine.queue.value.upcoming().map { it.track.id })
        assertEquals(listOf("a", "x"), f.exo.loadedFirst)
    }

    @Test fun repeatOneSwitchedOnAsAPairHandsOverRepeatsIt() = runTest {
        val f = pair()
        startItem(f, 2)
        f.engine.setRepeat(RepeatMode.ONE); runCurrent()
        startItem(f, 3)
        assertEquals("a", f.current)
        assertEquals(listOf("a", "a"), f.exo.loadedFirst)
    }
    @Test fun shuffleSwitchedOffAsTheLastPairHandsOverFinishesTheQueue() = runTest {
        // Shuffled order b, c, a with the pair b, c last in the saved order.
        val saved = QueueState(listOf(QueueEntry(1, song("a")), QueueEntry(2, song("b"), linkedToNext = true), QueueEntry(3, song("c"))),
            listOf(1, 2, 0), cursor = 0, shuffle = true, nextUid = 4)
        val f = Fixture(this, saved)
        f.store.settings.value = f.store.settings.value.copy(shuffle = true); runCurrent()
        f.engine.play(); runCurrent()
        startItem(f, 3)
        f.engine.setShuffle(false); runCurrent()
        startItem(f, 1)
        assertEquals("c", f.current)
        assertFalse(f.engine.player.value.playRequested)
    }
    @Test fun lateItemStartAfterUnpairedSongIsStillFollowed() = runTest {
        val f = pair(links = emptySet())
        startItem(f, 2)
        f.engine.playNext(song("x")); runCurrent()
        startItem(f, 3)
        assertEquals("c", f.current)
        assertEquals(1, f.exo.loads)
    }

    private fun TestScope.withUnavailableSong(names: List<Track>, links: Set<Int>, repeat: RepeatMode = RepeatMode.OFF): Fixture {
        val f = Fixture(this); runCurrent()
        f.auth.unavailable = SourceType.JELLYFIN
        f.engine.setRepeat(repeat)
        f.engine.setQueue(names, links = links); runCurrent()
        return f
    }
    @Test fun previousLeavesAPairWhoseFirstSongIsUnavailable() = runTest {
        val f = withUnavailableSong(listOf(song("x"), song("j", SourceType.JELLYFIN), song("b")), links = setOf(1))
        startItem(f, 3)
        f.engine.previous(); runCurrent()
        assertEquals("x", f.current)
    }
    @Test fun repeatOneStaysInBlockWhoseLastSongIsUnavailable() = runTest {
        val f = withUnavailableSong(listOf(song("a"), song("b"), song("j", SourceType.JELLYFIN), song("next")), links = setOf(0, 1), RepeatMode.ONE)
        startItem(f, 2)
        endRun(f.exo)
        assertEquals("a", f.current)
    }
    @Test fun playMovesOnInsideABlockWhenTheCurrentSongLostItsProvider() = runTest {
        val f = pair(listOf(song("j", SourceType.JELLYFIN), song("b"), song("c")))
        f.engine.pause(); runCurrent()
        f.auth.unavailable = SourceType.JELLYFIN
        f.engine.play(); runCurrent()
        assertEquals("b", f.current)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun unavailableSingleSongStillShowsTheNotice() = runTest {
        val f = withUnavailableSong(listOf(song("j", SourceType.JELLYFIN), song("b")), links = emptySet())
        assertEquals("j", f.current)
        assertTrue(f.engine.player.value.disabledReason!!.startsWith("Playback disabled: jellyfin"))
        assertFalse(f.engine.player.value.playRequested)
    }

    @Test fun pairedRunSkipsDisconnectedJellyfinBetweenPlexSongs() = runTest {
        val f = Fixture(this); runCurrent()
        f.auth.unavailable = SourceType.JELLYFIN
        f.engine.setQueue(listOf(song("a", SourceType.PLEX), song("b", SourceType.JELLYFIN),
            song("c", SourceType.PLEX)), links = setOf(0, 1)); runCurrent()
        assertEquals(listOf("a", "c"), f.exo.songs)
        startItem(f, 3)
        assertEquals("c", f.current)
        assertTrue(f.engine.player.value.playRequested)
    }

    @Test fun fullyDisconnectedBlockPausesLikeASingleSong() = runTest {
        for (repeat in listOf(RepeatMode.OFF, RepeatMode.ONE, RepeatMode.ALL)) {
            val f = Fixture(this); runCurrent()
            f.auth.unavailable = SourceType.JELLYFIN
            f.engine.setRepeat(repeat)
            f.engine.setQueue(listOf(song("j1", SourceType.JELLYFIN), song("j2", SourceType.JELLYFIN), song("next")), links = setOf(0)); runCurrent()
            assertEquals("$repeat", "j1", f.current)
            assertTrue(f.engine.player.value.disabledReason!!.startsWith("Playback disabled: jellyfin is not configured"))
            assertFalse(f.engine.player.value.playRequested)
            f.engine.play(); runCurrent()
            assertEquals("j1", f.current)
            assertFalse(f.engine.player.value.playRequested)
            f.engine.next(); runCurrent()
            assertEquals("next", f.current)
            assertTrue(f.engine.player.value.playRequested)
        }
    }
    @Test fun reachingAFullyDisconnectedBlockPausesThere() = runTest {
        val f = Fixture(this); runCurrent()
        f.auth.unavailable = SourceType.JELLYFIN
        f.engine.setQueue(listOf(song("a"), song("j1", SourceType.JELLYFIN), song("j2", SourceType.JELLYFIN), song("next")), links = setOf(1)); runCurrent()
        startItem(f, 2)
        assertEquals("j1", f.current)
        assertFalse(f.engine.player.value.playRequested)
        assertTrue(f.engine.player.value.disabledReason!!.startsWith("Playback disabled: jellyfin"))
    }

    @Test fun songsAddedAsAPairStartsPlayAfterIt() = runTest {
        val f = pair(listOf(song("x"), song("a"), song("b"), song("c")), links = setOf(1))
        f.engine.playNext(song("p")); f.engine.playNext(song("q")); runCurrent()
        // The player had already moved on to a when the songs were added.
        startItem(f, 2)
        assertEquals("a", f.current)
        assertEquals(listOf("b", "p", "q", "c"), f.engine.queue.value.upcoming().map { it.track.id })
        assertEquals(listOf("x", "a", "b", "p", "q", "c"), f.engine.queue.value.entries.map { it.track.id })
        assertEquals(setOf(1), f.engine.queue.value.links)
        f.engine.playNext(song("r")); runCurrent()
        assertEquals(listOf("b", "p", "q", "r", "c"), f.engine.queue.value.upcoming().map { it.track.id })
        assertEquals("the pair is not restarted", 1, f.exo.loads)
        assertEquals(listOf("a", "b", "p", "q", "r", "c"), f.exo.songs)
    }
    @Test fun shuffleSwitchedOnAsAPairStartsLeavesEverySongUpcoming() = runTest {
        repeat(20) {
            val f = pair(listOf("x", "a", "b", "c", "d", "e", "f").map { song(it) }, links = setOf(1))
            f.engine.setShuffle(true); runCurrent()
            startItem(f, 2)
            assertEquals("a", f.current)
            val upcoming = f.engine.queue.value.upcoming().map { it.track.id }
            assertEquals("b", upcoming.first())
            assertEquals(listOf("b", "c", "d", "e", "f"), upcoming.sorted())
            assertEquals(1, f.exo.loads)
        }
    }

    @Test fun playRecoversAfterAddingToEntirelyUnplayableRepeatOnePair() = runTest {
        val f = pair(listOf(unplayable("a"), unplayable("b")), RepeatMode.ONE)
        assertEquals("Nothing playable in the queue", f.engine.player.value.error)
        f.engine.playNext(song("c")); runCurrent()
        f.engine.play(); runCurrent()
        assertEquals("c", f.current)
        assertEquals(PlaybackStateType.PLAYING, f.engine.player.value.status)
    }

    @Test fun pairPlaysInOneRunWithoutReload() = runTest {
        val f = pair()
        assertEquals(listOf("a", "b", "c"), f.exo.songs)
        startItem(f, 2)
        assertEquals("b", f.current)
        assertEquals(1, f.exo.loads)
    }
    @Test fun nextDuringFirstSongLeavesPair() = runTest {
        val f = pair()
        f.engine.next(); runCurrent()
        assertEquals("c", f.current)
    }
    @Test fun playEntryOnSecondSongStartsAtFirst() = runTest {
        val f = pair()
        f.engine.next(); runCurrent()
        f.engine.playEntry(2); runCurrent()
        assertEquals("a", f.current)
        assertEquals("a", f.exo.loadedFirst.last())
    }
    @Test fun startingOnSecondSongStartsAtFirst() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"), song("c")), startIndex = 1, links = setOf(0)); runCurrent()
        assertEquals("a", f.current)
    }
    @Test fun previousInSecondSongReturnsToFirst() = runTest {
        for (position in listOf(0L, 9_000L)) {
            val f = pair()
            f.exo.position = position
            startItem(f, 2)
            assertEquals(position, f.engine.positionMs())
            f.engine.previous(); runCurrent()
            assertEquals("a", f.current)
            assertEquals(0L, f.engine.positionMs())
        }
    }
    @Test fun previousDuringBreakAfterPairStartsPairAgain() = runTest {
        val f = pair()
        startItem(f, 2)
        f.engine.setPendingBreak(PendingBreak(3, "dj", "file:///dj.wav")); runCurrent()
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Break("dj"))); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        f.engine.previous(); runCurrent()
        assertEquals("a", f.current)
        assertEquals("a", f.exo.loadedFirst.last())
        assertNull(f.engine.player.value.activeBreak)
        assertTrue(f.events.contains(EngineEvent.BreakEnded("dj")))
    }
    @Test fun previousDuringBreakSkipsUnplayableFirstSong() = runTest {
        val f = pair(listOf(unplayable("bad"), song("a"), song("b"), song("c")), links = setOf(0, 1))
        startItem(f, 3)
        f.engine.setPendingBreak(PendingBreak(4, "dj", "file:///dj.wav")); runCurrent()
        f.engine.next(); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        f.engine.previous(); runCurrent()
        assertEquals("a", f.current)
    }
    @Test fun previousDuringBreakKeepsPlayNextStackOfUnpairedSong() = runTest {
        val f = pair(listOf(song("a"), song("b")), links = emptySet())
        f.engine.playNext(song("first")); runCurrent()
        f.engine.setPendingBreak(PendingBreak(3, "dj", "file:///dj.wav")); runCurrent()
        f.engine.next(); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        f.engine.previous(); runCurrent()
        f.engine.playNext(song("second")); runCurrent()
        assertEquals(listOf("first", "second", "b"), f.engine.queue.value.upcoming().map { it.track.id })
    }
    @Test fun repeatOneLoopsWholePair() = runTest {
        val f = pair(repeat = RepeatMode.ONE)
        assertEquals(listOf("a", "b"), f.exo.songs)
        assertFalse(f.exo.repeat)
        startItem(f, 2)
        assertFalse(f.exo.repeat)
        endRun(f.exo)
        assertEquals("a", f.current)
        assertEquals(listOf("a", "b"), f.exo.songs)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun repeatOneStillLoopsUnpairedSongInPlayer() = runTest {
        val f = pair(repeat = RepeatMode.ONE)
        f.engine.next(); runCurrent()
        assertEquals("c", f.current)
        assertTrue(f.exo.repeat)
    }
    @Test fun togglingRepeatOneDuringSecondSongDoesNotReload() = runTest {
        val f = pair()
        startItem(f, 2)
        f.engine.setRepeat(RepeatMode.ONE); runCurrent()
        assertEquals(listOf("b"), f.exo.songs)
        assertFalse(f.exo.repeat)
        assertEquals(1, f.exo.loads)
        f.engine.setRepeat(RepeatMode.OFF); runCurrent()
        assertEquals(listOf("b", "c"), f.exo.songs)
        assertEquals(1, f.exo.loads)
        assertEquals("b", f.current)
    }
    @Test fun failingPairWithRepeatOneMovesOn() = runTest {
        val f = pair(repeat = RepeatMode.ONE)
        fail(f.exo, 1)
        assertEquals("b", f.current)
        fail(f.exo, 2)
        assertEquals("c", f.current)
        assertEquals(listOf("a", "b", "c"), f.exo.loadedFirst)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun failingLastPairWithRepeatOneStops() = runTest {
        val f = pair(listOf(song("a"), song("b")), RepeatMode.ONE)
        fail(f.exo, 1); fail(f.exo, 2)
        assertEquals(PlaybackStateType.ERROR, f.engine.player.value.status)
        assertFalse(f.engine.player.value.playRequested)
        assertEquals(listOf("a", "b"), f.exo.loadedFirst)
    }
    @Test fun repeatOneMovesPastUnplayableRestOfBlock() = runTest {
        val f = pair(listOf(song("a"), unplayable("bad"), song("c")), RepeatMode.ONE)
        fail(f.exo, 1)
        assertEquals("c", f.current)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun repeatOneMovesPastUnplayableBlock() = runTest {
        val tracks = listOf(song("a"), unplayable("bad1"), unplayable("bad2"), song("c"))
        val f = pair(tracks, RepeatMode.ONE, links = setOf(1))
        f.engine.next(); runCurrent()
        assertEquals("c", f.current)
        f.engine.playEntry(2); runCurrent()
        assertEquals("c", f.current)
        assertEquals(PlaybackStateType.PLAYING, f.engine.player.value.status)
    }
    @Test fun mixedPairHandsOverToSpotify() = runTest {
        val f = pair(listOf(song("a"), spotifySong, song("c")))
        endRun(f.exo)
        assertEquals(1, f.remote.loads)
        assertEquals(spotifySong.id, f.current)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun mixedPairHandsOverFromSpotifyToExoAndBack() = runTest {
        val other = song("2234567890123456789012", SourceType.SPOTIFY)
        val f = pair(listOf(spotifySong, song("b"), other, song("c")), links = setOf(0, 1))
        assertEquals(1, f.remote.loads)
        endRun(f.remote)
        assertEquals("b", f.current)
        assertEquals(listOf("b"), f.exo.songs)
        assertEquals("Spotify stops before the other player starts", 1, f.remote.stops)
        endRun(f.exo)
        assertEquals(other.id, f.current)
        assertEquals(listOf(1, 2), listOf(f.exo.loads, f.remote.loads))
        endRun(f.remote)
        assertEquals("c", f.current)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun mixedPairUnderRepeatOneStartsAgainAtItsFirstSong() = runTest {
        val f = pair(listOf(song("a"), spotifySong, song("c")), RepeatMode.ONE)
        repeat(2) { round ->
            assertEquals("a", f.current)
            assertFalse("the pair repeats, not one song", f.exo.repeat)
            endRun(f.exo)
            assertEquals(spotifySong.id, f.current)
            assertFalse(f.remote.repeat)
            assertEquals(round + 1, f.remote.loads)
            endRun(f.remote)
        }
        assertEquals("a", f.current)
        assertEquals(listOf("a", "a", "a"), f.exo.loadedFirst)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun repeatOneSwitchedDuringSecondSongCountsAtItsEnd() = runTest {
        val on = pair()
        startItem(on, 2)
        on.engine.setRepeat(RepeatMode.ONE); runCurrent()
        endRun(on.exo)
        assertEquals("a", on.current)
        val off = pair(repeat = RepeatMode.ONE)
        startItem(off, 2)
        off.engine.setRepeat(RepeatMode.OFF); runCurrent()
        startItem(off, 3)
        assertEquals("c", off.current)
        assertEquals(1, off.exo.loads)
        val spotify = spotifySongs("a", "b", "c")
        val (real, api) = realSpotify()
        real.engine.setQueue(spotify, links = setOf(0)); runCurrent()
        advance(13_000)
        real.engine.setRepeat(RepeatMode.ONE); runCurrent()
        advance(7_100)
        assertEquals(spotify[0].id, real.current)
        assertEquals(spotify[0].id, api.currentTrack())
    }
    @Test fun spotifyFailureInPairStopsWithError() = runTest {
        val f = pair(listOf(song("a"), spotifySong, song("c")))
        endRun(f.exo)
        fail(f.remote, 2)
        assertEquals(PlaybackStateType.ERROR, f.engine.player.value.status)
        assertEquals("Server offline", f.engine.player.value.error)
        assertFalse(f.engine.player.value.playRequested)
        assertEquals(spotifySong.id, f.current)
        assertEquals(1, f.exo.loads)
    }
    @Test fun restoreInsidePairResumesSecondSong() = runTest {
        val saved = QueueOps.replace(QueueState(), listOf(song("a"), song("b"), song("c")), 1, kotlin.random.Random(0),
            links = setOf(0), startAtBlockHead = false)
        val f = Fixture(this, saved); runCurrent()
        f.engine.play(); runCurrent()
        assertEquals("b", f.current)
        assertEquals(listOf("b"), f.exo.loadedFirst)
    }
    @Test fun syncQueueKeepsExactStart() = runTest {
        val f = Fixture(this); runCurrent()
        f.engine.setQueue(listOf(song("a"), song("b"), song("c")), startIndex = 1, autoPlay = false,
            origin = ChangeOrigin.SYNC, links = setOf(0)); runCurrent()
        assertEquals("b", f.current)
        assertEquals(setOf(0), f.engine.queue.value.links)
    }
    @Test fun breakBeforeSecondSongIsDropped() = runTest {
        val f = pair()
        f.engine.setPendingBreak(PendingBreak(2, "dj", "file:///dj.wav")); runCurrent()
        assertTrue(f.events.contains(EngineEvent.BreakDropped("dj")))
        assertTrue(f.exo.run!!.items.none { it is PlanItem.Break })
    }
    @Test fun breakBeforeFirstPlayableSongOfPairPlays() = runTest {
        val f = pair(listOf(song("x"), unplayable("bad"), song("b")), links = setOf(1))
        f.engine.setPendingBreak(PendingBreak(3, "dj", "file:///dj.wav")); runCurrent()
        f.engine.next(); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        endRun(f.exo)
        assertEquals("b", f.current)
    }
    @Test fun jumpingIntoPairWithUnplayableFirstSongDropsItsBreak() = runTest {
        val f = pair(listOf(song("x"), unplayable("bad"), song("b")), links = setOf(1))
        f.engine.setPendingBreak(PendingBreak(3, "dj", "file:///dj.wav")); runCurrent()
        f.engine.playEntry(3); runCurrent()
        assertEquals("b", f.current)
        assertNull(f.engine.player.value.activeBreak)
        assertTrue(f.events.contains(EngineEvent.BreakDropped("dj")))
    }
    @Test fun playNextStackSurvivesMoveInsidePair() = runTest {
        val f = pair()
        f.engine.playNext(song("first")); runCurrent()
        startItem(f, 2)
        f.engine.playNext(song("second")); runCurrent()
        assertEquals(listOf("first", "second", "c"), f.engine.queue.value.upcoming().map { it.track.id })
        assertEquals(1, f.exo.loads)
    }
    @Test fun loopingPairDoesNotPrepareSpotifyForSongAfterIt() = runTest {
        val tracks = listOf(song("a"), song("b"), spotifySong)
        val looping = pair(tracks, RepeatMode.ONE)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(0, looping.remote.prepares)
        val continuing = pair(tracks)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, continuing.remote.prepares)
    }

    private fun spotifyId(name: String) = name.padEnd(22, '0')
    private fun spotifySongs(vararg names: String) = names.map { song(spotifyId(it), SourceType.SPOTIFY) }
    /** The engine on the real Spotify backend, with 10 s songs on a simulated device. */
    private fun TestScope.realSpotify(saved: QueueState = QueueState()): Pair<Fixture, FakeSpotifyPlayerApi> {
        val clock = { testScheduler.currentTime }
        val api = FakeSpotifyPlayerApi(clock).apply { defaultDurationMs = 10_000 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val backend = SpotifyBackend(api, SpotifyDeviceResolver(api, FakeSpotifyAppLauncher(), FakeSpotifyDevicePreferenceStore(), clock), scope, clock)
        val f = Fixture(this, saved, realSpotify = backend); runCurrent()
        return f to api
    }
    private fun TestScope.advance(ms: Long) { advanceTimeBy(ms); runCurrent() }
    private fun FakeSpotifyPlayerApi.lastStarted() = startCalls().last().split(":").let { it[4].split(",")[it[2].toInt()] }

    @Test fun spotifyInstallsPairedRunInsteadOfAdoptingForeignContext() = runTest {
        val (f, api) = realSpotify()
        api.setPlaying(listOf(spotifyId("a"), spotifyId("wrong")), 0, 0)
        f.engine.setQueue(spotifySongs("a", "b"), links = setOf(0)); runCurrent()
        advance(11_000)
        assertEquals(spotifyId("b"), api.currentTrack())
        assertEquals(spotifyId("b"), f.current)
        assertEquals(1, api.startCalls().size)
    }

    @Test fun spotifyLastInstalledSongFinishesNaturallyAfterRepeatAndQueueEdit() = runTest {
        val (f, api) = realSpotify()
        f.engine.setRepeat(RepeatMode.ONE)
        f.engine.setQueue(spotifySongs("a", "b"), links = setOf(0)); runCurrent()
        advance(13_000)
        f.engine.playNext(spotifySongs("c").single())
        f.engine.setRepeat(RepeatMode.OFF); runCurrent()
        advance(6_850)
        assertEquals(spotifyId("b"), api.currentTrack())
        assertEquals(1, api.startCalls().size)
        advance(2_000)
        assertEquals(spotifyId("c"), f.current)
    }

    @Test fun pausingNearEditedSpotifyBoundaryDoesNotAdvanceThePair() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("a", "b", "c"), links = setOf(0)); runCurrent()
        advance(15_000)
        f.engine.playNext(spotifySongs("x").single()); runCurrent()
        advance(3_500)
        f.engine.pause(); runCurrent()
        advance(11_000)
        assertEquals(spotifyId("b"), f.current)
        assertEquals(8_500L, api.progressNow())
        assertFalse(f.engine.player.value.playRequested)
        f.engine.play(); runCurrent()
        advance(2_000)
        assertEquals(spotifyId("x"), f.current)
    }

    @Test fun seekingNearEditedSpotifyBoundaryNeverPlaysTheOldNextSong() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("a", "b", "c"), links = setOf(0)); runCurrent()
        advance(13_000)
        f.engine.playNext(spotifySongs("x").single()); runCurrent()
        api.seekReportDelayMs = 900
        f.engine.seekTo(9_000); runCurrent()
        repeat(30) {
            advance(100)
            if (api.currentTrack() == spotifyId("c")) assertTrue("c plays: ${api.progressNow()}", api.progressNow() < 300)
        }
        assertEquals(spotifyId("x"), f.current)
    }
    @Test fun spotifySongOfAMixedPairIsNotCutBeforeTheHandOver() = runTest {
        for (tracks in listOf(spotifySongs("a") + song("b"), spotifySongs("a", "b") + song("c"))) {
            val (f, api) = realSpotify()
            f.engine.setQueue(tracks, links = tracks.indices.drop(1).map { it - 1 }.toSet()); runCurrent()
            advance((tracks.size - 1) * 10_000L - 50)
            assertFalse("pause" in api.calls)
            assertEquals(0, f.exo.loads)
            advance(1_000)
            assertEquals(tracks.last().id, f.current)
            assertEquals(1, f.exo.loads)
        }
    }

    @Test fun spotifyFollowsDeviceJumpBeyondEditedBoundary() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("a", "b", "c", "d"), links = setOf(0)); runCurrent()
        advance(3_000)
        f.engine.playNext(spotifySongs("x").single()); runCurrent()
        api.setPlaying(listOf("a", "b", "c", "d").map(::spotifyId), 3, 0)
        advance(3_000)
        assertEquals(spotifyId("d"), f.current)
        assertEquals(1, api.startCalls().size)
    }
    @Test fun spotifyFollowsTheNextSongPickedEarlyOnTheDevice() = runTest {
        val (f, api) = realSpotify()
        api.defaultDurationMs = 30_000
        f.engine.setQueue(spotifySongs("a", "b", "c", "d"), links = setOf(0)); runCurrent()
        advance(33_000)
        f.engine.playNext(spotifySongs("x").single()); runCurrent()
        api.setPlaying(listOf("a", "b", "c", "d").map(::spotifyId), 2, 0)
        advance(3_000)
        assertEquals(spotifyId("c"), f.current)
        assertEquals(1, api.startCalls().size)
    }

    @Test fun songAddedDuringASpotifyPairPlaysAfterItWithCrossfadeOn() = runTest {
        for (crossfade in listOf(1_000L, 5_000L, 12_000L)) {
            val (f, api) = realSpotify()
            api.crossfadeMs = crossfade
            api.defaultDurationMs = 30_000
            f.engine.setQueue(spotifySongs("a", "b", "c", "d"), links = setOf(0)); runCurrent()
            advance(30_000 - crossfade + 4_000)
            assertEquals(spotifyId("b"), f.current)
            f.engine.playNext(spotifySongs("x").single()); runCurrent()
            advance(30_000)
            assertEquals("crossfade $crossfade", spotifyId("x"), f.current)
            assertEquals(spotifyId("x"), api.currentTrack())
        }
    }

    @Test fun spotifyPairRepeatsRightAtItsEnd() = runTest {
        val (f, api) = realSpotify()
        f.engine.setRepeat(RepeatMode.ONE)
        f.engine.setQueue(spotifySongs("a", "b"), links = setOf(0)); runCurrent()
        advance(19_990)
        assertEquals(1, api.startCalls().size)
        assertFalse("pause" in api.calls)
        advance(20)
        assertEquals(2, api.startCalls().size)
        assertEquals(spotifyId("a"), api.currentTrack())
    }

    @Test fun editDuringSpotifyBlockNeverRestartsIt() = runTest {
        for (editAt in listOf(3_000L, 13_000L, 23_000L)) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a", "b", "c", "d"), links = setOf(0, 1)); runCurrent()
            advance(editAt)
            f.engine.playNext(spotifySongs("x").single())
            advance(29_000 - editAt)
            assertEquals("edit at $editAt", spotifyId("c"), f.current)
            assertEquals("edit at $editAt", 1, api.startCalls().size)
            advance(3_000)
            assertEquals("edit at $editAt", spotifyId("x"), f.current)
            assertEquals(2, api.startCalls().size)
            assertEquals(spotifyId("x"), api.lastStarted())
        }
    }
    @Test fun shuffleDuringSpotifyPairNeverRestartsIt() = runTest {
        for (editAt in listOf(3_000L, 13_000L)) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a", "b", "c", "d", "e", "f", "g", "h", "i", "j"), links = setOf(0)); runCurrent()
            advance(editAt)
            f.engine.setShuffle(true)
            advance(19_000 - editAt)
            assertEquals(spotifyId("b"), f.current)
            assertEquals(1, api.startCalls().size)
            val next = f.engine.queue.value.upcoming().first().track.id
            advance(3_000)
            assertEquals(next, f.current)
        }
    }
    @Test fun editAfterResumingInsideSpotifyPairDoesNotRestartSong() = runTest {
        val saved = QueueOps.replace(QueueState(), spotifySongs("a", "b", "c"), 1, kotlin.random.Random(0),
            links = setOf(0), startAtBlockHead = false)
        val (f, api) = realSpotify(saved)
        f.engine.play(); runCurrent()
        advance(3_000)
        f.engine.playNext(spotifySongs("x").single())
        advance(5_000)
        assertEquals(1, api.startCalls().size)
        advance(4_000)
        assertEquals(spotifyId("x"), f.current)
        assertEquals(spotifyId("x"), api.lastStarted())
    }
    @Test fun editAfterUnpairedSpotifySongStillReloads() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("a", "b", "c")); runCurrent()
        advance(13_000)
        f.engine.playNext(spotifySongs("x").single())
        advance(1_000)
        assertEquals(spotifyId("b"), f.current)
        assertEquals(2, api.startCalls().size)
        assertEquals(spotifyId("b"), api.lastStarted())
    }

    @Test fun playAfterFinishedPairStartsItsFirstSong() = runTest {
        for (command in listOf<(PlaybackEngine) -> Unit>({ it.play() }, { it.togglePlayPause() })) {
            val f = pair(listOf(song("x"), unplayable("bad"), song("a"), song("b")), links = setOf(1, 2))
            startItem(f, 4)
            f.exo.position = 10_000
            endRun(f.exo)
            assertFalse(f.engine.player.value.playRequested)
            assertEquals("b", f.current)
            command(f.engine); runCurrent()
            assertEquals("a", f.current)
            assertEquals(listOf("a", "b"), f.exo.songs)
            assertEquals(0L, f.exo.position)
            assertTrue(f.engine.player.value.playRequested)
            // Only the first play after the end is a new start.
            startItem(f, 4)
            f.engine.pause(); runCurrent(); f.engine.play(); runCurrent()
            assertEquals("b", f.current)
            assertEquals(2, f.exo.loads)
        }
    }
    @Test fun playAfterFinishedSingleSongReplaysIt() = runTest {
        val f = pair(listOf(song("a"), song("b")), links = emptySet())
        startItem(f, 2)
        endRun(f.exo)
        f.engine.play(); runCurrent()
        assertEquals("b", f.current)
        assertEquals(listOf("a", "b"), f.exo.loadedFirst)
        assertEquals(0L, f.exo.position)
    }
    @Test fun playAfterFailedSecondSongRetriesIt() = runTest {
        val f = pair(listOf(song("a"), song("b")))
        startItem(f, 2)
        fail(f.exo, 2)
        assertEquals(PlaybackStateType.ERROR, f.engine.player.value.status)
        f.engine.play(); runCurrent()
        assertEquals("b", f.current)
        assertEquals(listOf("a", "b"), f.exo.loadedFirst)
    }
    @Test fun failureAfterRestartingFinishedPairIsRetriedInPlace() = runTest {
        val f = pair(listOf(song("a"), song("b")))
        startItem(f, 2)
        endRun(f.exo)
        f.engine.play(); runCurrent()
        startItem(f, 2)
        fail(f.exo, 2)
        f.engine.play(); runCurrent()
        assertEquals("b", f.current)
    }
    @Test fun syncedQueueAfterFinishedPairKeepsExactStart() = runTest {
        val f = pair(listOf(song("a"), song("b")))
        startItem(f, 2)
        endRun(f.exo)
        f.engine.setQueue(listOf(song("a"), song("b")), startIndex = 1, autoPlay = false,
            origin = ChangeOrigin.SYNC, links = setOf(0))
        f.engine.play(); runCurrent()
        assertEquals("b", f.current)
    }
    @Test fun syncedPlayAfterFinishedPairKeepsCurrentSong() = runTest {
        val f = pair(listOf(song("a"), song("b")))
        startItem(f, 2)
        endRun(f.exo)
        f.engine.play(ChangeOrigin.SYNC); runCurrent()
        assertEquals("b", f.current)
    }
    @Test fun songAddedAfterFinishedPairClearsFinishedState() = runTest {
        val f = pair(listOf(song("a"), song("b")))
        startItem(f, 2)
        endRun(f.exo)
        f.engine.playNext(song("x")); f.engine.play(); runCurrent()
        assertEquals("b", f.current)
    }

    /** A song as another device sends it: known by id only. */
    private fun remoteSong(id: String, source: SourceType = SourceType.PLEX) = song(id, source).copy(url = null)

    @Test fun songsWithoutAStreamUrlPlayAndAreLookedUpAFewAhead() = runTest {
        val f = pair((1..60).map { remoteSong("$it") }, links = setOf(0))
        assertEquals("1", f.current)
        assertEquals(PlaybackStateType.PLAYING, f.engine.player.value.status)
        assertNull(f.engine.player.value.error)
        assertEquals("the start does not wait for the whole playlist", listOf((1..25).map { "$it" }), f.streams.requests)
        for (uid in 2L..21L) startItem(f, uid)
        assertEquals(1, f.streams.requests.size)
        startItem(f, 22)
        assertEquals((26..46).map { "$it" }, f.streams.requests.last())
        assertEquals("a gapless run", 1, f.exo.loads)
    }
    @Test fun lookedUpSongsStayWithoutUrlInTheQueue() = runTest {
        val f = pair(listOf(remoteSong("a"), remoteSong("b", SourceType.JELLYFIN), song("c")))
        advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(null, null), f.engine.queue.value.entries.take(2).map { it.track.url })
        assertEquals(listOf(true, true, false), f.engine.queue.value.entries.map { it.lookUpStream })
        assertEquals(listOf(null, null), f.persistence.saved.entries.take(2).map { it.track.url })
    }
    @Test fun songsTheServerNoLongerHasAreSkippedWithTheUsualMessage() = runTest {
        val f = Fixture(this); runCurrent()
        f.streams.gone += listOf("gone", "later")
        f.streams.answer = CompletableDeferred()
        f.exo.block = CompletableDeferred()
        f.engine.setQueue(listOf(remoteSong("gone"), remoteSong("b"), remoteSong("later"), remoteSong("d"))); runCurrent()
        assertEquals("gone", f.current)
        f.streams.answer!!.complete(Unit); runCurrent()
        assertEquals("b", f.current)
        assertEquals("Can't play \"gone\"", f.engine.player.value.error)
        assertTrue(f.engine.player.value.playRequested)
        f.exo.block!!.complete(Unit); runCurrent()
        assertEquals(listOf("b", "d"), f.exo.songs)
        assertEquals(PlaybackStateType.PLAYING, f.engine.player.value.status)
        startItem(f, 4)
        assertEquals("d", f.current)
    }
    @Test fun onlyMissingSongsEndLikeAnUnplayableQueue() = runTest {
        val f = Fixture(this); runCurrent()
        f.streams.gone += listOf("a", "b")
        f.engine.setQueue(listOf(remoteSong("a"), remoteSong("b"))); runCurrent()
        assertEquals("Nothing playable in the queue", f.engine.player.value.error)
        assertEquals(PlaybackStateType.ERROR, f.engine.player.value.status)
        assertFalse(f.engine.player.value.playRequested)
    }
    @Test fun missingLastSongOnRepeatAllGoesToTheStart() = runTest {
        val f = Fixture(this); runCurrent()
        f.streams.gone += "gone"
        f.engine.setRepeat(RepeatMode.ALL)
        f.engine.setQueue(listOf(song("a"), remoteSong("gone")), startIndex = 1); runCurrent()
        assertEquals("a", f.current)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun songsAreLookedUpOnlyWhileTheirServerIsConnected() = runTest {
        val f = Fixture(this); runCurrent()
        f.streams.available -= SourceType.PLEX
        f.engine.setQueue(listOf(remoteSong("p"), remoteSong("j", SourceType.JELLYFIN), remoteSong("p2")), autoPlay = false); runCurrent()
        assertEquals("j", f.current)
        assertEquals("Can't play \"p\"", f.engine.player.value.error)
        assertEquals("nothing is asked before it is needed", emptyList<List<String>>(), f.streams.requests)
        f.engine.play(); runCurrent()
        assertEquals(listOf(listOf("j")), f.streams.requests)
        f.streams.available += SourceType.PLEX
        f.auth.profiles.value = mapOf(SourceType.PLEX to ProviderConnectionProfile(SourceType.PLEX, connected = true, hasToken = true)); runCurrent()
        assertEquals(listOf("j", "p2"), f.exo.songs)
        assertEquals("j", f.current)
    }
    @Test fun failedLookupAheadLeavesTheSongToThePlayer() = runTest {
        val f = Fixture(this); runCurrent()
        f.streams.offline = true
        f.engine.setQueue(listOf(remoteSong("a"), remoteSong("b"))); runCurrent()
        assertEquals("a", f.current)
        assertEquals(listOf("a", "b"), f.exo.songs)
    }
    @Test fun restoredSongsWithoutAStreamUrlPlayToo() = runTest {
        val f = Fixture(this, QueueOps.replace(QueueState(), listOf(remoteSong("a"), remoteSong("b")), 0, kotlin.random.Random(0))); runCurrent()
        assertEquals(emptyList<List<String>>(), f.streams.requests)
        f.engine.play(); runCurrent()
        assertEquals(listOf("a", "b"), f.exo.songs)
        assertEquals(listOf(listOf("a", "b")), f.streams.requests)
    }

    @Test fun movingToAnotherCopyKeepsTheSongPlaying() = runTest {
        val f = pair(listOf(song("s"), song("b"), song("s"), song("c")), links = setOf(1))
        f.exo.position = 4_000
        f.changes.clear()
        f.engine.moveToCopy(3, ChangeOrigin.SYNC); runCurrent()
        assertEquals(2, f.engine.queue.value.cursor)
        assertEquals(3L, f.engine.player.value.currentUid)
        assertEquals(1, f.exo.loads)
        assertEquals(listOf<Pair<ItemKey, ItemKey>>(ItemKey.Song(1) to ItemKey.Song(3)), f.exo.copies)
        assertEquals(listOf("s", "c"), f.exo.songs)
        assertEquals(4_000L, f.exo.position)
        assertTrue(f.changes.isNotEmpty() && f.changes.all { it.origin == ChangeOrigin.SYNC })
        startItem(f, 4)
        assertEquals("c", f.current)
        assertEquals(1, f.exo.loads)
        // Not a copy of the current song, or no such entry.
        f.engine.moveToCopy(1, ChangeOrigin.SYNC); f.engine.moveToCopy(99, ChangeOrigin.SYNC); runCurrent()
        assertEquals("c", f.current)
    }
    @Test fun pausedQueueStartsAtTheCopyItWasMovedTo() = runTest {
        val f = Fixture(this, QueueOps.replace(QueueState(), listOf(song("s"), song("b"), song("s")), 0, kotlin.random.Random(0)))
        f.store.settings.value = PlayerSettings(positionMs = 2_500); runCurrent()
        f.engine.moveToCopy(3, ChangeOrigin.SYNC); f.engine.play(); runCurrent()
        assertEquals(listOf("s"), f.exo.songs)
        assertEquals(2_500L, f.exo.position)
        assertTrue(f.exo.copies.isEmpty())
    }
    @Test fun movingToAnotherCopyDoesNotRestartSpotify() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("s", "b", "s", "c"), links = setOf(1)); runCurrent()
        advance(4_000)
        f.engine.moveToCopy(3, ChangeOrigin.SYNC); runCurrent()
        advance(5_000)
        assertEquals(1, api.startCalls().size)
        assertEquals(spotifyId("s"), api.currentTrack())
        assertEquals(9_000L, api.progressNow())
        assertEquals(2, f.engine.queue.value.cursor)
        advance(1_500)
        assertEquals("the copy's follower plays next", spotifyId("c"), f.current)
        assertEquals(spotifyId("c"), api.currentTrack())
    }

    @Test fun equalSongsInARowLeaveTheHighlightUntilTheUniqueSuccessor() = runTest {
        for (crossfade in listOf(0L, 3_000L)) {
            val (f, api) = realSpotify()
            api.crossfadeMs = crossfade
            f.engine.setQueue(spotifySongs("s", "s", "s", "x"), links = setOf(0)); runCurrent()
            val uids = mutableListOf<Long>()
            repeat(40) { advance(1_000); f.engine.player.value.currentUid?.let { if (uids.lastOrNull() != it) uids += it } }
            assertEquals("crossfade $crossfade", listOf(1L, 4L), uids)
            assertEquals(1, api.startCalls().size)
        }
    }
    @Test fun seekingBackInARepeatedSongOnTheDeviceStaysAtThatCopy() = runTest {
        val (f, api) = realSpotify()
        api.defaultDurationMs = 60_000
        f.engine.setQueue(spotifySongs("s", "s", "x"), links = setOf(0)); runCurrent()
        advance(30_000)
        api.setPlaying(listOf("s", "s", "x").map(::spotifyId), 0, 1_000)
        advance(10_000)
        assertEquals(1L, f.engine.player.value.currentUid)
    }
    @Test fun shortSongsPassedAfterAnEditAreNotTakenForTheUsersPick() = runTest {
        val (f, api) = realSpotify()
        val songs = spotifySongs("a", "b", "c", "d", "e").mapIndexed { i, song -> if (i in 2..3) song.copy(durationMs = 700) else song }
        songs.filter { it.durationMs == 700L }.forEach { api.durations[it.id] = 700 }
        f.engine.setQueue(songs, links = setOf(0)); runCurrent()
        advance(12_000)
        f.engine.playNext(spotifySongs("x").single()); runCurrent()
        // No answers around the end of the pair, during which the device plays c, d and the beginning of e.
        advance(7_000); api.unreachable = true
        advance(2_500); api.unreachable = false
        advance(3_000)
        assertEquals(spotifyId("x"), f.current)
        assertEquals(spotifyId("x"), api.currentTrack())
    }
    @Test fun aPairTheDeviceHasBegunIsNotInterruptedByAnAddedSong() = runTest {
        for (at in listOf(8_500L, 10_350L, 10_450L, 10_900L)) {
            val (f, api) = realSpotify()
            // The device goes on to b between two polls.
            api.durations[spotifyId("a")] = 10_400
            f.engine.setQueue(spotifySongs("a", "b", "c", "d").mapIndexed { i, song -> if (i == 0) song.copy(durationMs = 10_400) else song },
                links = setOf(1)); runCurrent()
            advance(at)
            f.engine.playNext(spotifySongs("x").single()); runCurrent()
            advance(6_000)
            val entered = at > 10_400
            assertEquals("added at $at", spotifyId(if (entered) "b" else "x"), api.currentTrack())
            assertEquals(api.currentTrack(), f.current)
            assertEquals(if (entered) 1 else 2, api.startCalls().size)
            if (!entered) continue
            assertEquals(listOf("c", "x", "d").map(::spotifyId), f.upcoming)
            advance(16_500)
            assertEquals("the added song follows the pair", spotifyId("x"), f.current)
            assertEquals(spotifyId("x"), api.currentTrack())
        }
    }
    @Test fun aCopyIsNotAdoptedOnceTheDevicePlaysTheNextSong() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("s", "b", "s", "c"), links = setOf(1)); runCurrent()
        advance(8_500)
        api.setPlaying(listOf("s", "b", "s", "c").map(::spotifyId), 1, 0) // crossed over since the last report
        f.engine.moveToCopy(3, ChangeOrigin.SYNC); runCurrent()
        advance(5_000)
        assertEquals("the queue shows what is heard", api.currentTrack(), f.current)
        assertEquals(1, api.startCalls().size)
    }
    @Test fun aCopyIsMatchedWithTheSongThePlayerPlays() = runTest {
        val f = pair(listOf(song("s"), song("b"), song("s"), song("c")), links = emptySet())
        f.engine.moveToCopy(3, ChangeOrigin.SYNC); runCurrent()
        assertEquals(listOf<Pair<ItemKey, ItemKey>>(ItemKey.Song(1) to ItemKey.Song(3)), f.exo.copies)
    }

    @Test fun commandsCarryTheSongTheyAreFor() = runTest {
        val f = pair(links = emptySet())
        f.exo.block = CompletableDeferred()
        f.engine.next(); runCurrent()
        f.engine.seekTo(4_000); f.engine.setRepeat(RepeatMode.ONE); runCurrent()
        f.exo.block!!.complete(Unit); runCurrent()
        assertEquals(listOf<Pair<ItemKey, Long>>(ItemKey.Song(2) to 4_000L), f.exo.seeks)
        assertEquals(ItemKey.Song(2), f.exo.repeatKey)
        // The player had left the song when the seek reached it: the seek still names that song.
        f.engine.setRepeat(RepeatMode.OFF); runCurrent()
        f.exo.pauseGate = CompletableDeferred()
        f.engine.pause(); runCurrent()
        f.engine.seekTo(9_000); runCurrent()
        startItem(f, 3)
        f.exo.pauseGate!!.complete(Unit); runCurrent()
        assertEquals(ItemKey.Song(2) to 9_000L, f.exo.seeks.last())
        assertEquals("c", f.current)
    }
    @Test fun aSeekChosenInOneItemNeverReachesTheNext() = runTest {
        val f = pair(links = emptySet())
        f.engine.setPendingBreak(PendingBreak(3, "dj", "file:///dj.wav")); runCurrent()
        val song = ItemKey.Song(f.engine.queue.value.current!!.uid)
        f.engine.seekTo(4_000, item = song); runCurrent()
        assertEquals(4_000L, f.engine.positionMs())
        // Released in the same moment as the change: the engine decides, not the screen.
        f.engine.next(); f.engine.seekTo(9_000, item = song); runCurrent()
        assertEquals("b", f.current)
        assertEquals(0L, f.engine.positionMs())
        f.engine.next(); runCurrent()
        assertEquals(ItemKey.Break("dj"), f.engine.player.value.currentItem)
        f.engine.seekTo(9_000, item = ItemKey.Song(2)); runCurrent()
        assertEquals("the song before the break is not the break", 0L, f.engine.positionMs())
        f.engine.seekTo(1_000, item = ItemKey.Break("dj")); runCurrent()
        assertEquals(1_000L, f.engine.positionMs())
        f.engine.next(); runCurrent()
        assertEquals("c", f.current)
        f.engine.seekTo(9_000, item = ItemKey.Break("dj")); runCurrent()
        assertEquals(0L, f.engine.positionMs())
        f.engine.seekTo(5_000); runCurrent()
        assertEquals("a seek without an item is for whatever plays", 5_000L, f.engine.positionMs())
    }
    @Test fun aSeekJustBeforeTheEndIsNotLostToIt() = runTest {
        val f = pair(links = emptySet())
        f.exo.pauseGate = CompletableDeferred()
        f.engine.pause(); f.engine.play(); runCurrent()
        f.engine.seekTo(2_000)
        endRun(f.exo)
        f.exo.pauseGate!!.complete(Unit); runCurrent()
        assertEquals("a", f.current)
        assertEquals(2_000L, f.exo.position)
        assertTrue(f.engine.player.value.playRequested)
    }
    @Test fun repeatOneSwitchedOnAsASongEndsRepeatsIt() = runTest {
        val f = pair(links = emptySet())
        f.engine.setRepeat(RepeatMode.ONE)
        endRun(f.exo)
        assertEquals("a", f.current)
        assertTrue(f.engine.player.value.playRequested)
    }

    @Test fun lookupsForAnEarlierQueueOrConnectionAreIgnored() = runTest {
        for (reconnect in listOf(false, true)) {
            val f = Fixture(this); runCurrent()
            f.streams.gone += "a"
            val late = CompletableDeferred<Unit>().also { f.streams.answer = it }
            f.engine.setQueue(listOf(remoteSong("a"), remoteSong("b"))); runCurrent()
            f.streams.gone.clear(); f.streams.answer = null
            if (reconnect) f.auth.profiles.value = mapOf(SourceType.PLEX to ProviderConnectionProfile(SourceType.PLEX, connected = true, serverUrl = "https://new"))
            else f.engine.setQueue(listOf(remoteSong("a"), remoteSong("c")))
            runCurrent()
            late.complete(Unit); runCurrent()
            assertEquals("a", f.current)
            assertNull(f.engine.player.value.error)
        }
    }
    @Test fun songsWithAnAddressWithoutItsTokenAreLookedUp() = runTest {
        val synced = song("p", SourceType.PLEX).copy(url = "http://192.168.1.5:32400/library/parts/1/a.mp3")
        val f = pair(listOf(synced, synced.copy(id = "own", url = synced.url + "?X-Plex-Token=t"), song("j", SourceType.JELLYFIN)))
        assertEquals(listOf(true, false, false), f.engine.queue.value.entries.map { it.lookUpStream })
        assertEquals(listOf(listOf("p")), f.streams.requests)
    }

    @Test fun aDisconnectedPairPausesEvenWithoutAddresses() = runTest {
        for (tracks in listOf(listOf(remoteSong("p"), remoteSong("q")), listOf(remoteSong("p"), song("q", SourceType.PLEX)))) {
            val f = Fixture(this); runCurrent()
            f.streams.available.clear(); f.auth.unavailable = SourceType.PLEX
            f.engine.setQueue(listOf(song("a")) + tracks + song("next"), links = setOf(1)); runCurrent()
            assertEquals("the player does not go on past the pair", listOf("a"), f.exo.songs)
            endRun(f.exo)
            assertEquals("p", f.current)
            assertFalse(f.engine.player.value.playRequested)
            assertTrue(f.engine.player.value.disabledReason!!.startsWith("Playback disabled: plex"))
            assertEquals("nothing is loaded that could fail and move on", 1, f.exo.loads)
            f.engine.play(); runCurrent()
            assertEquals("p", f.current)
            // Connected again, it plays from its first song.
            f.streams.available += SourceType.PLEX; f.auth.unavailable = null
            f.auth.profiles.value = mapOf(SourceType.PLEX to ProviderConnectionProfile(SourceType.PLEX, connected = true)); runCurrent()
            assertNull(f.engine.player.value.disabledReason)
            f.engine.play(); runCurrent()
            assertEquals(listOf("p", "q", "next"), f.exo.songs)
        }
    }

    // ------------------------------------------------- the device is further than the app knows

    /** a plays for 8.5 s, then the device alone goes on to b. */
    private suspend fun TestScope.aheadOfTheApp(tracks: List<Track> = spotifySongs("a", "b", "c"), links: Set<Int> = emptySet()): Pair<Fixture, FakeSpotifyPlayerApi> {
        val (f, api) = realSpotify()
        f.engine.setQueue(tracks, links = links); runCurrent()
        advance(8_500)
        api.setPlaying(tracks.map { it.id }, 1, 0)
        return f to api
    }

    @Test fun aSeekNeverReachesTheNextSong() = runTest {
        for (links in listOf(emptySet(), setOf(0))) for (trouble in listOf("", "no answer", "nothing", "offline")) {
            val (f, api) = aheadOfTheApp(links = links)
            when (trouble) { "no answer" -> api.unanswered["state"] = 2; "nothing" -> api.available = false; "offline" -> api.unreachable = true }
            f.engine.seekTo(1_234); runCurrent()
            api.available = true; api.unreachable = false
            assertTrue(trouble, api.calls.none { it.startsWith("seek") })
            advance(2_500)
            assertEquals(trouble, spotifyId("b") to 2_500L, api.currentTrack() to api.progressNow())
            assertEquals(trouble, spotifyId("b"), f.current)
            assertTrue(trouble, api.calls.none { it.startsWith("seek") })
            assertEquals(1, api.startCalls().size)
            assertTrue(f.engine.player.value.playRequested)
            f.engine.seekTo(5_000); runCurrent()
            assertEquals("for the song that plays it works", 5_000L, api.progressNow())
        }
    }

    @Test fun aSeekWaitsUntilTheDeviceIsKnownToPlayTheSong() = runTest {
        for (trouble in listOf("state", "seek")) for (paused in listOf(false, true)) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a", "b")); runCurrent()
            advance(3_000)
            if (paused) { f.engine.pause(); runCurrent(); advance(6_000) }
            api.unanswered[trouble] = 2
            f.engine.seekTo(6_000); runCurrent()
            assertTrue(api.progressNow() < 6_000)
            advance(if (paused) 10_000 else 4_000)
            assertEquals("a later report sends it", listOf("seek:6000"), api.calls.filter { it.startsWith("seek") }.distinct())
            assertTrue("${api.progressNow()}", if (paused) api.progressNow() == 6_000L else api.progressNow() in 6_000L..10_000L)
            assertNull(f.engine.player.value.error)
            assertEquals(!paused, f.engine.player.value.playRequested)
        }
        // Two seeks: only the last one counts, and it is sent once.
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("a", "b")); runCurrent()
        advance(3_000)
        api.unanswered["state"] = 2
        f.engine.seekTo(6_000); runCurrent(); f.engine.seekTo(1_000); runCurrent()
        advance(4_000)
        assertEquals(listOf("seek:1000"), api.calls.filter { it.startsWith("seek") })
        // Play brings a waiting position along when the device was gone.
        f.engine.pause(); runCurrent()
        api.available = false
        f.engine.seekTo(7_000); runCurrent()
        f.engine.play(); runCurrent()
        assertEquals(7_000L, api.progressNow())
        assertEquals(spotifyId("a"), api.currentTrack())
    }

    @Test fun repeatOneNeverReachesTheNextSong() = runTest {
        for (trouble in listOf(false, true)) {
            val (f, api) = aheadOfTheApp()
            if (trouble) api.unanswered["state"] = 2 // asked again at once
            f.engine.setRepeat(RepeatMode.ONE); runCurrent()
            if (trouble) assertEquals("nobody knows what plays", RepeatMode.OFF, api.repeat)
            val started = f.events.filterIsInstance<EngineEvent.TrackStarted>().map { it.uid }
            if (!trouble) assertEquals("b is followed before anything is sent", 2L, started.last())
            advance(3_000)
            // The queue has gone on to b with Repeat One on, so now b repeats.
            assertEquals(spotifyId("b"), f.current)
            assertEquals(RepeatMode.ONE, api.repeat)
            advance(20_000)
            assertEquals(spotifyId("b"), api.currentTrack())
        }
    }

    @Test fun repeatOneThatCouldNotBeSentCatchesUp() = runTest {
        for (trouble in listOf("state", "setRepeatMode")) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a", "b")); runCurrent()
            advance(3_000)
            api.unanswered[trouble] = 2
            f.engine.setRepeat(RepeatMode.ONE); runCurrent()
            assertEquals(RepeatMode.OFF, api.repeat)
            assertNull(f.engine.player.value.error)
            advance(4_500)
            assertEquals(RepeatMode.ONE, api.repeat)
            advance(30_000)
            assertEquals(spotifyId("a"), f.current)
            f.engine.setRepeat(RepeatMode.OFF); runCurrent()
            assertEquals(RepeatMode.OFF, api.repeat)
        }
        // It never got through: the song ends as usual, and the engine starts it again.
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("a")); runCurrent()
        advance(3_000)
        api.unanswered["setRepeatMode"] = 1_000
        f.engine.setRepeat(RepeatMode.ONE); runCurrent()
        advance(9_000)
        assertEquals(spotifyId("a") to true, api.currentTrack() to api.playbackState()!!.isPlaying)
        assertEquals(2, api.startCalls().size)
    }

    /** A report with a different, unique song resolves the ambiguity; a seek for the old copy never follows. */
    @Test fun requestsForACopyDoNotHideThatTheNextCopyBegan() = runTest {
        for (request in listOf("repeat", "seek")) for (lost in listOf("state", "")) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("s", "s", "x")); runCurrent()
            advance(8_500)
            api.setPlaying(listOf("s", "s", "x").map(::spotifyId), 1, 0) // the second copy plays
            assertEquals(1L, f.engine.player.value.currentUid)
            if (lost.isNotEmpty()) api.unanswered[lost] = 2
            if (request == "repeat") f.engine.setRepeat(RepeatMode.ONE) else f.engine.seekTo(5_000)
            runCurrent()
            assertEquals("not sent before the copy is known", 1L, f.engine.player.value.currentUid)
            assertEquals(RepeatMode.OFF, api.repeat)
            advance(3_000)
            assertEquals("$request $lost", 1L, f.engine.player.value.currentUid)
            advance(9_000)
            assertEquals("$request $lost, unique successor", 3L, f.engine.player.value.currentUid)
            assertFalse(f.events.any { it is EngineEvent.TrackStarted && it.uid == 2L })
            if (request == "seek") assertTrue("the seek was for the first copy", api.calls.none { it.startsWith("seek") })
            assertEquals(1, api.startCalls().size)
        }
    }

    // ------------------------------------------------- pauses and jumps on the device

    @Test fun aSongPausedOnTheDeviceNeverStartsTheNextOne() = runTest {
        for (links in listOf(emptySet(), setOf(0), setOf(1))) for (left in listOf(2_500L, 1_900L, 1_400L, 1_000L, 500L, 300L)) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a", "b", "c"), links = links); runCurrent()
            advance(10_000 - left)
            api.externalPause()
            advance(30_000)
            val name = "$links, $left ms left"
            assertEquals(name, spotifyId("a") to 10_000 - left, api.currentTrack() to api.progressNow())
            assertEquals(name, 1, api.startCalls().size)
            assertEquals(name, spotifyId("a"), f.current)
            assertFalse(name, f.engine.player.value.playRequested)
            // It goes on where it was, whoever resumes it.
            if (left % 1_000 == 0L) f.engine.play() else api.resume()
            runCurrent(); advance(left + 5_100)
            assertEquals(name, spotifyId("b"), f.current)
            assertEquals(name, 1, api.startCalls().size)
            assertTrue(name, f.engine.player.value.playRequested)
        }
    }

    @Test fun anAddedSongDoesNotInterruptThePairAfterAPair() = runTest {
        for (added in listOf(1, 2)) for (late in listOf(100L, 300L, 500L)) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a", "b", "c", "d", "e"), links = setOf(0, 2)); runCurrent()
            advance(18_050)
            api.setPlaying(listOf("a", "b", "c", "d", "e").map(::spotifyId), 2, 0)
            advance(late)
            assertEquals("the app does not know yet", spotifyId("b"), f.current)
            for (x in listOf("x", "y").take(added)) f.engine.playNext(spotifySongs(x).single())
            runCurrent()
            advance(3_000)
            assertEquals(spotifyId("c"), f.current)
            assertEquals(1, api.startCalls().size)
            assertEquals(listOf("d", "x", "y").take(added + 1).map(::spotifyId) + spotifyId("e"), f.upcoming)
            advance(10_000)
            assertEquals(spotifyId("d"), f.current)
            advance(10_000)
            assertEquals("then the added song", spotifyId("x"), f.current)
            assertEquals(spotifyId("x"), api.currentTrack())
        }
    }

    /** The end of the first copy and a jump back to its start look the same, so nothing may be decided on it. */
    @Test fun consecutiveCopiesNeedProofBeforeChangingHighlightOrSendingCommands() = runTest {
        for (index in listOf(0, 1)) for (command in listOf("seek", "repeat")) {
            val (f, api) = realSpotify()
            val songs = spotifySongs("s", "s", "x")
            f.engine.setQueue(songs); runCurrent()
            advance(3_000)
            // The start request establishes the first occurrence even though the track ids are identical.
            f.engine.seekTo(4_000); runCurrent()
            assertTrue(api.calls.any { it.startsWith("seek") })
            advance(5_000)
            api.setPlaying(songs.map { it.id }, index, 0)
            advance(2_000)
            assertEquals(1L, f.engine.player.value.currentUid)
            api.calls.clear()
            repeat(2) {
                if (command == "seek") f.engine.seekTo(5_000) else f.engine.setRepeat(RepeatMode.ONE)
                runCurrent()
            }
            assertEquals(1L, f.engine.player.value.currentUid)
            assertFalse(api.calls.any { it.startsWith("seek") })
            assertEquals(RepeatMode.OFF, api.repeat)
            assertTrue(f.events.any { it is EngineEvent.Notice })
        }
    }

    @Test fun anExplicitlyStartedSecondCopyCanSeekAndRepeatOne() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("s", "s", "x"), startIndex = 1); runCurrent()
        advance(3_000)
        assertEquals(2L, f.engine.player.value.currentUid)
        f.engine.seekTo(4_000); runCurrent()
        f.engine.setRepeat(RepeatMode.ONE); runCurrent()
        assertTrue(api.calls.any { it.startsWith("seek") })
        assertEquals(RepeatMode.ONE, api.repeat)
        assertTrue(f.events.none { it is EngineEvent.Notice })
        f.engine.setRepeat(RepeatMode.OFF); runCurrent()
        assertEquals(RepeatMode.OFF, api.repeat)
    }

    @Test fun editedBoundaryHasOneStatusRetryDuringAnAmbiguousOutage() = runTest {
        val (f, api) = realSpotify()
        val songs = spotifySongs("s", "s", "x")
        f.engine.setQueue(songs, links = setOf(0)); runCurrent()
        advance(9_000)
        api.setPlaying(songs.map { it.id }, 0, 0)
        advance(3_000)
        f.engine.playNext(spotifySongs("y").single()); runCurrent()
        api.unreachable = true
        advance(140_000)
        api.calls.clear()
        advance(60_000)
        val retries = api.calls.count { it == "state" }
        assertTrue("expected one backoff owner still asking, got $retries requests", retries in 1..3)
        assertFalse("pause" in api.calls)
        api.unreachable = false
        val reads = api.calls.count { it == "state" }
        f.engine.seekTo(3_000); runCurrent()
        assertTrue(api.calls.count { it == "state" } > reads)
        assertFalse(api.calls.any { it.startsWith("seek") })
    }

    @Test fun aRewindNearTheEndIsNoProofOfTheNextCopy() = runTest {
        // Rewound, with the second copy still to come: it is not cut off when the first one ends.
        val (f, api) = realSpotify()
        val list = listOf("s", "s", "x").map(::spotifyId)
        f.engine.setQueue(spotifySongs("s", "s", "x"), links = setOf(0)); runCurrent()
        advance(9_000)
        api.setPlaying(list, 0, 0)
        advance(3_000)
        f.engine.playNext(spotifySongs("y").single()); runCurrent()
        api.calls.clear()
        advance(8_000)
        assertFalse("the device goes on to the real second copy", "pause" in api.calls)
        assertEquals(spotifyId("s"), api.currentTrack())
        advance(9_500)
        assertTrue("which is heard to its end", api.calls.filter { it == "pause" }.isEmpty() || api.currentTrack() != spotifyId("s"))
        advance(2_000)
        assertEquals(spotifyId("y"), f.current)

        // Neither copy can be proven, so none takes the place of another one.
        val (g, device) = realSpotify()
        g.engine.setQueue(spotifySongs("s", "s", "b", "s"), links = setOf(0)); runCurrent()
        advance(9_000)
        device.setPlaying(listOf("s", "s", "b", "s").map(::spotifyId), 0, 0)
        advance(3_000)
        val before = g.engine.queue.value
        assertFalse(g.engine.moveToCopy(4, ChangeOrigin.SYNC)); runCurrent()
        assertEquals(before, g.engine.queue.value)
        advance(3_000)
        assertFalse("pause" in device.calls)
        assertEquals(1, device.startCalls().size)
    }

    @Test fun aCopyIsOnlyTakenOverFromAPlayerThatConfirmsIt() = runTest {
        // Fake player: refused means nothing changed, also for the seek that sync would send next.
        val f = pair(listOf(song("s"), song("b"), song("s"), song("c")), links = emptySet())
        f.exo.refusesCopies = true
        val before = f.engine.queue.value
        assertFalse(f.engine.moveToCopy(3, ChangeOrigin.SYNC)); runCurrent()
        assertEquals(before, f.engine.queue.value)
        assertEquals(1L, f.engine.player.value.currentUid)
        assertFalse("no copy", f.engine.moveToCopy(2, ChangeOrigin.SYNC))
        assertFalse("no entry", f.engine.moveToCopy(99, ChangeOrigin.SYNC))
        f.exo.refusesCopies = false
        assertTrue(f.engine.moveToCopy(3, ChangeOrigin.SYNC))

        for (trouble in listOf("nothing", "no answer", "ahead")) {
            val (g, api) = realSpotify()
            val tracks = spotifySongs("s", "b", "s", "c")
            g.engine.setQueue(tracks, links = setOf(1)); runCurrent()
            advance(8_500)
            // The device is at b already, and nobody can say so when the other copy arrives.
            api.setPlaying(tracks.map { it.id }, 1, 0)
            when (trouble) { "nothing" -> api.available = false; "no answer" -> api.unanswered["state"] = 1 }
            assertFalse(trouble, g.engine.moveToCopy(3, ChangeOrigin.SYNC)); runCurrent()
            api.available = true
            advance(5_000)
            assertEquals("$trouble: b is no intruder", spotifyId("b"), g.current)
            assertEquals(spotifyId("b"), api.currentTrack())
            assertTrue(api.playbackState()!!.isPlaying)
            assertFalse("pause" in api.calls)
        }
    }

    @Test fun aPausedCopyIsTakenOverWithoutADevice() = runTest {
        for (gone in listOf(false, true)) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("s", "b", "s", "c")); runCurrent()
            advance(4_000)
            f.engine.pause(); runCurrent(); advance(6_000)
            if (gone) api.available = false
            assertTrue(f.engine.moveToCopy(3, ChangeOrigin.SYNC)); runCurrent()
            assertEquals(3L, f.engine.player.value.currentUid)
            assertFalse(f.engine.player.value.playRequested)
            f.engine.play(); runCurrent()
            api.available = true
            assertEquals(spotifyId("s") to 4_000L, api.currentTrack() to api.progressNow())
            advance(7_000)
            assertEquals(spotifyId("c"), f.current)
            assertEquals(spotifyId("c"), api.currentTrack())
        }
    }

    // ------------------------------------------------- from Spotify to another player

    @Test fun theNextPlayerWaitsUntilSpotifyIsSilent() = runTest {
        for (interrupted in listOf(null, "next", "pause", "queue")) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a") + song("b") + song("c")); runCurrent()
            advance(3_000)
            api.playForeign(spotifyId("picked"))
            api.failures["pause"] = 5
            advance(4_500)
            assertEquals("the queue goes on", "b", f.current)
            assertEquals("but not over the song that still sounds", 0, f.exo.loads)
            assertTrue(api.playbackState()!!.isPlaying)
            when (interrupted) {
                null -> {
                    advance(60_000)
                    assertFalse(api.playbackState()!!.isPlaying)
                    assertEquals(listOf("b"), f.exo.loadedFirst)
                    assertTrue(f.engine.player.value.playRequested)
                }
                // The user comes first: another player can then be the only one that works.
                "next" -> { f.engine.next(); runCurrent(); assertEquals(listOf("c"), f.exo.loadedFirst) }
                "pause" -> { f.engine.pause(); runCurrent(); assertFalse(f.engine.player.value.playRequested) }
                "queue" -> { f.engine.setQueue(listOf(song("z"))); runCurrent(); assertEquals(listOf("z"), f.exo.loadedFirst) }
            }
        }
    }

    /** Break "dj" announces d and e, linked, although b and c stand before them in the playlist. */
    private suspend fun TestScope.breakAfterShuffle(origin: ChangeOrigin, add: Int): Fixture {
        val tracks = listOf("a", "b", "c", "d", "e", "f").map { song(it) }
        val entries = tracks.mapIndexed { i, track -> QueueEntry(i + 1L, track, linkedToNext = i == 3) }
        val f = Fixture(this, QueueState(entries, listOf(0, 3, 4, 5, 2, 1), 0, shuffle = true, nextUid = 7))
        f.store.settings.value = PlayerSettings(shuffle = true); runCurrent()
        f.engine.play(); runCurrent()
        f.engine.setPendingBreak(PendingBreak(4, "dj", "file:///dj.wav")); runCurrent()
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Break("dj"))); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        repeat(add) { f.engine.playNext(song("x$it")) }
        f.engine.setShuffle(false, origin); runCurrent()
        return f
    }

    @Test fun shuffleOffDuringABreakSkipsNoSong() = runTest {
        for (origin in listOf(ChangeOrigin.USER, ChangeOrigin.SYNC)) for (add in 0..2) for (skip in listOf(false, true)) {
            val f = breakAfterShuffle(origin, add)
            val added = List(add) { "x$it" }
            val expected = listOf("d", "e") + added + listOf("b", "c", "f")
            assertEquals("$origin", expected, f.upcoming)
            assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
            assertEquals("links hold", setOf("d"), f.engine.queue.value.entries.filter { it.linkedToNext }.map { it.track.id }.toSet())
            // Other devices play the queue as it is sent; one that switched shuffle off itself has sent its own.
            val sent = f.engine.queue.value.entries.map { it.track.id }
            if (origin == ChangeOrigin.USER) assertEquals(listOf("a") + expected, sent) else assertEquals(listOf("a", "b", "c", "d", "e") + added + "f", sent)
            if (skip) { f.engine.next(); runCurrent() } else startItem(f, 4)
            assertEquals("d", f.current)
            assertEquals("b and c still come", expected.drop(1), f.upcoming)
            f.engine.playNext(song("late")); runCurrent()
            assertEquals(listOf("e") + added + listOf("late", "b", "c", "f"), f.upcoming)
        }
    }

    // ------------------------------------------------- connections

    /** The address of the server came by sync, but this device never signed in there. */
    @Test fun aPairOfAServerWithoutASignInPausesInsteadOfDisappearing() = runTest {
        for (tracks in listOf(listOf(remoteSong("p"), remoteSong("q")), listOf(remoteSong("p", SourceType.JELLYFIN), remoteSong("q", SourceType.JELLYFIN)),
            listOf(remoteSong("p"), remoteSong("q", SourceType.JELLYFIN)))) for (first in listOf(false, true)) {
            val f = Fixture(this); runCurrent()
            f.streams.available.clear() // while auth calls the provider connected
            f.engine.setQueue((if (first) emptyList() else listOf(song("a"))) + tracks + song("next"), links = setOf(if (first) 0 else 1)); runCurrent()
            if (!first) { assertEquals(listOf("a"), f.exo.songs); endRun(f.exo) }
            assertEquals("p", f.current)
            assertFalse(f.engine.player.value.playRequested)
            assertTrue(f.engine.player.value.disabledReason!!.startsWith("Playback disabled: "))
            assertEquals(if (first) 0 else 1, f.exo.loads)
            f.engine.play(); runCurrent()
            assertEquals("p" to false, f.current to f.engine.player.value.playRequested)
            f.streams.available += listOf(SourceType.PLEX, SourceType.JELLYFIN)
            f.streams.connectionChanges.value++; runCurrent()
            assertNull("signed in", f.engine.player.value.disabledReason)
            f.engine.play(); runCurrent()
            assertEquals(listOf("p", "q", "next"), f.exo.songs)
        }
        // One song of the pair can play: only the other one is left out, as for a provider that is not connected.
        val mixed = Fixture(this); runCurrent()
        mixed.streams.available -= SourceType.PLEX
        mixed.engine.setQueue(listOf(remoteSong("p"), song("own"), song("next")), links = setOf(0)); runCurrent()
        assertEquals(listOf("own", "next"), mixed.exo.songs)
        // Single songs are treated as before.
        val single = Fixture(this); runCurrent()
        single.streams.available.clear()
        single.engine.setQueue(listOf(song("j", SourceType.JELLYFIN), song("next"))); runCurrent()
        assertNull(single.engine.player.value.disabledReason)
        assertEquals(listOf("j", "next"), single.exo.songs)
    }

    @Test fun aNewTokenForgetsWhatTheOldOneSaid() = runTest {
        val f = Fixture(this); runCurrent()
        f.streams.gone += "a"
        val late = CompletableDeferred<Unit>().also { f.streams.answer = it }
        f.engine.setQueue(listOf(remoteSong("a"), remoteSong("b"))); runCurrent()
        f.streams.gone.clear(); f.streams.answer = null
        f.streams.connectionChanges.value++; runCurrent() // the profile stays the same
        late.complete(Unit); runCurrent()
        assertEquals("a", f.current)
        assertNull(f.engine.player.value.error)
        assertEquals("the new connection is asked again", 2, f.streams.requests.size)
    }

    @Test fun newDetailsOfTheSameSongsReloadNothing() = runTest {
        val f = pair(listOf(song("a"), song("b"), song("a")), links = setOf(0))
        val uids = f.engine.queue.value.entries.map { it.uid }
        f.changes.clear()
        val tracks = f.engine.queue.value.entries.mapIndexed { i, it -> it.track.copy(title = "New $i", imageUrl = "http://art/$i") }
        f.engine.updateTracks(tracks, ChangeOrigin.SYNC); runCurrent()
        assertEquals(tracks, f.engine.queue.value.entries.map { it.track })
        assertEquals(uids, f.engine.queue.value.entries.map { it.uid })
        assertEquals(setOf(0), f.engine.queue.value.links)
        assertEquals(1 to 0, f.exo.loads to f.exo.stops)
        assertTrue(f.changes.isNotEmpty() && f.changes.all { it.origin == ChangeOrigin.SYNC })
        f.changes.clear()
        f.engine.updateTracks(tracks, ChangeOrigin.SYNC)
        f.engine.updateTracks(tracks.reversed().map { it.copy(id = "z") }, ChangeOrigin.SYNC); runCurrent()
        assertTrue("nothing new, or another queue", f.changes.isEmpty())
        val (g, api) = realSpotify()
        g.engine.setQueue(spotifySongs("a", "b")); runCurrent(); advance(3_000)
        g.engine.updateTracks(g.engine.queue.value.entries.map { it.track.copy(title = "New") }, ChangeOrigin.SYNC); runCurrent()
        advance(8_000)
        assertEquals(1, api.startCalls().size)
        assertEquals(spotifyId("b"), g.current)
    }

    @Test fun shuffleDuringABreakKeepsWhatWasAnnouncedAndAddedNext() = runTest {
        repeat(20) {
            val f = duringBreak(listOf("a", "b", "c", "d", "e", "f").map { song(it) }, links = setOf(1))
            f.engine.playNext(song("p")); f.engine.playNext(song("q")); runCurrent()
            f.engine.setShuffle(true); runCurrent()
            assertEquals(listOf("a", "b", "p", "q"), f.upcoming.take(4))
            assertEquals(listOf("c", "d", "e", "f"), f.upcoming.drop(4).sorted())
            f.store.update { it.copy(spreadArtistsInShuffle = true) }; runCurrent()
            assertEquals(listOf("a", "b", "p", "q"), f.upcoming.take(4))
            assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
            f.engine.setShuffle(false); runCurrent()
            assertEquals(listOf("a", "b", "p", "q", "c", "d", "e", "f"), f.upcoming)
            startItem(f, 2)
            assertEquals("a", f.current)
        }
    }

    /** x, then a break before [tracks]; the break is playing and x is still current. */
    private suspend fun TestScope.duringBreak(tracks: List<Track>, links: Set<Int> = emptySet(), target: Long = 2): Fixture {
        val f = pair(listOf(song("x")) + tracks, links = links)
        f.engine.setPendingBreak(PendingBreak(target, "dj", "file:///dj.wav")); runCurrent()
        f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Break("dj"))); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        return f
    }
    private val Fixture.upcoming get() = engine.queue.value.upcoming().map { it.track.id }

    @Test fun songAddedDuringABreakPlaysAfterTheAnnouncedSong() = runTest {
        for (skip in listOf(false, true)) {
            val f = duringBreak(listOf(song("a"), song("c")))
            f.engine.playNext(song("p")); runCurrent()
            assertEquals("Up Next shows it at once", listOf("a", "p", "c"), f.upcoming)
            assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
            if (skip) { f.engine.next(); runCurrent() } else startItem(f, 2)
            assertEquals("a", f.current)
            assertEquals(listOf("p", "c"), f.upcoming)
            startItem(f, 4)
            assertEquals("p", f.current)
        }
    }
    @Test fun songsAddedDuringABreakFollowTheAnnouncedPairInOrder() = runTest {
        for (skip in listOf(false, true)) {
            val f = duringBreak(listOf(song("a"), song("b"), song("c")), links = setOf(1))
            f.engine.playNext(song("p")); f.engine.playNext(song("q")); runCurrent()
            assertEquals(listOf("a", "b", "p", "q", "c"), f.upcoming)
            assertEquals(listOf("x", "a", "b", "p", "q", "c"), f.engine.queue.value.entries.map { it.track.id })
            if (skip) { f.engine.next(); runCurrent() } else startItem(f, 2)
            assertEquals("a", f.current)
            f.engine.playNext(song("r")); runCurrent()
            assertEquals("the stack goes on after the break", listOf("b", "p", "q", "r", "c"), f.upcoming)
        }
    }
    @Test fun songAddedDuringABreakBeforeAnUnplayableSongFollowsAtOnce() = runTest {
        val f = duringBreak(listOf(song("a"), song("c")))
        f.engine.playNext(song("p")); runCurrent()
        endRun(f.exo)
        assertEquals("a", f.current)
        fail(f.exo, 2)
        assertEquals("p", f.current)
    }
    @Test fun songsAddedBeforeABreakKeepTheirPlace() = runTest {
        val f = pair(listOf(song("x"), song("a"), song("c")), links = emptySet())
        f.engine.playNext(song("early")); runCurrent()
        f.engine.setPendingBreak(PendingBreak(4, "dj", "file:///dj.wav")); runCurrent()
        f.engine.next(); runCurrent()
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        f.engine.playNext(song("p")); f.engine.playNext(song("q")); runCurrent()
        assertEquals(listOf("early", "p", "q", "a", "c"), f.upcoming)
        // Back at x, songs still go behind the one added there.
        f.engine.previous(); runCurrent()
        assertEquals("x", f.current)
        f.engine.playNext(song("r")); runCurrent()
        assertEquals(listOf("early", "r", "p", "q", "a", "c"), f.upcoming)
    }
    @Test fun songAddedAsABreakStartsPlaysInsteadOfTheBreak() = runTest {
        for (links in listOf(emptySet(), setOf(1))) {
            val f = pair(listOf(song("x"), song("a"), song("b")), links = links)
            f.engine.setPendingBreak(PendingBreak(2, "dj", "file:///dj.wav")); runCurrent()
            f.engine.playNext(song("p")); runCurrent()
            // The player had already moved on to the break.
            f.exo.events.emit(BackendEvent.ItemStarted(f.exo.id, ItemKey.Break("dj"))); runCurrent()
            assertEquals("p", f.current)
            assertNull(f.engine.player.value.activeBreak)
            assertTrue(f.events.contains(EngineEvent.BreakDropped("dj")))
            assertFalse(f.events.contains(EngineEvent.BreakStarted("dj")))
            assertTrue(f.engine.player.value.playRequested)
            assertEquals(listOf("a", "b"), f.upcoming)
        }
    }

    // ------------------------------------------------- a Spotify song that is in the queue more than once

    private fun Fixture.uid() = engine.player.value.currentUid
    private fun Fixture.finished() = engine.player.value.let { !it.playRequested && it.status == PlaybackStateType.PAUSED && it.error == null }

    @Test fun aSongThatComesAgainLaterIsShownAndCanSeek() = runTest {
        for (links in listOf(emptySet(), setOf(1))) for (crossfade in listOf(0L, 3_000L)) for (length in listOf(10_000L, 200_000L)) {
            val (f, api) = realSpotify()
            val name = "$links, crossfade $crossfade, $length"
            api.defaultDurationMs = length; api.crossfadeMs = crossfade
            f.engine.setQueue(spotifySongs("a", "b", "a", "c").map { it.copy(durationMs = length) }, links = links); runCurrent()
            val step = length - crossfade
            advance(step + 3_000)
            assertEquals(name, 2L, f.uid())
            advance(step)
            assertEquals(name, 3L, f.uid())
            f.engine.seekTo(1_000); runCurrent()
            assertEquals(name, 1, api.calls.count { it == "seek:1000" })
            advance(2_000)
            f.engine.seekTo(2_000); runCurrent()
            assertEquals(name, 1, api.calls.count { it == "seek:2000" })
            assertEquals(name, 3L, f.uid())
            advance(step)
            assertEquals(name, 4L, f.uid())
            assertEquals(name, spotifyId("c"), api.currentTrack())
            assertEquals(name, 1, api.startCalls().size)
            assertFalse(name, f.events.any { it is EngineEvent.Notice })
            f.engine.pause(); runCurrent()
        }
    }

    @Test fun repeatOneLoopsTheSecondCopyOfASongThatComesAgain() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("a", "b", "a", "c")); runCurrent()
        advance(23_000)
        f.engine.setRepeat(RepeatMode.ONE); runCurrent()
        assertEquals(RepeatMode.ONE, api.repeat)
        advance(25_000)
        assertEquals(3L, f.uid())
        f.engine.setRepeat(RepeatMode.OFF); runCurrent()
        advance(10_000)
        assertEquals(4L, f.uid())
        assertEquals(1, api.startCalls().size)
    }

    @Test fun anotherPlayerFollowsASongThatComesAgain() = runTest {
        for (source in listOf(SourceType.PLEX, SourceType.JELLYFIN)) for (links in listOf(emptySet(), setOf(1), setOf(2))) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a", "b", "a") + song("next", source), links = links); runCurrent()
            advance(29_900)
            assertEquals("$source $links", 3L, f.uid())
            assertEquals(0, f.exo.loads)
            advance(1_500)
            assertEquals("$source $links", 4L, f.uid())
            assertEquals(1, f.exo.loads)
            assertTrue(f.engine.player.value.playRequested)
            assertFalse(api.playbackState()!!.isPlaying)
            assertEquals(1, api.startCalls().size)
        }
    }

    @Test fun repeatAllStartsAQueueWithARepeatedSongAgainAndAgain() = runTest {
        for (links in listOf(emptySet(), setOf(1))) {
            val (f, api) = realSpotify()
            f.engine.setRepeat(RepeatMode.ALL)
            f.engine.setQueue(spotifySongs("a", "b", "a"), links = links); runCurrent()
            val uids = mutableListOf<Long>()
            repeat(125) { advance(1_000); f.uid()?.let { if (uids.lastOrNull() != it) uids += it } }
            assertEquals("$links", listOf(1L, 2L, 3L, 1L, 2L, 3L, 1L, 2L, 3L, 1L, 2L, 3L, 1L), uids)
            assertEquals(5, api.startCalls().size)
            assertTrue(f.engine.player.value.playRequested)
        }
    }

    /** Whatever the device does after the list, the queue is over once. */
    @Test fun aQueueWhoseFirstSongIsAlsoItsLastFinishes() = runTest {
        for (names in listOf(listOf("a", "b", "a"), listOf("a", "b", "c", "a"), listOf("a", "a", "b", "a"))) for (end in listOf("stops", "autoplay", "nothing")) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs(*names.toTypedArray())); runCurrent()
            if (end == "autoplay") api.autoplay = spotifyId("foreign")
            advance(names.size * 10_000L - 500)
            val name = "$names $end"
            assertEquals(name, names.size.toLong(), f.uid())
            if (end == "nothing") api.available = false
            advance(2_000)
            assertTrue(name, f.finished())
            api.available = true
            assertFalse(name, api.playbackState()!!.isPlaying)
            advance(40_000)
            assertTrue(name, f.finished())
            assertEquals(name, 1, api.startCalls().size)
            assertFalse(name, api.playbackState()!!.isPlaying)
        }
    }

    @Test fun aBreakAfterASongThatComesAgainStartsAtItsEnd() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("a", "b", "a", "c")); runCurrent()
        advance(22_000)
        f.engine.setPendingBreak(PendingBreak(4, "dj", "file:///dj.wav")); runCurrent()
        advance(7_600)
        assertNull(f.engine.player.value.activeBreak)
        advance(400)
        assertEquals("dj", f.engine.player.value.activeBreak?.breakId)
        assertEquals("nothing of the next song", spotifyId("a"), api.currentTrack())
        assertFalse(api.playbackState()!!.isPlaying)
        assertEquals(1, f.exo.loads)
    }

    /** Which copy plays stays unknown, but a device that stopped after the list has played them all. */
    @Test fun playbackGoesOnAfterEqualSongsAtTheEndOfTheList() = runTest {
        for (names in listOf(listOf("s", "s"), listOf("s", "s", "s"), listOf("b", "s", "s"), listOf("s", "b", "s", "s"))) for (links in listOf(emptySet(), setOf(0))) {
            val name = "$names $links"
            val songs = spotifySongs(*names.toTypedArray())
            val (f, api) = realSpotify()
            f.engine.setQueue(songs + song("next", SourceType.PLEX), links = links); runCurrent()
            advance(names.size * 10_000L - 200)
            assertEquals(name, 0, f.exo.loads)
            assertEquals("the first copy stays shown", names.size - names.takeLastWhile { it == "s" }.size + 1L, f.uid())
            advance(2_500)
            assertEquals(name, songs.size + 1L, f.uid())
            assertEquals(name, 1, f.exo.loads)
            assertTrue(name, f.engine.player.value.playRequested)
            assertEquals(name, 1, api.startCalls().size)

            val (g, device) = realSpotify()
            g.engine.setRepeat(RepeatMode.ALL)
            g.engine.setQueue(songs, links = links); runCurrent()
            repeat(3) { round ->
                advance(names.size * 10_000L + 1_500)
                assertEquals("$name round $round", round + 2, device.startCalls().size)
                assertEquals("$name round $round", 1L, g.uid())
                assertTrue(name, g.engine.player.value.playRequested)
                advance(500)
            }
        }
    }

    /** The end of one copy is not the end of them all, and a pause is no end. */
    @Test fun aPauseInTheSecondOfTwoEqualSongsStaysAPause() = runTest {
        for (at in listOf(9_500L, 10_300L, 11_500L, 13_000L, 19_500L)) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("s", "s") + song("next", SourceType.PLEX)); runCurrent()
            advance(at)
            api.externalPause()
            advance(30_000)
            assertEquals("paused at $at", 0, f.exo.loads)
            assertEquals("paused at $at", 1L, f.uid())
            assertFalse("paused at $at", f.engine.player.value.playRequested)
            api.resume()
            advance(20_000 - at + 6_000)
            assertEquals("resumed at $at", 3L, f.uid())
            assertEquals("resumed at $at", 1, f.exo.loads)
            assertEquals(1, api.startCalls().size)
        }
    }

    @Test fun aPairWhoseSecondSongWasPlayedBeforeStaysTogether() = runTest {
        for (at in listOf(3_000L, 13_000L, 19_900L, 23_000L)) {
            val (f, api) = realSpotify()
            f.engine.setQueue(spotifySongs("a", "b", "a", "c"), links = setOf(1)); runCurrent()
            advance(at)
            f.engine.playNext(spotifySongs("x").single()); runCurrent()
            val heard = mutableListOf<String?>()
            repeat(60) { advance(1_000); if (api.playbackState()!!.isPlaying && heard.lastOrNull() != api.currentTrack()) heard += api.currentTrack() }
            val order = when { at < 10_000 -> listOf("a", "x", "b", "a", "c"); at < 19_000 -> listOf("b", "a", "x", "c"); else -> listOf("a", "x", "c") }
            assertEquals("added at $at", order.map(::spotifyId), heard)
            assertTrue(f.finished())
        }
    }

    @Test fun equalSongsAtTheEndFinishWhateverTheDeviceDoesNext() = runTest {
        for (end in listOf("autoplay", "nothing")) for (next in listOf(true, false)) {
            val (f, api) = realSpotify()
            val name = "$end, next $next"
            f.engine.setQueue(spotifySongs("s", "s") + if (next) listOf(song("next", SourceType.PLEX)) else emptyList()); runCurrent()
            if (end == "autoplay") api.autoplay = spotifyId("foreign")
            advance(19_500)
            if (end == "nothing") api.available = false
            advance(2_000)
            assertEquals(name, if (next) 3L else 1L, f.uid())
            assertEquals(name, next, f.engine.player.value.playRequested)
            advance(30_000)
            assertEquals(name, 1, api.startCalls().size)
            api.available = true
            assertFalse(name, api.playbackState()!!.isPlaying)
        }
    }

    @Test fun repeatOneChosenInTheLastOfEqualSongsRepeatsTheSong() = runTest {
        val (f, api) = realSpotify()
        f.engine.setQueue(spotifySongs("s", "s") + song("next", SourceType.PLEX)); runCurrent()
        advance(13_000)
        f.engine.setRepeat(RepeatMode.ONE); runCurrent()
        assertEquals("not sent to a guessed copy", RepeatMode.OFF, api.repeat)
        advance(25_000)
        assertEquals(1L, f.uid())
        assertEquals(RepeatMode.ONE, api.repeat)
        assertTrue(api.playbackState()!!.isPlaying)
        assertEquals(0, f.exo.loads)
    }
}
