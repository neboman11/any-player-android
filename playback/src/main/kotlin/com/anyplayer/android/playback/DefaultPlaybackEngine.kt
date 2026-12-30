package com.anyplayer.android.playback

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.auth.AuthRepository
import com.anyplayer.android.data.providers.StreamLookup
import com.anyplayer.android.data.settings.PlayerSettingsStore
import com.anyplayer.android.feature.playback.service.AnyPlayerMediaLibraryService
import com.anyplayer.android.playback.backend.*
import com.anyplayer.android.playback.persistence.*
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/** Main-confined intent reducer with a single, non-cancelling backend command consumer. */
@Singleton
class DefaultPlaybackEngine internal constructor(
    private val backends: Map<BackendKind, PlaybackBackend>,
    private val auth: AuthRepository,
    private val persistence: PlaybackPersistence,
    private val settings: PlayerSettingsStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val startService: () -> Unit,
    private val streams: StreamLookup,
) : PlaybackEngine {
    @Inject constructor(
        @ApplicationContext context: Context,
        backends: Map<BackendKind, @JvmSuppressWildcards PlaybackBackend>,
        auth: AuthRepository,
        persistence: RoomPlaybackPersistence,
        settings: PlayerSettingsStore,
        streams: StreamLookup,
    ) : this(backends, auth, persistence, settings,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), SystemClock::elapsedRealtime,
        { if (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            try { context.startService(Intent(context, AnyPlayerMediaLibraryService::class.java)) }
            catch (_: IllegalStateException) { /* Media3 reports a resumable notification if FGS is denied. */ }
        } }, streams)

    private val mutableQueue = MutableStateFlow(QueueState())
    override val queue = mutableQueue.asStateFlow()
    private val mutablePlayer = MutableStateFlow(PlayerState())
    override val player = mutablePlayer.asStateFlow()
    private val mutableEvents = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 128)
    override val events = mutableEvents.asSharedFlow()
    private val mutableChanges = MutableSharedFlow<EngineChange>(extraBufferCapacity = 128)
    override val changes = mutableChanges.asSharedFlow()
    // Mutation delivery cannot drop when a sync push or DJ consumer is temporarily slow.
    private val eventMessages = Channel<EngineEvent>(Channel.UNLIMITED)
    private val changeMessages = Channel<EngineChange>(Channel.UNLIMITED)
    private val restored = CompletableDeferred<Unit>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val cursors = Channel<QueueState>(Channel.CONFLATED)
    private var lastCursorVersion = -1L
    private var lastCursorUid: Long? = null
    private var uidMapVersion = -1L
    private var uidPositions: Map<Long, Int> = emptyMap()
    /** The last song played to its end: the next player must not start before the last one is silent. */
    private var handingOver = false
    private var generation = 0L
    private var revision = 0L
    private var active: Applied? = null
    private var pending: PendingBreak? = null
    private var breakTarget: Long? = null
    private var breakItem: PendingBreak? = null
    /** Songs added while [breakItem] plays. They follow the block it announces, as if that were current. */
    private var addedDuringBreak = 0
    /** BreakStarted is sent once per break, even when a reload reports the break item again. */
    private var startedBreakId: String? = null
    private var seekSerial = 0L
    private var seekPosition = 0L
    /** The item [seekPosition] belongs to: the player may have moved on before the seek reaches it. */
    private var seekKey: ItemKey? = null
    private var strict = false
    private var lastGateUid: Long? = null
    private var contentWrite: Job? = null
    private var periodicSave: Job? = null
    private var prewarm: Job? = null
    private var warmedUid: Long? = null
    /** Why playback moves on: the user skipped, the song played to its end, or it could not be played. */
    private enum class Advance { SKIP, ENDED, FAILED }
    /** The queue whose last song played to its end; not set by a failure. See [isFinished]. */
    private var finishedQueue: QueueState? = null
    /** The last song of the pair that was next when shuffle was switched on during the current song. */
    private var nextBeforeShuffle: Long? = null
    /** Whether any queue entry has [QueueEntry.lookUpStream]. */
    private var hasLookups = false
    /** Counts queues and connections: the answer to a look-ahead for an earlier one says nothing about this one. */
    private var lookupEpoch = 0
    /** Songs whose stream was asked for ahead of time, and those of them their server no longer has. */
    private val askedStreams = HashSet<SongKey>()
    private val missingStreams = HashSet<SongKey>()
    private var checkedBlock: CheckedBlock? = null
    private data class Applied(val id: Long, val backend: PlaybackBackend, var run: Run,
        var key: ItemKey, var playing: Boolean, var seek: Long, var volume: Int = -1, var repeat: ItemKey? = null,
        var ended: Boolean = false)
    /** Waits for the player to confirm that it still plays the current song, of which [uid] is another copy. */
    private class CopyMove(val uid: Long, val origin: ChangeOrigin, val done: CompletableDeferred<Boolean> = CompletableDeferred())
    private var copyMove: CopyMove? = null
    /** Whether any song of the block at [entries] indices [range] can play while [disconnected] are unavailable. */
    private class CheckedBlock(val entries: List<QueueEntry>, val range: IntRange, val disconnected: Set<SourceType>, val playable: Boolean)

    init {
        backends.values.forEach { backend -> scope.launch { backend.events.collect { event -> onBackendEvent(backend, event) } } }
        scope.launch {
            try {
                val saved = persistence.restore()
                val flags = settings.awaitLoaded()
                mutableQueue.value = withLookups(saved.copy(shuffle = flags.shuffle, repeat = flags.repeat))
                mutablePlayer.value = PlayerState(status = if (saved.current == null) PlaybackStateType.IDLE else PlaybackStateType.PAUSED,
                    currentUid = saved.current?.uid, durationMs = saved.current?.track?.durationMs ?: 0,
                    anchorPositionMs = flags.positionMs, anchorElapsedRealtimeMs = clock(), volume = flags.volume,
                    normalization = flags.normalizationEnabled)
                strict = flags.normalizationStrict
                seekPosition = flags.positionMs
                changed(ChangeOrigin.RESTORE)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                mutablePlayer.value = mutablePlayer.value.copy(error = "Playback restore failed: ${e.message}")
                changed(ChangeOrigin.RESTORE)
            } finally { restored.complete(Unit) }
            // A new token alone changes the connection too, but no profile.
            merge(auth.profiles, streams.connectionChanges).collect {
                forgetLookups()
                refreshLookups()
                enforceGate(); requestReconcile()
            }
        }
        scope.launch {
            restored.await()
            for (ignored in wake) {
                try { reconcile() } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    mutablePlayer.value = mutablePlayer.value.copy(status = PlaybackStateType.ERROR,
                        playRequested = false, error = e.message ?: "Playback failed")
                    changed(ChangeOrigin.USER)
                }
            }
        }
        scope.launch {
            restored.await()
            for (snapshot in cursors) persistence.writeCursor(snapshot)
        }
        scope.launch {
            restored.await()
            settings.awaitLoaded()
            // Turning artist spreading on re-orders what is still to come in the current shuffle.
            settings.settings.map { it.spreadArtistsInShuffle }.distinctUntilChanged().drop(1).filter { it }.collect {
                val next = QueueOps.spreadUpcoming(queue.value, Random.Default, announcedSongs(queue.value))
                if (next != queue.value) { mutableQueue.value = next; validateBreak(); requestReconcile(); changed(ChangeOrigin.USER, true) }
            }
        }
        scope.launch { for (event in eventMessages) mutableEvents.emit(event) }
        scope.launch { for (change in changeMessages) mutableChanges.emit(change) }
    }

    override suspend fun awaitRestored() = restored.await()
    override fun positionMs(): Long {
        val p = player.value
        val position = p.anchorPositionMs + if (p.status == PlaybackStateType.PLAYING) (clock() - p.anchorElapsedRealtimeMs).coerceAtLeast(0) else 0
        return if (p.durationMs > 0) position.coerceAtMost(p.durationMs) else position
    }
    private fun command(block: () -> Unit) { scope.launch { restored.await(); block() } }
    /** A [command] that starts or stops something else than what the last song handed over to. */
    private fun replacing(block: () -> Unit) = command { handingOver = false; block() }
    private fun requestReconcile() { revision++; wake.trySend(Unit) }
    private fun orderPosition(uid: Long): Int {
        val q = queue.value
        if (uidMapVersion != q.contentVersion) {
            uidPositions = q.order.mapIndexed { position, index -> q.entries[index].uid to position }.toMap()
            uidMapVersion = q.contentVersion
        }
        return uidPositions[uid] ?: -1
    }
    private fun invalidateLoad() { finishedQueue = null; generation++; seekSerial++; requestReconcile() }
    private fun changed(origin: ChangeOrigin, content: Boolean = false) {
        changeMessages.trySend(EngineChange(origin, content))
        if (origin != ChangeOrigin.RESTORE) persist(content)
        periodicSave?.cancel()
        periodicSave = if (player.value.playRequested) scope.launch {
            while (isActive) { delay(15_000); saveFlags() }
        } else null
        schedulePrewarm()
    }
    private fun saveFlags() {
        val q = queue.value; val p = player.value; val position = positionMs()
        settings.update { it.copy(shuffle = q.shuffle, repeat = q.repeat, volume = p.volume,
            positionMs = position, normalizationEnabled = p.normalization, normalizationStrict = strict) }
    }
    private fun schedulePrewarm() {
        prewarm?.cancel()
        if (!player.value.playRequested || active?.backend?.kind != BackendKind.EXO) return
        val preparer = backends[BackendKind.SPOTIFY] as? BackendPreparer ?: return
        val q = queue.value
        val run = planPlayableRun(q, q.cursor, pending) ?: return
        val last = run.items.filterIsInstance<PlanItem.Song>().lastOrNull() ?: return
        val after = ended(QueueOps.moveTo(q, last.orderPos))?.takeIf { it.cursor > last.orderPos } ?: return
        val next = planPlayableRun(after, after.cursor, null) ?: return
        if (next.kind != BackendKind.SPOTIFY) return
        val target = (next.items.firstOrNull() as? PlanItem.Song)?.entry ?: return
        if (target.uid == warmedUid) return
        val untilBoundary = (player.value.durationMs - positionMs()).coerceAtLeast(0) +
            run.items.filterIsInstance<PlanItem.Song>().drop(1).sumOf { it.entry.track.durationMs ?: 0 }
        prewarm = scope.launch {
            delay((untilBoundary - 20_000).coerceAtLeast(0))
            warmedUid = target.uid
            scope.launch { preparer.prepare() }
        }
    }
    private fun persist(content: Boolean) {
        saveFlags()
        if (content) {
            contentWrite?.cancel()
            contentWrite = scope.launch {
                delay(500)
                // Once started, commit is never cancelled by a subsequent edit.
                val snapshot = queue.value
                withContext(NonCancellable) { persistence.writeContent(snapshot) }
                cursors.trySend(queue.value)
            }
        } else {
            val snapshot = queue.value
            if (snapshot.contentVersion != lastCursorVersion || snapshot.current?.uid != lastCursorUid) {
                lastCursorVersion = snapshot.contentVersion
                lastCursorUid = snapshot.current?.uid
                cursors.trySend(snapshot)
            }
        }
    }
    private fun anchor(position: Long = positionMs(), duration: Long = player.value.durationMs) {
        mutablePlayer.value = player.value.copy(anchorPositionMs = position.coerceAtLeast(0),
            anchorElapsedRealtimeMs = clock(), durationMs = duration.coerceAtLeast(0))
    }
    private fun gateReason(): String? {
        val q = queue.value
        val source = q.current?.track?.source ?: return null
        return if (if (inPair(q, q.cursor)) isAvailable(source) else isConnected(source)) null else "Playback disabled: ${source.name.lowercase()} is not configured/authenticated. Reconnect it in Settings. Next/Previous still works."
    }
    private fun isConnected(source: SourceType): Boolean =
        try { auth.isSourceConnected(source) } catch (_: Exception) { true }
    /** Whether the songs of [source] in a pair can play. Another device's settings can bring the address of a server without a sign-in. */
    private fun isAvailable(source: SourceType): Boolean = isConnected(source) && (source !in LOOKUP_SOURCES || streams.canLookUp(source))

    private fun enforceGate(): Boolean {
        val reason = gateReason(); val p = player.value; val uid = queue.value.current?.uid
        if (reason == null) lastGateUid = null
        val pause = reason != null && p.playRequested && lastGateUid != uid
        if (pause) { lastGateUid = uid; anchor(); }
        if (p.disabledReason != reason || pause) {
            mutablePlayer.value = player.value.copy(disabledReason = reason,
                playRequested = if (pause) false else player.value.playRequested,
                status = if (pause) PlaybackStateType.PAUSED else player.value.status)
            changed(ChangeOrigin.USER)
        }
        return reason == null
    }
    private fun transport(play: Boolean, origin: ChangeOrigin) {
        val allowed = enforceGate()
        if (play && allowed && active?.ended == true) {
            seekPosition = 0
            anchor(0)
            invalidateLoad()
        }
        anchor()
        mutablePlayer.value = player.value.copy(playRequested = play && allowed,
            status = if (play && allowed) PlaybackStateType.BUFFERING else if (queue.value.current == null) PlaybackStateType.IDLE else PlaybackStateType.PAUSED,
            error = if (player.value.status == PlaybackStateType.ERROR) null else player.value.error)
        if (play && allowed) startService()
        requestReconcile(); changed(origin)
    }
    override fun setQueue(tracks: List<Track>, startIndex: Int, autoPlay: Boolean, origin: ChangeOrigin,
        links: Set<Int>, randomStart: Boolean) = replacing {
        dropBreak()
        forgetLookups()
        mutableQueue.value = withLookups(QueueOps.replace(queue.value, tracks, startIndex, Random.Default,
            randomStart && autoPlay && origin == ChangeOrigin.USER, settings.settings.value.spreadArtistsInShuffle, links,
            startAtBlockHead = origin == ChangeOrigin.USER))
        eventMessages.trySend(EngineEvent.QueueReplaced)
        selectCurrent(0); invalidateLoad(); transport(autoPlay, origin); changed(origin, true)
    }
    override suspend fun moveToCopy(uid: Long, origin: ChangeOrigin): Boolean {
        val move = CopyMove(uid, origin)
        command {
            copyMove?.done?.complete(false)
            copyMove = move
            requestReconcile()
        }
        return move.done.await()
    }
    /** The place of [uid] when it is another copy of the current song. */
    private fun copyPosition(uid: Long): Int? {
        val q = queue.value
        val position = orderPosition(uid).takeIf { it >= 0 && it != q.cursor } ?: return null
        return position.takeIf { q.entryAt(it).track.songKey() == q.current?.track?.songKey() }
    }
    /** The queue only moves once the player has confirmed that it is at the current song: it can have gone on by itself. */
    private suspend fun follow(move: CopyMove) {
        var moved = false
        try {
            val position = copyPosition(move.uid) ?: return
            val from = queue.value.current?.uid
            val applied = active?.takeIf { it.id == generation && !it.ended && breakItem == null }
            if (applied != null) {
                val run = planPlayableRun(QueueOps.moveTo(queue.value, position), position, pending)
                if (run?.kind != applied.backend.kind || applied.key != from?.let(ItemKey::Song)) return
                val key = ItemKey.Song(move.uid)
                if (!applied.backend.moveToCopy(applied.id, run, applied.key, key)) return
                // The user can have started something else, or the song has ended, while the player was asked.
                if (applied.id != generation || queue.value.current?.uid != from) return
                applied.key = key
                applied.run = run
            }
            mutableQueue.value = QueueOps.moveTo(queue.value, copyPosition(move.uid) ?: return)
            mutablePlayer.value = player.value.copy(currentUid = move.uid)
            if (seekKey == from?.let(ItemKey::Song)) seekKey = ItemKey.Song(move.uid)
            if (breakItem != null) { dropBreak(); invalidateLoad() }
            validateBreak(); requestReconcile(); changed(move.origin)
            moved = true
        } finally { move.done.complete(moved) }
    }
    override fun updateTracks(tracks: List<Track>, origin: ChangeOrigin) = command {
        val q = queue.value
        if (tracks.size != q.entries.size || tracks.indices.any { tracks[it].songKey() != q.entries[it].track.songKey() }) return@command
        mutableQueue.value = withLookups(QueueOps.updateTracks(q, tracks) ?: return@command)
        requestReconcile(); changed(origin, true)
    }
    /** Marks the songs whose stream URL their server can be asked for. */
    private fun withLookups(q: QueueState): QueueState {
        val sources = LOOKUP_SOURCES.filterTo(HashSet()) { streams.canLookUp(it) }
        val marks = BooleanArray(q.entries.size) { i -> q.entries[i].track.let { it.source in sources && streams.needsLookup(it) && it.songKey() !in missingStreams } }
        hasLookups = marks.any { it }
        if (marks.indices.all { q.entries[it].lookUpStream == marks[it] }) return q
        return q.copy(entries = q.entries.mapIndexed { i, entry -> if (marks[i] == entry.lookUpStream) entry else entry.copy(lookUpStream = marks[i]) })
    }
    /** Applies [withLookups] to the queue; false when nothing changed. */
    private fun refreshLookups(): Boolean {
        val q = withLookups(queue.value)
        if (q === queue.value) return false
        // The AI DJ has to check its target again. This is no edit of the user, so it is saved but not synced.
        mutableQueue.value = q.copy(contentVersion = q.contentVersion + 1)
        validateBreak(); changed(ChangeOrigin.SYNC, true)
        return true
    }
    /** Finds the streams of the next songs before the player needs them, a few songs per request. */
    private fun lookUpAhead() {
        if (!hasLookups) return
        val q = queue.value
        fun unasked(count: Int) = (q.cursor.coerceAtLeast(0) until minOf(q.cursor + count, q.order.size)).map(q::entryAt)
            .filter { it.lookUpStream }.map { it.track.songKey() }.filter { it !in askedStreams }
        if (unasked(LOOKUP_NEAR).isEmpty()) return
        val songs = unasked(LOOKUP_AHEAD).distinct()
        askedStreams += songs
        val epoch = lookupEpoch
        scope.launch { streams.prepare(songs).let { if (it.isNotEmpty() && epoch == lookupEpoch) skipMissing(it) } }
    }
    private fun forgetLookups() { lookupEpoch++; askedStreams.clear(); missingStreams.clear() }
    /** From now on [songs] are treated like any other song that can't play. */
    private fun skipMissing(songs: Set<SongKey>) {
        missingStreams += songs
        if (!refreshLookups()) return
        val q = queue.value
        val current = q.current
        if (breakItem == null && current != null && current.track.songKey() in songs && !isPlayable(q, q.cursor)) {
            val wrapped = if (q.repeat == RepeatMode.ALL && firstPlayable(q, q.cursor) == null) firstPlayable(q, 0) else null
            if (wrapped != null) mutableQueue.value = QueueOps.moveTo(q, wrapped)
            selectCurrent(0)
            if (wrapped != null) mutablePlayer.value = player.value.copy(error = cantPlay(current))
            invalidateLoad(); transport(player.value.playRequested, ChangeOrigin.USER)
        } else requestReconcile()
    }
    private fun cantPlay(entry: QueueEntry) = "Can't play \"${entry.track.title}\""
    override fun playNext(track: Track) = command {
        val q = queue.value
        val announced = breakTarget?.let(::orderPosition) ?: -1
        mutableQueue.value = withLookups(if (breakItem == null || announced < 0) QueueOps.playNext(q, track) else
            QueueOps.playNext(q.copy(cursor = announced, playNextOffset = addedDuringBreak++), track)
                .copy(cursor = q.cursor, playNextOffset = q.playNextOffset))
        if (player.value.currentUid == null) selectCurrent(0)
        validateBreak(); requestReconcile(); changed(ChangeOrigin.USER, true)
    }
    override fun playEntry(uid: Long, autoPlay: Boolean) = replacing {
        if (orderPosition(uid) >= 0) {
            finishBreak()
            mutableQueue.value = QueueOps.startAtUid(queue.value, uid)
            validateBreak(); selectCurrent(0); invalidateLoad(); transport(autoPlay, ChangeOrigin.USER)
        }
    }
    override fun play(origin: ChangeOrigin) = replacing { if (origin == ChangeOrigin.USER) userPlay() else transport(true, origin) }
    override fun pause(origin: ChangeOrigin) = replacing { transport(false, origin) }
    override fun togglePlayPause() = replacing {
        if (player.value.playRequested) transport(false, ChangeOrigin.USER) else userPlay()
    }
    /** Play after the queue has finished is a new start, so it begins at the first song of the last block. */
    private fun userPlay() {
        val q = queue.value
        // A song added after a block that can't play starts here, and so does the rest of a block whose
        // current song lost its provider.
        val stuck = inPair(q, q.cursor) && !isPlayable(q, q.cursor) && firstPlayable(q, q.cursor) != null
        if ((isFinished() && returnToBlockStart()) || stuck) { selectCurrent(0); invalidateLoad() }
        transport(true, ChangeOrigin.USER)
    }
    /** Whether the queue played to its end and neither its content nor the current song changed since. */
    private fun isFinished(): Boolean {
        val q = queue.value
        return finishedQueue?.let { it.contentVersion == q.contentVersion && it.cursor == q.cursor } == true
    }
    /** Moves to the first playable song of the current block; false when it is already current. */
    private fun returnToBlockStart(): Boolean {
        val q = queue.value
        // Past the restart threshold, "previous" never leaves the block.
        val position = previousPosition(q, Long.MAX_VALUE) ?: return false
        mutableQueue.value = QueueOps.moveTo(q, position)
        return true
    }
    override fun next() = replacing { advance(Advance.SKIP) }
    override fun previous() = replacing {
        if (breakItem != null) {
            dropBreak()
            returnToBlockStart()
            selectCurrent(0); invalidateLoad(); transport(true, ChangeOrigin.USER)
        } else {
            val q = queue.value
            val position = previousPosition(q, positionMs())
            if (position == null) seek(0, ChangeOrigin.USER)
            else {
                mutableQueue.value = QueueOps.moveTo(q, position)
                validateBreak(); selectCurrent(0); invalidateLoad(); transport(true, ChangeOrigin.USER)
            }
        }
    }
    private fun inPair(q: QueueState, pos: Int) = pos in q.order.indices &&
        (!q.isBlockStart(pos) || q.entryAt(pos).linkedToNext)

    /**
     * Songs of a block are skipped when their provider is known to be unavailable, as long as another song of
     * the block can play. Single songs, and blocks where nothing can, show the notice instead.
     */
    private fun pairProviderUnavailable(q: QueueState, pos: Int): Boolean {
        val source = q.entryAt(pos).track.source
        return source in LOOKUP_SOURCES && inPair(q, pos) && !isAvailable(source) && blockCanPlay(q, pos)
    }

    /** Remembers the last answer, as whole blocks are checked song by song. */
    private fun blockCanPlay(q: QueueState, pos: Int): Boolean {
        val disconnected = LOOKUP_SOURCES.filterNotTo(HashSet()) { isAvailable(it) }
        val index = q.order[pos]
        checkedBlock?.let { if (it.entries === q.entries && index in it.range && it.disconnected == disconnected) return it.playable }
        val range = index - (pos - q.blockStart(pos))..index + (q.blockEnd(pos) - pos)
        val playable = range.any { q.entries[it].track.source !in disconnected && backendFor(q.entries[it]) != BackendKind.UNPLAYABLE }
        checkedBlock = CheckedBlock(q.entries, range, disconnected, playable)
        return playable
    }

    /**
     * Whether playback has to pause at [pos] with the notice about its provider: no song of its pair can play,
     * and this one could if the provider were connected, even when only then its address can be looked up.
     */
    private fun waitsForProvider(q: QueueState, pos: Int): Boolean {
        val entry = q.entryAt(pos)
        return entry.track.source in LOOKUP_SOURCES && inPair(q, pos) && !isAvailable(entry.track.source) && !blockCanPlay(q, pos) &&
            (backendFor(entry) != BackendKind.UNPLAYABLE || entry.track.needsLookup())
    }

    private fun isPlayable(q: QueueState, pos: Int) =
        if (backendFor(q.entryAt(pos)) == BackendKind.UNPLAYABLE) waitsForProvider(q, pos) else !pairProviderUnavailable(q, pos)

    private fun ended(q: QueueState) = QueueOps.ended(q) { isPlayable(q, it) }
    private fun previousPosition(q: QueueState, positionMs: Long) = QueueOps.previous(q, positionMs) { isPlayable(q, it) }
    private fun planPlayableRun(q: QueueState, from: Int, pending: PendingBreak?) =
        planRun(q, from, pending, shouldSkip = { pairProviderUnavailable(q, it) }, stopAt = { waitsForProvider(q, it) })

    private fun firstPlayable(q: QueueState, from: Int): Int? =
        if (from < 0) null else QueueOps.firstPlayable(from until q.order.size) { isPlayable(q, it) }
    /** The queue at the next playable song for [cause], or null when playback has nowhere to go. */
    private fun advanced(cause: Advance, throughUid: Long? = null): QueueState? {
        val current = queue.value
        val confirmed = throughUid?.let(::orderPosition)?.takeIf { it > current.cursor }
        val q = if (confirmed == null) current else QueueOps.moveTo(current, confirmed)
        val next = when (cause) {
            Advance.SKIP -> QueueOps.skip(q)
            Advance.ENDED -> ended(if (confirmed != null && q.repeat == RepeatMode.ONE) q.copy(repeat = RepeatMode.OFF) else q)
                ?.let { if (it.repeat == q.repeat) it else it.copy(repeat = q.repeat) }
            Advance.FAILED -> QueueOps.advance(q)
        } ?: return null
        val position = firstPlayable(next, next.cursor)
            ?: (if (next.repeat == RepeatMode.ALL) firstPlayable(next, 0) else null) ?: return null
        return QueueOps.moveTo(next, position)
    }
    private fun advance(cause: Advance, throughUid: Long? = null) {
        val manual = cause == Advance.SKIP
        handingOver = cause == Advance.ENDED
        val intent = manual || player.value.playRequested
        val target = if (breakItem != null) breakTarget?.let { QueueOps.jumpToUid(queue.value, it).copy(playNextOffset = addedDuringBreak) }
            else advanced(cause, throughUid)
        if (breakItem != null) finishBreak()
        else if (target != null && pending != null && target.current?.uid == pending?.beforeUid && target.cursor > queue.value.cursor) {
            breakItem = pending; pending = null; breakTarget = target.current?.uid
            mutablePlayer.value = player.value.copy(activeBreak = ActiveBreak(breakItem!!.breakId, 0),
                anchorPositionMs = 0, anchorElapsedRealtimeMs = clock(), durationMs = 0)
            seekPosition = 0; invalidateLoad(); transport(intent, ChangeOrigin.USER); return
        }
        if (target == null) {
            if (manual) return
            anchor(active?.backend?.positionMs() ?: positionMs())
            mutablePlayer.value = player.value.copy(playRequested = false, status = PlaybackStateType.PAUSED)
            active?.ended = true
            finishedQueue = queue.value
            requestReconcile(); changed(ChangeOrigin.USER); return
        }
        mutableQueue.value = target
        validateBreak(); selectCurrent(0); invalidateLoad(); transport(intent, ChangeOrigin.USER)
    }
    private fun selectCurrent(position: Long) {
        val q = queue.value; val first = firstPlayable(q, q.cursor)
        if (first != null && first != q.cursor) mutableQueue.value = QueueOps.moveTo(q, first)
        val current = queue.value.current
        seekPosition = position
        seekKey = current?.let { ItemKey.Song(it.uid) }
        mutablePlayer.value = player.value.copy(currentUid = current?.uid, activeBreak = null,
            anchorPositionMs = position, anchorElapsedRealtimeMs = clock(), durationMs = current?.track?.durationMs ?: 0,
            error = when {
                q.current != null && first == null -> "Nothing playable in the queue"
                q.current != null && first != q.cursor -> q.current?.let(::cantPlay)
                else -> null
            })
    }
    override fun seekTo(ms: Long, origin: ChangeOrigin, item: ItemKey?) = command {
        if (item == null || item == playingKey()) seek(ms, origin)
    }
    private fun seek(ms: Long, origin: ChangeOrigin) {
        seekPosition = ms.coerceAtLeast(0).let { if (player.value.durationMs > 0) it.coerceAtMost(player.value.durationMs) else it }
        seekKey = playingKey()
        anchor(seekPosition); seekSerial++; requestReconcile(); changed(origin)
    }
    override fun setVolume(percent: Int, origin: ChangeOrigin) = command {
        mutablePlayer.value = player.value.copy(volume = percent.coerceIn(0, 100)); requestReconcile(); changed(origin)
    }
    override fun setShuffle(on: Boolean, origin: ChangeOrigin) = command {
        val q = queue.value
        val next = QueueOps.setShuffle(q, on, Random.Default, settings.settings.value.spreadArtistsInShuffle, announcedSongs(q)).let {
            // Other devices play the queue in insertion order. One that switched shuffle off itself has sent its own.
            if (!on && origin != ChangeOrigin.SYNC) QueueOps.takeOverOrder(it) else it
        }
        if (next != q) {
            // The player may already be moving on to this pair.
            nextBeforeShuffle = (q.blockEnd(q.cursor) + 1).takeIf { on && breakItem == null && it in q.order.indices }?.let { q.entryAt(q.blockEnd(it)).uid }
            mutableQueue.value = next; validateBreak(); requestReconcile(); changed(origin, true) }
    }
    /** While a break plays, how many upcoming songs are settled: up to the block it announces and the songs added to follow it. */
    private fun announcedSongs(q: QueueState): Int {
        val target = breakTarget?.takeIf { breakItem != null }?.let(::orderPosition)?.takeIf { it > q.cursor } ?: return 0
        return q.blockEnd(target) + addedDuringBreak - q.cursor
    }
    override fun setRepeat(mode: RepeatMode, origin: ChangeOrigin) = command {
        mutableQueue.value = QueueOps.setRepeat(queue.value, mode); requestReconcile(); changed(origin)
    }
    override fun setNormalization(enabled: Boolean, strict: Boolean) = command {
        this.strict = strict; mutablePlayer.value = player.value.copy(normalization = enabled)
        requestReconcile(); changed(ChangeOrigin.USER)
    }
    override fun setPendingBreak(pendingBreak: PendingBreak?) = command {
        if (pending?.breakId != pendingBreak?.breakId) pending?.let { eventMessages.trySend(EngineEvent.BreakDropped(it.breakId)) }
        pending = pendingBreak
        validateBreak(); requestReconcile(); changed(ChangeOrigin.USER)
    }
    private fun validateBreak() {
        pending?.let { b ->
            val q = queue.value
            // A break may only play before a block's first playable song, and only while that block is still ahead.
            val start = q.blockStart(orderPosition(b.beforeUid))
            if (start <= q.cursor || firstPlayable(q, start)?.let { q.entryAt(it).uid } != b.beforeUid) {
                pending = null; eventMessages.trySend(EngineEvent.BreakDropped(b.breakId))
            }
        }
    }
    private fun finishBreak() {
        breakItem?.let { eventMessages.trySend(EngineEvent.BreakEnded(it.breakId)) }
        breakItem = null; breakTarget = null; addedDuringBreak = 0
        mutablePlayer.value = player.value.copy(activeBreak = null)
    }
    private fun dropBreak() {
        pending?.let { eventMessages.trySend(EngineEvent.BreakDropped(it.breakId)) }; pending = null
        finishBreak()
    }
    private fun desiredRun(): Run? {
        breakItem?.let { b ->
            // Keep the target queued behind the break so EXO loads it during the break, not after it.
            val spliced = planPlayableRun(queue.value, orderPosition(b.beforeUid), b)
            return spliced?.takeIf { (it.items.firstOrNull() as? PlanItem.Break)?.breakId == b.breakId } ?: breakRun(b)
        }
        return planPlayableRun(queue.value, queue.value.cursor, pending)
    }
    private fun playingKey(): ItemKey? = breakItem?.let { ItemKey.Break(it.breakId) } ?: queue.value.current?.let { ItemKey.Song(it.uid) }
    private fun loopedKey(): ItemKey? = if (breakItem == null && QueueOps.loopsCurrentSong(queue.value)) playingKey() else null

    /**
     * Stops [backend] before another one starts. After a song that ended by itself this is tried until it worked, the
     * plan changed ([rev]) or the user started something else, which then comes first. False when it still has to stop.
     */
    private suspend fun silence(backend: PlaybackBackend?, rev: Long): Boolean {
        var wait = 1_000L
        while (backend != null && !backend.stop() && handingOver) {
            withTimeoutOrNull(wait) { wake.receive() }
            if (rev != revision) return false
            wait = (wait * 2).coerceAtMost(30_000)
        }
        return true
    }
    private suspend fun reconcile() {
        while (true) {
            copyMove?.let { copyMove = null; follow(it) }
            val rev = revision
            val q = queue.value
            if (breakItem == null && q.cursor in q.order.indices && waitsForProvider(q, q.cursor) && active.let { it == null || it.id != generation }) {
                // Loading would fail, and a failure moves on to the next song instead of waiting here.
                enforceGate()
                if (silence(active?.backend, rev)) active = null
                if (rev != revision) continue
                return
            }
            val run = desiredRun()
            val key = playingKey()
            val backend = run?.let { backends[it.kind] }
            val old = active
            if (backend == null || key == null || run == null) {
                if (silence(old?.backend, rev)) active = null
                if (rev != revision) continue
                mutablePlayer.value = player.value.copy(playRequested = false,
                    status = if (queue.value.current == null) PlaybackStateType.IDLE else PlaybackStateType.ERROR,
                    error = when { queue.value.current == null -> null; run?.kind == BackendKind.SPOTIFY -> "Spotify playback is not available in this build"; else -> "Nothing playable in the queue" })
                changed(ChangeOrigin.USER); return
            }
            enforceGate()
            val requested = player.value.playRequested
            if (requested) lookUpAhead()
            val seek = seekSerial
            var applied = active
            if (applied == null || applied.backend !== backend || applied.id != generation || applied.key != key) {
                if (applied?.backend !== backend) silence(applied?.backend, rev)
                if (rev != revision) continue
                // Restore is local-only: do not load even a paused Spotify run until first play.
                if (!requested && applied == null) return
                val id = ++generation
                applied = Applied(id, backend, run, key, requested, seek)
                active = applied
                val source = if (breakItem != null) SourceType.ALL else queue.value.current?.track?.source ?: SourceType.ALL
                val volume = VolumeNormalization.effective(player.value.volume, source, player.value.normalization)
                val repeat = loopedKey()
                backend.setVolume(volume)
                backend.setRepeatOne(repeat)
                applied.volume = volume
                applied.repeat = repeat
                backend.load(id, run, 0, seekPosition, requested)
                if (rev != revision) continue
            } else {
                if (applied.run != run) { backend.updateUpcoming(applied.id, run, key); applied.run = run }
                if (rev != revision) continue
                if (applied.seek != seek) { seekKey?.let { backend.seekTo(it, seekPosition) }; applied.seek = seek }
                if (rev != revision) continue
                if (applied.playing != requested) { if (requested) backend.play() else backend.pause(); applied.playing = requested }
            }
            if (rev != revision) continue
            val source = if (breakItem != null) SourceType.ALL else queue.value.current?.track?.source ?: SourceType.ALL
            val volume = VolumeNormalization.effective(player.value.volume, source, player.value.normalization)
            if (applied.volume != volume) { backend.setVolume(volume); applied.volume = volume }
            val repeat = loopedKey()
            if (applied.repeat != repeat) { backend.setRepeatOne(repeat); applied.repeat = repeat }
            if (rev == revision) return
        }
    }
    private fun onBackendEvent(backend: PlaybackBackend, event: BackendEvent) {
        if (event is BackendEvent.BreakVoice) { eventMessages.trySend(EngineEvent.BreakVoice(event.note)); return }
        val applied = active ?: return
        var contentChanged = false
        if (event.loadId != generation || event.loadId != applied.id || backend !== applied.backend) return
        when (event) {
            is BackendEvent.ItemStarted -> {
                when (val key = event.key) {
                    is ItemKey.Song -> {
                        var pos = orderPosition(key.uid)
                        if (pos < 0) return
                        val shuffled = nextBeforeShuffle == queue.value.let { it.entryAt(it.blockEnd(pos)).uid }
                        nextBeforeShuffle = null
                        // An edit came too late to stop a pair that was next: its songs follow the pair.
                        if (breakItem == null) QueueOps.startOvertakingBlock(queue.value, pos, shuffled, afterPair = backend.kind == BackendKind.SPOTIFY)?.let {
                            mutableQueue.value = it
                            pos = it.cursor
                            contentChanged = true
                        }
                        val q = queue.value
                        // EXO was already leaving the block when the queue changed: play what comes next now.
                        // On Spotify the user can pick any song on the device, and that song is followed.
                        if (backend.kind == BackendKind.EXO && breakItem == null && inPair(q, q.cursor) &&
                            pos !in q.blockStart(q.cursor)..q.blockEnd(q.cursor) && advanced(Advance.ENDED)?.cursor != pos) {
                            advance(Advance.ENDED)
                            return
                        }
                        val sameItem = player.value.currentUid == key.uid
                        val skipped = (q.cursor + 1 until pos).firstOrNull { !isPlayable(q, it) }
                            ?.let { cantPlay(q.entryAt(it)) }
                        val added = if (key.uid == breakTarget) addedDuringBreak else 0
                        if (breakItem != null) finishBreak()
                        if (queue.value.cursor != pos) mutableQueue.value = QueueOps.moveTo(queue.value, pos)
                        if (added > 0) mutableQueue.value = queue.value.copy(playNextOffset = added)
                        applied.key = key
                        // A skipped-track error is a notice, not a lasting error: in a gapless in-run
                        // transition the replacement is already PLAYING, so none remains.
                        val playing = player.value.status == PlaybackStateType.PLAYING
                        mutablePlayer.value = player.value.copy(currentUid = key.uid, activeBreak = null,
                            error = when { playing -> null; sameItem -> skipped ?: player.value.error; else -> skipped })
                        anchor(backend.positionMs(), backend.durationMs().takeIf { it > 0 } ?: (queue.value.current?.track?.durationMs ?: 0))
                        validateBreak(); eventMessages.trySend(EngineEvent.TrackStarted(key.uid, pos))
                    }
                    is ItemKey.Break -> {
                        if (breakItem == null && pending?.breakId == key.breakId) {
                            if (advanced(Advance.ENDED)?.current?.uid != pending?.beforeUid) {
                                // An edit put another song in front of the announced one just before the break began.
                                dropBreak()
                                advance(Advance.ENDED)
                                return
                            }
                            breakItem = pending; breakTarget = pending?.beforeUid; pending = null
                        }
                        if (breakItem?.breakId != key.breakId) return
                        applied.key = key
                        mutablePlayer.value = player.value.copy(activeBreak = ActiveBreak(key.breakId, backend.durationMs()))
                        anchor(backend.positionMs(), backend.durationMs())
                        if (startedBreakId != key.breakId) {
                            startedBreakId = key.breakId
                            eventMessages.trySend(EngineEvent.BreakStarted(key.breakId))
                        }
                    }
                }
                requestReconcile()
            }
            is BackendEvent.PlayingChanged -> {
                anchor(backend.positionMs(), backend.durationMs())
                val intent = if (event.byPlayer) event.isPlaying || event.buffering else player.value.playRequested
                mutablePlayer.value = player.value.copy(playRequested = intent,
                    status = when {
                        player.value.status == PlaybackStateType.ERROR && !event.isPlaying && !event.buffering -> PlaybackStateType.ERROR
                        event.isPlaying -> PlaybackStateType.PLAYING
                        event.buffering || intent -> PlaybackStateType.BUFFERING
                        else -> PlaybackStateType.PAUSED
                    },
                    // Healthy playback supersedes any shown error (e.g. the skipped track's notice).
                    error = if (event.isPlaying) null else player.value.error)
                applied.playing = intent
                enforceGate(); requestReconcile()
            }
            is BackendEvent.PositionDiscontinuity -> anchor(event.positionMs, event.durationMs)
            is BackendEvent.RunEnded -> {
                if (applied.ended) return
                when {
                    event.throughUid?.let(::orderPosition)?.let { it > queue.value.cursor } == true -> {
                        advance(Advance.ENDED, event.throughUid)
                        return
                    }
                    // The song was over before a newer seek reached the player: it goes on from there.
                    applied.seek != seekSerial && seekKey == playingKey() -> { anchor(seekPosition); invalidateLoad() }
                    // Repeat was switched on too late for the player to loop the song itself.
                    loopedKey() != null && player.value.playRequested -> { selectCurrent(0); invalidateLoad() }
                    else -> { advance(Advance.ENDED); return }
                }
            }
            is BackendEvent.BreakVoice -> return
            is BackendEvent.Notice -> { eventMessages.trySend(EngineEvent.Notice(event.message)); return }
            is BackendEvent.Error -> {
                val hasNext = breakTarget != null || advanced(Advance.FAILED) != null
                if (backend.kind == BackendKind.EXO && hasNext) {
                    advance(Advance.FAILED)
                } else {
                    applied.ended = true
                    mutablePlayer.value = player.value.copy(status = PlaybackStateType.ERROR, playRequested = false, error = event.message)
                    requestReconcile()
                }
            }
        }
        changed(ChangeOrigin.USER, contentChanged)
    }

    private companion object {
        /** The providers whose songs need a stream URL and a connected server. */
        val LOOKUP_SOURCES = setOf(SourceType.JELLYFIN, SourceType.PLEX)
        /** Once one of the next [LOOKUP_NEAR] songs is unknown, those among the next [LOOKUP_AHEAD] are looked up together. */
        const val LOOKUP_NEAR = 5
        const val LOOKUP_AHEAD = 25
    }
}
