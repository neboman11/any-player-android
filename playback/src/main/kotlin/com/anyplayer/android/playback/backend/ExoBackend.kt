package com.anyplayer.android.playback.backend

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.media3.common.*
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
    private var repeatOne = false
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
    private var preRollWatch: Job? = null
    private var preRollWatchId: String? = null

    /** Position of the talk-over voice while it speaks; read on the main thread. */
    @VisibleForTesting val overlayVoicePositionMs: Long?
        get() = voicePlayer?.takeIf { activeOverlay != null && !voiceFinished && it.mediaItemCount > 0 }?.currentPosition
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
    private suspend fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val factory = cache.factory()
        return ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(factory))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_NETWORK).build().also {
                it.volume = volume
                it.repeatMode = if (repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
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
            if (existing != null) {
                p.seekTo(existing, positionMs)
                updateTimeline(run, target)
            } else {
                val end = minOf(startIndex + 2, run.items.size)
                p.setMediaItems(run.items.subList(startIndex, end).map(::toMediaItem), 0, positionMs)
            }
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
    private fun updateTimeline(run: Run, currentKey: ItemKey) {
        val p = player ?: return
        val index = run.items.indexOfFirst { it.key() == currentKey }
        if (index < 0) return
        // Media3 can load every source on its timeline. Drop the played item before adding another.
        val currentIndex = p.currentMediaItemIndex
        if (currentIndex > 0) p.removeMediaItems(0, currentIndex)
        val next = run.items.getOrNull(index + 1)
        if (p.mediaItemCount > 1) {
            if (next != null && key(p.getMediaItemAt(1).mediaId) == next.key()) return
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
        prefetchJob = next?.let { scope.launch { cache.prefetch(it.entry.track) } }
    }
    private fun prepareVoice(uri: String): ExoPlayer {
        val voice = voicePlayer ?: ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), false)
            .build().also {
                voicePlayer = it
                it.volume = volume
                it.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) finishOverlay()
                    }

                    override fun onPlayerError(error: PlaybackException) = finishOverlay()
                })
            }
        if (voice.currentMediaItem?.mediaId != uri) {
            voice.playWhenReady = false
            voice.setMediaItem(MediaItem.Builder().setMediaId(uri).setUri(uri).build())
            voice.prepare()
        }
        return voice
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
        val upcoming = preRollBreak(main, currentKey)
        val remembered = activeOverlay
        val duration = durationMs()
        fun positionOf(item: PlanItem.Break) =
            overlayVoicePositionMs(item.breakId, checkNotNull(item.overlay), currentKey, main.currentPosition, duration)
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
        // Reaching the break item from the fade-out: continue it where the voice already is.
        val handoff = active != null && active == currentBreak && active == remembered && preRolling && !allowRewind
        val nowPreRolling = active != null && preRolls(active)
        if (active != remembered) {
            if (remembered != null) stopVoice()
            rampStartedAt = null
            activeOverlay = active
            voiceFinished = false
        }
        if (active != remembered || nowPreRolling != preRolling) {
            preRolling = nowPreRolling
            updateVolumeRamp()
        }
        watchPreRoll(main, upcoming?.takeIf { it != active })
        if (handoff && active != null) {
            val overlay = checkNotNull(active.overlay)
            val voicePosition = voicePlayer?.takeIf { !voiceFinished && it.currentMediaItem?.mediaId == overlay.voiceUri }
                ?.currentPosition
            preRollHandoffMs(overlay, voicePosition, main.currentPosition)?.let {
                main.seekTo(it)
                return
            }
        }
        if (active != null && position != null && !voiceFinished) {
            val overlay = checkNotNull(active.overlay)
            if (position >= overlay.voiceMs) {
                finishOverlay()
                return
            }
            val voice = prepareVoice(overlay.voiceUri)
            if (voice.playerError != null || voice.playbackState == Player.STATE_ENDED) {
                finishOverlay()
                return
            }
            if (allowRewind && shouldSeekOverlayVoice(position, voice.currentPosition, allowRewind = true)) voice.seekTo(position)
            if (!main.playWhenReady) {
                voice.playWhenReady = false
                voiceClockJob?.cancel()
                voiceClockJob = null
            } else if (voiceClockJob == null) {
                voiceClockJob = scope.launch { followSongClock(main, voice, active.breakId, overlay) }
            }
        } else {
            prepareNextVoice(main)
        }
    }

    /** The next item's break, when its voice starts during the fade-out of the current song. */
    private fun preRollBreak(main: ExoPlayer, currentKey: ItemKey?): PlanItem.Break? {
        if (currentKey !is ItemKey.Song || main.repeatMode == Player.REPEAT_MODE_ONE) return null
        val nextIndex = main.currentMediaItemIndex + 1
        if (nextIndex >= main.mediaItemCount) return null
        val next = main.getMediaItemAt(nextIndex).localConfiguration?.tag as? PlanItem.Break ?: return null
        val overlay = next.overlay ?: return null
        return next.takeIf { overlay.preRollMs > 0 && overlay.previousUid == currentKey.uid }
    }

    /** Re-syncs the overlay when the playing song reaches [upcoming]'s head start. */
    private fun watchPreRoll(main: ExoPlayer, upcoming: PlanItem.Break?) {
        if (upcoming == null || !main.playWhenReady) {
            preRollWatch?.cancel()
            preRollWatch = null
            return
        }
        if (preRollWatch?.isActive == true && preRollWatchId == upcoming.breakId) return
        preRollWatch?.cancel()
        preRollWatchId = upcoming.breakId
        val preRollMs = checkNotNull(upcoming.overlay).preRollMs
        preRollWatch = scope.launch {
            while (true) {
                val duration = durationMs()
                val wait = if (duration > 0) duration - preRollMs - main.currentPosition else 1_000
                if (duration > 0 && wait <= 0) break
                delay(wait.coerceIn(20, 1_000))
            }
            preRollWatch = null
            syncOverlay()
        }
    }

    /**
     * Keeps the voice on the main player's clock across the pre-rolled fade-out, the break item and the
     * target song. The voice talks only while that clock moves: EXO stays READY with a frozen clock at
     * the end of the break item while a slow song loads, and a voice running through that wait would
     * talk over silence and then run ahead of the intro it was timed to. Also enforces the cutoff if the
     * voice itself stalls.
     */
    private suspend fun followSongClock(main: ExoPlayer, voice: ExoPlayer, breakId: String, overlay: BreakOverlay) {
        var last = -1L
        var lastKey: ItemKey? = null
        while (currentCoroutineContext().isActive) {
            val currentKey = main.currentMediaItem?.mediaId?.let(::key)
            val target = overlayVoicePositionMs(breakId, overlay, currentKey, main.currentPosition, durationMs()) ?: return
            if (target >= overlay.voiceMs) {
                finishOverlay()
                return
            }
            // A new item's clock restarts, so it counts as moving until the next tick.
            val running = main.isPlaying && (target > last || currentKey != lastKey)
            last = target
            lastKey = currentKey
            if (running && shouldSeekOverlayVoice(target, voice.currentPosition, allowRewind = !voice.isPlaying)) {
                voice.seekTo(target)
            }
            voice.playWhenReady = running
            delay(50)
        }
    }

    private fun prepareNextVoice(main: ExoPlayer) {
        val nextIndex = main.currentMediaItemIndex + 1
        val nextBreak = if (nextIndex < main.mediaItemCount) {
            main.getMediaItemAt(nextIndex).localConfiguration?.tag as? PlanItem.Break
        } else null
        val uri = nextBreak?.overlay?.voiceUri
        if (uri != null) prepareVoice(uri) else stopVoice()
    }

    private fun finishOverlay() {
        if (activeOverlay == null || voiceFinished) return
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
    override suspend fun seekTo(ms: Long) = commands.withLock { player?.seekTo(ms); syncOverlay(allowRewind = true) }
    override suspend fun setVolume(effectivePercent: Int) = commands.withLock {
        volume = effectivePercent / 100f
        voicePlayer?.volume = volume
        updateVolumeRamp()
    }
    override suspend fun setRepeatOne(on: Boolean) = commands.withLock { repeatOne = on; player?.repeatMode = if (on) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF; Unit }
    override suspend fun stop() = commands.withLock {
        retryJob?.cancel(); prefetchJob?.cancel(); prefetchedUid = null
        changing = true
        try {
            activeOverlay = null
            voiceFinished = false
            preRolling = false
            preRollWatch?.cancel()
            preRollWatch = null
            stopVoice()
            voicePlayer?.release()
            voicePlayer = null
            rampStartedAt = null
            updateVolumeRamp()
            player?.stop(); player?.clearMediaItems(); run = null
        } finally { changing = false }
    }
    override fun positionMs(): Long = player?.currentPosition ?: 0
    override fun durationMs(): Long = player?.duration?.takeIf { it != C.TIME_UNSET } ?: 0
    private fun key(id: String): ItemKey? = if (id.startsWith("dj-filler:")) ItemKey.Break(id.removePrefix("dj-filler:")) else id.toLongOrNull()?.let(ItemKey::Song)
    private fun toMediaItem(item: PlanItem): MediaItem = when (item) {
        is PlanItem.Song -> MediaItem.Builder().setMediaId(item.entry.uid.toString()).setUri(item.entry.track.url)
            .setCustomCacheKey("${item.entry.track.source}:${item.entry.track.id}")
            .setMediaMetadata(MediaMetadata.Builder().setTitle(item.entry.track.title).setArtist(item.entry.track.artist).setAlbumTitle(item.entry.track.album).build()).build()
        is PlanItem.Break -> MediaItem.Builder().setMediaId("dj-filler:${item.breakId}").setUri(item.audioUri).setTag(item)
            .setMediaMetadata(MediaMetadata.Builder().setTitle("AnyPlayer DJ").build()).build()
    }
}

internal fun PlanItem.key(): ItemKey = when (this) {
    is PlanItem.Song -> ItemKey.Song(entry.uid)
    is PlanItem.Break -> ItemKey.Break(breakId)
}
