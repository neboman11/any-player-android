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
    private var conflictPreferences: SyncPreferences? = null
    private var playlistConfirmationPreferences: SyncPreferences? = null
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
                pullNow(it, confirm = false, startup = true)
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
                    if (hasServerData(snapshot, preferences)) {
                        conflictPreferences = preferences
                        mutableState.update { it.copy(conflictPending = true, status = "Server already has synced data - choose which side to keep.") }
                    } else {
                        conflictPreferences = null
                        mutableState.update { it.copy(conflictPending = false) }
                        status(if (pushLocal(preferences, snapshot)) "Connected. Pushed local data to server." else "Connected, but some local data failed to push.")
                    }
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

    override fun pull(confirmPlaylistOverwrite: Boolean) {
        observeLocalChanges()
        mutableState.update { it.copy(playlistConfirmationRequired = false) }
        scope.launch { engine.awaitRestored(); action { pullNow(it, confirmPlaylistOverwrite, startup = false) } }
    }

    override fun resolveConflict(useLocal: Boolean) {
        scope.launch {
            val playlistOnly = !state.value.conflictPending && playlistPush.awaitingConfirmation
            val selected = (if (playlistOnly) playlistConfirmationPreferences else conflictPreferences) ?: return@launch
            action { preferences ->
                if (target(selected) != target(preferences)) {
                    dismissConflict()
                    return@action
                }
                if (playlistOnly) {
                    if (useLocal) status(if (playlistPush.push(preferences, overwrite = true)) "Pushed local data to server." else "Some local data failed to push to server.")
                    else pullNow(preferences, confirm = true, startup = false)
                    return@action
                }
                conflictPreferences = null
                mutableState.update { it.copy(conflictPending = false) }
                if (useLocal) status(if (pushLocal(preferences)) "Pushed local data to server." else "Some local data failed to push to server.")
                else pullNow(preferences, confirm = true, startup = false)
            }
        }
    }

    /** Cancel undoes Connect: no automatic push or remote apply until the next Connect or app start. */
    override fun dismissConflict() {
        if (!state.value.conflictPending && playlistPush.awaitingConfirmation) {
            mutableState.update { it.copy(playlistConfirmationRequired = false, status = "Playlist sync paused: confirm in Settings") }
            return
        }
        synchronized(realtimeLock) {
            pendingStartup = null
            confirmedPreferences = null
            realtimeJob?.cancel()
        }
        conflictPreferences = null
        mutableState.update { it.copy(conflictPending = false, status = "Sync connect cancelled.") }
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

    private suspend fun pullNow(preferences: SyncPreferences, confirm: Boolean, startup: Boolean) {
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
        val applied = applySnapshot(snapshot, preferences, confirm, preserveEmpty = startup, applyPlayback = !startup || unchanged,
            merge = startup, startup = startup)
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
        val current = decodeTrack(data["current_track"])
        val remoteQueue = (data["queue"] as? JsonArray)?.mapNotNull(::decodeTrack).orEmpty()
        if (preserveEmpty && current == null && remoteQueue.isEmpty()) return@withContext false
        suppressUntil = now() + ECHO_WINDOW_MS
        val prepend = current != null && remoteQueue.none { sameTrack(it, current) }
        val tracks = if (prepend) listOf(current) + remoteQueue else remoteQueue
        val remoteIndex = decodeCurrentIndex(data, remoteQueue, current)
        val remoteLinks = decodeQueueLinks(data, remoteQueue)?.let { links -> if (prepend) links.mapTo(LinkedHashSet()) { it + 1 } else links }
        withContext(applyDispatcher) {
            data.number("volume")?.let { engine.setVolume(it.toInt(), ChangeOrigin.SYNC) }
            data.boolean("shuffle")?.takeIf { it != engine.queue.value.shuffle }?.let { engine.setShuffle(it, ChangeOrigin.SYNC) }
            engine.setRepeat(remoteRepeat(data), ChangeOrigin.SYNC)
            val local = engine.queue.value
            if (current != null) {
                val localTracks = local.entries.map { it.track }
                // A sender that does not know links must not remove them from the same songs.
                val links = remoteLinks ?: if (tracks.map { it.songKey() } == localTracks.map { it.songKey() }) local.links else emptySet()
                if (tracks != localTracks || local.current?.track != current || links != local.links) {
                    engine.setQueue(tracks, remoteIndex ?: tracks.indexOfFirst { sameTrack(it, current) }.coerceAtLeast(0), autoPlay = false,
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
        confirm: Boolean,
        preserveEmpty: Boolean = false,
        applyPlayback: Boolean = true,
        appStateOnly: Boolean = false,
        realtime: Boolean = false,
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
                conflictPreferences = preferences
                mutableState.update { it.copy(conflictPending = true, status = "Server already has synced data - choose which side to keep.") }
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
            applyPlaylistSnapshot(snapshot, preferences, confirm, realtime)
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

    /** [realtime] and [askWhenBothChanged] as in [mergePlaylists]. */
    private suspend fun applyPlaylistSnapshot(
        snapshot: JsonObject, preferences: SyncPreferences, confirm: Boolean, realtime: Boolean, askWhenBothChanged: Boolean = false,
    ): Boolean {
        val target = syncBaseTarget(preferences)
        var decision = PlaylistMerge.UNCHANGED
        var upload: JsonElement? = null
        val applied = imports.apply {
            var summary: ImportSummary? = null
            if (preferences.syncPlaylists) restorePairsOnce(snapshot, target)
            // Compare and capture the exact local export to write in the same transaction as the merge.
            playlistTransaction {
                val local = if (preferences.syncPlaylists && !confirm) config.exportPlaylistsJson() else null
                decision = if (local == null) PlaylistMerge.APPLY_REMOTE else mergePlaylists(snapshot, target, realtime, askWhenBothChanged, local)
                if (decision == PlaylistMerge.CONFIRM) {
                    playlistPush.awaitingConfirmation = true
                    playlistConfirmationPreferences = preferences
                    mutableState.update { it.copy(playlistConfirmationRequired = true, playlistSyncPaused = true) }
                    status(if (realtime) "Playlist sync paused: confirm in Settings" else "Sync cancelled: playlist overwrite requires confirmation.")
                } else {
                    if (decision == PlaylistMerge.PUSH_LOCAL) upload = local
                    val replace = preferences.syncPlaylists && decision == PlaylistMerge.APPLY_REMOTE
                    if (replace || preferences.syncProviderConfiguration) {
                        val file = buildJsonObject {
                            put("export_version", 1)
                            put("provider_configs", if (preferences.syncProviderConfiguration) snapshot["provider_configuration"] ?: JsonObject(emptyMap()) else JsonObject(emptyMap()))
                            put("custom_playlists", if (replace) snapshot["playlists"] ?: JsonArray(emptyList()) else JsonArray(emptyList()))
                        }
                        summary = config.importJson(file, if (replace) MergePolicy.REPLACE_ALL else MergePolicy.MERGE_KEEP_LOCAL, dryRun = false)
                        if (replace) playlistPush.record(target, snapshot["playlists"] ?: JsonArray(emptyList()), config.exportPlaylistsJson())
                    }
                }
            }
            summary
        }
        upload?.let { playlistPush.push(preferences, it, expectedVersion = snapshot.number("version")) }
        return applied && (decision != PlaylistMerge.CONFIRM || realtime)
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
            SyncBase.PLAYLISTS to playlistsSignature(snapshot["playlists"]),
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

    private enum class PlaylistMerge { APPLY_REMOTE, PUSH_LOCAL, UNCHANGED, CONFIRM }

    /**
     * Three-way merge against the playlists base. When only one side changed since the base, that side
     * wins silently. When both changed, [realtime] (server updates and automatic uploads) keeps this device's
     * copy (it made the latest edit), unless either side has pairs or [askWhenBothChanged] is set. Those ask,
     * and so do startup and manual pulls, any pull before the first sync with this target (no base) with
     * local playlists, or one while an earlier pull still awaits that confirmation.
     */
    private suspend fun mergePlaylists(
        snapshot: JsonObject, target: String, realtime: Boolean, askWhenBothChanged: Boolean, local: JsonElement,
    ): PlaylistMerge {
        val localPlaylists = (local as? JsonArray)?.isNotEmpty() == true
        val agreed = base.get(SyncBase.PLAYLISTS, target)
        if (localPlaylists && (snapshot["playlists"] as? JsonArray).isNullOrEmpty() &&
            (agreed == null || playlistsSignature(snapshot["playlists"]) != agreed.remote)) return PlaylistMerge.CONFIRM
        if (agreed == null) {
            val remote = snapshot["playlists"] ?: JsonArray(emptyList())
            if (playlistsSignature(local) == playlistsSignature(remote)) {
                playlistPush.record(target, remote, local)
                return PlaylistMerge.UNCHANGED
            }
            return if (localPlaylists) PlaylistMerge.CONFIRM else PlaylistMerge.APPLY_REMOTE
        }
        if (playlistPush.awaitingConfirmation) return PlaylistMerge.CONFIRM
        val remote = snapshot["playlists"] ?: JsonArray(emptyList())
        val localSignature = playlistsSignature(local)
        val remoteSignature = playlistsSignature(remote)
        val localChanged = localSignature != agreed.local
        val remoteChanged = remoteSignature != agreed.remote
        return when {
            !remoteChanged -> if (localChanged) PlaylistMerge.PUSH_LOCAL else PlaylistMerge.UNCHANGED
            !localChanged -> PlaylistMerge.APPLY_REMOTE
            realtime && localSignature == remoteSignature -> {
                playlistPush.record(target, remote, local)
                PlaylistMerge.UNCHANGED
            }
            realtime && !askWhenBothChanged && !hasPairs(local) && !hasPairs(remote) -> PlaylistMerge.PUSH_LOCAL
            else -> PlaylistMerge.CONFIRM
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

    private fun canPush() = confirmedPreferences != null && observedQueue && now() >= suppressUntil && !state.value.conflictPending

    private fun canWriteAppState(preferences: SyncPreferences): Boolean {
        if (canPush()) return true
        // Connect temporarily unconfirms this account. Retry only if it restores that account.
        if (confirmedPreferences == null) deferredAppPushTarget = syncBaseTarget(preferences)
        return false
    }

    private fun realtimePreferences(): SyncPreferences? = confirmedPreferences?.let { confirmed ->
        settings.preferences.value.copy(serverTarget = confirmed.serverTarget, authToken = confirmed.authToken)
    }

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

    /** [emptySnapshot]: what an account without data returned on Connect. Without it the user chose this device's data. */
    private suspend fun pushLocal(preferences: SyncPreferences, emptySnapshot: JsonObject? = null): Boolean = supervisorScope {
        val id = settings.clientId()
        // Goes first: the other uploads move the version it expects.
        val playlistsStored = !preferences.syncPlaylists || domainPush {
            if (emptySnapshot == null) playlistPush.push(preferences, overwrite = true)
            else {
                val target = syncBaseTarget(preferences)
                restorePairsOnce(emptySnapshot, target)
                playlistPush.record(target, JsonArray(emptyList()))
                playlistPush.push(preferences, expectedVersion = emptySnapshot.number("version"))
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

    private fun canPushDomains() = confirmedPreferences != null && !state.value.conflictPending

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
        /** A pull is waiting for the user to confirm a playlist overwrite; pushing would bypass that choice. */
        @Volatile var awaitingConfirmation = false
        private var lastPushAt = Long.MIN_VALUE
        private var retryJob: Job? = null
        private var retryDelay = MIN_PUSH_INTERVAL_MS
        private var pendingTarget: String? = null
        private var reconcileBeforePush = false
        /** The last attempt failed without a version conflict, so edits on both sides since then are for the user to decide. */
        private var askWhenBothChanged = false

        fun request() { if (canPushDomains()) requests.trySend(Unit) }

        suspend fun consume() {
            for (ignored in requests) {
                throttle()
                // Consume changes coalesced during the throttle delay; export the latest state once.
                while (requests.tryReceive().isSuccess) Unit
                operation.withLock {
                    val preferences = realtimePreferences() ?: return@withLock
                    val target = syncBaseTarget(preferences)
                    if (!canPushDomains() || !selected(preferences) || target.isEmpty() || awaitingConfirmation) return@withLock
                    val agreed = base.get(domain, target)
                    if (agreed == null && requireBase && pendingTarget != target) return@withLock
                    if (domain == SyncBase.PLAYLISTS) {
                        if (!domainPush { mergeAndPush(preferences, target, agreed) }) failed(target)
                        return@withLock
                    }
                    if (reconcileBeforePush) {
                        val snapshot = client.snapshot(preferences)
                        if (snapshot == null) {
                            scheduleRetry()
                        } else {
                            reconcileBeforePush = false
                            val domains = preferences.copy(syncAppState = false, syncProviderConfiguration = false,
                                syncPlaylists = domain == SyncBase.PLAYLISTS, syncSettings = domain == SyncBase.SETTINGS)
                            applySnapshot(snapshot, domains, confirm = false, applyPlayback = false, merge = true)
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
         * Playlists only: reads the server right before an automatic upload, so that the merge decides about
         * edits this device has not seen. False when nothing was decided and it has to run again.
         */
        private suspend fun mergeAndPush(preferences: SyncPreferences, target: String, agreed: SyncSignatures?): Boolean {
            if (!reconcileBeforePush && signature(export()) == agreed?.local) return true
            val snapshot = client.snapshot(preferences)
            if (snapshot?.number("version") == null) return false
            forgetRolledBackServer(snapshot, target)
            reconcileBeforePush = false
            // The snapshot's version is not recorded: only its playlists are applied here.
            val applied = applyPlaylistSnapshot(snapshot, preferences.copy(syncProviderConfiguration = false),
                confirm = false, realtime = true, askWhenBothChanged = askWhenBothChanged)
            // A failed upload has scheduled its own retry.
            if (applied && !reconcileBeforePush) stopRetrying()
            return applied
        }

        /** Playlists need [expectedVersion], or [overwrite] for the user's explicit choice of this device's copy. */
        suspend fun push(
            preferences: SyncPreferences, data: JsonElement? = null, expectedVersion: Long? = null, overwrite: Boolean = false,
        ): Boolean {
            throttle()
            val target = syncBaseTarget(preferences)
            pendingTarget = target
            var payload = data
            var conflict = false
            val success = domainPush {
                if (domain == SyncBase.PLAYLISTS && !overwrite && expectedVersion == null) return@domainPush false
                if (domain == SyncBase.PLAYLISTS && overwrite && !base.pairsRestored(target)) {
                    // Pairs an older version of this app did not import are not part of the user's choice.
                    client.snapshot(preferences)?.let { restorePairsOnce(it, target) }
                }
                val current = payload ?: export().also { payload = it }
                val id = settings.clientId()
                if (domain == SyncBase.PLAYLISTS && expectedVersion != null) {
                    val result = client.pushPlaylists(preferences, id, current, expectedVersion)
                    conflict = result == WriteResult.Conflict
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

        private fun failed(target: String, conflict: Boolean = false) {
            lastPushAt = now()
            pendingTarget = target
            askWhenBothChanged = !conflict
            reconcileBeforePush = true
            scheduleRetry()
        }

        private fun stopRetrying() {
            retryJob?.cancel()
            retryJob = null
            retryDelay = MIN_PUSH_INTERVAL_MS
            pendingTarget = null
            reconcileBeforePush = false
            askWhenBothChanged = false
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
            base.set(domain, target, signature(data), signature(local))
            awaitingConfirmation = false
            reconcileBeforePush = false
            if (domain == SyncBase.PLAYLISTS) mutableState.update { it.copy(playlistConfirmationRequired = false, playlistSyncPaused = false) }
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
                        action(startup = true, selected = initial) { pullNow(it, confirm = false, startup = true) }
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
                                if (!state.value.conflictPending) {
                                    // Local playback changed since the last push (e.g. started from the car while sync was
                                    // still connecting) is newer than the server's copy: store it before the pull can rewind it.
                                    val current = realtimePreferences() ?: preferences
                                    if (current.syncAppState && revisions.get() != pushedRevision.get() && canPush()) pushAppState(current)
                                    val revision = revisions.get()
                                    val snapshot = client.snapshot(preferences) ?: throw java.io.IOException("Sync server unavailable.")
                                    // Changes made while the snapshot loads are newer than it; their own push follows.
                                    applySnapshot(snapshot, realtimePreferences() ?: preferences, confirm = false,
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

    internal suspend fun receiveUpdate(preferences: SyncPreferences, event: SyncUpdate) {
        if (state.value.conflictPending) return
        val current = realtimePreferences() ?: preferences
        if (target(preferences) != target(current)) return
        resetVersionIfNeeded(preferences)
        if (event.version != null && event.version < lastSyncVersion) {
            client.snapshot(preferences)?.let { applySnapshot(it, current, confirm = false, merge = true) }
            return
        }
        if (event.sourceClientId == settings.clientId()) return
        val seen = seenVersions[event.namespace] ?: 0
        if (event.version != null && event.version <= seen) return
        when (event.namespace) {
            APP_STATE -> if (current.syncAppState) {
                val snapshot = client.appState(preferences) ?: client.snapshot(preferences, seen) ?: return
                applySnapshot(snapshot, current, confirm = false, appStateOnly = true, merge = true)
            }
            "playlists", "provider_configuration", "settings" -> {
                if (event.namespace in current.namespaces()) client.snapshot(preferences, seen)?.let {
                    val domain = current.copy(
                        syncAppState = false, syncPlaylists = event.namespace == "playlists",
                        syncSettings = event.namespace == "settings",
                        syncProviderConfiguration = event.namespace == "provider_configuration",
                    )
                    applySnapshot(it, domain, confirm = false, applyPlayback = false, realtime = true)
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

/** The document namespaces the user syncs, by their wire names. */
private fun SyncPreferences.namespaces() = listOfNotNull(APP_STATE.takeIf { syncAppState }, "playlists".takeIf { syncPlaylists },
    "settings".takeIf { syncSettings }, "provider_configuration".takeIf { syncProviderConfiguration })

private fun SyncPreferences.anyDomain() = syncAppState || syncPlaylists || syncSettings || syncProviderConfiguration

private fun decodeTrack(element: JsonElement?): Track? = try {
    element?.let { AppJson.decodeFromJsonElement(Track.serializer(), it) }
} catch (_: Exception) { null }

/**
 * [appStateSignature] of a received app state. [missingLinks] and [missingIndex] stand in for what the
 * sender left out; the links index the queue as applied, current track included.
 */
internal fun remoteSignature(data: JsonObject, missingLinks: Set<Int> = emptySet(), missingIndex: Int? = null): String {
    val current = decodeTrack(data["current_track"])
    val queue = (data["queue"] as? JsonArray)?.mapNotNull(::decodeTrack).orEmpty()
    val links = decodeQueueLinks(data, queue)?.toList() ?: run {
        // appStateSignature counts a prepended current track itself.
        val offset = if (current != null && queue.none { sameTrack(it, current) }) 1 else 0
        missingLinks.map { it - offset }
    }
    return appStateSignature(current, queue, data.boolean("shuffle"), remoteRepeat(data).name.lowercase(), links,
        decodeCurrentIndex(data, queue, current) ?: missingIndex)
}

private fun remoteRepeat(data: JsonObject) = when (data.string("repeat_mode")) { "one" -> RepeatMode.ONE; "all" -> RepeatMode.ALL; else -> RepeatMode.OFF }

/** Legacy payload: queue is insertion order, not shuffled play order. Defaults omit null/empty data. */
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
                queue.current?.track, queue.entries.map { it.track }, queue.links.toList(), encodeQueueLinks(queue),
                encodeCurrentIndex(queue),
            )
        }
    }
}
