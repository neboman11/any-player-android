package com.anyplayer.android.playback.spotify

import android.os.SystemClock
import com.anyplayer.android.core.model.BackendKind
import com.anyplayer.android.core.model.PlanItem
import com.anyplayer.android.core.model.RepeatMode
import com.anyplayer.android.core.model.Run
import com.anyplayer.android.core.model.normalizeSpotifyTrackId
import com.anyplayer.android.playback.backend.BackendEvent
import com.anyplayer.android.playback.backend.BackendPreparer
import com.anyplayer.android.playback.backend.ItemKey
import com.anyplayer.android.playback.backend.PlaybackBackend
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Plays a SPOTIFY [Run] on a Spotify Connect device through the Web API (design §6.2, §12.3).
 *
 * The run's tracks are sent as one `uris` list so the device advances natively; a poller (only
 * while a run is held) maps the polled track back to run items. All state lives on one
 * single-threaded [scope]; commands, polls and timers are serialized by [commandMutex] and run in
 * [scope], so a caller's cancellation never aborts a request half-way.
 */
@Singleton
class SpotifyBackend internal constructor(
    private val api: SpotifyPlayerApi,
    private val devices: SpotifyDeviceResolver,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
) : PlaybackBackend, BackendPreparer {

    @Inject
    constructor(api: SpotifyPlayerApi, devices: SpotifyDeviceResolver) : this(
        api,
        devices,
        CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)),
        SystemClock::elapsedRealtime,
    )

    override val kind: BackendKind = BackendKind.SPOTIFY

    private val _events = MutableSharedFlow<BackendEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: Flow<BackendEvent> = _events.asSharedFlow()

    private class Item(val uid: Long, val trackId: String, val durationMs: Long, val linkedToNext: Boolean)

    private data class Anchor(val positionMs: Long, val atMs: Long, val playing: Boolean, val durationMs: Long)

    private val commandMutex = Mutex()

    // Run state: confined to [scope], mutated under [commandMutex].
    private var loadId = 0L
    private var holding = false
    /** False while a paused load/seek waits for the first play (no network until then). */
    private var started = false
    private var ended = false
    /** What the Spotify device has loaded, in `uris` order. */
    private var items: List<Item> = emptyList()
    private var currentIndex = -1
    /** The last proven occurrence. A rewind can be the next copy, but it cannot move the highlight. */
    private var provenIndex = -1
    private val copyProven get() = provenIndex == currentIndex
    /** Unless [copyProven]: the furthest equal copy the device can have come to since the last proven one. */
    private var furthestIndex = -1
    /** Which copy plays is unknown, but it can be the last song of the list, and nothing but copies of it was left. */
    private val onLastCopy get() = !copyProven && furthestIndex == stopIndex && stopIndex == items.lastIndex
    /** While an edited boundary is uncertain and Spotify is unreachable, the end timer owns status retries. */
    private var boundaryStatusWaitMs = 0L
    private var passedBoundaryUid: Long? = null
    /** Last item allowed to play; the end-of-item pause fires after it. */
    private var stopIndex = -1
    private var pendingPositionMs = 0L
    private var intendedPlaying = false
    private var reportedPlaying = false
    private var reportedBuffering = false
    private var playingSeen = false
    private var lastPlayingRemainingMs = Long.MAX_VALUE
    private var stoppedAtEndPolls = 0
    /** The song to loop, as requested; others play once. */
    private var repeatUid: Long? = null
    private val repeatOne get() = repeatUid != null && items.getOrNull(currentIndex)?.uid == repeatUid
    /** What the device has last confirmed about [repeatOne]. */
    private var sentRepeatOne: Boolean? = null
    /** The device loops the current song. Until it has confirmed that, the song ends like any other. */
    private val looping get() = repeatOne && sentRepeatOne == true
    /** [repeatOne] could not be sent yet, as nothing told which song the device plays, or the request got no answer. */
    private var repeatWaits = false

    /** A requested position for the song [uid], until the device is known to play that song and has accepted it. */
    private class Seek(val uid: Long, val positionMs: Long)
    private var pendingSeek: Seek? = null
    private var shuffleChecked = false
    private var startedAtMs = 0L
    private var startPositionMs = 0L

    private var settleUntilMs = 0L
    private var settleIndex = -1
    private var settlePositionMs = 0L
    private var settleStartedAtMs = 0L

    private var unknownId: String? = null
    private var unknownStreak = 0
    private var nullStreak = 0
    private var manualPauseUntilMs = 0L

    private var stallIndex = -1
    private var stallProgressMs = 0L
    private var stallSinceMs = 0L

    private var recoveryAttempts = 0
    private var lastRecoveryAtMs: Long? = null
    private var recoveryExhausted = false
    private var recoveryFailed = false

    private var desiredVolume: Int? = null
    private var sentVolume: Int? = null

    @Volatile private var anchor = Anchor(0L, 0L, playing = false, durationMs = 0L)

    private var pollerJob: Job? = null
    private val pollWake = Channel<Unit>(Channel.CONFLATED)
    private var endTimerJob: Job? = null
    /** Some songs of the run are linked: what Spotify plays by itself must follow the run exactly. */
    private var pairedRun = false
    private var reloadJob: Job? = null
    /** An edit changed the next song, and the device does not have the new list yet. */
    private var reloadPending = false
    /** The run ended because the user plays something else on the device; it must not sound over another player. */
    private var foreignPlaying = false
    /** Stopped here, but the device has not confirmed that it is silent. */
    private var sounding = false
    private var reloadGeneration = 0L
    /** When an edit made the song after the current one one that must not follow. */
    private var nextForbiddenAtMs: Long? = null
    /**
     * The run is over, but the device was not silenced yet. That is tried again, less and less often, until it worked or
     * a command starts something else, whatever fails meanwhile.
     */
    private var handOverDue = false
    private var handOverWaitMs = 0L
    private var handOverJob: Job? = null
    /** A pause of [handOverDue] got no answer, so the device may have followed it. */
    private var pauseUnanswered = false
    /** Commands that wait for [commandMutex]. They come before what a check was about to do. */
    private var waitingCommands = 0
    private var volumeJob: Job? = null
    /** Device of the last successful start; settings target it (Spotify 404s untargeted calls until it's active). */
    private var playingDeviceId: String? = null

    // ---------------------------------------------------------------- commands

    override suspend fun load(loadId: Long, run: Run, startIndex: Int, positionMs: Long, playWhenReady: Boolean) = command {
        val wasAudible = audible()
        resetRun()
        sounding = wasAudible
        this.loadId = loadId
        holding = true
        items = run.songs()
        pairedRun = run.hasLinks()
        stopIndex = items.lastIndex
        shuffleChecked = false
        if (items.isEmpty()) {
            holding = false
            emit(BackendEvent.Error(loadId, null, "Spotify queue is empty"))
            return@command
        }
        val start = run.items.take(startIndex.coerceIn(0, run.items.size)).count { it is PlanItem.Song }
            .coerceAtMost(items.lastIndex)
        currentIndex = start
        provenIndex = start
        intendedPlaying = playWhenReady
        emit(BackendEvent.ItemStarted(loadId, key(start)))

        if (!playWhenReady) {
            // Restore / paused load: no network until the first play (design §6.1).
            pendingPositionMs = positionMs
            setAnchor(positionMs, playing = false)
            emitPosition()
            if (wasAudible) sounding = !pauseQuietly()
            return@command
        }

        try {
            val snapshot = pollState()
            shuffleChecked = true
            if (!pairedRun && snapshot != null && snapshot.isPlaying && matches(snapshot, items[start]) &&
                items.count { matches(snapshot, it) } == 1 && abs(snapshot.progressMs - positionMs) <= ADOPT_TOLERANCE_MS
            ) {
                adopt(snapshot)
                return@command
            }
            if (snapshot?.shuffle == true) forceShuffleOff()
            startAt(start, positionMs)
        } catch (e: SpotifyCommandException) {
            fail(e, "Spotify failed to start playback")
            return@command
        }
        afterStart()
    }

    override suspend fun updateUpcoming(loadId: Long, run: Run, currentKey: ItemKey) = command {
        if (loadId != this.loadId || !holding || ended) return@command
        val uid = (currentKey as? ItemKey.Song)?.uid ?: return@command
        val songs = run.songs()
        val runCurrent = songs.indexOfFirst { it.uid == uid }
        if (runCurrent < 0) return@command
        pairedRun = pairedRun || run.hasLinks()

        if (!started) {
            // Nothing is on the device yet: the next start simply uses the new list.
            items = songs
            stopIndex = items.lastIndex
            currentIndex = runCurrent
            provenIndex = runCurrent
            return@command
        }

        val previousStop = stopIndex
        val current = if (items.getOrNull(currentIndex)?.uid == uid) currentIndex else items.indexOfFirst { it.uid == uid }
        if (current < 0) return@command
        val newTail = songs.subList(runCurrent + 1, songs.size)
        val loadedTail = items.subList(current + 1, items.size)
        var common = 0
        while (common < loadedTail.size && common < newTail.size && loadedTail[common].uid == newTail[common].uid) common++

        when {
            // The loaded window is still the run's prefix; edits beyond it need nothing.
            common == loadedTail.size -> {
                cancelReload()
                stopIndex = items.lastIndex
            }
            // The next item within the loaded window changed (play next, shuffle): reload.
            // Not at the end of a block: that would restart its last song, so the run ends there.
            common == 0 && newTail.isNotEmpty() && run.blockEndUid != uid -> {
                stopIndex = current
                scheduleReload(songs, uid)
            }
            // The run ends earlier (break / EXO item next) or diverges later: stop before the
            // divergence; a later updateUpcoming reloads once the divergence becomes "next".
            else -> {
                cancelReload()
                stopIndex = current + common
            }
        }
        if (stopIndex > current) nextForbiddenAtMs = null
        else if (previousStop > current && current < items.lastIndex) nextForbiddenAtMs = clock()
        armEndTimer()
    }

    override suspend fun moveToCopy(loadId: Long, run: Run, from: ItemKey, key: ItemKey): Boolean = command {
        if (loadId != this.loadId || !holding || ended || handOverDue) return@command false
        val old = (from as? ItemKey.Song)?.uid
        val uid = (key as? ItemKey.Song)?.uid ?: return@command false
        val songs = run.songs().let { songs -> songs.subList(songs.indexOfFirst { it.uid == uid }.coerceAtLeast(0), songs.size) }
        if (songs.firstOrNull()?.uid != uid || items.getOrNull(currentIndex)?.trackId != songs[0].trackId) return@command false
        if (items[currentIndex].uid != old) return@command false
        if (started) {
            // The device can be further than the last report says, and only a report of this very song proves that it is not.
            val report = readState()
            val snapshot = report.snapshot
            val atCurrent = snapshot != null && playsCurrent(snapshot)
            if (report.failed || !(atCurrent && copyProven) && (intendedPlaying || snapshot?.isPlaying == true)) {
                if (snapshot != null && !atCurrent) follow(report)
                return@command false
            }
            if (!atCurrent || !copyProven) {
                // Paused, and nobody knows at which copy: the next start simply uses the new list.
                started = false
                cancelEndTimer()
                pendingPositionMs = pendingSeek?.positionMs ?: positionMs()
                pendingSeek = null
            }
        }
        cancelReload()
        pairedRun = pairedRun || run.hasLinks()
        if (!started) {
            items = songs
            currentIndex = 0
            provenIndex = 0
            stopIndex = items.lastIndex
            return@command true
        }
        // The device keeps its list: what it plays as the new run wants it takes over the new keys, and the
        // rest is kept out like any other song that must not follow.
        var same = 1
        while (same < songs.size && items.getOrNull(currentIndex + same)?.trackId == songs[same].trackId) same++
        val end = currentIndex + same
        items = items.subList(0, currentIndex) + songs.subList(0, same) + items.subList(end, items.size)
        if (repeatUid == old) repeatUid = uid
        pendingSeek = pendingSeek?.let { Seek(uid, it.positionMs) }
        nextForbiddenAtMs = null
        stopIndex = end - 1
        armEndTimer()
        true
    }

    override suspend fun seekToItem(key: ItemKey, positionMs: Long) = command {
        if (!holding) return@command
        val uid = (key as? ItemKey.Song)?.uid
        val index = items.indexOfFirst { it.uid == uid }
        if (index < 0) {
            emit(BackendEvent.Error(loadId, key, SpotifyMessages.commandFailed("startQueue")))
            return@command
        }
        cancelReload()
        endHandOver()
        pendingSeek = null
        ended = false
        stopIndex = maxOf(stopIndex, index)
        currentIndex = index
        provenIndex = index
        emit(BackendEvent.ItemStarted(loadId, key(index)))
        if (!started || !intendedPlaying) {
            started = false
            cancelEndTimer()
            pendingPositionMs = positionMs
            setAnchor(positionMs, playing = false)
            emitPosition()
            return@command
        }
        try {
            startAt(index, positionMs)
        } catch (e: SpotifyCommandException) {
            fail(e, "Spotify failed to start playback")
            return@command
        }
        afterStart()
    }

    override suspend fun play() = command {
        if (!holding || ended) return@command
        resetRecovery()
        if (!started) {
            try {
                startAt(currentIndex, pendingPositionMs)
            } catch (e: SpotifyCommandException) {
                fail(e, "Spotify failed to resume playback")
                return@command
            }
            afterStart()
            return@command
        }
        if (handOverDue) return@command scheduleHandOver(0)
        // A position the device has not got yet: starting the song there also makes sure that it is this song.
        val seek = pendingSeek
        val resumed = seek == null && try {
            api.resume()
            true
        } catch (_: SpotifyCommandException) {
            false
        }
        if (!resumed) {
            try {
                startAt(currentIndex, seek?.positionMs ?: positionMs())
            } catch (e: SpotifyCommandException) {
                fail(e, "Spotify failed to resume playback")
                return@command
            }
            afterStart()
            return@command
        }
        manualPauseUntilMs = 0L
        intendedPlaying = true
        setAnchor(positionMs(), playing = true)
        reportPlaying(isPlaying = true, buffering = false, byPlayer = false)
        emitPosition()
        ensurePoller()
        if (boundaryStatusWaitMs != 0L) retryBoundaryStatus(immediate = true) else wakePoller()
        armEndTimer()
    }

    override suspend fun pause() = command {
        if (!holding) return@command
        cancelEndTimer()
        handOverJob?.cancel()
        if (!started || ended) {
            intendedPlaying = false
            setAnchor(positionMs(), playing = false)
            reportPlaying(isPlaying = false, buffering = false, byPlayer = false)
            return@command
        }
        manualPauseUntilMs = clock() + MANUAL_PAUSE_GRACE_MS
        try {
            api.pause()
        } catch (e: SpotifyCommandException) {
            // Spotify rejects pausing playback that is already paused (403 "Restriction violated"),
            // e.g. after the user paused in the Spotify app; only a still-playing device is a failure.
            // A 204 (no active playback) counts as "not playing" too.
            if (e.httpStatus == null || pollState()?.isPlaying == true) {
                manualPauseUntilMs = 0L
                fail(e, "Spotify failed to pause")
                if (handOverDue) scheduleHandOver(handOverWaitMs)
                else if (boundaryStatusWaitMs != 0L) retryBoundaryStatus(immediate = true)
                else armEndTimer()
                return@command
            }
        }
        manualPauseUntilMs = clock() + MANUAL_PAUSE_GRACE_MS
        intendedPlaying = false
        resetStall()
        setAnchor(positionMs(), playing = false)
        reportPlaying(isPlaying = false, buffering = false, byPlayer = false)
        emitPosition()
        boundaryStatusWaitMs = 0L
        wakePoller()
        // The song was over already, and now the device is silent too.
        if (handOverDue) endRun()
    }

    override suspend fun seekTo(key: ItemKey, ms: Long) = command {
        if (!holding || ended || items.getOrNull(currentIndex)?.uid != (key as? ItemKey.Song)?.uid) return@command
        val target = ms.coerceAtLeast(0L)
        if (!started) {
            pendingPositionMs = target
            setAnchor(target, playing = false)
            emitPosition()
            return@command
        }
        pendingSeek = Seek(items[currentIndex].uid, target)
        if (!handOverDue || !copyProven) return@command sendRequests()
        handOverWaitMs = BOUNDARY_RETRY_DELAY_MS
        startAgain()
    }

    /** The user goes back into a song that was over: that replaces the hand-over, also when it takes several tries. */
    private suspend fun startAgain() {
        try {
            startAt(currentIndex, pendingSeek?.positionMs ?: 0L)
        } catch (e: SpotifyCommandException) {
            if (e.httpStatus != null) {
                pendingSeek = null
                fail(e, "Spotify failed to start playback")
            }
            return scheduleHandOver(nextHandOverWait())
        }
        afterStart()
    }

    /**
     * Spotify applies a seek or Repeat One to whatever it plays by then. So the device is asked first: if it has gone on to
     * another song, that one is followed and the request dropped; if nobody knows, the request waits for the next report.
     * Between the answer and the request the device can still go on; Spotify has no request that names the song.
     */
    private suspend fun sendRequests() {
        val report = readState()
        when {
            report.failed && needsBoundaryStatusRetry() -> retryBoundaryStatus()
            report.snapshot?.let(::playsCurrent) == false || boundaryStatusWaitMs != 0L -> follow(report)
            else -> applyRequests(report)
        }
        if (pendingSeek != null || repeatWaits) {
            if (!copyProven && (pendingSeek != null || repeatOne)) {
                emit(BackendEvent.Notice(loadId, "Spotify can't tell which copy of this song is playing."))
            }
            if (boundaryStatusWaitMs == 0L) wakePoller()
        }
    }

    /** Sends what waits, if [report] shows the song it is for. */
    private suspend fun applyRequests(report: Report) {
        val runs = holding && started && !ended
        // A seek into a song that is over is dropped; when the run ends, the engine starts the song at that position.
        if (!runs || pendingSeek?.uid != items.getOrNull(currentIndex)?.uid) pendingSeek = null
        if (!runs) repeatWaits = false
        if (pendingSeek == null && !repeatWaits) return
        if (report.snapshot?.let(::playsCurrent) != true) return
        pendingSeek?.let { seek ->
            pendingSeek = null
            try {
                api.seek(seek.positionMs)
                seekAccepted(seek.positionMs)
            } catch (e: SpotifyCommandException) {
                // Without an answer it is tried again; Spotify's own refusal is final.
                if (e.httpStatus == null) pendingSeek = seek else fail(e, "Spotify command failed")
            }
        }
        if (repeatWaits) sendRepeat(quietly = false)
    }

    private fun seekAccepted(target: Long) {
        endHandOver()
        beginSettle(currentIndex, target)
        resetStall()
        stoppedAtEndPolls = 0
        setAnchor(target, playing = anchor.playing)
        emitPosition()
        armEndTimer()
    }

    /** Whether [snapshot] shows the current song, as far as it can tell. */
    private fun playsCurrent(snapshot: SpotifyPlaybackSnapshot): Boolean =
        copyProven && matches(snapshot, items[currentIndex]) &&
            if (clock() < settleUntilMs) settleProgressMatches(snapshot, clock()) else !ambiguousOccurrence(snapshot, locate(snapshot))

    override suspend fun setVolume(effectivePercent: Int) {
        val volume = effectivePercent.coerceIn(0, 100)
        scope.launch {
            desiredVolume = volume
            volumeJob?.cancel()
            volumeJob = scope.launch {
                delay(VOLUME_DEBOUNCE_MS)
                commandMutex.withLock {
                    volumeJob = null
                    if (holding && started && !ended) applyVolume()
                }
            }
        }
    }

    override suspend fun setRepeatOne(key: ItemKey?) = command {
        repeatUid = (key as? ItemKey.Song)?.uid
        repeatWaits = false
        if (holding && started && !ended) {
            // Switching it off cannot make a wrong song loop.
            if (repeatOne) { repeatWaits = true; sendRequests() } else sendRepeat(quietly = false)
        }
        armEndTimer()
    }

    override suspend fun stop(): Boolean = command {
        val audible = audible()
        resetRun()
        holding = false
        intendedPlaying = false
        setAnchor(positionMs(), playing = false)
        sounding = audible && !pauseQuietly()
        !sounding
    }

    /**
     * Pre-resolves the Connect device (launching Spotify while in the foreground) so the next start
     * is a single request. True when a device is ready; never emits backend events.
     */
    override suspend fun prepare(): Boolean = scope.async {
        try {
            prepareDevice()
            true
        } catch (_: SpotifyCommandException) {
            false
        }
    }.await()

    /** Resolves a Connect device ahead of a handoff; failures retain the legacy messages. */
    suspend fun prepareDevice() = command { devices.resolve(); Unit }

    override fun positionMs(): Long {
        val a = anchor
        val position = if (a.playing) a.positionMs + (clock() - a.atMs) else a.positionMs
        return if (a.durationMs > 0) position.coerceIn(0L, a.durationMs) else position.coerceAtLeast(0L)
    }

    override fun durationMs(): Long = anchor.durationMs

    // ---------------------------------------------------------------- start / adopt

    /** Starts the loaded list at [index]; throws [SpotifyCommandException]. Requires [commandMutex]. */
    private suspend fun startAt(index: Int, positionMs: Long) {
        if (!shuffleChecked) {
            // Strict: with device shuffle on, Spotify would play the URI list out of the app's order.
            if (pollState()?.shuffle == true) forceShuffleOff()
            shuffleChecked = true
        }
        val ids = items.map { it.trackId }
        var deviceId = devices.resolve()
        try {
            api.startPlayback(deviceId, ids, index, positionMs)
        } catch (e: SpotifyCommandException) {
            // A cached/pre-resolved device may have gone away: look it up once more.
            devices.invalidate()
            val fresh = devices.resolve()
            if (fresh == deviceId) throw e
            api.startPlayback(fresh, ids, index, positionMs)
            deviceId = fresh
        }
        playingDeviceId = deviceId
        boundaryStatusWaitMs = 0L
        endHandOver()
        pendingSeek = null
        sounding = false
        started = true
        ended = false
        intendedPlaying = true
        manualPauseUntilMs = 0L
        currentIndex = index
        provenIndex = index
        nextForbiddenAtMs = null
        playingSeen = false
        lastPlayingRemainingMs = Long.MAX_VALUE
        stoppedAtEndPolls = 0
        unknownId = null
        unknownStreak = 0
        nullStreak = 0
        startedAtMs = clock()
        startPositionMs = positionMs
        resetStall()
        beginSettle(index, positionMs)
        setAnchor(positionMs, playing = false)
        // The track is already playing: settings Spotify rejects while the device activates must
        // not report the start as failed.
        sendRepeat(quietly = true)
        applyVolume()
    }

    private fun afterStart() {
        reportPlaying(isPlaying = true, buffering = true, byPlayer = false)
        emitPosition()
        ensurePoller()
        armEndTimer()
    }

    /** The device already plays the target near the requested position: take it over as-is. */
    private suspend fun adopt(snapshot: SpotifyPlaybackSnapshot) {
        started = true
        sounding = false
        playingDeviceId = null // already playing: untargeted calls reach the active device
        manualPauseUntilMs = 0L
        playingSeen = true
        startedAtMs = clock()
        startPositionMs = snapshot.progressMs
        if (snapshot.shuffle) forceShuffleOff()
        sendRepeat(quietly = true)
        applyVolume()
        setAnchor(snapshot.progressMs, playing = true, durationMs = durationFor(snapshot, currentIndex))
        reportPlaying(isPlaying = true, buffering = false, byPlayer = false)
        emitPosition()
        ensurePoller()
        armEndTimer()
    }

    // ---------------------------------------------------------------- polling

    private fun ensurePoller() {
        if (pollerJob?.isActive == true) return
        pollerJob = scope.launch {
            while (true) {
                val wait = pollDelayMs() ?: break
                withTimeoutOrNull(wait) { pollWake.receive() }
                commandMutex.withLock { pollOnce() }
            }
        }
    }

    private fun wakePoller() {
        pollWake.trySend(Unit)
    }

    /** 1 s when <5 s remain, 2 s while playing (or starting), 5 s while paused; null = stop. */
    private fun pollDelayMs(): Long? {
        if (!holding || !started || ended || recoveryExhausted) return null
        if (boundaryStatusWaitMs != 0L) return MAX_HAND_OVER_WAIT_MS
        val a = anchor
        if (!a.playing) return if (intendedPlaying) POLL_PLAYING_MS else POLL_PAUSED_MS
        val remaining = a.durationMs - positionMs()
        // The end timer checks by itself from here on.
        if (endTimerJob?.isActive == true && remaining <= POLL_NEAR_END_MS) return POLL_PLAYING_MS
        return if (a.durationMs > 0 && remaining < NEAR_END_POLL_WINDOW_MS) POLL_NEAR_END_MS else POLL_PLAYING_MS
    }

    /** The answer to one status request: no [snapshot] means that nothing plays, or with [failed] that nobody knows. */
    private class Report(val snapshot: SpotifyPlaybackSnapshot?, val failed: Boolean = false)

    private suspend fun readState(): Report =
        try {
            Report(api.playbackState())
        } catch (_: SpotifyCommandException) {
            Report(null, failed = true)
        }

    private suspend fun pollState(): SpotifyPlaybackSnapshot? = readState().snapshot

    private suspend fun pollOnce() {
        // While the run is over, only [retryHandOver] asks.
        if (!holding || !started || ended || handOverDue || boundaryStatusWaitMs != 0L) return
        val report = readState()
        if (waitingCommands == 0) follow(report)
    }

    private suspend fun follow(report: Report) {
        if (report.failed && needsBoundaryStatusRetry()) {
            retryBoundaryStatus()
            return
        }
        if (boundaryStatusWaitMs != 0L) {
            boundaryStatusWaitMs = 0L
            cancelEndTimer()
            wakePoller()
        }
        onPoll(report)
        applyRequests(report)
    }

    private suspend fun onPoll(report: Report) {
        if (!holding || !started || ended || recoveryExhausted) return
        val now = clock()
        if (now < manualPauseUntilMs) return
        val snapshot = report.snapshot
        if (snapshot == null) {
            if (pastEnd()) {
                onNoReportAtEnd(report)
                return
            }
            nullStreak++
            if (intendedPlaying && now >= settleUntilMs && nullStreak >= NULL_POLLS_FOR_LOSS) {
                recover(REASON_SNAPSHOT_LOST, positionMs())
            }
            return
        }
        nullStreak = 0

        val inSettle = now < settleUntilMs
        var index = if (inSettle) indexOf(snapshot, settleIndex) else locate(snapshot)
        if (!inSettle && ambiguousOccurrence(snapshot, index)) {
            if (onLastCopy && !snapshot.isPlaying && !looping && stoppedAtEnd(snapshot, durationFor(snapshot, currentIndex))) return endRun()
            if (copyProven) furthestIndex = currentIndex
            if (!matches(snapshot, items[currentIndex])) furthestIndex = maxOf(furthestIndex, index ?: 0)
            else if (rewound(snapshot) && furthestIndex < items.lastIndex && matches(snapshot, items[furthestIndex + 1]) &&
                reachedByItself(currentIndex + 1, snapshot.progressMs)
            ) furthestIndex++
            provenIndex = -1
            // Keep the position, but not a new occurrence, when both copies have the same song.
            if (!matches(snapshot, items[currentIndex])) return
            index = currentIndex
        }
        val passedStop = index != null && index > stopIndex
        // The device cannot have got there by itself yet, so the user picked this song on it.
        val deviceJump = index != null && passedStop && copyProven && pairedRun && snapshot.isPlaying && (playingSeen || !inSettle) &&
            !reachedByItself(index, snapshot.progressMs)
        // The edit that put another song first came too late: the device has begun this pair, which plays on.
        val enteredPair = index != null && passedStop && snapshot.isPlaying && playingSeen && !deviceJump &&
            pairBegan(index, snapshot.progressMs, now)
        if (passedStop && playingSeen && !deviceJump && !enteredPair) {
            // A distinct successor proves Spotify passed the boundary without proving any intervening copy.
            if (!copyProven) passedBoundaryUid = items[stopIndex].uid
            finishAtBoundary(report)
            return
        }
        if (inSettle && !deviceJump) {
            if (index != settleIndex || !settleProgressMatches(snapshot, now)) return
            settleUntilMs = 0L
        }

        if (intendedPlaying && !playingSeen && now - startedAtMs >= STALL_MS) {
            recover(REASON_STALLED, startPositionMs)
            return
        }

        if (index == null) {
            if (snapshot.isPlaying && endsByItself() && pastEnd(END_TOLERANCE_WINDOW_MS)) {
                // Autoplay follows the list: it must not play on over what comes next here.
                finishAtBoundary(report)
                return
            }
            val id = snapshot.trackId.orEmpty()
            if (id == unknownId) unknownStreak++ else {
                unknownId = id
                unknownStreak = 1
            }
            if (unknownStreak >= UNKNOWN_POLLS_FOR_EXIT && playingSeen) {
                foreignPlaying = snapshot.isPlaying
                endRun()
            }
            return
        }
        unknownId = null
        unknownStreak = 0

        if (index < currentIndex && !inSettle) {
            // Natural playback never goes backwards: after the last uri Spotify resets to the
            // first one, paused.
            if (!snapshot.isPlaying && playingSeen && (currentIndex >= stopIndex || onLastCopy)) endRun()
            return
        }
        if (passedStop) {
            if (!deviceJump && !enteredPair) return
            cancelReload()
            stopIndex = items.lastIndex
            settleUntilMs = 0L
        }

        var trackChanged = false
        if (index != currentIndex) {
            provenIndex = index
            currentIndex = index
            nextForbiddenAtMs = null
            playingSeen = false
            lastPlayingRemainingMs = Long.MAX_VALUE
            stoppedAtEndPolls = 0
            resetStall()
            trackChanged = true
            emit(BackendEvent.ItemStarted(loadId, key(index)))
            if (sentRepeatOne != repeatOne) sendRepeat(quietly = true)
        }

        val duration = durationFor(snapshot, index)
        if (snapshot.isPlaying) {
            playingSeen = true
            // An accepted restart or a frozen is_playing response is not recovery evidence.
            if (recoveryAttempts > 0 && (trackChanged || snapshot.progressMs > startPositionMs)) resetRecovery()
            recoveryFailed = false
            lastPlayingRemainingMs = if (duration > 0) duration - snapshot.progressMs else Long.MAX_VALUE
        }
        if (snapshot.shuffle) forceShuffleOffQuietly()

        val inTrackGap = !snapshot.isPlaying && intendedPlaying && index < stopIndex && duration > 0 && snapshot.progressMs >= duration - TRACK_GAP_MS
        if (!snapshot.isPlaying && playingSeen && !looping) {
            if (copyProven && index >= stopIndex) {
                if (stoppedAtEnd(snapshot, duration)) {
                    endRun()
                    return
                }
            } else if (inTrackGap) {
                // It can be the change of songs, so one report does not count yet. Then it is a pause, unless all was heard.
                if (++stoppedAtEndPolls >= STOPPED_AT_END_POLLS && copyProven && duration - snapshot.progressMs <= STOPPED_AT_END_MS) {
                    continueAt(index + 1)
                    return
                }
            } else {
                stoppedAtEndPolls = 0
            }
        } else {
            stoppedAtEndPolls = 0
        }

        var stateChanged = false
        if (!snapshot.isPlaying) {
            if (recoveryFailed && intendedPlaying) {
                recover(REASON_ERROR_STATE, positionMs())
                return
            }
            if (playingSeen && intendedPlaying && (!inTrackGap || stoppedAtEndPolls >= STOPPED_AT_END_POLLS)) {
                // Paused outside the app (Spotify app, another controller): adopt it.
                intendedPlaying = false
                stateChanged = reportPlaying(isPlaying = false, buffering = false, byPlayer = true)
            }
        } else {
            stateChanged = reportPlaying(isPlaying = true, buffering = false, byPlayer = !intendedPlaying)
            intendedPlaying = true
        }

        if (snapshot.isPlaying) {
            if (stallIndex == index && snapshot.progressMs == stallProgressMs) {
                if (now - stallSinceMs >= STALL_MS) {
                    recover(REASON_STALLED, snapshot.progressMs)
                    return
                }
            } else {
                stallIndex = index
                stallProgressMs = snapshot.progressMs
                stallSinceMs = now
            }
        } else {
            resetStall()
        }

        if (snapshot.isPlaying && index == stopIndex && copyProven && !looping && duration > 0 && remainingNow(snapshot, duration) <= 0) {
            // All of it was heard; anything that would follow on the device must not.
            finishAtBoundary(report)
            return
        }

        val drift = abs(positionMs() - snapshot.progressMs)
        if (trackChanged || stateChanged || drift > DRIFT_TOLERANCE_MS || anchor.playing != snapshot.isPlaying ||
            anchor.durationMs != duration
        ) {
            setAnchor(snapshot.progressMs, playing = snapshot.isPlaying, durationMs = duration)
            if (trackChanged || stateChanged || drift > DRIFT_TOLERANCE_MS) emitPosition()
        } else if (duration - snapshot.progressMs < NEAR_END_POLL_WINDOW_MS) {
            // Close to the end the timer needs the device's position, not one that is a little off.
            setAnchor(snapshot.progressMs, playing = snapshot.isPlaying, durationMs = duration)
        }
        armEndTimer()
    }

    // ---------------------------------------------------------------- end of item / run

    /**
     * No song is known to follow the current one on the device. After a list this app sent Spotify stops by itself or goes on
     * with Autoplay; after one it was already playing anything can follow. That is paused when it is heard, not before.
     */
    private fun endsByItself(): Boolean = !looping && (currentIndex == stopIndex || onLastCopy) && stopIndex == items.lastIndex

    /** How long before its end the stop item is paused, to keep out a following song that must not play. Never for another reason. */
    private fun endLead(): Long = if (endsByItself() || !copyProven) 0L else END_LEAD_MS

    /** Playing time left of the stop item before the run ends; negative after that. Unlike [positionMs] not cut off at the end. */
    private fun remainingToEnd(): Long {
        val a = anchor
        return a.durationMs - endLead() - a.positionMs - if (a.playing) clock() - a.atMs else 0L
    }

    private fun remainingNow(snapshot: SpotifyPlaybackSnapshot, duration: Long): Long = duration - endLead() - snapshot.progressMs

    /** Whether the stop item should be over, or within [toleranceMs]. That is only a calculation, never a reason to end the run. */
    private fun pastEnd(toleranceMs: Long = 0L): Boolean = intendedPlaying && playingSeen && !looping &&
        (currentIndex == stopIndex || onLastCopy && items[currentIndex].trackId == items[stopIndex].trackId) &&
        anchor.durationMs > 0 && remainingToEnd() <= toleranceMs

    /**
     * Watches the end of the stop item. The timer decides nothing: it asks the device, and [onPoll] ends the run
     * once the device stopped at the end, moved past it or was paused there. [recheck]: the song should be over by
     * now, but was not when last asked.
     */
    private fun armEndTimer(recheck: Boolean = false) {
        if (boundaryStatusWaitMs != 0L) return
        cancelEndTimer()
        if (!holding || !started || !intendedPlaying || ended || handOverDue || looping || currentIndex != stopIndex) return
        val a = anchor
        if (!a.playing || a.durationMs <= 0) return
        val remaining = remainingToEnd()
        val wait = when {
            !recheck -> remaining.coerceAtLeast(0L)
            remaining >= POLL_NEAR_END_MS -> remaining
            // Checks get rarer when the device stays unreachable.
            remaining <= 0 -> (-remaining / 4).coerceIn(END_CHECK_MS, MAX_HAND_OVER_WAIT_MS)
            else -> remaining.coerceIn(MIN_END_CHECK_MS, END_CHECK_MS)
        }
        val armedFor = loadId
        endTimerJob = scope.launch {
            delay(wait)
            commandMutex.withLock {
                endTimerJob = null
                if (armedFor == loadId) onEndTimer()
            }
        }
    }

    private fun needsBoundaryStatusRetry() = !copyProven && intendedPlaying && stopIndex < items.lastIndex

    private fun retryBoundaryStatus(immediate: Boolean = false) {
        cancelEndTimer()
        val wait = if (immediate) 0L else (boundaryStatusWaitMs * 2).coerceIn(BOUNDARY_RETRY_DELAY_MS, MAX_HAND_OVER_WAIT_MS)
        if (!immediate) boundaryStatusWaitMs = wait
        val armedFor = loadId
        endTimerJob = scope.launch {
            delay(wait)
            commandMutex.withLock {
                endTimerJob = null
                if (armedFor != loadId || !holding || !started || ended) return@withLock
                if (waitingCommands != 0) retryBoundaryStatus(immediate = true)
                else follow(readState())
            }
        }
    }

    private fun cancelEndTimer() {
        endTimerJob?.cancel()
        endTimerJob = null
    }

    private suspend fun onEndTimer() {
        if (!holding || !started || !intendedPlaying || ended || currentIndex != stopIndex) return
        val report = readState()
        // What waits can change the end or replace the song, so it goes first and this is asked again.
        if (waitingCommands == 0) follow(report)
        if (endTimerJob == null || remainingToEnd() < POLL_NEAR_END_MS) armEndTimer(recheck = true)
    }

    /**
     * The stop item should be over and there is no report. A device that says nothing plays has most likely stopped,
     * but it may also lag behind. So it is paused a moment after the end, and only what comes of that ends the run.
     */
    private suspend fun onNoReportAtEnd(report: Report) {
        val quietFor = if (endsByItself()) SILENT_END_MS else END_LEAD_MS
        // With an unproven copy the device may well have another one to play.
        if (-remainingToEnd() < quietFor || report.failed && !copyProven) return
        finishAtBoundary(report)
    }

    /** Whether a device that is not playing has finished the stop item; anything else is a pause. */
    private fun stoppedAtEnd(snapshot: SpotifyPlaybackSnapshot, duration: Long): Boolean {
        if (intendedPlaying && duration > 0 && duration - snapshot.progressMs <= STOPPED_AT_END_MS) return true
        val backBy = positionMs() - snapshot.progressMs
        // Spotify goes back to the start after the last song.
        return snapshot.progressMs <= END_TOLERANCE_WINDOW_MS && lastPlayingRemainingMs <= NEAR_END_POLL_WINDOW_MS &&
            (backBy > END_TOLERANCE_WINDOW_MS || intendedPlaying && remainingToEnd() <= 0 && snapshot.progressMs <= RESET_POSITION_MS)
    }

    private fun endRun() {
        if (!playingSeen || ended) return
        ended = true
        // With Repeat One the song starts again, whichever copy it was.
        val throughUid = passedBoundaryUid ?: if (onLastCopy && !repeatOne) items[stopIndex].uid else null
        endHandOver()
        cancelEndTimer()
        cancelReload()
        setAnchor(positionMs(), playing = false)
        emit(BackendEvent.RunEnded(loadId, throughUid))
    }

    /**
     * The run is over: do not hand audio to another backend unless Spotify actually stopped this item. [report] is what the
     * device has just said. Near the end of a track Spotify can refuse the pause (403/404) while it still reports the old one.
     */
    private suspend fun finishAtBoundary(report: Report) {
        if (!playingSeen || ended) return
        cancelEndTimer()
        if (!handOverDue) {
            handOverDue = true
            handOverWaitMs = BOUNDARY_RETRY_DELAY_MS
        }
        if (waitingCommands > 0) return scheduleHandOver(0)
        val rejection = pauseAtBoundary()
        if (rejection == null || !report.failed && report.snapshot == null && rejection.httpStatus in NOTHING_PLAYS) return endRun()
        if (rejection.httpStatus == null) pauseUnanswered = true
        scheduleHandOver(nextHandOverWait())
    }

    private fun nextHandOverWait(): Long =
        handOverWaitMs.also { handOverWaitMs = (it * 2).coerceAtMost(MAX_HAND_OVER_WAIT_MS) }

    private fun scheduleHandOver(waitMs: Long) {
        handOverJob?.cancel()
        handOverJob = scope.launch {
            delay(waitMs)
            commandMutex.withLock {
                handOverJob = null
                if (handOverDue && !ended) retryHandOver()
            }
        }
    }

    private fun endHandOver() {
        passedBoundaryUid = null
        handOverDue = false
        pauseUnanswered = false
        handOverJob?.cancel()
        handOverJob = null
    }

    /** Tries [finishAtBoundary] again, unless the device plays what it should after all: it was behind, or the user went back. */
    private suspend fun retryHandOver() {
        if (pendingSeek != null && copyProven) return startAgain()
        val report = readState()
        if (waitingCommands > 0) return scheduleHandOver(0)
        val snapshot = report.snapshot ?: return finishAtBoundary(report)
        val index = locate(snapshot)
        if (ambiguousOccurrence(snapshot, index)) return resumeRun(report)
        val stillOn = index == currentIndex && !stoppedAtEnd(snapshot, durationFor(snapshot, index))
        when {
            // Paused in the middle of the song, and not by this app. At its start it is the device that has gone back after the list.
            !snapshot.isPlaying -> if (stillOn && !pauseUnanswered && snapshot.progressMs > RESET_POSITION_MS) resumeRun(report) else endRun()
            index != null && index in currentIndex..stopIndex && (index < stopIndex || remainingNow(snapshot, durationFor(snapshot, index)) > 0) -> resumeRun(report)
            else -> finishAtBoundary(report)
        }
    }

    private suspend fun resumeRun(report: Report) {
        endHandOver()
        follow(report)
        armEndTimer()
    }

    /**
     * Whether the device has gone on to the pair after the current song before the edit that puts something else there could
     * reach it: item [index] of that pair is at [progressMs]. Such a pair plays on, and the edit counts after it.
     */
    private fun pairBegan(index: Int, progressMs: Long, now: Long): Boolean {
        val pair = currentIndex + 1
        if (index < pair || !items[pair].linkedToNext || (pair until index).any { !items[it].linkedToNext }) return false
        if (reloadPending) return true
        val beganAt = now - progressMs - (pair until index).sumOf { items[it].durationMs }
        return nextForbiddenAtMs?.let { beganAt <= it + PAIR_BEGAN_TOLERANCE_MS } == true
    }

    /** Null when Spotify accepted the pause. */
    private suspend fun pauseAtBoundary(): SpotifyCommandException? =
        try {
            api.pause()
            null
        } catch (e: SpotifyCommandException) {
            e
        }

    private fun audible(): Boolean = sounding || holding && started && (intendedPlaying && !ended || foreignPlaying)

    /** Spotify stopped at the end of a mid-run item: continue with the next one. */
    private suspend fun continueAt(index: Int) {
        try {
            startAt(index, 0L)
        } catch (e: SpotifyCommandException) {
            fail(e, "Spotify failed to start playback")
            return
        }
        emit(BackendEvent.ItemStarted(loadId, key(index)))
        afterStart()
    }

    // ---------------------------------------------------------------- reload

    private fun scheduleReload(songs: List<Item>, uid: Long) {
        reloadJob?.cancel()
        val generation = ++reloadGeneration
        reloadPending = true
        val forLoad = loadId
        reloadJob = scope.launch {
            delay(RELOAD_DEBOUNCE_MS)
            commandMutex.withLock {
                reloadJob = null
                if (generation == reloadGeneration && forLoad == loadId && holding && !ended) reload(songs, uid)
            }
        }
    }

    private fun cancelReload() {
        reloadGeneration++
        reloadPending = false
        reloadJob?.cancel()
        reloadJob = null
    }

    private suspend fun reload(songs: List<Item>, uid: Long) {
        if (!copyProven) return
        val index = songs.indexOfFirst { it.uid == uid }
        if (index < 0) return
        if (started && intendedPlaying && anchor.durationMs - positionMs() <= MAX_CROSSFADE_MS + POLL_NEAR_END_MS) {
            // So close to the end the device may already play the next song: then there is nothing to go back to.
            val report = readState()
            if (report.snapshot?.isPlaying == true && !playsCurrent(report.snapshot)) follow(report)
            if (ended || !copyProven || items.getOrNull(currentIndex)?.uid != uid) return
        }
        reloadPending = false
        val position = pendingSeek?.positionMs ?: positionMs()
        items = songs
        stopIndex = items.lastIndex
        currentIndex = index
        provenIndex = index
        if (!started || !intendedPlaying) {
            started = false
            cancelEndTimer()
            pendingPositionMs = position
            return
        }
        try {
            startAt(index, position)
        } catch (e: SpotifyCommandException) {
            fail(e, "Spotify failed to start playback")
            return
        }
        setAnchor(position, playing = true)
        armEndTimer()
    }

    // ---------------------------------------------------------------- recovery

    private suspend fun recover(reason: String, positionMs: Long) {
        if (recoveryExhausted || !intendedPlaying) return
        val now = clock()
        val cooldown = if (recoveryAttempts == 0) RECOVERY_FIRST_COOLDOWN_MS else RECOVERY_COOLDOWN_MS
        val last = lastRecoveryAtMs
        if (last != null && now - last < cooldown) return
        if (recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) {
            recoveryExhausted = true
            intendedPlaying = false
            resetStall()
            cancelEndTimer()
            setAnchor(positionMs, playing = false)
            reportedPlaying = false
            reportedBuffering = false
            emit(BackendEvent.Error(loadId, key(currentIndex), SpotifyMessages.recoveryExhausted(reason)))
            return
        }
        recoveryAttempts++
        lastRecoveryAtMs = now
        try {
            startAt(currentIndex.coerceAtLeast(0), pendingSeek?.positionMs ?: positionMs)
            recoveryFailed = false
        } catch (_: SpotifyCommandException) {
            recoveryFailed = true
            return
        }
        afterStart()
    }

    private fun resetRecovery() {
        recoveryAttempts = 0
        lastRecoveryAtMs = null
        recoveryExhausted = false
        recoveryFailed = false
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun <T> command(block: suspend () -> T): T = scope.async {
        waitingCommands++
        commandMutex.withLock {
            waitingCommands--
            block()
        }
    }.await()

    private fun resetRun() {
        boundaryStatusWaitMs = 0L
        pollerJob?.cancel()
        pollerJob = null
        cancelEndTimer()
        cancelReload()
        endHandOver()
        pendingSeek = null
        repeatWaits = false
        nextForbiddenAtMs = null
        started = false
        ended = false
        pairedRun = false
        foreignPlaying = false
        sentRepeatOne = null
        items = emptyList()
        currentIndex = -1
        provenIndex = -1
        stopIndex = -1
        pendingPositionMs = 0L
        playingSeen = false
        lastPlayingRemainingMs = Long.MAX_VALUE
        stoppedAtEndPolls = 0
        reportedPlaying = false
        reportedBuffering = false
        settleUntilMs = 0L
        unknownId = null
        unknownStreak = 0
        nullStreak = 0
        resetStall()
        resetRecovery()
    }

    private fun resetStall() {
        stallIndex = -1
        stallProgressMs = 0L
        stallSinceMs = 0L
    }

    private fun beginSettle(index: Int, positionMs: Long) {
        settleIndex = index
        settlePositionMs = positionMs
        settleStartedAtMs = clock()
        settleUntilMs = settleStartedAtMs + SETTLE_WINDOW_MS
    }

    private fun settleProgressMatches(snapshot: SpotifyPlaybackSnapshot, now: Long): Boolean {
        val expected = settlePositionMs + if (snapshot.isPlaying) now - settleStartedAtMs else 0L
        return abs(snapshot.progressMs - expected) <= SETTLE_POSITION_TOLERANCE_MS
    }

    /** Spotify cannot distinguish a rewind from entering another occurrence of the same track. */
    private fun ambiguousOccurrence(snapshot: SpotifyPlaybackSnapshot, index: Int?): Boolean {
        if (index == null) return false
        // Copies the device cannot have come to yet leave no doubt.
        if (!matches(snapshot, items[currentIndex])) return snapshot.isPlaying && (currentIndex + 1..items.lastIndex).any {
            it != index && matches(snapshot, items[it]) && reachedByItself(it, snapshot.progressMs)
        }
        if (!copyProven || index != currentIndex) return true
        return rewound(snapshot) && (currentIndex > 0 && matches(snapshot, items[currentIndex - 1]) ||
            currentIndex < items.lastIndex && matches(snapshot, items[currentIndex + 1]) && reachedByItself(currentIndex + 1, snapshot.progressMs))
    }

    /** Whether the song in [snapshot], which equals the current one, has begun again. */
    private fun rewound(snapshot: SpotifyPlaybackSnapshot): Boolean = playingSeen && snapshot.repeat != RepeatMode.ONE &&
        positionMs() - snapshot.progressMs > minOf(END_TOLERANCE_WINDOW_MS, anchor.durationMs / 2)

    /** A candidate position for a report, not evidence that playback advanced to another copy. */
    private fun locate(snapshot: SpotifyPlaybackSnapshot): Int? {
        val nearest = indexOf(snapshot, currentIndex) ?: return null
        // A device that loops the song starts it again by itself, whether or not that was requested here.
        if (!snapshot.isPlaying || !playingSeen || snapshot.repeat == RepeatMode.ONE || nearest < currentIndex || anchor.durationMs <= 0) return nearest
        if (nearest == currentIndex && positionMs() - snapshot.progressMs <= minOf(END_TOLERANCE_WINDOW_MS, anchor.durationMs / 2)) return nearest
        return (maxOf(nearest, currentIndex + 1)..items.lastIndex)
            .filter { matches(snapshot, items[it]) && (nearest != currentIndex || reachedByItself(it, snapshot.progressMs)) }
            .minByOrNull { abs(lead(it, snapshot.progressMs)) } ?: nearest
    }

    /** How much more music than time passed since the last report if the device played on until [progressMs] of item [index]. */
    private fun lead(index: Int, progressMs: Long): Long {
        val a = anchor
        var music = a.durationMs - a.positionMs + progressMs
        for (i in currentIndex + 1 until index) music += items[i].durationMs
        return music - if (a.playing) clock() - a.atMs else 0L
    }

    /** Whether the device can have come to [progressMs] of item [index] without the user. Crossfade makes it faster than the clock. */
    private fun reachedByItself(index: Int, progressMs: Long): Boolean {
        var tolerance = POLL_NEAR_END_MS
        for (i in currentIndex until index) {
            val duration = if (i == currentIndex) anchor.durationMs else items[i].durationMs
            // Crossfade cannot save more of the current song than was left of it. After a pause nobody knows how long it plays again.
            tolerance += minOf(MAX_CROSSFADE_MS, duration / 2, if (i == currentIndex && anchor.playing) duration - anchor.positionMs else duration)
        }
        return lead(index, progressMs) <= tolerance
    }

    /** Matches `item.id` or `item.linked_from.id`; searches [preferred], then forward, then backward. */
    private fun indexOf(snapshot: SpotifyPlaybackSnapshot, preferred: Int): Int? {
        if (snapshot.trackId == null && snapshot.linkedFromId == null) return null
        val start = preferred.coerceIn(0, items.lastIndex.coerceAtLeast(0))
        for (i in start until items.size) if (matches(snapshot, items[i])) return i
        for (i in start - 1 downTo 0) if (matches(snapshot, items[i])) return i
        return null
    }

    private fun matches(snapshot: SpotifyPlaybackSnapshot, item: Item): Boolean =
        snapshot.trackId == item.trackId || (snapshot.linkedFromId != null && snapshot.linkedFromId == item.trackId)

    private fun durationFor(snapshot: SpotifyPlaybackSnapshot, index: Int): Long =
        snapshot.durationMs.takeIf { it > 0 } ?: items.getOrNull(index)?.durationMs ?: 0L

    private fun key(index: Int): ItemKey.Song = ItemKey.Song(items[index].uid)

    private fun setAnchor(positionMs: Long, playing: Boolean, durationMs: Long = items.getOrNull(currentIndex)?.durationMs ?: 0L) {
        val duration = if (durationMs > 0) durationMs else anchor.durationMs.takeIf { playing || it > 0 } ?: 0L
        anchor = Anchor(positionMs.coerceAtLeast(0L), clock(), playing, duration)
    }

    private fun emitPosition() {
        emit(BackendEvent.PositionDiscontinuity(loadId, positionMs(), anchor.durationMs))
    }

    /** Emits on a change of (playing, buffering); returns whether it changed. */
    private fun reportPlaying(isPlaying: Boolean, buffering: Boolean, byPlayer: Boolean): Boolean {
        if (isPlaying == reportedPlaying && buffering == reportedBuffering) return false
        reportedPlaying = isPlaying
        reportedBuffering = buffering
        emit(BackendEvent.PlayingChanged(loadId, isPlaying, buffering, byPlayer))
        return true
    }

    private fun fail(error: SpotifyCommandException, fallback: String) {
        val index = currentIndex
        emit(BackendEvent.Error(loadId, items.getOrNull(index)?.let { ItemKey.Song(it.uid) }, error.message ?: fallback))
    }

    private fun emit(event: BackendEvent) {
        _events.tryEmit(event)
    }

    /** False while the device may still play. */
    private suspend fun pauseQuietly(): Boolean {
        manualPauseUntilMs = clock() + MANUAL_PAUSE_GRACE_MS
        val rejection = pauseAtBoundary() ?: return true
        manualPauseUntilMs = 0L
        // Spotify also refuses to pause what does not play.
        return rejection.httpStatus != null && readState().let { !it.failed && it.snapshot?.isPlaying != true }
    }

    /**
     * The app owns play order, so device shuffle is switched off before a start; a failure aborts
     * the start (throws) because Spotify would otherwise play the run out of order.
     */
    private suspend fun forceShuffleOff() {
        api.setShuffle(false, playingDeviceId)
        shuffleChecked = true
    }

    /** Mid-run re-check (user turned shuffle on in Spotify): the next poll retries, so stay quiet. */
    private suspend fun forceShuffleOffQuietly() {
        try {
            forceShuffleOff()
        } catch (_: SpotifyCommandException) {
        }
    }

    /**
     * Sends [repeatOne] while the device is known to play the current song. Without an answer it is tried again; a refusal
     * is final, and after an automatic start or change of songs ([quietly]) not worth an error.
     */
    private suspend fun sendRepeat(quietly: Boolean) {
        val loop = repeatOne
        try {
            api.setRepeat(if (loop) RepeatMode.ONE else RepeatMode.OFF, playingDeviceId)
            sentRepeatOne = loop
            repeatWaits = false
        } catch (e: SpotifyCommandException) {
            repeatWaits = e.httpStatus == null
            if (e.httpStatus != null && !quietly) fail(e, "Spotify command failed")
        }
    }

    private suspend fun applyVolume() {
        val volume = desiredVolume ?: return
        if (volume == sentVolume) return
        try {
            api.setVolume(volume, playingDeviceId)
            sentVolume = volume
        } catch (_: SpotifyCommandException) {
            sentVolume = null
        }
    }

    private fun Run.hasLinks() = blockEndUid != null || items.any {
        it is PlanItem.Song && it.entry.linkedToNext
    }

    private fun Run.songs(): List<Item> = items.mapNotNull { item ->
        (item as? PlanItem.Song)?.let {
            Item(it.entry.uid, normalizeSpotifyTrackId(it.entry.track.id), it.entry.track.durationMs ?: 0L, it.entry.linkedToNext)
        }
    }

    internal companion object {
        const val ADOPT_TOLERANCE_MS = 3_000L
        const val SETTLE_WINDOW_MS = 3_000L
        const val SETTLE_POSITION_TOLERANCE_MS = 3_000L
        const val POLL_NEAR_END_MS = 1_000L
        const val POLL_PLAYING_MS = 2_000L
        const val POLL_PAUSED_MS = 5_000L
        const val NEAR_END_POLL_WINDOW_MS = 5_000L
        /** The longest crossfade the Spotify app offers. */
        const val MAX_CROSSFADE_MS = 12_000L
        const val END_LEAD_MS = 300L
        /** A device that stopped this close to the end has played the song; further away the user paused it. */
        const val STOPPED_AT_END_MS = 250L
        /** How often a song that should be over is checked while the device still plays it. */
        const val END_CHECK_MS = 250L
        const val MIN_END_CHECK_MS = 50L
        /** How long after the calculated end a device that reports nothing is told to pause. */
        const val SILENT_END_MS = 1_000L
        const val RESET_POSITION_MS = 700L
        /** Spotify's answers to a pause when nothing plays. */
        val NOTHING_PLAYS = setOf(403, 404)
        const val END_TOLERANCE_WINDOW_MS = 2_000L
        const val TRACK_GAP_MS = 1_500L
        const val STOPPED_AT_END_POLLS = 2
        const val UNKNOWN_POLLS_FOR_EXIT = 2
        const val NULL_POLLS_FOR_LOSS = 3
        const val DRIFT_TOLERANCE_MS = 750L
        const val STALL_MS = 10_000L
        const val MANUAL_PAUSE_GRACE_MS = 5_000L
        const val MAX_RECOVERY_ATTEMPTS = 3
        const val RECOVERY_FIRST_COOLDOWN_MS = 2_500L
        const val RECOVERY_COOLDOWN_MS = 4_000L
        const val RELOAD_DEBOUNCE_MS = 300L
        /** The first wait after a hand-over that failed; it doubles up to [MAX_HAND_OVER_WAIT_MS]. */
        const val BOUNDARY_RETRY_DELAY_MS = 1_000L
        const val MAX_HAND_OVER_WAIT_MS = 30_000L
        /** Reports are a little old when they arrive. */
        const val PAIR_BEGAN_TOLERANCE_MS = 500L
        const val VOLUME_DEBOUNCE_MS = 300L
        const val REASON_SNAPSHOT_LOST = "Spotify snapshot unavailable after interruption"
        const val REASON_STALLED = "Spotify playback stalled while reporting playing"
        const val REASON_ERROR_STATE = "Spotify failed to recover from error state"
    }
}
