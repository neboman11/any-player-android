package com.anyplayer.android.sync

import androidx.room.withTransaction
import com.anyplayer.android.data.db.AppDatabase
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
    private val playlistChanges: Flow<*>,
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
    ) : this(engine, settings, playerSettings, playlists, config, client, network,
        CoroutineScope(SupervisorJob() + Dispatchers.IO), Dispatchers.Main.immediate,
        { System.nanoTime() / 1_000_000 }, { jitterBase -> Random.nextLong((jitterBase * 3 / 4).coerceAtLeast(1), jitterBase + 1) },
        imports, base, { block -> database.withTransaction { block() } },
        database.invalidationTracker.createFlow("custom_playlists", "playlist_tracks", "union_playlist_sources", "playlist_song_links"))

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
    /** The open question about all selected domains, from Connect or about the settings. */
    @Volatile private var conflict: Conflict? = null
    /** Its answer, until every domain followed it. Nothing is sent or applied automatically before that. */
    @Volatile private var choice: Choice? = null
    private val choiceRetry = Retry { carryOut(it) }
    /** The open question about playlists alone. */
    @Volatile private var question: Question? = null
    /** The account whose playlists answer is still to be carried out; works without a confirmed connection, too. */
    @Volatile private var answering: SyncPreferences? = null
    /** Updates whose namespace could not be read yet, by namespace. */
    private val missedUpdates = HashMap<String, SyncUpdate>()
    private val missedRetry = Retry(::readMissedUpdates)
    @Volatile private var confirmedPreferences: SyncPreferences? = null
    @Volatile private var pendingStartup: SyncPreferences? = null
    private var legacyBasesChecked = false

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
        forgetConflict()
        // Even a failed explicit Connect ends continuity with the previous server.
        invalidateTransport()
        observeLocalChanges()
        scope.launch {
            engine.awaitRestored()
            settings.awaitLoaded()
            // Do not race conflict detection with an existing socket or queued automatic pushes.
            realtimeJob?.cancelAndJoin()
            action { preferences ->
                val snapshot = client.snapshot(preferences)
                if (snapshot == null) {
                    confirmedPreferences = null
                    status("Sync server unavailable.")
                } else {
                    confirmedPreferences = preferences
                    val asked = preferences.takeIf { it.syncPlaylists }?.let { compare(snapshot, it) }
                    val open = if (asked == null || asked.local != asked.remote || (snapshot["playlists"] as? JsonArray).isNullOrEmpty()) preferences
                        else preferences.copy(syncPlaylists = false).also {
                            restorePairsOnce(snapshot, asked.target)
                            playlistPush.record(asked.target, snapshot.playlists(), config.exportPlaylistsJson())
                        }
                    if (hasServerData(snapshot, open)) ask(Conflict(preferences, asked))
                    else status(if (pushLocal(open, snapshot, toEmptyServer = true)) "Connected. Pushed local data to server." else "Connected, but some local data failed to push.")
                }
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

    override fun pull() {
        observeLocalChanges()
        // The user turns to the server again, so an answer still waiting for it is out of date.
        choice = null
        mutableState.update { it.copy(playlistConfirmationRequired = false) }
        scope.launch { engine.awaitRestored(); action { pullNow(it, startup = false) } }
    }

    private class Question(val target: String, val local: String, val remote: String, val preferences: SyncPreferences)
    /** [playlists]: the copies the question was asked about, when playlists are synced. */
    private class Conflict(val preferences: SyncPreferences, val playlists: Question?)
    private class Choice(val preferences: SyncPreferences, val useLocal: Boolean)

    private suspend fun compare(snapshot: JsonObject, preferences: SyncPreferences) = Question(syncBaseTarget(preferences),
        playlistsSignature(config.exportPlaylistsJson()), playlistsSignature(snapshot.playlists()), preferences)

    private fun ask(asked: Conflict) {
        conflict = asked
        mutableState.update { it.copy(conflictPending = true, status = "Server already has synced data - choose which side to keep.") }
    }

    /** Whether the user has to decide first, or has decided and the server does not know yet. */
    private fun undecided() = state.value.conflictPending || choice != null

    /**
     * The answer belongs to the exact playlists that were compared for the question. It is kept, over a restart
     * too, until the server has confirmed the result; if either copy changed meanwhile, it is decided again.
     */
    override fun resolveConflict(useLocal: Boolean) {
        val all = conflict?.takeIf { state.value.conflictPending }
        val playlists = if (all != null) all.playlists else question
        val preferences = all?.preferences ?: playlists?.preferences ?: return
        val made = Choice(preferences, useLocal)
        if (all != null) choice = made
        conflict = null
        question = null
        mutableState.update { it.copy(conflictPending = false, playlistConfirmationRequired = false) }
        scope.launch {
            action { current ->
                if (target(preferences) != target(current)) {
                    cancelConnect()
                    return@action
                }
                playlists?.let { base.setAnswer(it.target, PlaylistAnswer(it.local, it.remote, if (useLocal) PlaylistChoice.LOCAL else PlaylistChoice.SERVER)) }
                if (all == null) {
                    answering = preferences
                    playlistPush.carryOutAnswer(current, useLocal)
                } else if (choice === made) carryOut(current)
            }
        }
    }

    /** Applies [choice] to every selected domain, now and again until that worked. Requires [operation]. */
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
        var done = false
        try {
            if (made.useLocal) {
                done = pushLocal(preferences, snapshot)
                if (!state.value.playlistSyncPaused) status(if (done) "Pushed local data to server." else "Some local data failed to push to server.")
            } else {
                if (applySnapshot(snapshot, preferences)) status("Sync pull complete.")
                done = true
            }
        } finally {
            if (done) choiceRetry.stop() else { choice = made; choiceRetry.schedule(preferences) }
        }
    }

    override fun dismissConflict() {
        val asked = if (state.value.conflictPending) conflict?.playlists else question
        // Not asked again about these copies, neither now nor after a restart.
        asked?.let { scope.launch { operation.withLock { base.setAnswer(it.target, PlaylistAnswer(it.local, it.remote, PlaylistChoice.DISMISSED)) } } }
        question = null
        if (!state.value.conflictPending && playlistPush.held) {
            mutableState.update { it.copy(playlistConfirmationRequired = false, status = "Playlist sync paused: confirm in Settings") }
        } else cancelConnect()
    }

    /** Cancel undoes Connect: no automatic push or remote apply until the next Connect or app start. */
    private fun cancelConnect() {
        synchronized(realtimeLock) {
            pendingStartup = null
            confirmedPreferences = null
            realtimeJob?.cancel()
        }
        forgetConflict()
        mutableState.update { it.copy(conflictPending = false, status = "Sync connect cancelled.") }
    }

    private fun forgetConflict() {
        conflict = null
        choice = null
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
            versionTarget = target(preferences)
            forgetVersions()
        }
    }
    private fun forgetVersions() {
        lastSyncVersion = 0
        seenVersions.clear()
    }
    private fun status(value: String) { mutableState.update { it.copy(status = value) } }

    private suspend fun pullNow(preferences: SyncPreferences, startup: Boolean) {
        val beforeQueue = engine.queue.value
        val beforeRevision = revisions.get()
        val snapshot = client.snapshot(preferences)
        if (snapshot == null) {
            status(if (startup) "Sync server unavailable. Continued with local state." else "Sync server unavailable.")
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
        val applied = applySnapshot(snapshot, preferences, if (startup) PlaylistTrigger.START else PlaylistTrigger.PULL,
            preserveEmpty = startup, applyPlayback = !startup || unchanged, merge = startup, startup = startup)
        if (applied) status(if (!preferences.anyDomain()) "Sync completed with no selected domains." else "Sync pull complete.")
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
        withContext(applyDispatcher) {
            data.number("volume")?.let { engine.setVolume(it.toInt(), ChangeOrigin.SYNC) }
            data.boolean("shuffle")?.takeIf { it != engine.queue.value.shuffle }?.let { engine.setShuffle(it, ChangeOrigin.SYNC) }
            engine.setRepeat(remoteRepeat(data), ChangeOrigin.SYNC)
            val local = engine.queue.value
            if (current != null) {
                // Only other songs make another queue. Details and addresses can differ between devices, and loading
                // the queue again for them would interrupt the song.
                val sameSongs = tracks.map { it.songKey() } == local.entries.map { it.track.songKey() }
                // A sender that does not know links must not remove them from the same songs.
                val links = remoteLinks ?: if (sameSongs) local.links else emptySet()
                if (!sameSongs || local.current?.track?.songKey() != current.songKey() || links != local.links) {
                    val known = local.entries.asReversed().associate { it.track.songKey() to it.track }
                    engine.setQueue(tracks.map { it.keepingAddressesOf(known[it.songKey()]) }, remoteIndex ?: tracks.indexOfFirst { sameTrack(it, current) }.coerceAtLeast(0), autoPlay = false,
                        origin = ChangeOrigin.SYNC, links = links)
                } else if (remoteIndex != null && remoteIndex != local.order[local.cursor]) {
                    engine.moveToCopy(local.entries[remoteIndex].uid, ChangeOrigin.SYNC)
                }
            } else if (remoteQueue.isEmpty() && local.entries.isNotEmpty()) {
                engine.setQueue(emptyList(), autoPlay = false, origin = ChangeOrigin.SYNC)
            }
            data.number("position")?.let { if (abs(engine.positionMs() - it) > 2_500) engine.seekTo(it, ChangeOrigin.SYNC) }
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
    ): Boolean {
        val target = syncBaseTarget(preferences)
        if (!appStateOnly && !legacyBasesChecked) {
            adoptLegacyBases(snapshot, preferences)
            legacyBasesChecked = true
        }
        forgetRolledBackServer(snapshot, target)
        if (!appStateOnly && preferences.syncSettings) {
            val data = snapshot["settings"] as? JsonObject ?: JsonObject(emptyMap())
            val local = playerSettings.awaitLoaded()
            val enabled = data.boolean("audio_normalization_enabled") ?: data.boolean("audioNormalizationEnabled") ?: local.normalizationEnabled
            val strict = data.boolean("audio_normalization_strict_mode") ?: data.boolean("audioNormalizationStrictMode") ?: local.normalizationStrict
            val agreed = base.get(SyncBase.SETTINGS, target)
            val localData = settingsJson(local.normalizationEnabled, local.normalizationStrict)
            val localSignature = settingsSignature(localData)
            val remoteSignature = settingsSignature(data)
            val localChanged = agreed != null && localSignature != agreed.local
            val remoteChanged = agreed != null && remoteSignature != agreed.remote
            if (merge && localChanged && remoteChanged && localSignature != remoteSignature) {
                val selected = selectedFor(preferences)
                ask(Conflict(preferences, if (selected.syncPlaylists) compare(snapshot, selected) else null))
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
        val applied = appStateOnly || (!preferences.syncPlaylists && !preferences.syncProviderConfiguration) ||
            applyPlaylistSnapshot(snapshot, preferences, trigger)
        snapshot.number("version")?.let { version ->
            // The version belongs to the whole document, but only the namespaces applied here are up to date.
            lastSyncVersion = maxOf(lastSyncVersion, version)
            for (namespace in if (appStateOnly) listOf(APP_STATE) else preferences.namespaces()) {
                seenVersions[namespace] = maxOf(seenVersions[namespace] ?: 0, version)
            }
            base.recordVersion(target, version)
        }
        return applied
    }

    /** A version below the last one seen means a reset or restored server: nothing agreed with it still holds. */
    private suspend fun forgetRolledBackServer(snapshot: JsonObject, target: String) {
        val version = snapshot.number("version") ?: return
        if (serverQueue?.let { it.target == target && version < it.version } == true) serverQueue = null
        if (base.version(target)?.let { version < it } == true) {
            if (serverQueue?.target == target) serverQueue = null
            base.clear(target)
            forgetVersions()
        }
    }

    /**
     * Follows [decidePlaylists] for the playlists in [snapshot]. False when that could not be done, or when the user
     * has to decide and [trigger] is no update.
     */
    private suspend fun applyPlaylistSnapshot(snapshot: JsonObject, preferences: SyncPreferences, trigger: PlaylistTrigger): Boolean {
        val target = syncBaseTarget(preferences)
        var step = PlaylistStep.UNCHANGED
        var upload: JsonElement? = null
        val applied = imports.apply {
            var summary: ImportSummary? = null
            if (preferences.syncPlaylists) restorePairsOnce(snapshot, target)
            // Compare and capture the exact local export to write in the same transaction as the merge.
            playlistTransaction {
                val local = if (preferences.syncPlaylists) config.exportPlaylistsJson() else null
                if (local != null) step = playlistStep(snapshot, target, trigger, local)
                when (step) {
                    PlaylistStep.UPLOAD -> { upload = local; playlistPush.held = false; question = null }
                    PlaylistStep.ASK, PlaylistStep.WAIT -> {
                        playlistPush.held = true
                        answering = null
                        question = if (step == PlaylistStep.WAIT) null else compare(snapshot, preferences).also { base.setAnswer(target, null) }
                        mutableState.update { it.copy(playlistConfirmationRequired = step == PlaylistStep.ASK, playlistSyncPaused = true) }
                        status(if (step == PlaylistStep.WAIT || trigger == PlaylistTrigger.REALTIME) "Playlist sync paused: confirm in Settings"
                            else "Sync cancelled: playlist overwrite requires confirmation.")
                    }
                    else -> Unit
                }
                val replace = step == PlaylistStep.TAKE_SERVER
                // Server addresses have nothing to do with a question about playlists.
                val asking = step == PlaylistStep.ASK || step == PlaylistStep.WAIT
                if (replace || preferences.syncProviderConfiguration && (!asking || !(snapshot["provider_configuration"] as? JsonObject).isNullOrEmpty())) {
                    val file = buildJsonObject {
                        put("export_version", 1)
                        put("provider_configs", if (preferences.syncProviderConfiguration) snapshot["provider_configuration"] ?: JsonObject(emptyMap()) else JsonObject(emptyMap()))
                        put("custom_playlists", if (replace) snapshot.playlists() else JsonArray(emptyList()))
                    }
                    summary = config.importJson(file, if (replace) MergePolicy.REPLACE_ALL else MergePolicy.MERGE_KEEP_LOCAL, dryRun = false)
                    if (replace) playlistPush.record(target, snapshot.playlists(), config.exportPlaylistsJson())
                }
            }
            summary
        }
        // The user's answer stands until the import works.
        if (!applied && base.answer(target)?.choice == PlaylistChoice.SERVER) {
            answering = preferences
            playlistPush.failed(target)
        }
        upload?.let { playlistPush.push(preferences, it, expectedVersion = snapshot.number("version")) }
        return applied && (step != PlaylistStep.ASK && step != PlaylistStep.WAIT || trigger == PlaylistTrigger.REALTIME)
    }

    /** Collects the facts for [decidePlaylists] and remembers what the server is now known to have. */
    private suspend fun playlistStep(snapshot: JsonObject, target: String, trigger: PlaylistTrigger, local: JsonElement): PlaylistStep {
        val remote = snapshot.playlists()
        val localSignature = playlistsSignature(local)
        val remoteSignature = playlistsSignature(remote)
        val agreed = base.get(SyncBase.PLAYLISTS, target)
        val sent = base.sentPlaylists(target)
        val pairs = hasPairs(local) || hasPairs(remote) || agreed?.pairs == true
        // The agreement can stem from a version that signed addresses with their credentials.
        val facts = PlaylistFacts(localSignature, remoteSignature, localEmpty = (local as? JsonArray).isNullOrEmpty(),
            remoteEmpty = (remote as? JsonArray).isNullOrEmpty(), agreed = agreed != null,
            localChanged = agreed != null && localSignature != agreed.local &&
                playlistsSignature(config.exportPlaylistsWithCredentials(), withCredentials = true) != agreed.local,
            remoteChanged = agreed != null && remoteSignature != agreed.remote && playlistsSignature(remote, withCredentials = true) != agreed.remote,
            pairs, sent, base.answer(target), questioned = playlistPush.held, uncertain = playlistPush.uncertain)
        val step = decidePlaylists(facts, trigger)
        when {
            step == PlaylistStep.AGREED -> playlistPush.record(target, remote, local)
            step == PlaylistStep.UNCHANGED -> if (agreed != SyncSignatures(remoteSignature, localSignature, pairs) || playlistPush.held) playlistPush.record(target, remote, local)
            remoteSignature == sent -> base.set(SyncBase.PLAYLISTS, target, sent, pairs = pairs)
        }
        return step
    }

    /**
     * Restores pairs once per account, in a transaction of its own that a failed import cannot roll back. The
     * mark follows the commit: marked but unsaved pairs would be erased on the server by the next upload.
     * Not cancellable, so that a dropped connection does not interrupt it halfway.
     */
    private suspend fun restorePairsOnce(snapshot: JsonObject, target: String) = withContext(NonCancellable) {
        if (base.pairsRestored(target)) return@withContext
        playlistTransaction { restorePairs(snapshot, target, base, config) }
        base.markPairsRestored(target)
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

    private fun canPush() = confirmedPreferences != null && observedQueue && now() >= suppressUntil && !undecided()

    private fun canWriteAppState(preferences: SyncPreferences): Boolean {
        if (canPush()) return true
        // Connect temporarily unconfirms this account. Retry only if it restores that account.
        if (confirmedPreferences == null) deferredAppPushTarget = syncBaseTarget(preferences)
        return false
    }

    private fun realtimePreferences(): SyncPreferences? = confirmedPreferences?.let { confirmed ->
        selectedFor(confirmed)
    }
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
     * Uploads this device's data after the user chose it, or [toEmptyServer] on Connect. Playlists follow
     * [decidePlaylists] like everywhere, so a choice made for other copies than these is not carried out blindly.
     */
    private suspend fun pushLocal(preferences: SyncPreferences, snapshot: JsonObject, toEmptyServer: Boolean = false): Boolean = supervisorScope {
        val id = settings.clientId()
        // Goes first: the other uploads move the version it expects.
        val playlistsStored = !preferences.syncPlaylists || domainPush {
            if (toEmptyServer) {
                val target = syncBaseTarget(preferences)
                restorePairsOnce(snapshot, target)
                playlistPush.record(target, JsonArray(emptyList()))
                playlistPush.push(preferences, expectedVersion = snapshot.number("version"))
            } else {
                applyPlaylistSnapshot(snapshot, preferences.copy(syncProviderConfiguration = false), PlaylistTrigger.REALTIME) && !playlistPush.retrying
            }
        }
        val pushes = buildList {
            if (preferences.syncAppState) add(async { pushAppState(preferences) })
            if (preferences.syncSettings) add(async { domainPush { settingsPush.push(preferences) } })
            if (preferences.syncProviderConfiguration) add(async { domainPush { client.push(preferences, "provider-configuration", id, config.exportProviderConfigJson()) } })
        }
        pushes.awaitAll().all { it } && playlistsStored
    }

    private suspend fun domainPush(block: suspend () -> Boolean): Boolean = try { block() } catch (e: Exception) {
        if (e is CancellationException) throw e
        false
    }

    private fun canPushDomains() = confirmedPreferences != null && !undecided()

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
        private var lastPushAt = Long.MIN_VALUE
        private var retryJob: Job? = null
        private var retryDelay = MIN_PUSH_INTERVAL_MS
        private var pendingTarget: String? = null
        /** The last attempt failed, so the server has to be read before the next. */
        var retrying = false
            private set
        /** The last attempt failed without a version conflict, so edits on both sides since then are for the user to decide. */
        var uncertain = false
            private set

        private fun answered() = domain == SyncBase.PLAYLISTS && answering != null && !undecided()
        fun request() { if (canPushDomains() || answered()) requests.trySend(Unit) }

        suspend fun consume() {
            for (ignored in requests) {
                throttle()
                // Consume changes coalesced during the throttle delay; export the latest state once.
                while (requests.tryReceive().isSuccess) Unit
                operation.withLock {
                    val answered = answered()
                    val preferences = (if (answered) answering?.let(::selectedFor) else realtimePreferences()) ?: return@withLock
                    val target = syncBaseTarget(preferences)
                    if (!(answered || canPushDomains()) || !selected(preferences) || target.isEmpty() || held) return@withLock
                    val agreed = base.get(domain, target)
                    if (agreed == null && requireBase && pendingTarget != target && !answered) return@withLock
                    if (domain == SyncBase.PLAYLISTS) {
                        if (!answered && !retrying && signature(export()) == agreed?.local) return@withLock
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
            val applied = applyPlaylistSnapshot(snapshot, preferences.copy(syncProviderConfiguration = false), PlaylistTrigger.REALTIME)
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
            val success = domainPush {
                val current = payload ?: export().also { payload = it }
                val id = settings.clientId()
                if (domain == SyncBase.PLAYLISTS) {
                    if (expectedVersion == null) return@domainPush false
                    base.setSentPlaylists(target, signature(current))
                    val result = client.pushPlaylists(preferences, id, current, expectedVersion)
                    conflict = result == WriteResult.Conflict
                    if (conflict) base.setSentPlaylists(target, null)
                    result is WriteResult.Stored
                } else client.push(preferences, namespace, id, current)
            }
            // Even failed attempts are throttled: never burst on a failing server.
            lastPushAt = now()
            if (success) {
                record(target, checkNotNull(payload))
                stopRetrying()
            } else failed(target, conflict)
            return success
        }

        fun failed(target: String, conflict: Boolean = false) {
            lastPushAt = now()
            pendingTarget = target
            uncertain = !conflict
            retrying = true
            scheduleRetry()
        }

        private fun stopRetrying() {
            retryJob?.cancel()
            retryJob = null
            retryDelay = MIN_PUSH_INTERVAL_MS
            pendingTarget = null
            retrying = false
            uncertain = false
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

        /** Remote wire data and its locally applied representation may differ after a lossy import. */
        suspend fun record(target: String, data: JsonElement, local: JsonElement = data) {
            retrying = false
            if (domain != SyncBase.PLAYLISTS) return base.set(domain, target, signature(data), signature(local))
            base.set(domain, target, signature(data), signature(local), hasPairs(data) || hasPairs(local))
            base.setAnswer(target, null)
            base.setSentPlaylists(target, null)
            held = false
            question = null
            answering = null
            mutableState.update { it.copy(playlistConfirmationRequired = false, playlistSyncPaused = false) }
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
                                if (!undecided()) {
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
        if (undecided()) return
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
internal const val CHOICE_WAITS = "Sync server unavailable. Your choice will be applied when it can be reached."

private fun JsonObject.playlists(): JsonElement = get("playlists") ?: JsonArray(emptyList())

/** The document namespaces the user syncs, by their wire names. */
private fun SyncPreferences.namespaces() = listOfNotNull(APP_STATE.takeIf { syncAppState }, "playlists".takeIf { syncPlaylists },
    "settings".takeIf { syncSettings }, "provider_configuration".takeIf { syncProviderConfiguration })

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
