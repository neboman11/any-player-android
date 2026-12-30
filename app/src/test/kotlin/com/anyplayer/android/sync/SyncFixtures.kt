package com.anyplayer.android.sync

import com.anyplayer.android.data.db.entity.PlaylistImportReceipt

import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.playlists.PlaylistRepository
import com.anyplayer.android.data.settings.*
import com.anyplayer.android.data.transfer.*
import com.anyplayer.android.playback.*
import com.anyplayer.android.playback.backend.ItemKey
import java.io.InputStream
import java.lang.reflect.Proxy
import kotlin.random.Random
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal inline fun <reified T> unused(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
    error("Unexpected ${T::class.java.simpleName}.${method.name}")
} as T

internal val song = Track("one", "One", "Artist", source = SourceType.JELLYFIN)
internal val secondSong = song.copy(id = "two", title = "Two")
internal val localPlaylist = CustomPlaylist("local", "Local", createdAt = "2026-01-01T00:00:00Z", updatedAt = "2026-01-01T00:00:00Z", trackCount = 0, playlistType = PlaylistType.STANDARD)

private fun remoteQueue(data: JsonObject, queue: List<Track>, current: Track? = null) = RemoteQueue(JsonObject(data + buildJsonObject {
    put("queue", AppJson.encodeToJsonElement(queue))
    current?.let { put("current_track", AppJson.encodeToJsonElement(it)) }
}))
internal fun decodeQueueLinks(data: JsonObject, queue: List<Track>): Set<Int>? = remoteQueue(data, queue).links
internal fun decodeCurrentIndex(data: JsonObject, queue: List<Track>, current: Track?): Int? = remoteQueue(data, queue, current).currentIndex

internal class FakeEngine : PlaybackEngine {
    override val queue = MutableStateFlow(QueueState())
    override val player = MutableStateFlow(PlayerState())
    override val events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 32)
    override val changes = MutableSharedFlow<EngineChange>(extraBufferCapacity = 32)
    val calls = mutableListOf<String>()
    val origins = mutableListOf<ChangeOrigin>()
    var onRestore: suspend () -> Unit = {}
    override suspend fun awaitRestored() { onRestore() }
    override fun positionMs() = player.value.anchorPositionMs
    private fun changed(call: String, origin: ChangeOrigin, content: Boolean = false) {
        calls += call; origins += origin; changes.tryEmit(EngineChange(origin, content))
    }
    override fun setQueue(tracks: List<Track>, startIndex: Int, autoPlay: Boolean, origin: ChangeOrigin, links: Set<Int>, randomStart: Boolean) {
        queue.value = QueueOps.replace(queue.value, tracks, startIndex, Random(1), links = links, startAtBlockHead = origin == ChangeOrigin.USER)
        changed("queue:$autoPlay", origin, true)
    }
    var refusesCopies = false
    override suspend fun moveToCopy(uid: Long, origin: ChangeOrigin): Boolean {
        if (refusesCopies) return false
        queue.value = QueueOps.jumpToUid(queue.value, uid); changed("copy:$uid", origin)
        return true
    }
    override fun updateTracks(tracks: List<Track>, origin: ChangeOrigin) {
        queue.value = QueueOps.updateTracks(queue.value, tracks) ?: return
        changed("details", origin, true)
    }
    override fun play(origin: ChangeOrigin) { player.value = player.value.copy(status = PlaybackStateType.PLAYING); changed("play", origin) }
    override fun pause(origin: ChangeOrigin) { player.value = player.value.copy(status = PlaybackStateType.PAUSED); changed("pause", origin) }
    override fun seekTo(ms: Long, origin: ChangeOrigin, item: ItemKey?) { player.value = player.value.copy(anchorPositionMs = ms); changed("seek:$ms", origin) }
    override fun setVolume(percent: Int, origin: ChangeOrigin) { player.value = player.value.copy(volume = percent); changed("volume:$percent", origin) }
    override fun setShuffle(on: Boolean, origin: ChangeOrigin) { queue.value = queue.value.copy(shuffle = on); changed("shuffle:$on", origin, true) }
    override fun setRepeat(mode: RepeatMode, origin: ChangeOrigin) { queue.value = queue.value.copy(repeat = mode); changed("repeat:$mode", origin) }
    override fun setNormalization(enabled: Boolean, strict: Boolean) { calls += "normalization:$enabled:$strict" }
    override fun playNext(track: Track) { queue.value = QueueOps.playNext(queue.value, track); changed("playNext", ChangeOrigin.USER, true) }
    override fun playEntry(uid: Long, autoPlay: Boolean) { error("unused") }
    override fun togglePlayPause() { error("unused") }
    override fun next() { error("unused") }
    override fun previous() { error("unused") }
    override fun setPendingBreak(pendingBreak: PendingBreak?) { error("unused") }
}

