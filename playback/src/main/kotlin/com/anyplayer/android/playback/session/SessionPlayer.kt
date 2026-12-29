package com.anyplayer.android.playback.session

import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import com.anyplayer.android.core.model.*
import com.anyplayer.android.playback.PlaybackEngine
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlin.math.abs

/** A paged play-order projection; no decoder and no position polling. */
@OptIn(UnstableApi::class)
class SessionPlayer(private val engine: PlaybackEngine) : SimpleBasePlayer(Looper.getMainLooper()) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var itemData = HashMap<Long, MediaItemData>()
    /** What [itemData] was made of. */
    private var itemTracks = HashMap<Long, Track>()
    private var version = -1L
    private var start = 0
    private var end = -1
    private var window = emptyList<MediaItemData>()
    private var breakId: String? = null
    private var breakDuration = -1L
    private var cachedCurrentDuration = -1L
    private var cachedCurrentUid: Long? = null
    private var lastAnchorUid: Long? = null
    private var lastAnchorPositionMs = 0L
    private var lastAnchorElapsedMs = 0L
    private var lastAnchorPlaying = false
    init { scope.launch { combine(engine.queue, engine.player) { _, _ -> }.collect { invalidateState() } } }
    override fun getState(): State {
        val q = engine.queue.value; val p = engine.player.value
        val builder = State.Builder().setAvailableCommands(COMMANDS)
        val current = q.current
        if (current == null) {
            if (window.isNotEmpty()) {
                itemData = HashMap()
                itemTracks = HashMap()
                window = emptyList()
                end = -1
                cachedCurrentUid = null
                lastAnchorUid = null
            }
            return builder.setPlaybackState(Player.STATE_IDLE).build()
        }
        val activeBreak = p.activeBreak
        val first = (q.cursor - 10).coerceAtLeast(0)
        val last = (q.cursor + 50).coerceAtMost(q.order.lastIndex)
        if (version != q.contentVersion || start != first || end != last) {
            start = first
            end = last
            version = q.contentVersion
            val previousData = itemData
            val previousTracks = itemTracks
            itemData = HashMap()
            itemTracks = HashMap()
            window = (start..end).map { index ->
                val entry = q.entryAt(index)
                itemTracks[entry.uid] = entry.track
                val known = previousData[entry.uid]?.takeIf { previousTracks[entry.uid] == entry.track }
                // Its known length has to be put in again.
                if (known == null && entry.uid == cachedCurrentUid) cachedCurrentUid = null
                (known ?: entry.toMediaItemData()).also { itemData[entry.uid] = it }
            }
            breakId = null
        }
        if (cachedCurrentUid != p.currentUid || cachedCurrentDuration != p.durationMs) {
            cachedCurrentUid = p.currentUid; cachedCurrentDuration = p.durationMs
            if (p.activeBreak == null && p.durationMs > 0) {
                val updated = MediaItemData.Builder(current.uid).setMediaItem(itemData.getValue(current.uid).mediaItem)
                    .setDurationUs(p.durationMs * 1000).setIsSeekable(true).build()
                itemData[current.uid] = updated
                window = window.map { if (it.uid == current.uid) updated else it }
            }
        }
        if (breakId != activeBreak?.breakId || breakDuration != (activeBreak?.durationMs ?: -1L)) {
            window = (start..end).map { itemData.getValue(q.entryAt(it).uid) }
            breakId = activeBreak?.breakId; breakDuration = activeBreak?.durationMs ?: -1
            activeBreak?.let {
                val id = "dj-filler:${it.breakId}"
                val item = MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle("AnyPlayer DJ").setIsPlayable(true).setIsBrowsable(false).build()).build()
                val dj = MediaItemData.Builder(id).setMediaItem(item).setIsSeekable(true)
                    .setDurationUs(it.durationMs.takeIf { d -> d > 0 }?.times(1000) ?: C.TIME_UNSET).build()
                val insertion = (q.cursor - start + 1).coerceIn(0, window.size)
                window = window.toMutableList().apply { add(insertion, dj) }
            }
        }
        val currentUid = if (activeBreak != null) "dj-filler:${activeBreak.breakId}" else current.uid
        val currentIndex = window.indexOfFirst { it.uid == currentUid }
        // Engine-originated seeks (UI, sync, restart-on-previous) only move the anchor, which SimpleBasePlayer cannot see
        // through the position supplier; report a seek discontinuity when the anchor jumps within the same item.
        if (p.anchorPositionMs != lastAnchorPositionMs || p.anchorElapsedRealtimeMs != lastAnchorElapsedMs || p.currentUid != lastAnchorUid) {
            val predicted = lastAnchorPositionMs + if (lastAnchorPlaying) p.anchorElapsedRealtimeMs - lastAnchorElapsedMs else 0
            if (p.currentUid == lastAnchorUid && activeBreak == null && abs(p.anchorPositionMs - predicted) > SEEK_TOLERANCE_MS) {
                builder.setPositionDiscontinuity(Player.DISCONTINUITY_REASON_SEEK, p.anchorPositionMs)
            }
            lastAnchorUid = p.currentUid; lastAnchorPositionMs = p.anchorPositionMs; lastAnchorElapsedMs = p.anchorElapsedRealtimeMs
        }
        lastAnchorPlaying = p.status == PlaybackStateType.PLAYING
        return builder.setPlaylist(window).setCurrentMediaItemIndex(currentIndex.coerceAtLeast(0))
            .setPlayWhenReady(p.playRequested, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(when {
                p.status == PlaybackStateType.ERROR || p.status == PlaybackStateType.IDLE -> Player.STATE_IDLE
                p.status == PlaybackStateType.BUFFERING || p.playRequested && p.status != PlaybackStateType.PLAYING -> Player.STATE_BUFFERING
                else -> Player.STATE_READY
            })
            .setPlayerError(if (p.status == PlaybackStateType.ERROR) PlaybackException(p.error ?: "Playback failed", null, PlaybackException.ERROR_CODE_UNSPECIFIED) else null)
            .setShuffleModeEnabled(q.shuffle)
            .setRepeatMode(when (q.repeat) { RepeatMode.OFF -> Player.REPEAT_MODE_OFF; RepeatMode.ONE -> Player.REPEAT_MODE_ONE; RepeatMode.ALL -> Player.REPEAT_MODE_ALL })
            .setVolume(p.volume / 100f).setContentPositionMs { engine.positionMs() }.build()
    }
    private fun QueueEntry.toMediaItemData(): MediaItemData = MediaItemData.Builder(uid).setMediaItem(toMediaItem())
        .setDurationUs(track.durationMs?.takeIf { it > 0 }?.times(1000) ?: C.TIME_UNSET).setIsSeekable(true).build()
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) engine.play() else engine.pause(); return Futures.immediateVoidFuture()
    }
    override fun handleStop(): ListenableFuture<*> { engine.pause(); return Futures.immediateVoidFuture() }
    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> { engine.setShuffle(shuffleModeEnabled); return Futures.immediateVoidFuture() }
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        engine.setRepeat(when (repeatMode) { Player.REPEAT_MODE_ONE -> RepeatMode.ONE; Player.REPEAT_MODE_ALL -> RepeatMode.ALL; else -> RepeatMode.OFF })
        return Futures.immediateVoidFuture()
    }
    override fun handleSetVolume(volume: Float): ListenableFuture<*> { engine.setVolume((volume * 100).toInt()); return Futures.immediateVoidFuture() }
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val position = if (positionMs == C.TIME_UNSET) 0 else positionMs
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> engine.next()
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> engine.previous()
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> engine.seekTo(position)
            else -> when (val uid = window.getOrNull(mediaItemIndex)?.uid) {
                is Long -> {
                    val action = engine.queue.value.itemSeek(uid, positionMs.takeUnless { it == C.TIME_UNSET }, engine.player.value.activeBreak != null)
                    if (action != ItemSeek.SEEK) engine.playEntry(uid)
                    if (action != ItemSeek.PLAY_ENTRY) engine.seekTo(position)
                }
                is String -> engine.seekTo(position)
            }
        }
        return Futures.immediateVoidFuture()
    }
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        val q = engine.queue.value
        val ids = QueueMediaIds(q)
        val resolved = mediaItems.mapNotNull { ids.resolve(it.mediaId) }
        if (resolved.isNotEmpty() && resolved.map { it.uid }.toSet() != q.entries.map { it.uid }.toSet()) {
            val selection = q.withWholeBlocks(resolved, startIndex)
            val position = selection.positionFor(resolved[startIndex.coerceIn(resolved.indices)], startPositionMs)
            engine.setQueue(selection.entries.map { it.track }, selection.startIndex, autoPlay = false, links = selection.links)
            if (position != C.TIME_UNSET) engine.seekTo(position)
        }
        return Futures.immediateVoidFuture()
    }
    override fun handleRelease(): ListenableFuture<*> { scope.cancel(); return Futures.immediateVoidFuture() }
    companion object {
        private const val SEEK_TOLERANCE_MS = 1000L
        private val COMMANDS = Player.Commands.Builder().addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA, Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_SET_VOLUME, Player.COMMAND_GET_VOLUME, Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS).build()
    }
}

fun QueueEntry.toMediaItem(): MediaItem {
    // Every media app on the device can read these, and the session's own picture loader signs in by itself.
    val track = track.withoutCredentials()
    return MediaItem.Builder().setMediaId(uid.toString()).apply { track.url?.let { setUri(it) } }
        .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist).setAlbumTitle(track.album)
            .setArtworkUri(track.imageUrl?.toUri()).setIsBrowsable(false).setIsPlayable(true).build()).build()
}
