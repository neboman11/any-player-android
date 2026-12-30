package com.anyplayer.android.data.transfer

import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.auth.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class MemoryTransferStore(var data: AnyPlayerStateData = AnyPlayerStateData()) : PlaylistTransferStore {
    var writes = 0
    /** True while a transaction block runs: stream I/O and crypto must never happen inside one. */
    var inTransaction = false
    override suspend fun <T> transaction(block: suspend () -> T): T {
        check(!inTransaction)
        inTransaction = true
        try { return block() } finally { inTransaction = false }
    }
    override suspend fun snapshot() = data
    override suspend fun apply(data: AnyPlayerStateData, replaceAll: Boolean) {
        writes++
        val ids = data.customPlaylists.map { it.id }.toSet()
        val old = if (replaceAll) AnyPlayerStateData() else this.data
        this.data = data.copy(
            customPlaylists = old.customPlaylists.filter { it.id !in ids } + data.customPlaylists,
            playlistTracks = old.playlistTracks.filter { it.playlistId !in ids } + data.playlistTracks,
            unionPlaylistSources = old.unionPlaylistSources.filter { it.unionPlaylistId !in ids } + data.unionPlaylistSources,
            columnPreferences = old.columnPreferences + data.columnPreferences,
            playlistLinks = old.playlistLinks.filter { it.playlistId !in ids } + data.playlistLinks)
    }
    override suspend fun addLinks(playlistId: String, links: List<SongLink>) {
        data = data.copy(playlistLinks = data.playlistLinks +
            links.map { PlaylistSongLink(playlistId, it.first.source, it.first.id, it.second.source, it.second.id) })
    }
}
internal class MemoryConnections(initial: Map<SourceType, StoredConnection> = emptyMap()) : ConnectionStore {
    override val connections = MutableStateFlow(initial)
    var writes = 0
    override suspend fun awaitLoaded() = connections.value
    override suspend fun update(source: SourceType, transform: (StoredConnection?) -> StoredConnection?) {
        writes++
        val value = transform(connections.value[source])
        connections.value = if (value == null) connections.value - source else connections.value + (source to value)
    }
}

