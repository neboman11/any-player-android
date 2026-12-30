package com.anyplayer.android.playback.backend

import com.anyplayer.android.core.model.BackendKind
import com.anyplayer.android.core.model.Run
import kotlinx.coroutines.flow.Flow

/** Identifies a plan item independent of its index: a queue entry uid or a DJ break id. */
sealed interface ItemKey {
    data class Song(val uid: Long) : ItemKey
    data class Break(val breakId: String) : ItemKey
}

/** Every event carries the [loadId] of the load that produced it; the engine drops stale ones. */
sealed interface BackendEvent {
    val loadId: Long

    data class ItemStarted(override val loadId: Long, val key: ItemKey) : BackendEvent
    /** [isPlaying] false with [byPlayer] true = pause originated outside the engine (focus loss, noisy, external Spotify pause). */
    data class PlayingChanged(override val loadId: Long, val isPlaying: Boolean, val buffering: Boolean, val byPlayer: Boolean) : BackendEvent
    /** Position jumped or drifted; the engine re-anchors from [positionMs]. */
    data class PositionDiscontinuity(override val loadId: Long, val positionMs: Long, val durationMs: Long) : BackendEvent
    /** The run finished. [throughUid] identifies a stop point the device is known to have passed without showing each item. */
    data class RunEnded(override val loadId: Long, val throughUid: Long? = null) : BackendEvent
    data class Error(override val loadId: Long, val key: ItemKey?, val message: String) : BackendEvent
    data class Notice(override val loadId: Long, val message: String) : BackendEvent
    /** A diagnostic note about a break's voice; delivered whatever the current load. */
    data class BreakVoice(override val loadId: Long, val note: String) : BackendEvent
}

/**
 * Plays one [Run] at a time; the engine owns the order. Commands are serialized per backend and
 * never cancelled half-way; results of superseded loads are discarded via [loadId].
 */
interface PlaybackBackend {
    val kind: BackendKind
    val events: Flow<BackendEvent>

    suspend fun load(loadId: Long, run: Run, startIndex: Int, positionMs: Long, playWhenReady: Boolean)
    /**
     * The upcoming part of the run changed while [currentKey] keeps playing. EXO edits the
     * timeline after the current item; SPOTIFY sets a stop point or reloads (design §12.3).
     */
    suspend fun updateUpcoming(loadId: Long, run: Run, currentKey: ItemKey)
    /**
     * The song playing as [from] now counts as [key], another copy of it, and [run] tells what follows there.
     * Must not interrupt it, even if the backend then has to end the run after it. False, and nothing changes, unless
     * the player certainly is at [from]; if it has moved on, its [BackendEvent.ItemStarted] tells where it is.
     */
    suspend fun moveToCopy(loadId: Long, run: Run, from: ItemKey, key: ItemKey): Boolean
    /** Moves to another item of the already loaded run without rebuilding it. */
    suspend fun seekToItem(key: ItemKey, positionMs: Long)
    suspend fun play()
    suspend fun pause()
    /** Ignored when [key] is no longer the playing item. */
    suspend fun seekTo(key: ItemKey, ms: Long)
    suspend fun setVolume(effectivePercent: Int)
    /** Loops [key] while it is the playing item; null ends any loop. */
    suspend fun setRepeatOne(key: ItemKey?)
    /** False while the output may still be audible, so that calling it again can help. */
    suspend fun stop(): Boolean
    fun positionMs(): Long
    fun durationMs(): Long
}
