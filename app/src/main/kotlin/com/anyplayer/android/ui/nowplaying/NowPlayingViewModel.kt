package com.anyplayer.android.ui.nowplaying

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anyplayer.android.core.model.BackendKind
import com.anyplayer.android.core.model.PlaybackStateType
import com.anyplayer.android.core.model.QueueState
import com.anyplayer.android.core.model.RepeatMode
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.backendFor
import com.anyplayer.android.dj.DjController
import com.anyplayer.android.dj.introTrackKey
import com.anyplayer.android.playback.PlaybackEngine
import com.anyplayer.android.playback.PlayerState
import com.anyplayer.android.playback.backend.ItemKey
import com.anyplayer.android.ui.components.ComputeDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@Immutable
data class NowPlayingUi(
    val title: String = "—",
    val artist: String = "—",
    val imageUrl: String? = null,
    /** True while an AI DJ break plays (title shows "AnyPlayer DJ"). */
    val djBreak: Boolean = false,
    val status: PlaybackStateType = PlaybackStateType.IDLE,
    val disabledReason: String? = null,
    val error: String? = null,
    val durationMs: Long = 0,
    /** Position anchor; the ticker re-reads the engine whenever it moves (seek, play/pause, track). */
    val anchorPositionMs: Long = 0,
    val anchorElapsedMs: Long = 0,
    val canSeek: Boolean = false,
    /** The song or DJ break the position belongs to. */
    val item: ItemKey? = null,
    val volume: Int = 100,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF,
    val queue: QueueUi = QueueUi(),
    val cleanIntro: CleanIntroUi? = null,
) {
    val isPlaying: Boolean get() = status == PlaybackStateType.PLAYING
}

@Immutable
data class CleanIntroUi(val track: Track, val excluded: Boolean, val manualOnsetMs: Long? = null)

private data class QueueHeader(val track: Track?, val shuffle: Boolean, val repeat: RepeatMode)

@HiltViewModel
class NowPlayingViewModel @Inject constructor(
    private val engine: PlaybackEngine,
    private val dj: DjController,
    @ComputeDispatcher computeDispatcher: CoroutineDispatcher,
) : ViewModel() {

    /** Queue content the cached rows were built from; only touched by the [queueUi] collector. */
    private var rowSource: Pair<QueueState, List<QueueRowUi>>? = null

    /** Built off-main when the queue content or cursor (or the DJ hint) changes; rows are rebuilt only for new content. */
    private val queueUi = combine(
        engine.queue.distinctUntilChanged { old, new ->
            old.contentVersion == new.contentVersion && old.cursor == new.cursor
        },
        combine(dj.showEntriesInQueue, dj.songsAway, dj.preparationStatus, dj.breakShape) { show, away, status, shape ->
            DjQueueHint(show, away, status, shape)
        },
    ) { queue, hint -> QueueUiBuilder.build(queue, hint, rowsFor(queue)) }
        .flowOn(computeDispatcher)

    private fun rowsFor(queue: QueueState): List<QueueRowUi> {
        val cached = rowSource
        if (cached != null && cached.first.entries === queue.entries && cached.first.order === queue.order) return cached.second
        return QueueUiBuilder.rows(queue).also { rowSource = queue to it }
    }

    private val queueHeader = engine.queue
        .map { QueueHeader(it.current?.track, it.shuffle, it.repeat) }
        .distinctUntilChanged()

    private val headerWithIntro = combine(queueHeader, dj.enabled, dj.blendIntros, dj.exclusions, dj.manualOnsets) {
            header, enabled, blend, exclusions, onsets ->
        val intro = header.track?.takeIf { enabled && blend && backendFor(it) == BackendKind.EXO }?.let { track ->
            val key = introTrackKey(track)
            CleanIntroUi(track, exclusions.any { it.trackKey == key }, onsets.firstOrNull { it.trackKey == key }?.vocalOnsetMs)
        }
        header to intro
    }

    private val mutableVocalStart = MutableStateFlow<VocalStartUi?>(null)
    val vocalStart: StateFlow<VocalStartUi?> = mutableVocalStart.asStateFlow()
    private var detection: Job? = null

    val state: StateFlow<NowPlayingUi> = combine(headerWithIntro, engine.player, queueUi) { (header, intro), player, queue ->
        buildUi(header, player, queue, intro)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NowPlayingUi())

    private fun buildUi(header: QueueHeader, player: PlayerState, queue: QueueUi, intro: CleanIntroUi?): NowPlayingUi {
        val dj = player.activeBreak
        val track = header.track
        return NowPlayingUi(
            title = if (dj != null) DJ_TITLE else track?.title ?: "—",
            artist = if (dj != null) "—" else track?.artist?.ifBlank { null } ?: "—",
            imageUrl = if (dj != null) null else track?.imageUrl,
            djBreak = dj != null,
            status = player.status,
            disabledReason = player.disabledReason,
            error = player.error,
            durationMs = dj?.durationMs ?: player.durationMs,
            anchorPositionMs = player.anchorPositionMs,
            anchorElapsedMs = player.anchorElapsedRealtimeMs,
            canSeek = (dj != null || track != null) && (dj?.durationMs ?: player.durationMs) > 0,
            item = player.currentItem,
            volume = player.volume,
            shuffle = header.shuffle,
            repeat = header.repeat,
            queue = queue,
            cleanIntro = intro.takeIf { dj == null },
        )
    }

    /** Extrapolated position; read by the position ticker, never stored in state. */
    fun positionMs(): Long = engine.positionMs()

    fun toggleCleanIntro(intro: CleanIntroUi) = dj.setIntroExcluded(intro.track, !intro.excluded)

    /** Opens the editor prefilled with the manual vocal start, else the current position, and loads the detected one. */
    fun openVocalStart(intro: CleanIntroUi) {
        detection?.cancel()
        val track = intro.track
        mutableVocalStart.value = VocalStartUi(track, intro.manualOnsetMs ?: engine.positionMs().coerceAtLeast(0),
            manual = intro.manualOnsetMs != null)
        detection = viewModelScope.launch {
            val detected = dj.introTiming(track)?.analyzedOnsetMs
            mutableVocalStart.update { ui -> if (ui?.track == track) ui.copy(detectedMs = detected, detecting = false) else ui }
        }
    }

    fun saveVocalStart(text: String) {
        val ui = mutableVocalStart.value ?: return
        val ms = parseVocalStart(text) ?: return
        dj.setManualOnset(ui.track, ms)
        closeVocalStart()
    }

    fun clearVocalStart() {
        val ui = mutableVocalStart.value ?: return
        dj.clearManualOnset(introTrackKey(ui.track))
        closeVocalStart()
    }

    fun closeVocalStart() {
        detection?.cancel()
        mutableVocalStart.value = null
    }

    fun togglePlayPause() = engine.togglePlayPause()

    fun next() = engine.next()

    fun previous() = engine.previous()

    /** [item]: the song or break the position was chosen in. */
    fun seekTo(positionMs: Long, item: ItemKey? = null) = engine.seekTo(positionMs, item = item)

    fun setVolume(percent: Int) = engine.setVolume(percent.coerceIn(0, 100))

    fun toggleShuffle() = engine.setShuffle(!engine.queue.value.shuffle)

    fun setRepeat(mode: RepeatMode) = engine.setRepeat(mode)

    fun playEntry(uid: Long) = engine.playEntry(uid)
}
