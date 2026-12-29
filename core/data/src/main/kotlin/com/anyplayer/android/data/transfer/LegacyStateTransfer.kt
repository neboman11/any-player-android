package com.anyplayer.android.data.transfer

import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.auth.StoredConnection
import com.anyplayer.android.data.auth.mediaServers
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*

@Singleton
class LegacyStateTransfer @Inject constructor(
    private val importer: PlaylistImporter,
    private val connections: ConnectionStore,
    /** Legacy wrote `BuildConfig.VERSION_NAME` into `sourceApp.appVersion`; the app module binds it. */
    @Named("appVersionName") private val appVersionName: String,
) : StateTransfer {
    private val crypto = StateTransferCrypto()

    override suspend fun export(output: OutputStream, mode: ExportMode, passphrase: String?, playback: PlaybackStatus?) = withContext(Dispatchers.IO) {
        if (mode == ExportMode.PRIVATE) requireNotNull(passphrase) { "Passphrase is required for private exports" }
        val stored = connections.awaitLoaded()
        // Only the snapshot reads run in a transaction; PBKDF2 and the (possibly slow SAF) write follow it.
        val snapshot = importer.snapshot()
        val pairs = snapshot.playlistLinks.map { it.toSongLink() to it.playlistId }
            .sortedWith(compareBy<Pair<SongLink, String>, SongLink>(SongLinks.ORDER) { it.first }.thenBy { it.second })
            .map { (link, id) ->
                StateSongPair(id, link.first.source.name.lowercase(), link.first.id, link.second.source.name.lowercase(), link.second.id)
            }
        val data = snapshot.copy(connections = stored.mapValues { (_, connection) -> connection.toExport(mode) },
            playbackState = playback, playlistLinks = emptyList()).withoutCredentials()
        val seed = AnyPlayerStateEnvelope(createdAt = Instant.now().toString(), sourceApp = SourceAppInfo("android", appVersionName), data = data, integrity = Integrity(""))
        val envelope = seed.copy(integrity = integrityOf(seed, pairs))
        val plain = encodeEnvelope(envelope, pairs)
        val encoded = if (mode == ExportMode.PRIVATE) AppJson.encodeToString(crypto.encrypt(plain, requireNotNull(passphrase))) else plain
        output.writer(Charsets.UTF_8).use { it.write(encoded) }
    }

    override suspend fun import(input: InputStream, policy: MergePolicy, passphrase: String?, dryRun: Boolean): ImportSummary = withContext(Dispatchers.IO) {
        // Read, decrypt and verify before touching the database; only the apply step is transactional.
        val raw = input.reader(Charsets.UTF_8).use { it.readText() }
        val warnings = mutableListOf<String>()
        val envelope = decodeAndVerify(raw, passphrase, warnings)
        val summary = importer.import(envelope.data.withoutCredentials(), policy, dryRun, "import",
            servers = connections.awaitLoaded().mediaServers())
        var imported = 0
        for (connection in envelope.data.connections.values) {
            val token = if (passphrase != null) connection.token ?: connection.apiKey else null
            if (connection.source == SourceType.SPOTIFY && token != null) warnings += "Spotify raw access token ignored by policy"
            val acceptedToken = token?.takeIf { it.isNotBlank() && connection.source != SourceType.SPOTIFY }
            if (connection.serverUrl.isNullOrBlank() && acceptedToken == null && connection.spotifyConnected != true) continue
            /** The file's own token belongs to its address; the one of this device does not go along with it. */
            fun StoredConnection.received() = if (acceptedToken == null) withServer(connection.serverUrl)
                else copy(token = null).withServer(connection.serverUrl)
            if ((connections.awaitLoaded()[connection.source] ?: StoredConnection(connection.source)).received() == null) {
                warnings += otherServer(connection.source)
                continue
            }
            if (!dryRun) connections.update(connection.source) { existing ->
                val local = existing ?: StoredConnection(connection.source)
                (local.received() ?: return@update local).copy(
                    username = connection.username ?: local.username,
                    token = acceptedToken ?: local.token,
                    spotifyPremium = connection.spotifyPremium ?: local.spotifyPremium,
                    playbackReady = local.playbackReady ?: (connection.source != SourceType.SPOTIFY),
                )
            }
            imported++
        }
        // Like playlists, MERGE_KEEP_LOCAL keeps the local player flags; dry runs change nothing.
        val playback = envelope.data.playbackState?.takeIf { !dryRun && policy != MergePolicy.MERGE_KEEP_LOCAL }
        summary.copy(connectionsImported = imported, connectionsSkipped = envelope.data.connections.size - imported, warnings = summary.warnings + warnings,
            playbackSettings = playback?.let { ImportedPlaybackSettings(it.volume, it.shuffle, it.repeatMode) })
    }

    internal fun decodeAndVerify(raw: String, passphrase: String?, warnings: MutableList<String>? = null): AnyPlayerStateEnvelope {
        val root = AppJson.parseToJsonElement(raw).jsonObject
        val encrypted = root["encrypted"]?.jsonPrimitive?.booleanOrNull == true ||
            (listOf("saltBase64", "nonceBase64", "ciphertextBase64").all { root[it]?.jsonPrimitive?.contentOrNull != null } && root["kdfIterations"]?.jsonPrimitive != null)
        val plain = if (encrypted) crypto.decrypt(AppJson.decodeFromString<EncryptedStateFile>(raw),
            requireNotNull(passphrase) { "Passphrase required for encrypted import" }) else raw
        val plainRoot = if (encrypted) AppJson.parseToJsonElement(plain).jsonObject else root
        val data = plainRoot["data"]?.jsonObject
        val rawPairs = data?.get("playlistLinks")
        val pairs = rawPairs?.let { AppJson.decodeFromJsonElement<List<StateSongPair>>(it) }.orEmpty()
        val envelope = if (rawPairs == null) AppJson.decodeFromString<AnyPlayerStateEnvelope>(plain) else {
            AppJson.decodeFromJsonElement<AnyPlayerStateEnvelope>(JsonObject(plainRoot + ("data" to JsonObject(data - "playlistLinks"))))
        }
        require(envelope.format == ANY_PLAYER_STATE_FORMAT) { "Invalid format" }
        require(envelope.version == ANY_PLAYER_STATE_VERSION) { "Unsupported state version: ${envelope.version}" }
        // Verify every pair, including unknown sources, before dropping anything.
        require(integrityOf(envelope, pairs) == envelope.integrity) { "Integrity check failed" }
        if (pairs.isEmpty()) return envelope

        val playlistIds = envelope.data.customPlaylists.mapTo(HashSet()) { it.id }
        val links = pairs.mapNotNull { pair ->
            require(pair.playlistId in playlistIds) { "Malformed reference: song pair points to missing playlist ${pair.playlistId}" }
            val first = pair.firstSource.toConfigSourceTypeOrNull()
            val second = pair.secondSource.toConfigSourceTypeOrNull()
            if (first == null || second == null) {
                warnings?.add("Unknown source in song pair; skipped")
                null
            } else {
                PlaylistSongLink(pair.playlistId, first, pair.firstTrackId, second, pair.secondTrackId)
            }
        }
        return envelope.copy(data = envelope.data.copy(playlistLinks = links))
    }

    private fun integrityOf(envelope: AnyPlayerStateEnvelope, pairs: List<StateSongPair>): Integrity =
        Integrity(crypto.sha256(encodeEnvelope(envelope.copy(integrity = Integrity("")), pairs)))

    private fun encodeEnvelope(envelope: AnyPlayerStateEnvelope, pairs: List<StateSongPair>): String {
        if (pairs.isEmpty()) return AppJson.encodeToString(envelope)
        val root = AppJson.encodeToJsonElement(envelope).jsonObject
        val data = root.getValue("data").jsonObject
        val pairedData = JsonObject(data + ("playlistLinks" to AppJson.encodeToJsonElement(pairs)))
        return AppJson.encodeToString(JsonObject(root + ("data" to pairedData)))
    }

    @Serializable
    private data class StateSongPair(
        val playlistId: String,
        val firstSource: String,
        val firstTrackId: String,
        val secondSource: String,
        val secondTrackId: String,
    )

    private fun StoredConnection.toExport(mode: ExportMode) = ExportedConnection(
        source, serverUrl?.let(::serverAddress), username,
        token = token.takeIf { mode == ExportMode.PRIVATE && source != SourceType.SPOTIFY },
        apiKey = token.takeIf { mode == ExportMode.PRIVATE && source == SourceType.JELLYFIN },
        spotifyConnected = source == SourceType.SPOTIFY, spotifyPremium = spotifyPremium,
    )
}

/** The addresses of playlists and songs, of files written by older versions, or for a file that is to leave the device. */
private fun AnyPlayerStateData.withoutCredentials() = copy(customPlaylists = customPlaylists.map { it.withoutCredentials() },
    playlistTracks = playlistTracks.map { it.withoutCredentials() }, playbackState = playbackState?.withoutCredentials())