internal class FakeSyncSettings(initial: SyncPreferences) : SyncSettingsStore {
    override val preferences = MutableStateFlow(initial)
    override suspend fun awaitLoaded() = preferences.value
    override suspend fun update(transform: (SyncPreferences) -> SyncPreferences) { preferences.value = transform(preferences.value) }
    var beforeClientId: suspend () -> Unit = {}
    override suspend fun clientId(): String {
        beforeClientId()
        return "this-client"
    }
}

internal class FakeSyncBase : SyncBaseStore {
    val values = MutableStateFlow<Map<Pair<SyncBase, String>, String>>(emptyMap())
    private val versions = mutableMapOf<String, Long>()
    private val localValues = mutableMapOf<Pair<SyncBase, String>, String>()
    val restoredTargets = MutableStateFlow(emptySet<String>())
    var onMarkPairsRestored: suspend () -> Unit = {}
    /** Throwing here stands for an app that dies before an agreement is written. */
    var onSet: suspend (SyncBase) -> Unit = {}
    val restores = mutableMapOf<String, PairRestore>()
    override suspend fun restoring(target: String) = restores[target]
    override suspend fun setRestoring(target: String, restore: PairRestore) { restores[target] = restore }
    override suspend fun get(domain: SyncBase, target: String) = values.value[domain to target]?.let {
        SyncSignatures(it, localValues[domain to target] ?: it, target in paired)
    }
    private val paired = mutableSetOf<String>()
    val answers = java.util.concurrent.ConcurrentHashMap<String, PlaylistAnswer>()
    val sent = mutableMapOf<String, String>()
    override suspend fun answer(target: String) = answers[target]
    override suspend fun setAnswer(target: String, answer: PlaylistAnswer?) { if (answer == null) answers -= target else answers[target] = answer }
    override suspend fun sentPlaylists(target: String) = sent[target]
    override suspend fun setSentPlaylists(target: String, signature: String?) { if (signature == null) sent -= target else sent[target] = signature }
    override suspend fun set(domain: SyncBase, target: String, signature: String, localSignature: String, pairs: Boolean, version: Long?) {
        onSet(domain)
        if (version != null) versions[target] = maxOf(version, versions[target] ?: -1)
        if (domain == SyncBase.PLAYLISTS) { if (pairs) paired += target else paired -= target }
        localValues[domain to target] = localSignature
        // Like the real one, it keeps one account per domain.
        values.value = values.value.filterKeys { it.first != domain || it.second == target } + ((domain to target) to signature)
    }
    override suspend fun version(target: String) = versions[target]
    override suspend fun recordVersion(target: String, version: Long) { versions[target] = maxOf(version, versions[target] ?: -1) }
    override suspend fun recordRollback(target: String, version: Long) {
        val hadPlaylists = get(SyncBase.PLAYLISTS, target) != null
        clear(target)
        recordVersion(target, version)
        if (hadPlaylists) set(SyncBase.PLAYLISTS, target, LOST_AGREEMENT)
    }
    override suspend fun finishImport(receipt: PlaylistImportReceipt) {
        val (target, remote, local, pairs, version) = receipt
        set(SyncBase.PLAYLISTS, target, remote, local, pairs, version)
        setAnswer(target, null)
        setSentPlaylists(target, null)
    }
    override suspend fun clear(target: String) {
        values.value = values.value.filterKeys { it.second != target }
        localValues.keys.removeAll { it.second == target }
        versions.remove(target); answers -= target; sent -= target; paired -= target
    }
    override suspend fun legacyTargets() = values.value.keys.map { it.second }.filterNot { '#' in it }.toSet()
    override suspend fun pairsRestored(target: String) = target in restoredTargets.value
    override suspend fun markPairsRestored(target: String) {
        onMarkPairsRestored()
        restoredTargets.value += target
        restores -= target
    }
}

internal class FakePlayerSettings : PlayerSettingsStore {
    override val settings = MutableStateFlow(PlayerSettings())
    override suspend fun awaitLoaded() = settings.value
    override fun update(transform: (PlayerSettings) -> PlayerSettings) { settings.value = transform(settings.value) }
}

internal class FakePlaylists : PlaylistRepository by unused<PlaylistRepository>() {
    override val customPlaylists = MutableStateFlow<List<CustomPlaylist>>(emptyList())
    override fun observeLinks(id: String) = flowOf(emptyList<SongLink>())
    override suspend fun linkSongs(playlistId: String, first: SongKey, second: SongKey) = false
    override suspend fun unlinkSong(playlistId: String, song: SongKey) = Unit
}