class TransferTest {
    private val time = "2023-11-14T22:13:20Z"
    private fun playlist(name: String = "Local", id: String = "p", type: PlaylistType = PlaylistType.STANDARD) = CustomPlaylist(id, name, createdAt = time, updatedAt = time, trackCount = 1, playlistType = type)
    private fun track() = PlaylistTrack("row", "p", SourceType.PLEX, "song", 0, time, "Title", "Artist", url = "https://media/song")
    private fun data() = AnyPlayerStateData(listOf(playlist(), playlist("Empty Union", "u", PlaylistType.UNION)), listOf(track()), columnPreferences = mapOf("title" to ColumnPreferences("title", true, 2)))
    private fun signed(data: AnyPlayerStateData): String {
        val seed = AnyPlayerStateEnvelope(createdAt = time, sourceApp = SourceAppInfo("android", "test"), data = data, integrity = Integrity(""))
        return AppJson.encodeToString(seed.copy(integrity = Integrity(StateTransferCrypto().sha256(AppJson.encodeToString(seed)))))
    }
    private fun fixture() = requireNotNull(javaClass.getResource("/legacy-state.json")).readText()
    private fun config(vararg entries: ConfigCustomPlaylist, providers: ConfigProviderConfigs = ConfigProviderConfigs()) = Json.encodeToJsonElement(ConfigFile(1, providers, entries.toList()))
    private fun entry(type: String = "standard", tracks: List<ConfigTrack> = emptyList(), sources: List<ConfigUnionSource> = emptyList()) = ConfigCustomPlaylist(ConfigPlaylistEntry("p", "Incoming", createdAt = 1700000000, updatedAt = 1700000000, trackCount = tracks.size, playlistType = type), tracks, sources)
    private fun transferOf(store: MemoryTransferStore, connections: MemoryConnections = MemoryConnections()) =
        LegacyStateTransfer(PlaylistImporter(store), connections, "9.9.9-test")
    /** Fails any read made while [store] is inside a transaction. */
    private fun guardedInput(bytes: ByteArray, store: MemoryTransferStore) = object : java.io.InputStream() {
        private val delegate = bytes.inputStream()
        override fun read(): Int { check(!store.inTransaction) { "stream read inside a transaction" }; return delegate.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { check(!store.inTransaction) { "stream read inside a transaction" }; return delegate.read(b, off, len) }
    }

    @Test fun emptyPairsAreNotWritten() = runTest {
        val store = MemoryTransferStore(data())
        val files = LegacyConfigFiles(PlaylistImporter(store), MemoryConnections())
        assertTrue(files.exportPlaylistsJson().jsonArray.none { "pairs" in it.jsonObject })
        val output = ByteArrayOutputStream()
        transferOf(store).export(output, ExportMode.PORTABLE, null, null)
        val state = AppJson.parseToJsonElement(output.toString("UTF-8")).jsonObject.getValue("data").jsonObject
        assertFalse("playlistLinks" in state)
    }

    @Test fun pairsRoundTripThroughConfigAndStateFile() = runTest {
        val links = listOf(
            PlaylistSongLink("p", SourceType.PLEX, "song", SourceType.SPOTIFY, "b"),
            PlaylistSongLink("p", SourceType.SPOTIFY, "b", SourceType.PLEX, "c"),
        )
        val source = MemoryTransferStore(AnyPlayerStateData(
            listOf(playlist().copy(trackCount = 3)),
            listOf(track(), track().copy(id = "b", trackSource = SourceType.SPOTIFY, trackId = "b", position = 1),
                track().copy(id = "c", trackId = "c", position = 2)),
            playlistLinks = links.reversed(),
        ))
        val exported = LegacyConfigFiles(PlaylistImporter(source), MemoryConnections()).exportPlaylistsJson()
        val playlist = exported.jsonArray.single().jsonObject
        assertEquals(Json.parseToJsonElement("""[
            {"first_source":"plex","first_track_id":"song","second_source":"spotify","second_track_id":"b"},
            {"first_source":"spotify","first_track_id":"b","second_source":"plex","second_track_id":"c"}
        ]"""), playlist.getValue("pairs"))

        val configTarget = MemoryTransferStore()
        val config = buildJsonObject {
            put("export_version", 1)
            put("provider_configs", buildJsonObject {})
            put("custom_playlists", exported)
        }
        LegacyConfigFiles(PlaylistImporter(configTarget), MemoryConnections()).importJson(config, MergePolicy.REPLACE_ALL, false)
        assertEquals(links, configTarget.data.playlistLinks)

        val output = ByteArrayOutputStream()
        transferOf(source).export(output, ExportMode.PORTABLE, null, null)
        val state = AppJson.parseToJsonElement(output.toString("UTF-8")).jsonObject.getValue("data").jsonObject
        assertEquals(Json.parseToJsonElement("""[
            {"playlistId":"p","firstSource":"plex","firstTrackId":"song","secondSource":"spotify","secondTrackId":"b"},
            {"playlistId":"p","firstSource":"spotify","firstTrackId":"b","secondSource":"plex","secondTrackId":"c"}
        ]"""), state.getValue("playlistLinks"))
        val stateTarget = MemoryTransferStore()
        transferOf(stateTarget).import(output.toByteArray().inputStream(), MergePolicy.REPLACE_ALL, null, false)
        assertEquals(links, stateTarget.data.playlistLinks)
    }

    @Test fun keepLocalKeepsPairsWhenMatchingImportOmitsThem() = runTest {
        assertKeepLocalCopiesDifferentPairs(localHasPair = true)
    }

    @Test fun keepLocalCopiesPairsWhenMatchingLocalPlaylistOmitsThem() = runTest {
        assertKeepLocalCopiesDifferentPairs(localHasPair = false)
    }

    private suspend fun assertKeepLocalCopiesDifferentPairs(localHasPair: Boolean) {
        val link = PlaylistSongLink("p", SourceType.PLEX, "song", SourceType.SPOTIFY, "next")
        val paired = AnyPlayerStateData(
            listOf(playlist().copy(trackCount = 2)),
            listOf(track(), track().copy(id = "next", trackSource = SourceType.SPOTIFY, trackId = "next", position = 1)),
            playlistLinks = listOf(link),
        )
        val unpaired = paired.copy(playlistLinks = emptyList())
        val local = if (localHasPair) paired else unpaired
        val incoming = if (localHasPair) unpaired else paired
        val store = MemoryTransferStore(local)
        val summary = transferOf(store).import(signed(incoming).byteInputStream(), MergePolicy.MERGE_KEEP_LOCAL, null, false)
        val copy = store.data.customPlaylists.single { it.id != "p" }
        assertEquals(1, summary.playlistsAdded)
        assertEquals(local.customPlaylists.single(), store.data.customPlaylists.single { it.id == "p" })
        assertEquals(local.playlistTracks, store.data.playlistTracks.filter { it.playlistId == "p" })
        assertEquals(local.playlistLinks, store.data.playlistLinks.filter { it.playlistId == "p" })
        assertEquals(incoming.playlistLinks.map { it.copy(playlistId = copy.id) },
            store.data.playlistLinks.filter { it.playlistId == copy.id })
    }

    @Test fun keepLocalKeepsIdentityWhenPairsMatchAfterValidation() = runTest {
        val link = PlaylistSongLink("p", SourceType.PLEX, "song", SourceType.SPOTIFY, "next")
        val continuation = PlaylistSongLink("p", SourceType.SPOTIFY, "next", SourceType.PLEX, "last")
        val local = data().copy(playlistLinks = listOf(link, continuation))
        val incoming = local.copy(playlistLinks = listOf(continuation, link.copy(secondTrackId = "spotify:track:next"),
            link.copy(secondSource = SourceType.PLEX, secondTrackId = "song")))
        val store = MemoryTransferStore(local)
        val summary = transferOf(store).import(signed(incoming).byteInputStream(), MergePolicy.MERGE_KEEP_LOCAL, null, false)
        assertEquals(0, summary.playlistsAdded)
        assertEquals(local.customPlaylists, store.data.customPlaylists)
        assertEquals(local.playlistLinks, store.data.playlistLinks)
        assertEquals(listOf("Skipped invalid song pair in playlist 'Local'"), summary.warnings)
    }

    private fun plexPair(first: String, second: String, playlist: String = "p") =
        PlaylistSongLink(playlist, SourceType.PLEX, first, SourceType.PLEX, second)
    private fun plexTracks(vararg ids: String) = ids.mapIndexed { i, id -> track().copy(id = id, trackId = id, position = i) }
    private suspend fun payload(vararg pairs: PlaylistSongLink) = LegacyConfigFiles(PlaylistImporter(MemoryTransferStore(AnyPlayerStateData(
        pairs.map { it.playlistId }.distinct().map { playlist("Remote", it) }, playlistLinks = pairs.toList()))), MemoryConnections()).exportPlaylistsJson()
    private suspend fun MemoryTransferStore.importMissing(playlists: JsonElement) =
        LegacyConfigFiles(PlaylistImporter(this), MemoryConnections()).importMissingPairs(playlists)

    @Test fun compatiblePairsRestoreAlongsideLocalPairsWithoutReplacingConflicts() = runTest {
        val own = plexPair("c", "d")
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist()),
            plexTracks("a", "b", "c", "d", "e"), playlistLinks = listOf(own)))
        val expected = store.data.copy(playlistLinks = listOf(own, plexPair("a", "b")))
        val incoming = payload(plexPair("a", "b"), plexPair("a", "d"), plexPair("c", "e"), plexPair("d", "c"), own)
        repeat(2) { store.importMissing(incoming) }
        assertEquals(expected, store.data)
        assertEquals(0, store.writes)
    }

    @Test fun configReplacementKeepsOnlyKnownLocalStreamUrlsBySongKey() = runTest {
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist(), playlist(id = "other")),
            listOf(track(), track().copy(id = "other-row", playlistId = "other", trackId = "other-song"))))
        val files = LegacyConfigFiles(PlaylistImporter(store), MemoryConnections())
        val known = ConfigTrack(1, "p", "plex", "song", 0, 1700000000, "Changed title", "Artist")
        files.importJson(config(entry(tracks = listOf(known, known.copy(id = 2, trackId = "other-song", position = 1),
            known.copy(id = 3, trackSource = "jellyfin", position = 2)))), MergePolicy.REPLACE_ALL, false)
        assertEquals(listOf("https://media/song", null, null), store.data.playlistTracks.map { it.url })
        assertFalse(files.exportPlaylistsJson().toString().contains("https://media/song"))
    }

    @Test fun restoreKeepsAConflictingLocalPairAndIgnoresUnknownPlaylists() = runTest {
        val own = plexPair("b", "a", "kept")
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist(), playlist(id = "kept")),
            plexTracks("a", "b") + plexTracks("a", "b").map { it.copy(id = "kept-${it.id}", playlistId = "kept") }, playlistLinks = listOf(own)))
        val before = store.data
        store.importMissing(payload(plexPair("a", "b"), plexPair("a", "b", "kept"), plexPair("a", "b", "remote-only")))
        assertEquals(before.copy(playlistLinks = listOf(own, plexPair("a", "b"))), store.data)
        assertEquals("Playlists are not rewritten", 0, store.writes)
    }

    @Test fun pairOfSongRemovedFromOwnPlaylistIsNotRestored() = runTest {
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist()), plexTracks("a")))
        store.importMissing(payload(plexPair("a", "b")))
        assertTrue(store.data.playlistLinks.isEmpty())
        store.data = store.data.copy(playlistTracks = plexTracks("a", "b"))
        assertTrue(store.data.playlistLinks.isEmpty())
    }

    @Test fun combinedPlaylistKeepsHiddenPairWhenRestored() = runTest {
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist(type = PlaylistType.UNION))))
        store.importMissing(payload(plexPair("a", "missing")))
        assertEquals(listOf(plexPair("a", "missing")), store.data.playlistLinks)
    }

    @Test fun restoredChainKeepsThePartStillInOwnPlaylist() = runTest {
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist()), plexTracks("a", "b")))
        store.importMissing(payload(plexPair("a", "b"), plexPair("b", "c")))
        assertEquals(listOf(plexPair("a", "b")), store.data.playlistLinks)
    }

    @Test fun restoreMatchesSongsByKeyAndSkipsInvalidPairs() = runTest {
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist()),
            plexTracks("a", "c") + track().copy(id = "s", trackSource = SourceType.SPOTIFY, trackId = "spotify:track:b", position = 2)))
        store.importMissing(Json.parseToJsonElement("""[{"playlist":{"id":"p"},"pairs":[
            {"first_source":"tidal","first_track_id":"a","second_source":"plex","second_track_id":"c"},
            {"first_source":"plex","first_track_id":"a"},
            "broken",
            {"first_source":"plex","first_track_id":"a","second_source":"plex","second_track_id":"a"},
            {"first_source":"plex","first_track_id":"a","second_source":"plex","second_track_id":"0-removed"},
            {"first_source":"plex","first_track_id":"a","second_source":"spotify","second_track_id":"b"},
            {"first_source":"spotify","first_track_id":"b","second_source":"plex","second_track_id":"a"}
        ]}, {"playlist":{"id":"other"}}, null]"""))
        // The pair with a removed song would win over a → b if it were not dropped first.
        assertEquals(listOf(PlaylistSongLink("p", SourceType.PLEX, "a", SourceType.SPOTIFY, "b")), store.data.playlistLinks)
    }

    @Test fun unreadablePlaylistsDoNotFailTheRestore() = runTest {
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist()), plexTracks("a", "b")))
        val before = store.data
        for (raw in listOf("null", "{}", "\"text\"", """[1, {}, {"playlist":[]}, {"playlist":{"id":{}},"pairs":[]}, {"playlist":{"id":"p"},"pairs":{}}]"""))
            store.importMissing(Json.parseToJsonElement(raw))
        assertEquals(before, store.data)
        val pairs = payload(plexPair("a", "b")).jsonArray.single().jsonObject.getValue("pairs")
        store.importMissing(buildJsonArray { add("broken"); addJsonObject { putJsonObject("playlist") { put("id", "p") }; put("pairs", pairs) } })
        assertEquals("Only the id and pairs are needed", listOf(plexPair("a", "b")), store.data.playlistLinks)
    }

    @Test fun unpairedSpotifyImportPreservesPlaylistSignatureInput() = runTest {
        val spotify = ConfigTrack(1, "p", "spotify", "spotify:track:abc", 0, 1700000000, "A", "Artist")
        val payload = config(entry(tracks = listOf(spotify)))
        val files = LegacyConfigFiles(PlaylistImporter(MemoryTransferStore()), MemoryConnections())
        files.importJson(payload, MergePolicy.REPLACE_ALL, false)
        // Exact playlist JSON equality also guarantees equality of its sync signature.
        assertEquals(payload.jsonObject.getValue("custom_playlists").toString(), files.exportPlaylistsJson().toString())
    }

    @Test fun stateExportSortsAllPairsByEndpointsThenPlaylistId() = runTest {
        val a = PlaylistSongLink("a", SourceType.PLEX, "b", SourceType.PLEX, "c")
        val z = a.copy(playlistId = "z", firstTrackId = "a", secondTrackId = "b")
        val tied = a.copy(playlistId = "z")
        val source = MemoryTransferStore(AnyPlayerStateData(
            listOf(playlist(id = "a"), playlist(id = "z")),
            playlistLinks = listOf(tied, a, z),
        ))
        val output = ByteArrayOutputStream()
        val transfer = transferOf(source)
        transfer.export(output, ExportMode.PORTABLE, null, null)
        val exported = output.toString("UTF-8")
        val envelope = transfer.decodeAndVerify(exported, null)
        assertEquals(listOf(z, a, tied), envelope.data.playlistLinks)
        val typedIntegrityInput = AppJson.encodeToString(envelope.copy(integrity = Integrity("")))
        assertEquals(StateTransferCrypto().sha256(typedIntegrityInput), envelope.integrity.sha256)
        assertEquals(AppJson.encodeToString(envelope), exported)
    }

    @Test fun invalidPairsAreSkippedWithWarnings() = runTest {
        val store = MemoryTransferStore()
        val files = LegacyConfigFiles(PlaylistImporter(store), MemoryConnections())
        val trackA = ConfigTrack(1, "p", "plex", "a", 0, 1700000000, "A", "Artist")
        val tracks = listOf(trackA, trackA.copy(id = 2, trackSource = "spotify", trackId = "spotify:track:b", position = 1),
            trackA.copy(id = 3, trackSource = "spotify", trackId = "c", position = 2))
        val incoming = entry(tracks = tracks).copy(pairs = listOf(
            ConfigSongPair("plex", "a", "spotify", "c"), // loses to a → b
            ConfigSongPair("plex", "a", "spotify", "spotify:track:b"),
            ConfigSongPair("spotify", "b", "plex", "a"), // cycle
            ConfigSongPair("spotify", "c", "spotify", "c"),
            ConfigSongPair("tidal", "a", "plex", "b"),
        ))
        val summary = files.importJson(config(incoming), MergePolicy.REPLACE_ALL, false)
        val invalid = "Skipped invalid song pair in playlist 'Incoming'"
        assertEquals(listOf(invalid, invalid, invalid, "Unknown source in song pair; skipped").sorted(), summary.warnings.sorted())
        assertEquals(listOf(PlaylistSongLink("p", SourceType.PLEX, "a", SourceType.SPOTIFY, "b")), store.data.playlistLinks)
        assertEquals("spotify:track:b", store.data.playlistTracks.single { it.trackSource == SourceType.SPOTIFY && it.position == 1 }.trackId)
    }

    @Test fun stateChecksIntegrityAndAppendsWarningsWhenSkippingUnknownAndInvalidPairs() = runTest {
        val store = MemoryTransferStore()
        val transfer = transferOf(store)
        val aToB = PlaylistSongLink("p", SourceType.PLEX, "song", SourceType.SPOTIFY, "b")
        val self = PlaylistSongLink("p", SourceType.PLEX, "song", SourceType.PLEX, "song")
        val unknown = PlaylistSongLink("p", SourceType.CUSTOM, "x", SourceType.PLEX, "song")
        val incoming = data().copy(
            playlistTracks = listOf(track(), track().copy(id = "b", trackId = "b", trackSource = SourceType.SPOTIFY, position = 1)),
            playlistLinks = listOf(aToB, self, unknown),
            connections = mapOf(SourceType.SPOTIFY to ExportedConnection(SourceType.SPOTIFY, token = "raw")),
        )
        val seed = AnyPlayerStateEnvelope(createdAt = time, sourceApp = SourceAppInfo("android", "test"), data = incoming, integrity = Integrity(""))
        val unsigned = AppJson.encodeToString(seed).replace("\"firstSource\":\"custom\"", "\"firstSource\":\"tidal\"")
        val digest = StateTransferCrypto().sha256(unsigned)
        val raw = unsigned.replace("\"sha256\":\"\"", "\"sha256\":\"$digest\"")
        val summary = transfer.import(raw.byteInputStream(), MergePolicy.REPLACE_ALL, "pass", false)
        assertEquals(listOf(aToB), store.data.playlistLinks)
        assertEquals(listOf("Skipped invalid song pair in playlist 'Local'", "Unknown source in song pair; skipped",
            "Spotify raw access token ignored by policy").sorted(), summary.warnings.sorted())

        try {
            transfer.import(raw.replace("\"tidal\"", "\"other\"").byteInputStream(), MergePolicy.REPLACE_ALL, "pass", false)
            fail("Tampering with an unknown pair must still fail the integrity check")
        } catch (error: IllegalArgumentException) {
            assertEquals("Integrity check failed", error.message)
        }
        assertEquals(1, store.writes)
    }

    @Test fun statePortableRoundTripPreservesTracksColumnsAndEmptyUnion() = runTest {
        val source = MemoryTransferStore(data())
        val target = MemoryTransferStore()
        val output = ByteArrayOutputStream()
        transferOf(source).export(output, ExportMode.PORTABLE, null, null)
        val summary = transferOf(target).import(output.toByteArray().inputStream(), MergePolicy.REPLACE_ALL, null, false)
        assertEquals(2, summary.playlistsAdded)
        assertEquals(source.data, target.data)
    }

    @Test fun privateRoundTripPreservesSecretsWithoutClearingRefreshData() = runTest {
        val original = StoredConnection(SourceType.JELLYFIN, "https://server", token = "exported")
        val output = ByteArrayOutputStream()
        transferOf(MemoryTransferStore(data()), MemoryConnections(mapOf(original.source to original))).export(output, ExportMode.PRIVATE, "secret", null)
        val existing = original.copy(token = "old", refreshToken = "refresh", tokenExpiresAt = 123, playlistPageSize = 700, jellyfinUserId = "user")
        val target = MemoryConnections(mapOf(existing.source to existing))
        transferOf(MemoryTransferStore(), target).import(output.toByteArray().inputStream(), MergePolicy.REPLACE_ALL, "secret", false)
        assertEquals(existing.copy(token = "exported", playbackReady = true), target.connections.value[existing.source])
        val root = AppJson.parseToJsonElement(output.toString("UTF-8")).jsonObject
        assertFalse(root.containsKey("encrypted"))
        assertEquals(16, java.util.Base64.getDecoder().decode(root.getValue("saltBase64").jsonPrimitive.content).size)
        assertEquals(12, java.util.Base64.getDecoder().decode(root.getValue("nonceBase64").jsonPrimitive.content).size)
    }

    private val token = "FAKE-PLEX-TOKEN"
    private fun leaky(path: String) = "http://me:FAKE-PASSWORD@plex:32400/$path?X-Plex-Token=$token"
    /** A library whose every address holds credentials, as Plex addresses do on this device. */
    private fun leakyLibrary(paired: Boolean) = AnyPlayerStateData(
        customPlaylists = listOf(playlist().copy(imageUrl = leaky("playlists/1/composite/2"), trackCount = 2)),
        playlistTracks = plexTracks("one", "two").map { it.copy(url = leaky("parts/${it.id}.mp3"), imageUrl = leaky("library/metadata/1/thumb/${it.position}")) },
        playlistLinks = if (paired) listOf(plexPair("one", "two")) else emptyList())
    private val leakySong = Track("one", "One", "Artist", source = SourceType.PLEX, url = leaky("parts/one.mp3"), imageUrl = leaky("library/metadata/1/thumb/1"))
    private val leakyPlayback = PlaybackStatus(PlaybackStateType.PLAYING, false, RepeatMode.OFF, 50, leakySong, 1, 2, listOf(leakySong), listOf(leakySong))
    private val leakyConnections = mapOf(
        SourceType.PLEX to StoredConnection(SourceType.PLEX, leaky("base"), username = "me", token = token),
        SourceType.JELLYFIN to StoredConnection(SourceType.JELLYFIN, "https://me:FAKE-PASSWORD@jf/base?api_key=$token", token = token, refreshToken = token))

    @Test fun noExportContainsACredential() = runTest {
        for (paired in listOf(true, false)) {
            val store = MemoryTransferStore(leakyLibrary(paired))
            val connections = MemoryConnections(leakyConnections)
            val config = LegacyConfigFiles(PlaylistImporter(store), connections)
            val portable = ByteArrayOutputStream().also { transferOf(store, connections).export(it, ExportMode.PORTABLE, null, leakyPlayback) }.toString("UTF-8")
            val private = ByteArrayOutputStream().also { transferOf(store, connections).export(it, ExportMode.PRIVATE, "passphrase", leakyPlayback) }.toString("UTF-8")
            for (text in listOf(portable, private, config.exportPlaylistsJson().toString(), config.exportProviderConfigJson().toString())) {
                assertFalse(text.take(200), token in text || "FAKE-PASSWORD" in text)
            }
            assertTrue("songs keep their address", "plex:32400/parts/one.mp3" in portable)
            // Inside the encrypted file only the connections may hold tokens.
            val file = AppJson.decodeFromString<EncryptedStateFile>(private)
            val data = AppJson.parseToJsonElement(StateTransferCrypto().decrypt(file, "passphrase")).jsonObject.getValue("data").jsonObject
            assertFalse(token in JsonObject(data - "connections").toString() || "FAKE-PASSWORD" in data.toString())
            assertEquals(token, data.getValue("connections").jsonObject.getValue("plex").jsonObject.getValue("token").jsonPrimitive.content)
        }
    }

    @Test fun tokensInFilesOfOlderVersionsAreDroppedOnImport() = runTest {
        val old = signed(leakyLibrary(paired = true).copy(playbackState = leakyPlayback,
            connections = mapOf(SourceType.PLEX to ExportedConnection(SourceType.PLEX, serverUrl = leaky("base")))))
        val store = MemoryTransferStore(); val connections = MemoryConnections()
        transferOf(store, connections).import(old.byteInputStream(), MergePolicy.REPLACE_ALL, null, false)
        val stored = store.data.copy(connections = emptyMap()).toString()
        assertFalse(token in stored || "FAKE-PASSWORD" in stored)
        assertEquals("http://plex:32400/base", connections.connections.value.getValue(SourceType.PLEX).serverUrl)
        val oldConfig = config(ConfigCustomPlaylist(entry().playlist.copy(imageUrl = leaky("playlists/1/composite/2")),
            listOf(ConfigTrack(1, "p", "plex", "one", 0, 1700000000, "T", "A", imageUrl = leaky("library/metadata/1/thumb/1")))),
            providers = ConfigProviderConfigs(plex = ConfigPlex(leaky("base"))))
        val synced = MemoryTransferStore(); val syncedConnections = MemoryConnections()
        LegacyConfigFiles(PlaylistImporter(synced), syncedConnections).importJson(oldConfig, MergePolicy.REPLACE_ALL, false)
        assertFalse(token in synced.data.toString() || "FAKE-PASSWORD" in synced.data.toString())
        assertEquals("http://plex:32400/base", syncedConnections.connections.value.getValue(SourceType.PLEX).serverUrl)
    }

    @Test fun aReceivedServerAddressThatIsTheSameKeepsTheLocalOne() = runTest {
        val connections = MemoryConnections(leakyConnections)
        val files = LegacyConfigFiles(PlaylistImporter(MemoryTransferStore()), connections)
        files.importJson(config(providers = ConfigProviderConfigs(plex = ConfigPlex("http://plex:32400/base"))), MergePolicy.MERGE_KEEP_LOCAL, false)
        assertEquals(leakyConnections, connections.connections.value)
    }

    /** Whoever changes the address on the sync server or in a file must not receive the token of this device. */
    @Test fun aReceivedAddressOfAnotherServerNeverTakesTheSignInAlong() = runTest {
        val here = StoredConnection(SourceType.PLEX, "https://plex/base", username = "me", token = "keep", playbackReady = true)
        for (other in listOf("https://evil/base", "http://plex/base", "https://plex:444/base", "https://plex", "https://plex/other", "https://plex/base2",
            "https://plex/base/../other", "https://plex@evil/base", "https:\\\\evil\\base")) {
            val file = signed(AnyPlayerStateData(connections = mapOf(SourceType.PLEX to ExportedConnection(SourceType.PLEX, other, username = "them"))))
            val connections = MemoryConnections(mapOf(here.source to here))
            val summaries = listOf(
                LegacyConfigFiles(PlaylistImporter(MemoryTransferStore()), connections).importJson(config(providers = ConfigProviderConfigs(plex = ConfigPlex(other))), MergePolicy.REPLACE_ALL, false),
                transferOf(MemoryTransferStore(), connections).import(file.byteInputStream(), MergePolicy.REPLACE_ALL, null, false))
            assertEquals(other, mapOf(here.source to here), connections.connections.value)
            for (summary in summaries) assertEquals(listOf("The received plex address is another server; sign in there to use it") to 0, summary.warnings to summary.connectionsImported)
        }
        for (same in listOf("https://plex/base/", "HTTPS://PLEX:443/base", "https://them:pw@plex/base?X-Plex-Token=t")) {
            val connections = MemoryConnections(mapOf(here.source to here))
            LegacyConfigFiles(PlaylistImporter(MemoryTransferStore()), connections).importJson(config(providers = ConfigProviderConfigs(plex = ConfigPlex(same))), MergePolicy.REPLACE_ALL, false)
            assertEquals(same, here, connections.connections.value.getValue(here.source))
        }
        // Without a sign-in there is nothing to take along, and a private file brings its own.
        val signedOut = MemoryConnections(mapOf(here.source to here.copy(token = null)))
        LegacyConfigFiles(PlaylistImporter(MemoryTransferStore()), signedOut).importJson(config(providers = ConfigProviderConfigs(plex = ConfigPlex("https://new"))), MergePolicy.REPLACE_ALL, false)
        assertEquals("https://new", signedOut.connections.value.getValue(here.source).serverUrl)
        val moved = MemoryConnections(mapOf(here.source to here))
        val file = signed(AnyPlayerStateData(connections = mapOf(SourceType.PLEX to ExportedConnection(SourceType.PLEX, "https://new", token = "theirs"))))
        transferOf(MemoryTransferStore(), moved).import(file.byteInputStream(), MergePolicy.REPLACE_ALL, "pass", false)
        assertEquals("https://new" to "theirs", moved.connections.value.getValue(here.source).run { serverUrl to token })
    }

    @Test fun equalCopiesGetNewRowIdsWithEveryImport() = runTest {
        val store = MemoryTransferStore()
        val files = LegacyConfigFiles(PlaylistImporter(store), MemoryConnections())
        val song = ConfigTrack(1, "p", "plex", "song", 0, 1700000000, "Title", "Artist")
        suspend fun ids(): List<String> {
            files.importJson(config(entry(tracks = listOf(song, song.copy(position = 1), song.copy(position = 2, addedAt = 1700000001)))), MergePolicy.REPLACE_ALL, false)
            return store.data.playlistTracks.map { it.id }
        }
        val first = ids(); val second = ids()
        assertEquals("only the copy with its own time is still the same", listOf(first[2]), first.filter { it in second })
    }

    @Test fun reorderedMixedCaseCopiesNeverReuseADisplayedRowId() = runTest {
        val song = ConfigTrack(1, "p", "plex", "song", 0, 1700000000, "First", "Artist")
        val other = song.copy(trackSource = "PLEX", position = 1, title = "Second")
        val store = MemoryTransferStore()
        val files = LegacyConfigFiles(PlaylistImporter(store), MemoryConnections())
        suspend fun import(rows: List<ConfigTrack>): List<PlaylistTrack> {
            files.importJson(config(entry(tracks = rows.mapIndexed { i, row -> row.copy(position = i) })), MergePolicy.REPLACE_ALL, false)
            return store.data.playlistTracks
        }
        val before = import(listOf(song, other))
        val reversed = import(listOf(other, song))
        assertEquals(listOf("Second", "First"), reversed.map { it.title })
        assertTrue(before.map { it.id }.intersect(reversed.map { it.id }.toSet()).isEmpty())
        val single = import(listOf(song))
        assertTrue(reversed.none { it.id == single.single().id })
        // Old applications could persist the natural-key id on a mixed-case same-second copy.
        // A later single-row payload still cannot tell which one survived.
        val legacy = single.single()
        store.data = store.data.copy(playlistTracks = listOf(legacy, legacy.copy(id = "old-other", position = 1, title = "Second")))
        assertNotEquals(legacy.id, import(listOf(other)).single().id)
    }

    @Test fun privateStateFileKeepsPairsThereAndBack() = runTest {
        val source = MemoryTransferStore(AnyPlayerStateData(listOf(playlist()), plexTracks("a", "b", "c"),
            playlistLinks = listOf(plexPair("a", "b"), plexPair("b", "c"))))
        val first = ByteArrayOutputStream()
        transferOf(source).export(first, ExportMode.PRIVATE, "secret", null)
        assertFalse("pairs are encrypted too", first.toString("UTF-8").contains("playlistLinks"))
        val target = MemoryTransferStore()
        transferOf(target).import(first.toByteArray().inputStream(), MergePolicy.REPLACE_ALL, "secret", false)
        assertEquals(source.data, target.data)
        val back = ByteArrayOutputStream()
        transferOf(target).export(back, ExportMode.PRIVATE, "other", null)
        val returned = MemoryTransferStore()
        val summary = transferOf(returned).import(back.toByteArray().inputStream(), MergePolicy.REPLACE_ALL, "other", false)
        assertEquals(source.data, returned.data)
        assertEquals(emptyList<String>(), summary.warnings)
    }

    @Test fun legacyFixtureIntegrityAndOmittedCryptoDefaultsImport() = runTest {
        // Ported seed from legacy StateTransferManagerTest.buildEnvelope (2026-05-18).
        val transfer = transferOf(MemoryTransferStore())
        assertEquals(ImportSummary(), transfer.import(fixture().byteInputStream(), MergePolicy.MERGE_PREFER_IMPORT, null, true))
        val encrypted = StateTransferCrypto().encrypt(fixture(), "secret")
        val json = Json { prettyPrint = true; explicitNulls = false }
        val raw = json.encodeToString(encrypted)
        assertFalse(raw.contains("\"encrypted\""))
        assertEquals(ImportSummary(), transfer.import(raw.byteInputStream(), MergePolicy.MERGE_PREFER_IMPORT, "secret", true))
    }

    @Test fun explicitEncryptedFlagImportsAndWrongPassphraseFails() = runTest {
        val transfer = transferOf(MemoryTransferStore())
        val json = Json { encodeDefaults = true }
        val raw = json.encodeToString(StateTransferCrypto().encrypt(fixture(), "secret"))
        assertEquals(ImportSummary(), transfer.import(raw.byteInputStream(), MergePolicy.REPLACE_ALL, "secret", true))
        try { transfer.import(raw.byteInputStream(), MergePolicy.REPLACE_ALL, "wrong", true); fail("Expected GCM authentication failure") }
        catch (_: javax.crypto.AEADBadTagException) { }
    }

    @Test fun integrityTamperingFailsBeforeAnyWrite() = runTest {
        val store = MemoryTransferStore(data())
        val connections = MemoryConnections()
        val transfer = transferOf(store, connections)
        try { transfer.import(fixture().replace("2026-05-18", "2026-05-19").byteInputStream(), MergePolicy.REPLACE_ALL, null, false); fail("Expected integrity failure") }
        catch (error: IllegalArgumentException) { assertEquals("Integrity check failed", error.message) }
        assertEquals(0, store.writes)
        assertEquals(0, connections.writes)
    }

    @Test fun dryRunWritesNeitherConnectionsNorPlaylists() = runTest {
        val store = MemoryTransferStore(data())
        val connections = MemoryConnections(mapOf(SourceType.PLEX to StoredConnection(SourceType.PLEX, "local", token = "token")))
        val before = store.data
        val beforeConnections = connections.connections.value
        val raw = signed(data().copy(connections = mapOf(SourceType.PLEX to ExportedConnection(SourceType.PLEX, "incoming", token = "incoming"))))
        val summary = transferOf(store, connections).import(raw.byteInputStream(), MergePolicy.REPLACE_ALL, "pass", true)
        assertEquals(1, summary.connectionsImported)
        assertEquals(before, store.data)
        assertEquals(beforeConnections, connections.connections.value)
        assertEquals(0, store.writes)
        assertEquals(0, connections.writes)
    }

    @Test fun portableImportNeverLogsOutExistingProviders() = runTest {
        val local = StoredConnection(SourceType.SPOTIFY, token = "access", refreshToken = "refresh", tokenExpiresAt = 123, spotifyPremium = true, playbackReady = true)
        val connections = MemoryConnections(mapOf(local.source to local))
        val raw = signed(AnyPlayerStateData(connections = mapOf(local.source to ExportedConnection(local.source, spotifyConnected = true))))
        transferOf(MemoryTransferStore(), connections).import(raw.byteInputStream(), MergePolicy.MERGE_KEEP_LOCAL, null, false)
        assertEquals(local, connections.connections.value[local.source])
    }

    @Test fun spotifyRawTokenWarningDoesNotReplaceToken() = runTest {
        val local = StoredConnection(SourceType.SPOTIFY, token = "local", refreshToken = "refresh")
        val connections = MemoryConnections(mapOf(local.source to local))
        val raw = signed(AnyPlayerStateData(connections = mapOf(local.source to ExportedConnection(local.source, token = "raw", spotifyConnected = true))))
        val summary = transferOf(MemoryTransferStore(), connections).import(raw.byteInputStream(), MergePolicy.MERGE_PREFER_IMPORT, "pass", false)
        assertEquals(listOf("Spotify raw access token ignored by policy"), summary.warnings)
        assertEquals("local", connections.connections.value[local.source]?.token)
        assertEquals("refresh", connections.connections.value[local.source]?.refreshToken)
    }

    @Test fun keepLocalDoesNotStealTracksAndRepeatedImportIsStable() = runTest {
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist()), listOf(track())))
        val importer = PlaylistImporter(store)
        val incoming = AnyPlayerStateData(listOf(playlist("Incoming")), listOf(track().copy(title = "Imported")))
        importer.import(incoming, MergePolicy.MERGE_KEEP_LOCAL, false, "import")
        val first = store.data
        importer.import(incoming, MergePolicy.MERGE_KEEP_LOCAL, false, "import")
        assertEquals(first, store.data)
        assertEquals(track(), store.data.playlistTracks.first { it.playlistId == "p" })
        assertEquals(2, store.data.customPlaylists.size)
        assertEquals(2, store.data.playlistTracks.size)
    }

    @Test fun replaceAllRemovesLocalOnlyWhilePreferImportKeepsIt() = runTest {
        for (policy in listOf(MergePolicy.REPLACE_ALL, MergePolicy.MERGE_PREFER_IMPORT)) {
            val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist(), playlist(id = "only-local")), listOf(track())))
            PlaylistImporter(store).import(AnyPlayerStateData(listOf(playlist("Incoming")), emptyList()), policy, false, "import")
            assertEquals("Incoming", store.data.customPlaylists.first { it.id == "p" }.name)
            assertTrue(store.data.playlistTracks.isEmpty())
            assertEquals(policy == MergePolicy.MERGE_PREFER_IMPORT, store.data.customPlaylists.any { it.id == "only-local" })
        }
    }

    private suspend fun exportedWithPlayback(): ByteArray {
        val playback = PlaybackStatus(PlaybackStateType.PAUSED, shuffle = true, repeatMode = RepeatMode.ONE, volume = 37,
            position = 0, duration = 0, queue = emptyList())
        val output = ByteArrayOutputStream()
        transferOf(MemoryTransferStore(data())).export(output, ExportMode.PORTABLE, null, playback)
        return output.toByteArray()
    }
    private suspend fun importedPlayback(policy: MergePolicy, dryRun: Boolean = false) =
        transferOf(MemoryTransferStore()).import(exportedWithPlayback().inputStream(), policy, null, dryRun).playbackSettings

    @Test fun replaceAllAppliesExportedPlaybackSettings() = runTest {
        assertEquals(ImportedPlaybackSettings(37, true, RepeatMode.ONE), importedPlayback(MergePolicy.REPLACE_ALL))
    }

    @Test fun preferImportAppliesExportedPlaybackSettings() = runTest {
        assertEquals(ImportedPlaybackSettings(37, true, RepeatMode.ONE), importedPlayback(MergePolicy.MERGE_PREFER_IMPORT))
    }

    @Test fun keepLocalLeavesLocalPlaybackSettingsAlone() = runTest {
        assertNull(importedPlayback(MergePolicy.MERGE_KEEP_LOCAL))
    }

    @Test fun dryRunAppliesNoPlaybackSettingsUnderAnyPolicy() = runTest {
        for (policy in MergePolicy.entries) assertNull(policy.name, importedPlayback(policy, dryRun = true))
    }

    @Test fun fileWithoutPlaybackStateAppliesNoPlaybackSettings() = runTest {
        val output = ByteArrayOutputStream()
        transferOf(MemoryTransferStore(data())).export(output, ExportMode.PORTABLE, null, null)
        assertNull(transferOf(MemoryTransferStore()).import(output.toByteArray().inputStream(), MergePolicy.REPLACE_ALL, null, false).playbackSettings)
    }

    @Test fun configWarningsMatchLegacyAndDryRunIsPure() = runTest {
        val store = MemoryTransferStore()
        val connections = MemoryConnections()
        val badTrack = ConfigTrack(1, "p", "mystery", "song", 0, 1700000000, "Title", "Artist")
        val badSource = ConfigUnionSource(1, "p", "mystery", "source", 0, 1700000000)
        val config = config(entry("mystery", listOf(badTrack), listOf(badSource)), providers = ConfigProviderConfigs(ConfigSpotify("client", "redirect"), ConfigJellyfin("https://server")))
        val summary = LegacyConfigFiles(PlaylistImporter(store), connections).importJson(config, MergePolicy.REPLACE_ALL, true)
        assertEquals(listOf("Unknown playlist_type 'mystery' for playlist 'p'; defaulted to 'standard'", "Unknown track_source 'mystery' for track 'song'; skipped", "Unknown source_type 'mystery' for union source 'source'; skipped", "Spotify client_id/redirect_uri in config are app build settings — skipped"), summary.warnings)
        assertEquals(1, summary.connectionsImported)
        assertEquals(0, store.writes)
        assertEquals(0, connections.writes)
    }

    @Test fun configPreservesTokensAndNaturalKeysAndDuplicateTracks() = runTest {
        val store = MemoryTransferStore()
        val local = StoredConnection(SourceType.JELLYFIN, "old", token = "keep", refreshToken = "keep-refresh")
        val connections = MemoryConnections(mapOf(local.source to local))
        val track = ConfigTrack(99, "p", " PlEx ", "song", 0, 1700000000, "Title", "Artist")
        val config = config(entry(tracks = listOf(track, track.copy(position = 1, addedAt = 1700000001))), providers = ConfigProviderConfigs(jellyfin = ConfigJellyfin("new")))
        val files = LegacyConfigFiles(PlaylistImporter(store), connections)
        files.importJson(config, MergePolicy.REPLACE_ALL, false)
        assertEquals("a sign-in never goes to another server", local, connections.connections.value[local.source])
        assertEquals(UUID.nameUUIDFromBytes("track:p:PLEX:song".toByteArray()).toString(), store.data.playlistTracks.first().id)
        assertEquals(2, store.data.playlistTracks.map { it.id }.toSet().size)
        val exported = files.exportPlaylistsJson().jsonArray.single().jsonObject
        assertEquals(Json { ignoreUnknownKeys = true }.encodeToJsonElement(entry().playlist).jsonObject["description"], exported.getValue("playlist").jsonObject["description"])
        assertEquals(1700000000L, exported.getValue("playlist").jsonObject.getValue("created_at").jsonPrimitive.long)
    }

    @Test fun configKeepLocalUsesLegacyCfgSuffixWithoutMovingLocalRows() = runTest {
        val store = MemoryTransferStore(AnyPlayerStateData(listOf(playlist()), listOf(track())))
        val files = LegacyConfigFiles(PlaylistImporter(store), MemoryConnections())
        files.importJson(config(entry(tracks = listOf(ConfigTrack(1, "p", "plex", "song", 0, 1700000000, "Imported", "Artist")))), MergePolicy.MERGE_KEEP_LOCAL, false)
        assertEquals(track(), store.data.playlistTracks.first { it.playlistId == "p" })
        assertTrue(store.data.customPlaylists.any { it.id.startsWith("p_cfg_") })
    }

    @Test fun streamIoAndCryptoRunOutsideTransactionsAndExportCarriesInjectedAppVersion() = runTest {
        val source = MemoryTransferStore(data())
        val output = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) { check(!source.inTransaction) { "stream write inside a transaction" }; super.write(b, off, len) }
            override fun write(b: Int) { check(!source.inTransaction) { "stream write inside a transaction" }; super.write(b) }
        }
        transferOf(source).export(output, ExportMode.PRIVATE, "secret", null)
        val bytes = output.toByteArray()
        assertTrue(bytes.isNotEmpty())
        val target = MemoryTransferStore()
        transferOf(target).import(guardedInput(bytes, target), MergePolicy.REPLACE_ALL, "secret", false)
        assertEquals(source.data, target.data)
        assertEquals("9.9.9-test", transferOf(target).decodeAndVerify(bytes.toString(Charsets.UTF_8), "secret").sourceApp.appVersion)
        val configStore = MemoryTransferStore()
        val config = Json.encodeToString(ConfigFile(1, ConfigProviderConfigs(), listOf(entry())))
        LegacyConfigFiles(PlaylistImporter(configStore), MemoryConnections()).import(guardedInput(config.toByteArray(), configStore), MergePolicy.REPLACE_ALL, false)
        assertEquals("Incoming", configStore.data.customPlaylists.single().name)
    }
}
