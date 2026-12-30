package com.anyplayer.android.sync

import androidx.room.withTransaction
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.auth.mediaServers
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.db.entity.PlaylistImportReceipt
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.net.normalizeSyncServerAuthToken
import com.anyplayer.android.data.net.normalizeSyncServerBaseUrl
import com.anyplayer.android.data.playlists.PlaylistRepository
import com.anyplayer.android.data.settings.PlayerSettingsStore
import com.anyplayer.android.data.settings.SyncPreferences
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.data.sync.SyncEngine
import com.anyplayer.android.data.sync.SyncUiState
import com.anyplayer.android.data.transfer.ConfigFiles
import com.anyplayer.android.data.transfer.MergePolicy
import com.anyplayer.android.data.transfer.ImportSummary
import com.anyplayer.android.playback.ChangeOrigin
import com.anyplayer.android.playback.PlaybackEngine
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.Call

/** Process-owned, event-driven sync. Only start/Connect confirms a realtime target. */
@Singleton
class DefaultSyncEngine internal constructor(
    private val engine: PlaybackEngine,
    private val settings: SyncSettingsStore,
    private val playerSettings: PlayerSettingsStore,
    private val playlists: PlaylistRepository,
    private val config: ConfigFiles,
    private val client: SyncClient,
    private val network: SyncNetwork,
    private val scope: CoroutineScope,
    private val applyDispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val jitter: (Long) -> Long,
    private val imports: SyncImports,
    private val base: SyncBaseStore,
    private val playlistTransaction: suspend (suspend () -> Unit) -> Unit,
    private val importReceipt: suspend (String) -> PlaylistImportReceipt?,
    private val saveImportReceipt: suspend (PlaylistImportReceipt) -> Unit,
    private val clearImportReceipt: suspend (String) -> Unit,
    private val otherImportReceipt: suspend (String) -> PlaylistImportReceipt?,
    private val playlistChanges: Flow<*>,
    /** The addresses of the media servers this device is signed in to. */
    private val mediaServers: suspend () -> List<String>,
) : SyncEngine {
    @Inject constructor(
        engine: PlaybackEngine,
        settings: SyncSettingsStore,
        playerSettings: PlayerSettingsStore,
        playlists: PlaylistRepository,
        config: ConfigFiles,
        client: SyncClient,
        network: SyncNetwork,
        imports: SyncImports,
        base: SyncBaseStore,
        database: AppDatabase,
        connections: ConnectionStore,
    ) : this(engine, settings, playerSettings, playlists, config, client, network,
        CoroutineScope(SupervisorJob() + Dispatchers.IO), Dispatchers.Main.immediate,
        { System.nanoTime() / 1_000_000 }, { jitterBase -> Random.nextLong((jitterBase * 3 / 4).coerceAtLeast(1), jitterBase + 1) },
        imports, base, { block -> database.withTransaction { block() } },
        database.customPlaylistDao()::importReceipt, database.customPlaylistDao()::saveImportReceipt,
        database.customPlaylistDao()::clearImportReceipt, database.customPlaylistDao()::otherImportReceipt,
        database.invalidationTracker.createFlow("custom_playlists", "playlist_tracks", "union_playlist_sources", "playlist_song_links"),
        { connections.awaitLoaded().mediaServers() })

    private val mutableState = MutableStateFlow(SyncUiState())
    override val state: StateFlow<SyncUiState> = mutableState.asStateFlow()
    private val started = AtomicBoolean()
    private val observing = AtomicBoolean()
    private val operation = Mutex()
    private val revisions = AtomicLong()
    /** The newest local [revisions] value the server is known to hold. */
    private val pushedRevision = AtomicLong()
    private val pushRequests = Channel<Unit>(Channel.CONFLATED)
    // Guards realtimeJob against a concurrent Cancel (dismissConflict runs on the caller's thread).
    private val realtimeLock = Any()
    @Volatile private var realtimeJob: Job? = null
    @Volatile private var observedQueue = false
    @Volatile private var suppressUntil = Long.MIN_VALUE
    private var lastAppPushAt = Long.MIN_VALUE
    // Socket callbacks must invalidate proof without waiting for operation (which may
    // be waiting for HTTP). Register PATCH calls under the same lock before enqueue.
    private val transportLock = Any()
    private var connectionEpoch = 0L
    private var inFlightPatch: Call? = null
    /** The queue this client last stored on [ServerQueue.target], valid while the document stays at [ServerQueue.version]. */
    private var serverQueue: ServerQueue? = null
    private var deferredAppPushTarget: String? = null
    /** Sync targets whose server rejected `PATCH` (predates merge writes); they always get full pushes. */
    private val mergeUnsupported = HashSet<String>()
    @Volatile internal var lastSyncVersion = 0L
        private set
    /** The newest version whose copy of each namespace was applied; a read for one can already hold changes of others. */
    private val seenVersions = HashMap<String, Long>()
    private var versionTarget: Pair<String, String>? = null
    private val questionLock = Any()
    private var lastQuestion = 0L
    /** The open question about all selected domains, from Connect or about the settings. Guarded by [questionLock], as is [question]. */
    private var conflict: Question? = null
    /** The open question about playlists alone. */
    private var question: Question? = null
    /** The answer for all domains, until each of them followed it. Nothing of those is sent or applied automatically before that. */
    @Volatile private var choice: Choice? = null
    private val choiceRetry = Retry { carryOut(it) }
    /** The domains the first upload of a Connect has not sent yet. Nothing else sends them; the others sync as usual. */
    @Volatile private var pendingConnect: SyncPreferences? = null
    private val connectRetry = Retry(::connectAgain)
    /** The user's Force Pull, given by the local [revisions] of that moment, until it worked. */
    @Volatile private var pulling: Long? = null
    private val pullRetry = Retry(::pullAgain)
    /** The account whose playlists answer is still to be carried out; works without a confirmed connection, too. */
    @Volatile private var answering: SyncPreferences? = null
    /** Updates whose namespace could not be read yet, by namespace. */
    private val missedUpdates = HashMap<String, SyncUpdate>()
    private val missedRetry = Retry(::readMissedUpdates)
    @Volatile private var confirmedPreferences: SyncPreferences? = null
    @Volatile private var pendingStartup: SyncPreferences? = null
    private var legacyBasesChecked = false
    /** The last account checked for a Room receipt, invalidated before a new import can commit. */
    private var recoveredImportTarget: String? = null

    private val playlistPush = DomainPush(SyncBase.PLAYLISTS, "playlists", { it.syncPlaylists }, requireBase = true,
        { config.exportPlaylistsJson() }, ::playlistsSignature)
    private val settingsPush = DomainPush(SyncBase.SETTINGS, "settings", { it.syncSettings }, requireBase = false,
        { playerSettings.awaitLoaded().let { settingsJson(it.normalizationEnabled, it.normalizationStrict) } }, ::settingsSignature)

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        observeLocalChanges()
        scope.launch {
            engine.awaitRestored()
            settings.awaitLoaded()
            action(startup = true) {
                pendingStartup = it
                pullNow(it, startup = true)
            }
            beginRealtime()
        }
    }

    override fun connect() {
        // Explicit connection owns initial conflict resolution; a later startup must not pull over it.
        started.set(true)
        val previous = confirmedPreferences
        pendingStartup = null
        confirmedPreferences = null
        setPulling(null)
        forgetConflict()
        close(question = true)
        // Even a failed explicit Connect ends continuity with the previous server.
        invalidateTransport()
        observeLocalChanges()
        scope.launch {
            engine.awaitRestored()
            settings.awaitLoaded()
            // Do not race conflict detection with an existing socket or queued automatic pushes.
            realtimeJob?.cancelAndJoin()
            action { preferences ->
                connectRetry.stop()
                val snapshot = client.snapshot(preferences)
                if (snapshot == null) status("Sync server unavailable.") else connectSnapshot(preferences, snapshot)
            }
            operation.withLock {
                val deferred = deferredAppPushTarget
                deferredAppPushTarget = null
                if (confirmedPreferences == null) {
                    confirmedPreferences = previous
                    val restored = realtimePreferences()
                    if (deferred != null && restored?.syncAppState == true && syncBaseTarget(restored) == deferred) {
                        pushAppState(restored)
                    }
                }
            }
            beginRealtime()
        }
    }

    private suspend fun connectSnapshot(preferences: SyncPreferences, snapshot: JsonObject) {
        confirmedPreferences = preferences
        adoptLegacyBasesOnce(snapshot, preferences)
        forgetRolledBackServer(snapshot, syncBaseTarget(preferences))
        val others = preferences.copy(syncPlaylists = false)
        val stored = hasServerData(snapshot, others)
        val same = stored && holdsOurData(snapshot, others)
        val asked = playlistsToAskAbout(snapshot, preferences, PlaylistTrigger.CONNECT, alsoOneSided = stored)
        if (asked != null || stored && !same) {
            ask(preferences, asked, playlistOnlyConnect = !stored)
            return
        }
        if (same) agreeOnOurData(snapshot, others)
        val remaining = pushLocal(if (same) preferences.only(listOf("playlists")) else preferences, snapshot, firstConnect = true)
        if (remaining.syncPlaylists) {
            pendingConnect = remaining
            connectRetry.schedule(remaining)
        }
        status(if (remaining.anyDomain()) "Connected, but some local data failed to push." else if (same) "Connected." else "Connected. Pushed local data to server.")
    }

    private suspend fun connectAgain(preferences: SyncPreferences) {
        playlistOnlyConnectQuestion()?.let { open ->
            if (open.preferences === preferences) refreshConnectQuestion(open)
            return
        }
        if (pendingConnect !== preferences) return
        if (awaitsAnswer()) {
            connectRetry.schedule(preferences)
            return
        }
        if (target(settings.awaitLoaded()) != target(preferences)) {
            pendingConnect = null
            return
        }
        val snapshot = client.snapshot(preferences)
        if (snapshot == null) {
            connectRetry.schedule(preferences)
        } else {
            // This operation alone may write; queued realtime work still waits on operation.
            pendingConnect = null
            // The user can have switched domains off meanwhile.
            val left = preferences.only(settings.preferences.value.namespaces())
            if (left.anyDomain() && !domainPush { connectSnapshot(left, snapshot); true }) {
                pendingConnect = left
                connectRetry.schedule(left)
            }
        }
    }

    override fun pull() {
        observeLocalChanges()
        // The user turns to the server again, so an answer still waiting for it is out of date.
        choice = null
        close(question = true)
        pendingConnect = null
        setPulling(revisions.get())
        scope.launch {
            engine.awaitRestored()
            action {
                pullRetry.stop()
                pulling?.let { revision -> attemptPull(it, applyPlayback = revision == revisions.get()) }
            }
            if (normalizeSyncServerBaseUrl(settings.preferences.value.serverTarget).isEmpty()) setPulling(null)
        }
    }

    /** Two copies of the playlists, as signatures. */
    private data class Copies(val target: String, val local: String, val remote: String)
    /** [playlists]: the copies the user is asked about, unless the question is about other domains only. */
    private class Question(val id: Long, val preferences: SyncPreferences, val playlists: Copies?, val playlistOnlyConnect: Boolean = false)
    /** [preferences]: the domains that have not followed yet. */
    private class Choice(val preferences: SyncPreferences, val useLocal: Boolean)

    private suspend fun ask(preferences: SyncPreferences, playlists: Copies?, playlistOnlyConnect: Boolean = false) {
        playlists?.let { saveOpenQuestion(it) }
        synchronized(questionLock) {
            val asked = Question(++lastQuestion, preferences, playlists, playlistOnlyConnect)
            conflict = asked
            mutableState.update { it.copy(conflictQuestion = asked.id, status = "Server already has synced data - choose which side to keep.") }
        }
    }

    /** From now on, over a restart too, nothing replaces the playlists here unasked until the next agreement; see [decidePlaylists]. */
    private suspend fun saveOpenQuestion(playlists: Copies) =
        base.setAnswer(playlists.target, PlaylistAnswer(playlists.local, playlists.remote, PlaylistChoice.OPEN))

    private fun playlistOnlyConnectQuestion() = synchronized(questionLock) { conflict?.takeIf { it.playlistOnlyConnect } }

    /** Rechecks equality without letting any uploads or other decisions slip past the open question. */
    private suspend fun refreshConnectQuestion(open: Question) {
        val snapshot = client.snapshot(open.preferences)
        if (playlistOnlyConnectQuestion() !== open) return
        if (snapshot == null) { connectRetry.schedule(open.preferences); return }
        connectRetry.stop()
        val local = config.exportPlaylistsJson()
        val remote = snapshot.playlists()
        if (!samePlaylists(local, remote)) return
        val target = syncBaseTarget(open.preferences)
        forgetRolledBackServer(snapshot, target)
        playlistPush.record(target, remote, local, snapshot.number("version"))
        synchronized(questionLock) {
            if (conflict === open) {
                close(conflict = true)
                status("Connected.")
            }
        }
    }

    /** Asks about playlists alone, unless exactly that is asked already. */
    private fun askAboutPlaylists(preferences: SyncPreferences, playlists: Copies) = synchronized(questionLock) {
        if (question?.playlists == playlists || conflict?.playlists == playlists) return
        val asked = Question(++lastQuestion, preferences, playlists)
        question = asked
        mutableState.update { it.copy(playlistQuestion = asked.id) }
    }

    /** Ends the open question about playlists alone ([question]) or all domains ([conflict]); its id is used up. */
    private fun close(question: Boolean = false, conflict: Boolean = false) = synchronized(questionLock) {
        if (question) this.question = null
        if (conflict) this.conflict = null
        mutableState.update { it.copy(playlistQuestion = this.question?.id, conflictQuestion = this.conflict?.id) }
    }

    /** The question with this [id], which is used up by that; null when it was before. The second value tells whether it was about all domains. */
    private fun take(id: Long): Pair<Question, Boolean>? = synchronized(questionLock) {
        val all = conflict?.takeIf { it.id == id }
        val asked = all ?: question?.takeIf { it.id == id } ?: return null
        // An answer for all domains also covers the same question about playlists alone.
        close(question = all == null || all.playlists == question?.playlists, conflict = all != null)
        asked to (all != null)
    }

    /** Whether a question about all domains is open, or its answer still has to be carried out. */
    private fun awaitsAnswer() = state.value.conflictPending || choice != null
    /** Whether the user has to decide first about one of the [domains], or has decided and the server does not know yet. */
    private fun undecided(domains: (SyncPreferences) -> Boolean = { it.anyDomain() }) =
        state.value.conflictPending || pendingConnect?.let(domains) == true || choice?.preferences?.let(domains) == true

    /**
     * The answer belongs to the exact playlists that were compared for the question. It is kept, over a restart
     * too, until the server has confirmed the result; if either copy changed meanwhile, it is decided again.
     */
    override fun resolveConflict(question: Long, useLocal: Boolean) {
        val (asked, all) = take(question) ?: return
        val made = Choice(asked.preferences, useLocal)
        if (all) choice = made
        scope.launch {
            action { current ->
                if (target(asked.preferences) != target(current)) {
                    cancelConnect()
                    return@action
                }
                asked.playlists?.let { base.setAnswer(it.target, PlaylistAnswer(it.local, it.remote, if (useLocal) PlaylistChoice.LOCAL else PlaylistChoice.SERVER)) }
                if (!all) {
                    answering = asked.preferences
                    playlistPush.carryOutAnswer(current, useLocal)
                } else if (choice === made) carryOut(current)
            }
        }
    }

    /** Applies [choice] to every domain it was made for, now and again until each has followed. Requires [operation]. */
    private suspend fun carryOut(preferences: SyncPreferences) {
        val made = choice ?: return choiceRetry.stop()
        if (target(preferences) != target(made.preferences)) { choice = null; return }
        val snapshot = client.snapshot(preferences)
        if (snapshot == null) {
            status(CHOICE_WAITS)
            choiceRetry.schedule(preferences)
            return
        }
        // Lets the uploads below pass; no other can run meanwhile.
        choice = null
        var left = made.preferences
        try {
            left = if (made.useLocal) pushLocal(made.preferences, snapshot) else {
                val outcome = applySnapshot(snapshot, made.preferences)
                made.preferences.copy(syncAppState = false, syncSettings = false,
                    syncPlaylists = made.preferences.syncPlaylists && outcome.waits,
                    syncProviderConfiguration = made.preferences.syncProviderConfiguration && outcome == Outcome.FAILED)
            }
            // The playlists can have changed since the question. That is asked separately.
            if (left.anyDomain()) status("Some local data failed to push to server.".takeIf { made.useLocal } ?: IMPORT_WAITS)
            else status(if (state.value.playlistSyncPaused) PLAYLISTS_PAUSED else if (made.useLocal) "Pushed local data to server." else "Sync pull complete.")
        } finally {
            if (!left.anyDomain()) choiceRetry.stop() else { choice = Choice(left, made.useLocal); choiceRetry.schedule(preferences) }
        }
    }

    override fun dismissConflict(question: Long) {
        val (asked, all) = take(question) ?: return
        // Not asked again about these copies, neither now nor after a restart, unless that was settled, answered or replaced meanwhile.
        asked.playlists?.let { scope.launch { operation.withLock {
            if (base.answer(it.target) == PlaylistAnswer(it.local, it.remote, PlaylistChoice.OPEN)) {
                base.setAnswer(it.target, PlaylistAnswer(it.local, it.remote, PlaylistChoice.DISMISSED))
            }
        } } }
        if (all) cancelConnect() else status(PLAYLISTS_PAUSED)
    }

    /** Cancel undoes Connect: no automatic push or remote apply until the next Connect or app start. */
    private fun cancelConnect() {
        synchronized(realtimeLock) {
            pendingStartup = null
            confirmedPreferences = null
            realtimeJob?.cancel()
        }
        forgetConflict()
        status("Sync connect cancelled.")
    }

    private fun forgetConflict() {
        close(conflict = true)
        choice = null
        pendingConnect = null
        answering = null
    }

    /** Runs [block] again, later each time, until [stop]. */
    private inner class Retry(private val block: suspend (SyncPreferences) -> Unit) {
        private var job: Job? = null
        private var wait = MIN_PUSH_INTERVAL_MS
        /** Requires [operation], as does [stop]. */
        fun schedule(preferences: SyncPreferences) {
            job?.cancel()
            val backoff = wait
            wait = (wait * 2).coerceAtMost(60_000)
            job = scope.launch {
                delay(backoff)
                operation.withLock {
                    // Rescheduling from here on must not cancel this attempt.
                    job = null
                    block(preferences)
                }
            }
        }
        fun stop() { job?.cancel(); job = null; wait = MIN_PUSH_INTERVAL_MS }
    }

    private suspend fun action(startup: Boolean = false, selected: SyncPreferences? = null, block: suspend (SyncPreferences) -> Unit) = operation.withLock {
        mutableState.update { it.copy(inProgress = true) }
        try {
            val preferences = selected ?: settings.awaitLoaded()
            resetVersionIfNeeded(preferences)
            if (normalizeSyncServerBaseUrl(preferences.serverTarget).isEmpty()) status("Sync server target is not set.")
            else block(preferences)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            status(if (startup) "Sync server unavailable. Continued with local state." else "Sync server unavailable.")
        } finally { mutableState.update { it.copy(inProgress = false) } }
    }

    private fun target(preferences: SyncPreferences) = normalizeSyncServerBaseUrl(preferences.serverTarget) to normalizeSyncServerAuthToken(preferences.authToken)
    private fun resetVersionIfNeeded(preferences: SyncPreferences) {
        if (versionTarget != target(preferences)) {
            // A question about the playlists of one account says nothing about another. This one's answer is saved.
            if (versionTarget != null) {
                playlistPush.held = false
                close(question = true)
                mutableState.update { it.copy(playlistSyncPaused = false) }
            }
            versionTarget = target(preferences)
            forgetVersions()
        }
    }
    private fun forgetVersions() {
        lastSyncVersion = 0
        seenVersions.clear()
    }
    private fun status(value: String) { mutableState.update { it.copy(status = value) } }

    /** Repeats a Force Pull that did not work, until it does, the user does something else with sync, or chose another server. */
    private suspend fun pullAgain(preferences: SyncPreferences) {
        val asked = pulling ?: return pullRetry.stop()
        val current = settings.awaitLoaded()
        if (target(preferences) != target(current) || undecided()) { setPulling(null); return pullRetry.stop() }
        // What the user has played meanwhile stays.
        attemptPull(current, applyPlayback = asked == revisions.get())
    }

    private suspend fun attemptPull(preferences: SyncPreferences, applyPlayback: Boolean) {
        try {
            pullNow(preferences, startup = false, applyPlayback = applyPlayback)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            status(PULL_WAITS)
            pullRetry.schedule(preferences)
        }
    }

    private suspend fun pullNow(preferences: SyncPreferences, startup: Boolean, applyPlayback: Boolean = true) {
        val beforeQueue = engine.queue.value
        val beforeRevision = revisions.get()
        val snapshot = client.snapshot(preferences)
        if (snapshot == null) {
            status(if (startup) "Sync server unavailable. Continued with local state." else PULL_WAITS)
            if (!startup) pullRetry.schedule(preferences)
            return
        }
        if (startup) {
            confirmedPreferences = preferences
            pendingStartup = null
        }
        val afterQueue = engine.queue.value
        val unchanged = beforeRevision == revisions.get() &&
            beforeQueue.contentVersion == afterQueue.contentVersion &&
            beforeQueue.current?.uid == afterQueue.current?.uid && beforeQueue.shuffle == afterQueue.shuffle
        val outcome = applySnapshot(snapshot, preferences, if (startup) PlaylistTrigger.START else PlaylistTrigger.PULL,
            preserveEmpty = startup, applyPlayback = if (startup) unchanged else applyPlayback, merge = startup, startup = startup)
        when (outcome) {
            Outcome.DONE -> status(if (!preferences.anyDomain()) "Sync completed with no selected domains." else "Sync pull complete.")
            Outcome.ASKED -> Unit
            Outcome.NOT_SENT -> status("Some local data failed to push to server.")
            Outcome.FAILED -> status(IMPORT_WAITS)
        }
        if (startup) return
        if (outcome.waits) pullRetry.schedule(preferences) else { setPulling(null); pullRetry.stop() }
    }

    private fun setPulling(revision: Long?) {
        pulling = revision
        mutableState.update { it.copy(pullPending = revision != null) }
    }

    /** What became of the playlists and server addresses of a snapshot. */
    private enum class Outcome {
        DONE,
        /** The user has to decide about the playlists, or has dismissed that question. */
        ASKED,
        /** The upload of this device's playlists did not work. */
        NOT_SENT,
        /** They could not be saved on this device, so the server's copy still is to be applied. */
        FAILED;
        val waits get() = this == NOT_SENT || this == FAILED
    }

    /**
     * Startup and realtime pulls merge against the last state this device exchanged with the server: local
     * playback changed while the server was unreachable, or before sync started (e.g. under Android Auto),
     * is pushed instead of being rewound to a server copy no other client changed. Live local playback is
     * never replaced by the startup pull, nor by a [reconnect] pull that holds the same song and queue: its
     * position is only where the song was when it was last stored. Explicit pulls and conflict resolution
     * always apply the server.
     */
    private suspend fun reconcileAppState(
        data: JsonObject, preferences: SyncPreferences, preserveEmpty: Boolean, merge: Boolean, startup: Boolean, reconnect: Boolean,
    ) {
        val target = syncBaseTarget(preferences)
        if (merge) {
            val agreed = base.get(SyncBase.APP_STATE, target)
            val local = localSignature()
            val localNewer = agreed != null && remoteSignature(data) == agreed.remote && local != agreed.local
            if ((startup && engine.player.value.playRequested) || localNewer) {
                if (local != agreed?.local) pushAppState(preferences)
                return
            }
            // A sender that does not know links or the position leaves them out, but still holds this queue.
            if (reconnect && engine.player.value.playRequested &&
                remoteSignature(data, engine.queue.value.links, encodeCurrentIndex(engine.queue.value)) == local) {
                base.set(SyncBase.APP_STATE, target, remoteSignature(data), local)
                return
            }
        }
        if (applyAppState(data, preserveEmpty)) base.set(SyncBase.APP_STATE, target, remoteSignature(data), localSignature())
    }

    private fun localSignature(): String {
        val q = engine.queue.value
        return appStateSignature(q.current?.track, q.entries.map { it.track }, q.shuffle, q.repeat.name.lowercase(), q.links.toList(), encodeCurrentIndex(q))
    }

    /** All playback commands execute together on Main, preserving the legacy ordering. False when nothing was applied. */
    internal suspend fun applyAppState(data: JsonObject, preserveEmpty: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val remote = RemoteQueue(data)
        val current = remote.current
        val remoteQueue = remote.tracks
        if (preserveEmpty && current == null && remoteQueue.isEmpty()) return@withContext false
        suppressUntil = now() + ECHO_WINDOW_MS
        val prepend = current != null && remoteQueue.none { sameTrack(it, current) }
        val tracks = if (prepend) listOf(current) + remoteQueue else remoteQueue
        val remoteIndex = remote.currentIndex
        val remoteLinks = remote.links?.let { links -> if (prepend) links.mapTo(LinkedHashSet()) { it + 1 } else links }
        val servers = mediaServers()
        withContext(applyDispatcher) {
            data.number("volume")?.let { engine.setVolume(it.toInt(), ChangeOrigin.SYNC) }
            data.boolean("shuffle")?.takeIf { it != engine.queue.value.shuffle }?.let { engine.setShuffle(it, ChangeOrigin.SYNC) }
            engine.setRepeat(remoteRepeat(data), ChangeOrigin.SYNC)
            val local = engine.queue.value
            var atRemoteCopy = true
            if (current != null) {
                // Only other songs make another queue. Details and addresses can differ between devices, and loading
                // the queue again for them would interrupt the song.
                val sameSongs = tracks.map { it.songKey() } == local.entries.map { it.track.songKey() }
                // A sender that does not know links must not remove them from the same songs.
                val links = remoteLinks ?: if (sameSongs) local.links else emptySet()
                val addressed = keepAddresses(tracks, local.entries.map { it.track }, servers)
                if (!sameSongs || local.current?.track?.songKey() != current.songKey() || links != local.links) {
                    engine.setQueue(addressed, remoteIndex ?: tracks.indexOfFirst { sameTrack(it, current) }.coerceAtLeast(0), autoPlay = false,
                        origin = ChangeOrigin.SYNC, links = links)
                } else {
                    engine.updateTracks(addressed.mapIndexed { i, track -> track.keepingDetailsOf(local.entries[i].track) }, ChangeOrigin.SYNC)
                    if (remoteIndex != null && remoteIndex != local.order[local.cursor]) {
                        atRemoteCopy = engine.moveToCopy(local.entries[remoteIndex].uid, ChangeOrigin.SYNC)
                    }
                }
            } else if (remoteQueue.isEmpty() && local.entries.isNotEmpty()) {
                engine.setQueue(emptyList(), autoPlay = false, origin = ChangeOrigin.SYNC)
            }
            // A position in a copy the player is not at would be one in another song.
            data.number("position")?.takeIf { atRemoteCopy }?.let { if (abs(engine.positionMs() - it) > 2_500) engine.seekTo(it, ChangeOrigin.SYNC) }
            when (data.string("state")) {
                "playing" -> engine.play(ChangeOrigin.SYNC)
                "paused", "stopped" -> engine.pause(ChangeOrigin.SYNC)
            }
            suppressUntil = now() + ECHO_WINDOW_MS
        }
        true
    }

    private suspend fun applySnapshot(
        snapshot: JsonObject,
        preferences: SyncPreferences,
        trigger: PlaylistTrigger = PlaylistTrigger.START,
        preserveEmpty: Boolean = false,
        applyPlayback: Boolean = true,
        appStateOnly: Boolean = false,
        merge: Boolean = false,
        startup: Boolean = false,
        reconnect: Boolean = false,
    ): Outcome {
        val target = syncBaseTarget(preferences)
        if (!appStateOnly) adoptLegacyBasesOnce(snapshot, preferences)
        forgetRolledBackServer(snapshot, target)
        if (!appStateOnly && preferences.syncSettings) {
            val data = snapshot["settings"] as? JsonObject ?: JsonObject(emptyMap())
            val local = playerSettings.awaitLoaded()
            val enabled = data.normalizationEnabled() ?: local.normalizationEnabled
            val strict = data.normalizationStrict() ?: local.normalizationStrict
            val agreed = base.get(SyncBase.SETTINGS, target)
            val localData = settingsJson(local.normalizationEnabled, local.normalizationStrict)
            val localSignature = settingsSignature(localData)
            val remoteSignature = settingsSignature(data)
            val localChanged = agreed != null && localSignature != agreed.local
            val remoteChanged = agreed != null && remoteSignature != agreed.remote
            if (merge && localChanged && remoteChanged && localSignature != remoteSignature) {
                ask(preferences, playlistsToAskAbout(snapshot, selectedFor(preferences).withoutPendingConnect(), trigger))
            } else if (merge && localChanged && !remoteChanged) {
                settingsPush.push(preferences, localData)
            } else {
                playerSettings.update { it.copy(normalizationEnabled = enabled, normalizationStrict = strict) }
                withContext(applyDispatcher) {
                    suppressUntil = now() + ECHO_WINDOW_MS
                    engine.setNormalization(enabled, strict)
                }
                settingsPush.record(target, data, settingsJson(enabled, strict))
            }
        }
        if (preferences.syncAppState && applyPlayback) {
            (snapshot["app_state"] as? JsonObject)?.let { reconcileAppState(it, preferences, preserveEmpty, merge, startup, reconnect) }
        }
        val outcome = if (appStateOnly || !preferences.syncPlaylists && !preferences.syncProviderConfiguration) Outcome.DONE
            else applyPlaylistSnapshot(snapshot, preferences, trigger)
        val failed = if (outcome == Outcome.FAILED) preferences.namespaces().filter { it in IMPORTED_TOGETHER } else emptyList()
        val version = snapshot.number("version")
        if (version != null) {
            // The version belongs to the whole document, but only the namespaces applied here are up to date.
            lastSyncVersion = maxOf(lastSyncVersion, version)
            for (namespace in if (appStateOnly) listOf(APP_STATE) else preferences.namespaces() - failed.toSet()) {
                seenVersions[namespace] = maxOf(seenVersions[namespace] ?: 0, version)
            }
            base.recordVersion(target, version)
        }
        // A Force Pull is repeated as a whole.
        if (failed.isNotEmpty() && trigger != PlaylistTrigger.PULL) {
            for (namespace in failed) missedUpdates[namespace] = SyncUpdate(namespace, version, null)
            missedRetry.schedule(preferences)
        }
        return outcome
    }

    /** A version below the last one seen means a reset or restored server: nothing agreed with it still holds. */
    private suspend fun forgetRolledBackServer(snapshot: JsonObject, target: String) {
        finishPlaylistImport(target)
        val version = snapshot.number("version") ?: return
        if (serverQueue?.let { it.target == target && version < it.version } == true) serverQueue = null
        if (base.version(target)?.let { version < it } == true) {
            if (serverQueue?.target == target) serverQueue = null
            // Remembered over a restart: playlists the server has lost are neither uploaded nor taken silently.
            base.recordRollback(target, version)
            forgetVersions()
        }
    }

    /**
     * Room's receipt proves the import committed, even if the user edited its result before sync restarted. One of
     * another account says that these playlists are that account's: finished as well, it ends the agreement with
     * [target], and cannot count later for playlists that have changed accounts since.
     */
    private suspend fun finishPlaylistImport(target: String) {
        if (recoveredImportTarget == target) return
        (importReceipt(target) ?: otherImportReceipt(target))?.let {
            base.finishImport(it)
            clearImportReceipt(it.target)
            playlistPush.playlistsAgreed()
        }
        recoveredImportTarget = target
    }

    /** Follows [decidePlaylists] for the playlists in [snapshot]. */
    private suspend fun applyPlaylistSnapshot(snapshot: JsonObject, preferences: SyncPreferences, trigger: PlaylistTrigger): Outcome {
        val target = syncBaseTarget(preferences)
        var step = PlaylistStep.UNCHANGED
        var upload: JsonElement? = null
        val applied = imports.apply {
            if (preferences.syncPlaylists) {
                finishPlaylistImport(target)
                restorePairsOnce(snapshot, target)
            }
            // A connection that drops must not end this between the commit and the agreement.
            withContext(NonCancellable) {
                var summary: ImportSummary? = null
                var plan: PlaylistPlan? = null
                val version = snapshot.number("version")
                // Compare and capture the exact local export to write in the same transaction as the merge.
                playlistTransaction {
                    plan = if (preferences.syncPlaylists) planPlaylists(snapshot, target, trigger) else null
                    val replace = plan?.step == PlaylistStep.TAKE_SERVER
                    // Server addresses have nothing to do with a question about playlists.
                    val asking = plan?.step == PlaylistStep.ASK || plan?.step == PlaylistStep.WAIT
                    if (replace || preferences.syncProviderConfiguration && (!asking || !(snapshot["provider_configuration"] as? JsonObject).isNullOrEmpty())) {
                        val file = buildJsonObject {
                            put("export_version", 1)
                            put("provider_configs", if (preferences.syncProviderConfiguration) snapshot["provider_configuration"] ?: JsonObject(emptyMap()) else JsonObject(emptyMap()))
                            put("custom_playlists", if (replace) snapshot.playlists() else JsonArray(emptyList()))
                        }
                        val copies = plan?.copies
                        if (replace && copies != null) {
                            val answer = base.answer(target)
                            if (answer?.choice == PlaylistChoice.SERVER && answer.local == copies.local && answer.remote == copies.remote) {
                                base.setAnswer(target, answer.copy(importVersion = version))
                            }
                        }
                        summary = config.importJson(file, if (replace) MergePolicy.REPLACE_ALL else MergePolicy.MERGE_KEEP_LOCAL, dryRun = false)
                        if (replace && copies != null) {
                            val saved = config.exportPlaylistsJson()
                            recoveredImportTarget = null
                            saveImportReceipt(PlaylistImportReceipt(target, copies.remote, playlistsSignature(saved),
                                hasPairs(snapshot.playlists()) || hasPairs(saved), version))
                        }
                    }
                }
                plan?.let {
                    step = it.step
                    if (step == PlaylistStep.UPLOAD) upload = it.local
                    if (step == PlaylistStep.TAKE_SERVER) finishPlaylistImport(target)
                    else settle(it, snapshot, preferences, trigger)
                }
                summary
            }
        }
        if (!applied) {
            // The user's answer stands until the import works.
            if (base.answer(target)?.choice == PlaylistChoice.SERVER) {
                answering = preferences
                playlistPush.failed(target)
            }
            return Outcome.FAILED
        }
        upload?.let { if (!playlistPush.push(preferences, it, expectedVersion = snapshot.number("version"))) return Outcome.NOT_SENT }
        return if (step == PlaylistStep.ASK || step == PlaylistStep.WAIT) Outcome.ASKED else Outcome.DONE
    }

    /** A decision about [local] and the server's playlists, and the facts that have to be recorded with it. */
    private class PlaylistPlan(val step: PlaylistStep, val local: JsonElement, val copies: Copies, val pairs: Boolean, val agreed: SyncSignatures?, val arrived: Boolean)

    /** Collects the facts for [decidePlaylists]; changes nothing. */
    private suspend fun planPlaylists(snapshot: JsonObject, target: String, trigger: PlaylistTrigger): PlaylistPlan {
        val local = config.exportPlaylistsJson()
        val remote = snapshot.playlists()
        val copies = Copies(target, playlistsSignature(local), playlistsSignature(remote))
        val known = base.get(SyncBase.PLAYLISTS, target)
        val agreed = known?.takeIf { it.remote != LOST_AGREEMENT }
        val sent = base.sentPlaylists(target)
        val answer = base.answer(target)
        val pairs = hasPairs(local) || hasPairs(remote) || agreed?.pairs == true
        // The agreement can stem from a version that signed addresses with their credentials.
        val facts = PlaylistFacts(copies.local, copies.remote, same = copies.local == copies.remote || samePlaylists(local, remote), localEmpty = (local as? JsonArray).isNullOrEmpty(),
            remoteEmpty = (remote as? JsonArray).isNullOrEmpty(), agreed = agreed != null,
            localChanged = agreed != null && copies.local != agreed.local &&
                playlistsSignature(config.exportPlaylistsWithCredentials(), withCredentials = true) != agreed.local,
            remoteChanged = agreed != null && copies.remote != agreed.remote && playlistsSignature(remote, withCredentials = true) != agreed.remote,
            sent, answer,
            known = known != null || playlistPush.held || answer != null && answer.choice != PlaylistChoice.OPEN, rolledBack = known?.remote == LOST_AGREEMENT)
        return PlaylistPlan(decidePlaylists(facts, trigger), local, copies, pairs, agreed, arrived = copies.remote == sent)
    }

    /** The copies of the playlists when a question that also covers other domains has to include them. */
    private suspend fun playlistsToAskAbout(snapshot: JsonObject, preferences: SyncPreferences, trigger: PlaylistTrigger, alsoOneSided: Boolean = false): Copies? {
        if (!preferences.syncPlaylists) return null
        val plan = planPlaylists(snapshot, syncBaseTarget(preferences), trigger)
        val oneSided = plan.step == PlaylistStep.UPLOAD || plan.step == PlaylistStep.TAKE_SERVER
        return plan.copies.takeIf { plan.step == PlaylistStep.ASK || alsoOneSided && oneSided }
    }

    /** Records what follows from a decision that did not import the server's playlists. */
    private suspend fun settle(plan: PlaylistPlan, snapshot: JsonObject, preferences: SyncPreferences, trigger: PlaylistTrigger) {
        val target = plan.copies.target
        val remote = snapshot.playlists()
        val version = snapshot.number("version")
        when (plan.step) {
            PlaylistStep.AGREED -> return playlistPush.record(target, remote, plan.local, version)
            PlaylistStep.UNCHANGED -> if (plan.agreed != SyncSignatures(plan.copies.remote, plan.copies.local, plan.pairs) || playlistPush.held || base.answer(target) != null) {
                return playlistPush.record(target, remote, plan.local, version)
            }
            else -> Unit
        }
        if (plan.arrived) base.set(SyncBase.PLAYLISTS, target, plan.copies.remote, pairs = plan.pairs, version = version)
        when (plan.step) {
            PlaylistStep.UPLOAD -> {
                // The upload before this one has arrived, which settles what it was the answer to.
                if (plan.arrived) base.setAnswer(target, null)
                playlistPush.held = false
                close(question = true)
            }
            PlaylistStep.ASK, PlaylistStep.WAIT -> {
                playlistPush.held = true
                playlistPush.heldLocal = plan.copies.local
                answering = null
                if (plan.step == PlaylistStep.WAIT) close(question = true) else {
                    saveOpenQuestion(plan.copies)
                    askAboutPlaylists(preferences, plan.copies)
                }
                mutableState.update { it.copy(playlistSyncPaused = true) }
                status(if (plan.step == PlaylistStep.WAIT || trigger == PlaylistTrigger.REALTIME) PLAYLISTS_PAUSED
                    else "Sync cancelled: playlist overwrite requires confirmation.")
            }
            else -> Unit
        }
    }

    /**
     * Restores pairs once per account, in a transaction of its own that a failed import cannot roll back. The
     * mark follows the commit: marked but unsaved pairs would be erased on the server by the next upload.
     * Not cancellable, so that a dropped connection does not interrupt it halfway.
     */
    private suspend fun restorePairsOnce(snapshot: JsonObject, target: String) = withContext(NonCancellable) {
        if (base.pairsRestored(target)) return@withContext
        var restored: PairRestore? = null
        playlistTransaction { restored = restorePairs(snapshot, config).also { if (it.after != it.before) base.setRestoring(target, it) } }
        // The app can have died after an earlier commit; then only its record tells the restored pairs from an edit.
        val saved = restored?.let { now -> if (now.after != now.before) now else base.restoring(target)?.takeIf { it.after == now.after } }
        saved?.let { base.adopt(it, target) }
        base.markPairsRestored(target)
    }

    private suspend fun adoptLegacyBasesOnce(snapshot: JsonObject, preferences: SyncPreferences) {
        if (legacyBasesChecked) return
        adoptLegacyBases(snapshot, preferences)
        legacyBasesChecked = true
    }

    private suspend fun adoptLegacyBases(snapshot: JsonObject, preferences: SyncPreferences) {
        val url = normalizeSyncServerBaseUrl(preferences.serverTarget)
        val target = syncBaseTarget(preferences)
        val signatures = mapOf(
            SyncBase.APP_STATE to remoteSignature(snapshot["app_state"] as? JsonObject ?: JsonObject(emptyMap())),
            SyncBase.PLAYLISTS to playlistsSignature(snapshot["playlists"], withCredentials = true),
            SyncBase.SETTINGS to settingsSignature(snapshot["settings"] ?: JsonObject(emptyMap())),
        )
        for (legacy in base.legacyTargets()) {
            if (legacy == url) for ((domain, signature) in signatures) {
                val agreed = base.get(domain, legacy)
                if (agreed?.remote == signature && base.get(domain, target) == null) {
                    base.set(domain, target, agreed.remote, agreed.local)
                }
            }
            base.clear(legacy)
        }
    }

    private fun hasPairs(playlists: JsonElement) = (playlists as? JsonArray)?.any {
        ((it as? JsonObject)?.get("pairs") as? JsonArray)?.isNotEmpty() == true
    } == true

    private fun observeLocalChanges() {
        if (!observing.compareAndSet(false, true)) return
        scope.launch {
            launch { playlistPush.consume() }
            launch { settingsPush.consume() }
            // Watch child tables directly: a track/source write need not also touch its parent.
            launch { playlistChanges.collect { playlistPush.request() } }
            launch { playerSettings.settings.map { settingsJson(it.normalizationEnabled, it.normalizationStrict) }.distinctUntilChanged().collect { settingsPush.request() } }
            engine.awaitRestored()
            if (engine.queue.value.entries.isNotEmpty()) observedQueue = true
            launch { engine.queue.collect { if (it.entries.isNotEmpty()) observedQueue = true } }
            launch {
                // EngineChange covers discrete queue, status, volume and exact-position seek mutations.
                engine.changes.collect { change ->
                    if (change.origin == ChangeOrigin.USER) {
                        revisions.incrementAndGet()
                        if (engine.queue.value.entries.isNotEmpty()) observedQueue = true
                        if (canPush()) pushRequests.trySend(Unit)
                    }
                }
            }
            for (ignored in pushRequests) {
                if (lastAppPushAt != Long.MIN_VALUE) delay((MIN_PUSH_INTERVAL_MS - (now() - lastAppPushAt)).coerceAtLeast(0))
                // Consume changes coalesced during the throttle delay; serialize the latest state once.
                while (pushRequests.tryReceive().isSuccess) Unit
                operation.withLock {
                    val preferences = realtimePreferences() ?: return@withLock
                    if (canPush() && preferences.syncAppState && normalizeSyncServerBaseUrl(preferences.serverTarget).isNotEmpty()) {
                        pushAppState(preferences)
                    }
                }
            }
        }
    }

    private fun canPush() = confirmedPreferences != null && observedQueue && now() >= suppressUntil && !undecided { it.syncAppState }

    private fun canWriteAppState(preferences: SyncPreferences): Boolean {
        if (canPush()) return true
        // Connect temporarily unconfirms this account. Retry only if it restores that account.
        if (confirmedPreferences == null) deferredAppPushTarget = syncBaseTarget(preferences)
        return false
    }

    private fun realtimePreferences(): SyncPreferences? = confirmedPreferences?.let { confirmed ->
        selectedFor(confirmed).withoutPendingConnect()
    }
    private fun SyncPreferences.withoutPendingConnect() = pendingConnect?.let { only(namespaces() - it.namespaces().toSet()) } ?: this
    /** The domains selected now, for the account of [account]. */
    private fun selectedFor(account: SyncPreferences) =
        settings.preferences.value.copy(serverTarget = account.serverTarget, authToken = account.authToken)

    private suspend fun pushAppState(preferences: SyncPreferences): Boolean {
        if (!canWriteAppState(preferences)) return true
        if (lastAppPushAt != Long.MIN_VALUE) delay((MIN_PUSH_INTERVAL_MS - (now() - lastAppPushAt)).coerceAtLeast(0))
        if (!canWriteAppState(preferences)) return true
        val revision = revisions.get()
        val (payload, entries) = withContext(applyDispatcher) { AppStateSyncPayload.capture(engine) to engine.queue.value.entries }
        val target = syncBaseTarget(preferences)
        val clientId = settings.clientId()
        val epoch = synchronized(transportLock) { connectionEpoch }
        // Transport-only changes (play/pause/seek/next) merge without the queue while the server still
        // holds the exact queue this client stored; any other write to the document makes the merge conflict.
        val known = serverQueue?.takeIf {
            it.epoch == epoch && it.target == target && it.entries === entries &&
                payload.currentTrack != null && target !in mergeUnsupported
        }
        // A failed or interrupted write cannot establish what the server now holds.
        serverQueue = null
        var result = known?.let { previous ->
            try {
                client.merge(preferences, "app-state", clientId, payload.toJson(includeQueue = false), previous.version) { call ->
                    synchronized(transportLock) {
                        if (connectionEpoch != epoch) false
                        else { inFlightPatch = call; true }
                    }
                }
            } finally {
                synchronized(transportLock) { inFlightPatch = null }
            }
        }
        if (result == WriteResult.Unsupported) mergeUnsupported += target
        if (result == null || result == WriteResult.RetryFull || result == WriteResult.Unsupported) {
            if (!canWriteAppState(preferences)) return true
            result = client.pushVersioned(preferences, "app-state", clientId, payload.toJson(), readVersion = target !in mergeUnsupported)
        }
        // Even failed attempts are throttled: never burst on a failing server.
        lastAppPushAt = now()
        if (result !is WriteResult.Stored) return false
        pushedRevision.accumulateAndGet(revision) { a, b -> maxOf(a, b) }
        serverQueue = result.version?.let { ServerQueue(target, entries, it, epoch) }
        base.set(SyncBase.APP_STATE, target, payload.signature())
        return true
    }

    private class ServerQueue(val target: String, val entries: List<QueueEntry>, val version: Long, val epoch: Long)

    private fun invalidateTransport(): Long = synchronized(transportLock) {
        inFlightPatch?.cancel()
        mutableState.update { it.copy(realtimeConnected = false) }
        ++connectionEpoch
    }

    /**
     * Uploads this device's data after the user chose it, or on Connect. Playlists follow [decidePlaylists] like
     * everywhere, so a choice made for other copies than these is not carried out blindly. Returns the domains that
     * still have to be sent.
     */
    private suspend fun pushLocal(preferences: SyncPreferences, snapshot: JsonObject, firstConnect: Boolean = false): SyncPreferences = supervisorScope {
        val id = settings.clientId()
        // Goes first: the other uploads move the version it expects.
        playlistPush.conflicted = false
        val trigger = if (firstConnect) PlaylistTrigger.CONNECT else PlaylistTrigger.START
        val playlistsStored = !preferences.syncPlaylists || domainPush {
            !applyPlaylistSnapshot(snapshot, preferences.copy(syncProviderConfiguration = false), trigger).waits
        }
        if (!playlistsStored && firstConnect && playlistPush.conflicted) return@supervisorScope preferences
        // The user can have switched domains off meanwhile.
        val others = if (firstConnect) preferences.only(settings.preferences.value.namespaces()) else preferences
        val appState = async { !others.syncAppState || pushAppState(preferences) }
        val settingsSent = async { !others.syncSettings || domainPush { settingsPush.push(preferences) } }
        val providers = async { !others.syncProviderConfiguration || domainPush { client.push(preferences, "provider-configuration", id, config.exportProviderConfigJson()) } }
        preferences.copy(syncPlaylists = !playlistsStored, syncAppState = !appState.await(), syncSettings = !settingsSent.await(), syncProviderConfiguration = !providers.await())
    }

    /** Whether the queue, settings and server addresses in [snapshot] are what this device has, as far as it syncs them. */
    private suspend fun holdsOurData(snapshot: JsonObject, preferences: SyncPreferences): Boolean {
        fun stored(namespace: String) = snapshot[namespace] as? JsonObject ?: JsonObject(emptyMap())
        if (preferences.syncAppState && if (hasServerData(snapshot, preferences.only(listOf(APP_STATE)))) !isOurQueue(stored(APP_STATE))
            else engine.queue.value.entries.isNotEmpty()) return false
        if (preferences.syncSettings) {
            val local = playerSettings.awaitLoaded()
            if (stored("settings").run { normalizationEnabled() != local.normalizationEnabled || normalizationStrict() != local.normalizationStrict }) return false
        }
        if (!preferences.syncProviderConfiguration) return true
        val local = config.exportProviderConfigJson() as? JsonObject ?: JsonObject(emptyMap())
        fun JsonObject.address(provider: String) = (get(provider) as? JsonObject)?.string("base_url").orEmpty()
        return listOf("jellyfin", "plex").all { isSameServer(stored("provider_configuration").address(it), local.address(it)) }
    }

    /** Also false when the file of a custom song has moved, which the signatures do not tell. */
    private fun isOurQueue(data: JsonObject): Boolean {
        if (remoteSignature(data) != localSignature()) return false
        val remote = RemoteQueue(data)
        val queue = engine.queue.value
        val local = queue.entries.map { it.track }
        // A current song that is not in the received queue comes before it.
        val received = remote.tracks.let { if (it.size < local.size) listOfNotNull(remote.current) + it else it }
        return (received.zip(local) + listOfNotNull(remote.current).zip(listOfNotNull(queue.current?.track))).none { (theirs, ours) -> theirs.hasMovedFrom(ours) }
    }

    /** Records what [holdsOurData] has found, so that only later changes count. */
    private suspend fun agreeOnOurData(snapshot: JsonObject, preferences: SyncPreferences) {
        val target = syncBaseTarget(preferences)
        (snapshot[APP_STATE] as? JsonObject)?.takeIf { hasServerData(snapshot, preferences.only(listOf(APP_STATE))) }?.let { base.set(SyncBase.APP_STATE, target, remoteSignature(it)) }
        (snapshot["settings"] as? JsonObject)?.takeIf { preferences.syncSettings }?.let {
            settingsPush.record(target, it, settingsJson(it.normalizationEnabled() == true, it.normalizationStrict() == true))
        }
    }

    private suspend fun domainPush(block: suspend () -> Boolean): Boolean = try { block() } catch (e: Exception) {
        if (e is CancellationException) throw e
        false
    }

    /**
     * Playlists or settings. While sync is confirmed, local changes are pushed at least
     * [MIN_PUSH_INTERVAL_MS] apart (failed attempts included), and only when the local export differs
     * from the merge base, so a remote copy just applied is never echoed back.
     */
    private inner class DomainPush(
        val domain: SyncBase,
        val namespace: String,
        val selected: (SyncPreferences) -> Boolean,
        /** Without a base only Connect or a confirmed pull may decide which side wins. */
        val requireBase: Boolean,
        val export: suspend () -> JsonElement,
        val signature: (JsonElement) -> String,
    ) {
        val requests = Channel<Unit>(Channel.CONFLATED)
        /** A question about playlists is open or was dismissed; pushing would bypass the user's choice. */
        @Volatile var held = false
        /** The signature of this device's playlists in that question. Only after an edit there is something new to decide. */
        var heldLocal: String? = null
        private var lastPushAt = Long.MIN_VALUE
        private var retryJob: Job? = null
        private var retryDelay = MIN_PUSH_INTERVAL_MS
        private var pendingTarget: String? = null
        /** The last attempt failed, so the server has to be read before the next. */
        var retrying = false
            private set
        /** The last attempt failed because the server has a newer version. */
        var conflicted = false

        private fun canPush() = confirmedPreferences != null && !undecided(selected)
        private fun answered() = domain == SyncBase.PLAYLISTS && answering != null && !undecided(selected)
        fun request() {
            if (canPush() || answered() || domain == SyncBase.PLAYLISTS && playlistOnlyConnectQuestion() != null) requests.trySend(Unit)
        }

        suspend fun consume() {
            for (ignored in requests) {
                throttle()
                // Consume changes coalesced during the throttle delay; export the latest state once.
                while (requests.tryReceive().isSuccess) Unit
                operation.withLock {
                    if (domain == SyncBase.PLAYLISTS) playlistOnlyConnectQuestion()?.let { open ->
                        if (signature(export()) != open.playlists?.local) refreshConnectQuestion(open)
                        return@withLock
                    }
                    val answered = answered()
                    val preferences = (if (answered) answering?.let(::selectedFor) else realtimePreferences()) ?: return@withLock
                    val target = syncBaseTarget(preferences)
                    if (!(answered || canPush()) || !selected(preferences) || target.isEmpty()) return@withLock
                    val agreed = base.get(domain, target)?.takeIf { it.remote != LOST_AGREEMENT }
                    if (agreed == null && requireBase && pendingTarget != target && !answered && !held) return@withLock
                    if (domain == SyncBase.PLAYLISTS) {
                        if (!answered && (held || !retrying) && signature(export()) == (if (held) heldLocal else agreed?.local)) return@withLock
                        if (!domainPush { reconcile(preferences) }) failed(target)
                        return@withLock
                    }
                    if (retrying) {
                        val snapshot = client.snapshot(preferences)
                        if (snapshot == null) {
                            scheduleRetry()
                        } else {
                            retrying = false
                            val domains = preferences.copy(syncAppState = false, syncProviderConfiguration = false,
                                syncPlaylists = domain == SyncBase.PLAYLISTS, syncSettings = domain == SyncBase.SETTINGS)
                            applySnapshot(snapshot, domains, applyPlayback = false, merge = true)
                        }
                        return@withLock
                    }
                    domainPush {
                        val data = export()
                        signature(data) == agreed?.local || push(preferences, data)
                    }
                }
            }
        }

        /**
         * Playlists only: reads the server right before an automatic upload or for the user's answer, so that
         * [decidePlaylists] knows what this device has not seen. False when nothing was decided and it has to run again.
         */
        private suspend fun reconcile(preferences: SyncPreferences): Boolean {
            val snapshot = client.snapshot(preferences)
            if (snapshot?.number("version") == null) return false
            forgetRolledBackServer(snapshot, syncBaseTarget(preferences))
            retrying = false
            // The snapshot's version is not recorded: only its playlists are applied here.
            val applied = applyPlaylistSnapshot(snapshot, preferences.copy(syncProviderConfiguration = false), PlaylistTrigger.REALTIME) != Outcome.FAILED
            // A failed upload has scheduled its own retry.
            if (applied && !retrying) stopRetrying()
            return applied
        }

        suspend fun carryOutAnswer(preferences: SyncPreferences, useLocal: Boolean) {
            held = false
            when {
                !domainPush { reconcile(preferences) } -> { failed(syncBaseTarget(preferences)); status(CHOICE_WAITS) }
                held -> Unit
                retrying -> status("Some local data failed to push to server.")
                else -> status(if (useLocal) "Pushed local data to server." else "Sync pull complete.")
            }
        }

        /** Playlists always need the [expectedVersion] their upload was decided on. */
        suspend fun push(preferences: SyncPreferences, data: JsonElement? = null, expectedVersion: Long? = null): Boolean {
            throttle()
            val target = syncBaseTarget(preferences)
            pendingTarget = target
            var payload = data
            var conflict = false
            var version: Long? = null
            val success = domainPush {
                val current = payload ?: export().also { payload = it }
                val id = settings.clientId()
                if (domain == SyncBase.PLAYLISTS) {
                    if (expectedVersion == null) return@domainPush false
                    base.setSentPlaylists(target, signature(current))
                    val result = client.pushPlaylists(preferences, id, current, expectedVersion)
                    conflict = result == WriteResult.Conflict
                    // A server that ever is behind this write has lost it, also when it does not say its version.
                    if (result is WriteResult.Stored) version = maxOf(expectedVersion, result.version ?: 0)
                    if (conflict) base.setSentPlaylists(target, null)
                    result is WriteResult.Stored
                } else client.push(preferences, namespace, id, current)
            }
            // Even failed attempts are throttled: never burst on a failing server.
            lastPushAt = now()
            if (success) {
                record(target, checkNotNull(payload), version = version)
                version?.let { lastSyncVersion = maxOf(lastSyncVersion, it) }
                stopRetrying()
            } else failed(target, conflict)
            return success
        }

        fun failed(target: String, conflict: Boolean = false) {
            lastPushAt = now()
            pendingTarget = target
            conflicted = conflict
            retrying = true
            scheduleRetry()
        }

        private fun stopRetrying() {
            retryJob?.cancel()
            retryJob = null
            retryDelay = MIN_PUSH_INTERVAL_MS
            pendingTarget = null
            retrying = false
            conflicted = false
        }

        private fun scheduleRetry() {
            if (retryJob != null) return
            val backoff = retryDelay
            retryDelay = (retryDelay * 2).coerceAtMost(60_000)
            retryJob = scope.launch {
                delay(backoff)
                retryJob = null
                request()
            }
        }

        /**
         * Remote wire data and its locally applied representation may differ after a lossy import. [version]: the
         * document version known to have [data].
         */
        suspend fun record(target: String, data: JsonElement, local: JsonElement = data, version: Long? = null) {
            retrying = false
            if (domain != SyncBase.PLAYLISTS) return base.set(domain, target, signature(data), signature(local))
            base.set(domain, target, signature(data), signature(local), hasPairs(data) || hasPairs(local), version)
            base.setAnswer(target, null)
            base.setSentPlaylists(target, null)
            playlistsAgreed()
        }

        fun playlistsAgreed() {
            retrying = false
            held = false
            close(question = true)
            answering = null
            mutableState.update { it.copy(playlistSyncPaused = false) }
        }

        private suspend fun throttle() {
            if (lastPushAt != Long.MIN_VALUE) delay((MIN_PUSH_INTERVAL_MS - (now() - lastPushAt)).coerceAtLeast(0))
        }
    }

    private fun beginRealtime() {
        synchronized(realtimeLock) {
            realtimeJob?.cancel()
            val initial = confirmedPreferences ?: pendingStartup ?: return
            realtimeJob = scope.launch {
                network.available.collectLatest { online ->
                    if (!online) { mutableState.update { it.copy(realtimeConnected = false) }; return@collectLatest }
                    var backoff = MIN_PUSH_INTERVAL_MS
                    while (pendingStartup != null) {
                        action(startup = true, selected = initial) { pullNow(it, startup = true) }
                        if (pendingStartup == null) break
                        delay(jitter(backoff))
                        backoff = (backoff * 2).coerceAtMost(60_000)
                    }
                    confirmedPreferences?.let { reconnect(it) }
                }
            }
        }
    }

    private suspend fun reconnect(preferences: SyncPreferences) {
        var backoff = 1_000L
        while (currentCoroutineContext().isActive) {
            var openedAt: Long? = null
            try {
                client.updates(preferences, onOpening = ::invalidateTransport, onDisconnected = { invalidateTransport() }).collect { message ->
                    when (message) {
                        is SocketMessage.Open -> {
                            openedAt = now()
                            operation.withLock {
                                val open = playlistOnlyConnectQuestion()
                                if (open != null) refreshConnectQuestion(open)
                                else if (!awaitsAnswer()) {
                                    // Local playback changed since the last push (e.g. started from the car while sync was
                                    // still connecting) is newer than the server's copy: store it before the pull can rewind it.
                                    val current = realtimePreferences() ?: preferences
                                    if (current.syncAppState && revisions.get() != pushedRevision.get() && canPush()) pushAppState(current)
                                    val revision = revisions.get()
                                    val snapshot = client.snapshot(preferences) ?: throw IOException("Sync server unavailable.")
                                    // Changes made while the snapshot loads are newer than it; their own push follows.
                                    applySnapshot(snapshot, realtimePreferences() ?: preferences,
                                        applyPlayback = revision == revisions.get(), merge = true, reconnect = true)
                                }
                            }
                            synchronized(transportLock) {
                                if (connectionEpoch == message.epoch) mutableState.update { it.copy(realtimeConnected = true) }
                            }
                            playlistPush.request()
                            settingsPush.request()
                        }
                        is SocketMessage.Update -> operation.withLock { receiveUpdate(preferences, message.event) }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                mutableState.update { it.copy(realtimeConnected = false) }
            }
            if (openedAt?.let { now() - it >= 30_000 } == true) backoff = 1_000L
            delay(jitter(backoff))
            backoff = (backoff * 2).coerceAtMost(60_000)
        }
    }

    /**
     * Reads the namespace of [event] unless its version was seen. If it can't be read, that version still counts
     * as unseen, and it is tried again until it, or a later read of the namespace, succeeds.
     */
    internal suspend fun receiveUpdate(preferences: SyncPreferences, event: SyncUpdate) {
        if (event.namespace == "playlists") playlistOnlyConnectQuestion()?.let { open ->
            if (target(open.preferences) == target(preferences)) refreshConnectQuestion(open)
            return
        }
        if (undecided { event.namespace in it.namespaces() }) return
        val current = realtimePreferences() ?: preferences
        if (target(preferences) != target(current)) return
        resetVersionIfNeeded(preferences)
        try { readUpdate(preferences, current, event) } catch (_: IOException) {
            val earlier = missedUpdates[event.namespace]
            if (earlier?.version == null || event.version == null || event.version > earlier.version) missedUpdates[event.namespace] = event
            missedRetry.schedule(preferences)
        }
    }

    private suspend fun readMissedUpdates(preferences: SyncPreferences) {
        // A reconnect can have read them meanwhile.
        val events = missedUpdates.values.filter { it.version == null || it.version > (seenVersions[it.namespace] ?: 0) }
        missedUpdates.clear()
        if (confirmedPreferences == null) return
        for (event in events) receiveUpdate(preferences, event)
        if (missedUpdates.isEmpty()) missedRetry.stop()
    }

    private suspend fun readUpdate(preferences: SyncPreferences, current: SyncPreferences, event: SyncUpdate) {
        if (event.version != null && event.version < lastSyncVersion) {
            if (awaitsAnswer()) return
            applySnapshot(client.snapshot(preferences) ?: throw IOException("Sync server unavailable."), current, merge = true)
            return
        }
        if (event.sourceClientId == settings.clientId()) return
        val seen = seenVersions[event.namespace] ?: 0
        if (event.version != null && event.version <= seen) return
        when (event.namespace) {
            APP_STATE -> if (current.syncAppState) {
                val snapshot = client.appState(preferences) ?: client.changes(preferences, seen) ?: return
                applySnapshot(snapshot, current, appStateOnly = true, merge = true)
            }
            "playlists", "provider_configuration", "settings" -> {
                if (event.namespace in current.namespaces()) client.changes(preferences, seen)?.let {
                    val domain = current.copy(
                        syncAppState = false, syncPlaylists = event.namespace == "playlists",
                        syncSettings = event.namespace == "settings",
                        syncProviderConfiguration = event.namespace == "provider_configuration",
                    )
                    applySnapshot(it, domain, PlaylistTrigger.REALTIME, applyPlayback = false)
                }
            }
        }
    }

    internal companion object {
        const val ECHO_WINDOW_MS = 3_500L
        const val MIN_PUSH_INTERVAL_MS = 2_000L
        fun hasServerData(snapshot: JsonObject, preferences: SyncPreferences): Boolean {
            val app = snapshot["app_state"] as? JsonObject
            val hasTrack = try { app?.get("current_track")?.let { AppJson.decodeFromJsonElement(Track.serializer(), it) } != null } catch (_: Exception) { false }
            return (preferences.syncAppState && (hasTrack || (app?.get("queue") as? JsonArray)?.isNotEmpty() == true)) ||
                (preferences.syncPlaylists && (snapshot["playlists"] as? JsonArray)?.isNotEmpty() == true) ||
                (preferences.syncProviderConfiguration && (snapshot["provider_configuration"] as? JsonObject)?.isNotEmpty() == true) ||
                (preferences.syncSettings && (snapshot["settings"] as? JsonObject)?.isNotEmpty() == true)
        }
    }
}

private const val APP_STATE = "app_state"
/** The namespaces one import applies, so that they fail together. */
private val IMPORTED_TOGETHER = setOf("playlists", "provider_configuration")
private const val PLAYLISTS_PAUSED = "Playlist sync paused: confirm in Settings"
internal const val PULL_WAITS = "Sync server unavailable. The pull will be repeated when it can be reached."
internal const val IMPORT_WAITS = "Some server data could not be saved. It will be tried again."
internal const val CHOICE_WAITS = "Sync server unavailable. Your choice will be applied when it can be reached."

private fun JsonObject.normalizationEnabled() = boolean("audio_normalization_enabled") ?: boolean("audioNormalizationEnabled")
private fun JsonObject.normalizationStrict() = boolean("audio_normalization_strict_mode") ?: boolean("audioNormalizationStrictMode")
private fun JsonObject.playlists(): JsonElement = get("playlists") ?: JsonArray(emptyList())

/** The document namespaces the user syncs, by their wire names. */
private fun SyncPreferences.namespaces() = listOfNotNull(APP_STATE.takeIf { syncAppState }, "playlists".takeIf { syncPlaylists },
    "settings".takeIf { syncSettings }, "provider_configuration".takeIf { syncProviderConfiguration })

private fun SyncPreferences.only(namespaces: Collection<String>) = copy(syncAppState = syncAppState && APP_STATE in namespaces,
    syncPlaylists = syncPlaylists && "playlists" in namespaces, syncSettings = syncSettings && "settings" in namespaces,
    syncProviderConfiguration = syncProviderConfiguration && "provider_configuration" in namespaces)

private fun SyncPreferences.anyDomain() = syncAppState || syncPlaylists || syncSettings || syncProviderConfiguration

/**
 * [appStateSignature] of a received app state. [missingLinks] and [missingIndex] stand in for what the
 * sender left out; the links index the queue as applied, current track included.
 */
internal fun remoteSignature(data: JsonObject, missingLinks: Set<Int> = emptySet(), missingIndex: Int? = null): String {
    val remote = RemoteQueue(data)
    val links = remote.links?.toList() ?: run {
        // appStateSignature counts a prepended current track itself.
        val offset = if (remote.current != null && remote.tracks.none { sameTrack(it, remote.current) }) 1 else 0
        missingLinks.map { it - offset }
    }
    return appStateSignature(remote.current, remote.tracks, data.boolean("shuffle"), remoteRepeat(data).name.lowercase(), links,
        remote.currentIndex ?: missingIndex)
}

private fun remoteRepeat(data: JsonObject) = when (data.string("repeat_mode")) { "one" -> RepeatMode.ONE; "all" -> RepeatMode.ALL; else -> RepeatMode.OFF }

/** Legacy payload: queue is insertion order, not shuffled play order. Defaults omit null/empty data. Addresses go without credentials. */
internal data class AppStateSyncPayload(
    val state: String,
    val shuffle: Boolean,
    val repeatMode: String,
    val volume: Int,
    val position: Long,
    val duration: Long,
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val links: List<Int> = emptyList(),
    val queueLinks: JsonArray = JsonArray(emptyList()),
    val currentIndex: Int? = null,
) {
    fun toJson(includeQueue: Boolean = true): JsonObject = buildJsonObject {
        put("state", state); put("shuffle", shuffle); put("repeat_mode", repeatMode)
        put("volume", volume); put("position", position); put("duration", duration)
        currentTrack?.let { put("current_track", AppJson.encodeToJsonElement(Track.serializer(), it)) }
        if (includeQueue && queue.isNotEmpty()) {
            put("queue", JsonArray(queue.map { AppJson.encodeToJsonElement(Track.serializer(), it) }))
            put("queue_links", queueLinks)
        }
        // A merge keeps keys it does not name, so it has to clear the index of an earlier song.
        if (currentIndex != null) put("current_queue_index", currentIndex)
        else if (!includeQueue && currentTrack != null) put("current_queue_index", JsonNull)
    }
    fun signature() = appStateSignature(currentTrack, queue, shuffle, repeatMode, links, currentIndex)
    companion object {
        fun capture(engine: PlaybackEngine): AppStateSyncPayload {
            val queue = engine.queue.value
            val player = engine.player.value
            return AppStateSyncPayload(
                when (player.status) { PlaybackStateType.PLAYING -> "playing"; PlaybackStateType.PAUSED -> "paused"; else -> "stopped" },
                queue.shuffle, queue.repeat.name.lowercase(), player.volume, engine.positionMs(), player.durationMs,
                queue.current?.track?.withoutCredentials(), queue.entries.map { it.track.withoutCredentials() }, queue.links.toList(), encodeQueueLinks(queue),
                encodeCurrentIndex(queue),
            )
        }
    }
}