/** [playlists] stands in for Room: REPLACE_ALL imports replace it, exports return it and a failed [inTransaction] undoes it. */
internal class FakeConfig : ConfigFiles {
    val imports = mutableListOf<Pair<JsonElement, MergePolicy>>()
    val transaction = kotlinx.coroutines.sync.Mutex()
    var playlists: JsonElement = JsonArray(emptyList())
    var summary = ImportSummary()
    var onImport: suspend () -> Unit = {}
    var onImportPairs: suspend () -> Unit = {}
    /** Runs once the block of a transaction has finished; throwing fails the commit. */
    var onCommit: suspend () -> Unit = {}
    val importReceipts = mutableMapOf<String, PlaylistImportReceipt>()
    var beforeTransaction: () -> Unit = {}
    var beforeReceiptRemoval: () -> Unit = {}
    suspend fun inTransaction(block: suspend () -> Unit) = transaction.withLock {
        beforeTransaction()
        val before = playlists
        val receiptsBefore = importReceipts.toMap()
        try { block(); onCommit() } catch (e: Throwable) {
            playlists = before
            importReceipts.clear()
            importReceipts.putAll(receiptsBefore)
            throw e
        }
    }
    override suspend fun importMissingPairs(playlists: JsonElement) {
        val remote = (playlists as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .associate { (it["playlist"] as? JsonObject)?.string("id") to it["pairs"] }
        this.playlists = JsonArray(this.playlists.jsonArray.map { it.jsonObject }.map { entry ->
            val incoming = links(remote[entry.getValue("playlist").jsonObject.string("id")])
            val local = links(entry["pairs"])
            val missing = SongLinks.compatibleMissing(local.keys.toList(), incoming.keys.toList())
            if (missing.isEmpty()) entry else
                JsonObject(entry + ("pairs" to JsonArray((local + incoming.filterKeys { it in missing }).toSortedMap(SongLinks.ORDER).values.toList())))
        })
        onImportPairs()
    }
    private fun links(pairs: JsonElement?) = pairs?.jsonArray.orEmpty().associateBy { pair ->
        fun key(side: String) = SongKey(SourceType.valueOf(pair.jsonObject.string("${side}_source")!!.uppercase()), pair.jsonObject.string("${side}_track_id")!!)
        SongLink(key("first"), key("second"))
    }
    override suspend fun importJson(config: JsonElement, policy: MergePolicy, dryRun: Boolean): ImportSummary {
        check(!dryRun); onImport(); imports += config to policy
        if (policy == MergePolicy.REPLACE_ALL) playlists = normalize(config.jsonObject.getValue("custom_playlists"))
        return summary
    }
    override suspend fun import(input: InputStream, policy: MergePolicy, dryRun: Boolean): ImportSummary = error("unused")
    /** Like the real one, exports what it has without credentials. */
    override suspend fun exportPlaylistsJson(): JsonElement = playlists.withoutCredentials()
    override suspend fun exportPlaylistsWithCredentials(): JsonElement = playlists
    var providers: JsonElement = JsonObject(emptyMap())
    override suspend fun exportProviderConfigJson(): JsonElement = providers

    private fun normalize(data: JsonElement): JsonElement {
        val json = Json { ignoreUnknownKeys = true }
        val entries = json.decodeFromJsonElement<List<ConfigCustomPlaylist>>(data)
        fun source(value: String) = SourceType.entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }?.name?.lowercase()
        return JsonArray(entries.map { entry ->
            val type = PlaylistType.entries.firstOrNull { it.name.equals(entry.playlist.playlistType.trim(), ignoreCase = true) }
            val tracks = entry.tracks.mapNotNull { track -> source(track.trackSource)?.let { track.copy(trackSource = it) } }
                .sortedBy { it.position }.mapIndexed { index, track -> track.copy(position = index) }
            val sources = entry.unionSources.mapNotNull { row -> source(row.sourceType)?.let { row.copy(sourceType = it) } }
                .sortedBy { it.position }.mapIndexed { index, row -> row.copy(position = index) }
            val normalized = entry.copy(playlist = entry.playlist.copy(playlistType = (type ?: PlaylistType.STANDARD).name.lowercase()),
                tracks = tracks, unionSources = sources)
            JsonObject(json.encodeToJsonElement(normalized).jsonObject + mapOf(
                "tracks" to json.encodeToJsonElement(tracks), "union_sources" to json.encodeToJsonElement(sources)))
        })
    }
}
