package com.anyplayer.android.playback.backend

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.anyplayer.android.core.model.*
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One native gapless timeline, updated after the current item without rebuilding its source. */
@Singleton
class ExoBackend @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cache: AudioCache,
) : PlaybackBackend {
    override val kind = BackendKind.EXO
    private val mutableEvents = MutableSharedFlow<BackendEvent>(extraBufferCapacity = 128, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events = mutableEvents.asSharedFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Mutex()
    private var player: ExoPlayer? = null
    private var loadId = 0L
    private var byPlayer = false
    private var changing = false
    private var volume = 1f
    /** The item to loop; other items play once. */
    private var repeatKey: ItemKey? = null
    private var retries = 0
    private var retryKey: ItemKey? = null
    private var retryJob: Job? = null
    private var prefetchJob: Job? = null
    private var prefetchedUid: Long? = null
    private var run: Run? = null
    private var voicePlayer: ExoPlayer? = null
    private var activeOverlay: PlanItem.Break? = null
    private var voiceFinished = false
    private var voiceClockJob: Job? = null
    private var rampStartedAt: Long? = null
    private var rampJob: Job? = null
    /** The active voice started early, over the fade-out of the song still playing. */
    private var preRolling = false
    /** How much of the active voice's head start was left out because it started late. */
    private var lateMs = 0L
    private var endingWatch: Job? = null
    private var endingWatchId: String? = null

    /** Position of the talk-over voice while it speaks; read on the main thread. */
    @VisibleForTesting val overlayVoicePositionMs: Long?
        get() = voicePlayer?.takeIf { activeOverlay != null && !voiceFinished && it.mediaItemCount > 0 }?.currentPosition
    /** Whether that voice is really producing audio, rather than still starting up. */
    @VisibleForTesting val overlayVoiceAudible: Boolean get() = overlayVoicePositionMs != null && voicePlayer?.isPlaying == true
    /** The main player's volume, including any ducking; read on the main thread. */
    @VisibleForTesting val mainVolume: Float? get() = player?.volume

    private fun emitPlaying() {
        val p = player ?: return
        if (!changing) mutableEvents.tryEmit(BackendEvent.PlayingChanged(loadId, p.isPlaying,
            p.playbackState == Player.STATE_BUFFERING && p.playWhenReady, byPlayer))
    }
    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (changing) return
            applyRepeat()
            syncOverlay()
            val key = mediaItem?.let { key(it.mediaId) } ?: return
            if (retryKey != key) { retryKey = key; retries = 0; retryJob?.cancel() }
            mutableEvents.tryEmit(BackendEvent.ItemStarted(loadId, key))
            prefetch()
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncOverlay()
            emitPlaying()
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            byPlayer = !playWhenReady && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
            syncOverlay()
            emitPlaying()
        }
        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                byPlayer = true
                player?.pause()
                emitPlaying()
            }
            syncOverlay()
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (changing) return
            emitPlaying()
            if (playbackState == Player.STATE_ENDED) mutableEvents.tryEmit(BackendEvent.RunEnded(loadId))
        }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (changing) return
            syncOverlay(allowRewind = reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)
            mutableEvents.tryEmit(BackendEvent.PositionDiscontinuity(loadId, newPosition.positionMs, durationMs()))
        }
        override fun onPlayerError(error: PlaybackException) {
            val p = player ?: return
            val id = loadId
            val item = p.currentMediaItem?.let { key(it.mediaId) }
            if (item != retryKey) { retryKey = item; retries = 0 }
            retryJob?.cancel()
            if (retries < 3) {
                retries++
                retryJob = scope.launch {
                    delay(1500)
                    commands.withLock { if (loadId == id && player?.currentMediaItem?.let { key(it.mediaId) } == item) p.prepare() }
                }
            } else mutableEvents.tryEmit(BackendEvent.Error(id, item, error.message ?: error.errorCodeName))
        }
    }
    @OptIn(UnstableApi::class)
    private suspend fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val factory = cache.factory()
        return ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(factory))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_NETWORK).build().also {
                it.volume = volume
                it.addListener(listener); player = it
            }
    }
    override suspend fun load(loadId: Long, run: Run, startIndex: Int, positionMs: Long, playWhenReady: Boolean) = commands.withLock {
        val p = ensurePlayer()
        retryJob?.cancel(); retries = 0
        changing = true
        this.loadId = loadId; this.run = run; byPlayer = false
        try {
            val target = run.items[startIndex].key()
            val existing = (0 until p.mediaItemCount).firstOrNull { key(p.getMediaItemAt(it).mediaId) == target }
            // Skipping to a break starts its voice over; skipping past one drops it.
            if (target is ItemKey.Break || skipsActiveBreak(p, target)) dropOverlay()
            if (existing != null) {
                p.seekTo(existing, positionMs)
                updateTimeline(run, target)
            } else {
                val end = minOf(startIndex + 2, run.items.size)
                p.setMediaItems(run.items.subList(startIndex, end).map(::toMediaItem), 0, positionMs)
            }
            applyRepeat()
            p.playWhenReady = playWhenReady
            p.prepare()
        } finally { changing = false }
        syncOverlay()
        p.currentMediaItem?.let { key(it.mediaId) }?.let { retryKey = it; mutableEvents.tryEmit(BackendEvent.ItemStarted(loadId, it)) }
        emitPlaying(); prefetch()
    }
    override suspend fun updateUpcoming(loadId: Long, run: Run, currentKey: ItemKey) = commands.withLock {
        if (loadId == this.loadId && player?.currentMediaItem?.let { key(it.mediaId) } == currentKey) {
            this.run = run; updateTimeline(run, currentKey); syncOverlay(); prefetch()
        }
    }
    override suspend fun moveToCopy(loadId: Long, run: Run, from: ItemKey, key: ItemKey): Boolean = commands.withLock {
        val p = player
        val current = p?.currentMediaItem
        if (loadId != this.loadId || p == null || current == null || key !is ItemKey.Song || key(current.mediaId) != from) return@withLock false
        this.run = run
        if (repeatKey == from) repeatKey = key
        changing = true
        try {
            // Only the id changes, so the player keeps the source it is playing.
            p.replaceMediaItem(p.currentMediaItemIndex, current.buildUpon().setMediaId(key.uid.toString()).build())
            updateTimeline(run, key)
        } finally { changing = false }
        retryKey = key
        syncOverlay(); prefetch()
        true
    }
    private fun updateTimeline(run: Run, currentKey: ItemKey) {
        val p = player ?: return
        val index = run.items.indexOfFirst { it.key() == currentKey }
        if (index < 0) return
        // Media3 can load every source on its timeline. Drop the played item before adding another.
        val currentIndex = p.currentMediaItemIndex
        if (currentIndex > 0) p.removeMediaItems(0, currentIndex)
        val next = run.items.getOrNull(index + 1)
        if (p.mediaItemCount > 1) {
            // The same song can have got another address meanwhile, for another connection.
            if (next != null && p.getMediaItemAt(1).let { key(it.mediaId) == next.key() && it.localConfiguration?.uri == toMediaItem(next).localConfiguration?.uri }) return
            p.removeMediaItems(1, p.mediaItemCount)
        }
        if (next != null) p.addMediaItem(toMediaItem(next))
    }
    private fun prefetch() {
        val p = player ?: return
        val index = run?.items?.indexOfFirst { it.key() == p.currentMediaItem?.let { m -> key(m.mediaId) } } ?: -1
        val next = run?.items?.drop(index + 1)?.filterIsInstance<PlanItem.Song>()?.firstOrNull()
        if (next?.entry?.uid == prefetchedUid) return
        prefetchJob?.cancel(); prefetchedUid = next?.entry?.uid
        prefetchJob = next?.let { scope.launch { cache.prefetch(it.entry) } }
    }
    private fun prepareVoice(uri: String): ExoPlayer {
        val voice = voicePlayer ?: ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), false)
            .build().also {
                voicePlayer = it
                it.volume = volume
                it.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) finishOverlay("finished")
                    }

                    override fun onPlayerError(error: PlaybackException) = finishOverlay("voice playback failed (${error.errorCodeName})")
                })
            }
        if (voice.currentMediaItem?.mediaId != uri) {
            voice.playWhenReady = false
            voice.setMediaItem(MediaItem.Builder().setMediaId(uri).setUri(uri).build())
            voice.prepare()
        }
        return voice
    }

    /** Whether loading [target] cuts the active break's item short, rather than following its end. */
    private fun skipsActiveBreak(main: ExoPlayer, target: ItemKey): Boolean {
        val active = activeOverlay ?: return false
        val overlay = active.overlay ?: return false
        return target == ItemKey.Song(overlay.targetUid) && main.currentMediaItem?.mediaId?.let(::key) == active.key() &&
            main.playbackState != Player.STATE_ENDED && overlay.leadMs - main.currentPosition > 100
    }

    private fun dropOverlay() {
        val dropped = activeOverlay ?: return
        if (!voiceFinished) {
            note("stopped at ${secs(voicePlayer?.takeIf { it.mediaItemCount > 0 }?.currentPosition)} of " +
                "${secs(dropped.overlay?.voiceMs)}: skipped")
        }
        stopVoice()
        activeOverlay = null
        voiceFinished = false
        preRolling = false
        lateMs = 0
        rampStartedAt = null
        updateVolumeRamp()
    }

    private fun stopVoice() {
        voiceClockJob?.cancel()
        voiceClockJob = null
        voicePlayer?.takeIf { it.mediaItemCount > 0 }?.let {
            it.playWhenReady = false
            it.stop()
            it.clearMediaItems()
        }
    }

    private fun syncOverlay(allowRewind: Boolean = false) {
        if (changing) return
        val main = player ?: return
        val current = main.currentMediaItem
        val currentKey = current?.mediaId?.let(::key)
        val currentBreak = (current?.localConfiguration?.tag as? PlanItem.Break)?.takeIf { it.overlay != null }
        val upcoming = tiedBreak(main, currentKey)
        val remembered = activeOverlay
        val duration = songDurationMs(main)
        /** How late [item]'s voice starts: settled once it is active, null when it can't start here. */
        fun lateOf(item: PlanItem.Break, scheduledMs: Long) =
            if (item == remembered) lateMs else lateStartMs(checkNotNull(item.overlay), scheduledMs, item == currentBreak)
        fun positionOf(item: PlanItem.Break): Long? {
            val scheduled = overlayVoicePositionMs(item.breakId, checkNotNull(item.overlay), currentKey, main.currentPosition, duration)
                ?: return null
            return lateOf(item, scheduled)?.let { (scheduled - it).coerceAtLeast(0) }
        }
        fun preRolls(item: PlanItem.Break) = item.overlay?.let { currentKey is ItemKey.Song &&
            currentKey.uid == it.previousUid && currentKey.uid != it.targetUid } == true
        // A pre-rolled voice only talks while its break is still the next item.
        fun live(item: PlanItem.Break) = positionOf(item) != null && (!preRolls(item) || item == upcoming)
        // A run can end at the silence item and reload starting at its song without stopping EXO.
        val active = currentBreak
            ?: remembered?.takeIf { !voiceFinished && live(it) }
            ?: upcoming?.takeIf(::live)
            ?: remembered?.takeIf(::live)
        val position = active?.let(::positionOf)
        var enterBreakAt: Long? = null
        // Reaching the break item from the fade-out: continue it where the voice already is.
        val handoff = active != null && active == currentBreak && active == remembered && preRolling && !allowRewind
        val nowPreRolling = active != null && preRolls(active)
        if (active != remembered) {
            if (remembered != null) {
                if (!voiceFinished) {
                    val at = voicePlayer?.takeIf { it.mediaItemCount > 0 }?.currentPosition
                    note("stopped at ${secs(at)} of ${secs(remembered.overlay?.voiceMs)}: " +
                        if (active != null) "another break started" else "playback moved away from its break")
                }
                stopVoice()
            }
            rampStartedAt = null
            lateMs = active?.let { item ->
                overlayVoicePositionMs(item.breakId, checkNotNull(item.overlay), currentKey, main.currentPosition, duration)
                    ?.let { lateOf(item, it) }
            } ?: 0
            activeOverlay = active
            voiceFinished = false
            if (active != null && active == currentBreak && lateMs > main.currentPosition) enterBreakAt = lateMs
            active?.overlay?.let { overlay ->
                note(when {
                    nowPreRolling -> "started ${secs(overlay.preRollMs - lateMs)} before the previous song's music ends"
                    active == currentBreak && overlay.preRollMs > 0 && main.currentPosition < 150 ->
                        "started with its break; the next song follows ${secs(overlay.leadMs - lateMs)} later"
                    else -> "started at ${secs(position)} of ${secs(overlay.voiceMs)}"
                })
            }
        }
        if (active != remembered || nowPreRolling != preRolling) {
            preRolling = nowPreRolling
            updateVolumeRamp()
        }
        watchEnding(main, upcoming)
        enterBreakAt?.let {
            // The discontinuity syncs again, now with this voice active.
            main.seekTo(it)
            return
        }
        if (handoff && active != null) {
            val overlay = checkNotNull(active.overlay)
            val voicePosition = voicePlayer?.takeIf { !voiceFinished && it.currentMediaItem?.mediaId == overlay.voiceUri }
                ?.currentPosition
            preRollHandoffMs(overlay, voicePosition, main.currentPosition, lateMs)?.let {
                main.seekTo(it)
                return
            }
        }
        if (active != null && position != null && !voiceFinished) {
            val overlay = checkNotNull(active.overlay)
            if (position >= overlay.voiceMs + if (active == remembered) VOICE_OVERRUN_MS else 0) {
                finishOverlay("finished")
                return
            }
            val voice = prepareVoice(overlay.voiceUri)
            if (voice.playerError != null || voice.playbackState == Player.STATE_ENDED) {
                finishOverlay("the voice could not play")
                return
            }
            if (allowRewind && voiceDrifted(position, voice.currentPosition)) voice.seekTo(position)
            if (!main.playWhenReady) {
                voice.playWhenReady = false
                voiceClockJob?.cancel()
                voiceClockJob = null
            } else if (voiceClockJob?.isActive != true) {
                voiceClockJob = scope.launch { followSongClock(main, voice, active.breakId, overlay) }
            }
        } else {
            prepareNextVoice(main)
        }
    }

    /** The next item's break, when it is timed to the ending of the current song (a head start or skipped silence). */
    private fun tiedBreak(main: ExoPlayer, currentKey: ItemKey?): PlanItem.Break? {
        if (currentKey !is ItemKey.Song || main.repeatMode == Player.REPEAT_MODE_ONE) return null
        val nextIndex = main.currentMediaItemIndex + 1
        if (nextIndex >= main.mediaItemCount) return null
        val next = main.getMediaItemAt(nextIndex).localConfiguration?.tag as? PlanItem.Break ?: return null
        val overlay = next.overlay ?: return null
        return next.takeIf { (overlay.preRollMs > 0 || overlay.trimMs > 0) && overlay.previousUid == currentKey.uid }
    }

    /**
     * The playing song's length: ExoPlayer's once it knows it, else the queue's. A transcoded stream
     * has no length until it has been buffered to its end.
     */
    private fun songDurationMs(main: ExoPlayer): Long {
        durationMs().takeIf { it > 0 }?.let { return it }
        val uid = (main.currentMediaItem?.mediaId?.let(::key) as? ItemKey.Song)?.uid ?: return 0
        return run?.items?.firstNotNullOfOrNull { (it as? PlanItem.Song)?.entry?.takeIf { entry -> entry.uid == uid } }
            ?.track?.durationMs ?: 0
    }

    /**
     * Re-syncs the overlay when the playing song reaches [upcoming]'s head start, then moves on to
     * its break item where the song's trailing silence starts.
     */
    private fun watchEnding(main: ExoPlayer, upcoming: PlanItem.Break?) {
        if (upcoming == null || !main.playWhenReady) {
            endingWatch?.cancel()
            endingWatch = null
            return
        }
        if (endingWatch?.isActive == true && endingWatchId == upcoming.breakId) return
        endingWatch?.cancel()
        endingWatchId = upcoming.breakId
        val overlay = checkNotNull(upcoming.overlay)
        endingWatch = scope.launch {
            var headStartReached = overlay.preRollMs == 0L
            while (true) {
                val duration = songDurationMs(main)
                if (duration <= 0) {
                    delay(1_000)
                    continue
                }
                val musicEnd = duration - overlay.trimMs
                val wait = (if (headStartReached) musicEnd else musicEnd - overlay.preRollMs) - main.currentPosition
                if (wait > 0) {
                    delay(wait.coerceIn(20, 1_000))
                    continue
                }
                if (!headStartReached) {
                    headStartReached = true
                    syncOverlay()
                    continue
                }
                if (overlay.trimMs > 0) skipTail(main, upcoming, duration - main.currentPosition)
                break
            }
        }
    }

    /** Skips the playing song's trailing silence: on to [upcoming]'s break item, where its voice already is. */
    private fun skipTail(main: ExoPlayer, upcoming: PlanItem.Break, skippedMs: Long) {
        if (changing || !main.playWhenReady) return
        val nextIndex = main.currentMediaItemIndex + 1
        if (nextIndex >= main.mediaItemCount || main.getMediaItemAt(nextIndex).localConfiguration?.tag != upcoming) return
        val overlay = checkNotNull(upcoming.overlay)
        val at = when {
            activeOverlay != upcoming -> 0L
            voiceFinished -> overlay.leadMs
            else -> voicePlayer?.takeIf { it.currentMediaItem?.mediaId == overlay.voiceUri }?.currentPosition?.plus(lateMs)
                ?: overlay.preRollMs
        }.coerceIn(0, overlay.leadMs - 1)
        note("skipped ${secs(skippedMs)} of silence at the end of the previous song")
        main.seekTo(nextIndex, at)
    }

    /**
     * Keeps the voice on the main player's clock across the pre-rolled fade-out, the break item and the
     * target song. The voice talks only while that clock moves: EXO stays READY with a frozen clock at
     * the end of the break item while a slow song loads, and a voice running through that wait would
     * talk over silence and then run ahead of the intro it was timed to. A voice that starts late is
     * never jumped ahead to catch up, which would drop words and restart its slow start: see [catchUp].
     */
    private suspend fun followSongClock(main: ExoPlayer, voice: ExoPlayer, breakId: String, overlay: BreakOverlay) {
        var last = -1L
        var lastKey: ItemKey? = null
        var waitingSince: Long? = null
        var dueSince: Long? = null
        var heldMs = 0L
        while (true) {
            val currentKey = main.currentMediaItem?.mediaId?.let(::key)
            val scheduled = overlayVoicePositionMs(breakId, overlay, currentKey, main.currentPosition, songDurationMs(main)) ?: break
            val target = (scheduled - lateMs).coerceAtLeast(0)
            if (target >= overlay.voiceMs + VOICE_OVERRUN_MS) {
                finishOverlay("finished")
                return
            }
            // A new item's clock restarts, so it counts as moving until the next tick.
            val running = main.isPlaying && (scheduled > last || currentKey != lastKey)
            last = scheduled
            lastKey = currentKey
            voice.playWhenReady = running
            val now = SystemClock.elapsedRealtime()
            val at = voice.currentPosition
            if (running && !voice.isPlaying && at - target > VOICE_DRIFT_MS) {
                voice.seekTo(target)
            } else if (running) {
                val catchUp = catchUp(overlay, currentKey, target - at, lateMs, mayHold = heldMs < MAX_VOICE_HOLD_MS)
                lateMs += catchUp.absorbMs
                if (catchUp.holdMs > 0) {
                    heldMs += catchUp.holdMs
                    last = -1
                    main.seekTo((main.currentPosition - catchUp.holdMs).coerceAtLeast(0))
                }
                if (catchUp.skipVoice) {
                    note("skipped ahead from ${secs(at)} to ${secs(target)}: it was too late for the vocals")
                    voice.seekTo(target)
                }
            }
            if (voice.isPlaying) {
                dueSince?.let { if (now - it > VOICE_DRIFT_MS) note("audio began ${secs(now - it)} late, at ${secs(at)}") }
                dueSince = Long.MAX_VALUE
            } else if (running && dueSince == null) {
                dueSince = now
            }
            if (running) {
                waitingSince?.let { if (now - it >= 300) note("waited ${secs(now - it)} at ${secs(target)} for the song to play") }
                waitingSince = null
            } else if (main.playWhenReady && waitingSince == null) {
                waitingSince = now
            }
            delay(50)
        }
        // The voice is no longer due where playback is: let the overlay follow (stop it, or pick it up again).
        currentCoroutineContext().ensureActive()
        voiceClockJob = null
        syncOverlay()
    }

    private fun prepareNextVoice(main: ExoPlayer) {
        val nextIndex = main.currentMediaItemIndex + 1
        val nextBreak = if (nextIndex < main.mediaItemCount) {
            main.getMediaItemAt(nextIndex).localConfiguration?.tag as? PlanItem.Break
        } else null
        val uri = nextBreak?.overlay?.voiceUri
        if (uri != null) prepareVoice(uri) else stopVoice()
    }

    private fun finishOverlay(reason: String) {
        val overlay = activeOverlay?.overlay ?: return
        if (voiceFinished) return
        val at = voicePlayer?.takeIf { it.mediaItemCount > 0 }?.currentPosition
        note(if (reason == "finished") "finished at ${secs(at)} of ${secs(overlay.voiceMs)}"
            else "stopped at ${secs(at)} of ${secs(overlay.voiceMs)}: $reason")
        voiceFinished = true
        stopVoice()
        rampStartedAt = SystemClock.elapsedRealtime()
        updateVolumeRamp()
        player?.let(::prepareNextVoice)
    }

    private fun updateVolumeRamp() {
        rampJob?.cancel()
        applyOverlayVolume()
        rampJob = if (rampStartedAt != null) scope.launch {
            while (rampStartedAt != null) {
                delay(20)
                applyOverlayVolume()
            }
        } else null
    }

    private fun applyOverlayVolume() {
        val progress = rampStartedAt?.let { ((SystemClock.elapsedRealtime() - it) / 1_000f).coerceAtMost(1f) }
            ?: if (activeOverlay != null && !voiceFinished) 0f else 1f
        if (progress == 1f) rampStartedAt = null
        // The fade-out under a pre-rolled voice keeps its own level.
        player?.volume = overlayMainVolume(volume, activeOverlay?.overlay?.duckPercent ?: 100, if (preRolling) 1f else progress)
    }

    override suspend fun seekToItem(key: ItemKey, positionMs: Long) = commands.withLock {
        val p = player ?: return@withLock
        val index = (0 until p.mediaItemCount).firstOrNull { key(p.getMediaItemAt(it).mediaId) == key } ?: return@withLock
        p.seekTo(index, positionMs)
        if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) p.prepare()
        syncOverlay(allowRewind = true)
    }
    override suspend fun play() = commands.withLock {
        val p = player ?: return@withLock
        byPlayer = false
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
        syncOverlay()
    }
    override suspend fun pause() = commands.withLock { byPlayer = false; player?.pause(); syncOverlay() }
    override suspend fun seekTo(key: ItemKey, ms: Long) = commands.withLock {
        val p = player ?: return@withLock
        if (p.currentMediaItem?.let { key(it.mediaId) } != key) return@withLock
        p.seekTo(ms)
        syncOverlay(allowRewind = true)
    }
    override suspend fun setVolume(effectivePercent: Int) = commands.withLock {
        volume = effectivePercent / 100f
        voicePlayer?.volume = volume
        updateVolumeRamp()
    }
    override suspend fun setRepeatOne(key: ItemKey?) = commands.withLock { repeatKey = key; applyRepeat() }
    private fun applyRepeat() {
        val p = player ?: return
        val loops = repeatKey != null && p.currentMediaItem?.let { key(it.mediaId) } == repeatKey
        p.repeatMode = if (loops) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }
    override suspend fun stop(): Boolean = commands.withLock {
        retryJob?.cancel(); prefetchJob?.cancel(); prefetchedUid = null
        changing = true
        try {
            activeOverlay = null
            voiceFinished = false
            preRolling = false
            lateMs = 0
            endingWatch?.cancel()
            endingWatch = null
            stopVoice()
            voicePlayer?.release()
            voicePlayer = null
            rampStartedAt = null
            updateVolumeRamp()
            player?.stop(); player?.clearMediaItems(); run = null
        } finally { changing = false }
        true
    }
    private fun note(text: String) {
        mutableEvents.tryEmit(BackendEvent.BreakVoice(loadId, "DJ voice $text"))
    }
    private fun secs(ms: Long?) = ms?.let { String.format(java.util.Locale.ROOT, "%.1f s", it / 1000.0) } ?: "?"

    override fun positionMs(): Long = player?.currentPosition ?: 0
    override fun durationMs(): Long = player?.duration?.takeIf { it != C.TIME_UNSET } ?: 0
    private fun key(id: String): ItemKey? = if (id.startsWith("dj-filler:")) ItemKey.Break(id.removePrefix("dj-filler:")) else id.toLongOrNull()?.let(ItemKey::Song)
    @OptIn(UnstableApi::class)
    private fun toMediaItem(item: PlanItem): MediaItem = when (item) {
        is PlanItem.Song -> MediaItem.Builder().setMediaId(item.entry.uid.toString()).setUri(item.entry.streamUri())
            .setCustomCacheKey(item.entry.songCacheKey())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(item.entry.track.title).setArtist(item.entry.track.artist).setAlbumTitle(item.entry.track.album).build()).build()
        is PlanItem.Break -> MediaItem.Builder().setMediaId("dj-filler:${item.breakId}").setUri(item.audioUri).setTag(item)
            .setMediaMetadata(MediaMetadata.Builder().setTitle("AnyPlayer DJ").build()).build()
    }
}

internal fun PlanItem.key(): ItemKey = when (this) {
    is PlanItem.Song -> ItemKey.Song(entry.uid)
    is PlanItem.Break -> ItemKey.Break(breakId)
}
