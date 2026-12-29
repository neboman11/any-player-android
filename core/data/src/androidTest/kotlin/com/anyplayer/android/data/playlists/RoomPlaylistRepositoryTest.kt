package com.anyplayer.android.data.playlists

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.catalog.*
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.db.entity.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomPlaylistRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var catalog: FakeCatalog
    private lateinit var repo: RoomPlaylistRepository
    private fun song(id: String, title: String = id, source: SourceType = SourceType.PLEX) = Track(id, title, "Artist", source = source)

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java).build()
        catalog = FakeCatalog()
        repo = RoomPlaylistRepository(db, catalog)
    }
    @After fun tearDown() { db.close() }

    /** Removes the entry that is at [index] now, as the playlist screen does after asking. */
    private suspend fun PlaylistRepository.removeTrackAt(playlistId: String, index: Int) {
        assertTrue(removeEntry(playlistId, observeRows(playlistId).first()[index].entry!!))
    }

    @Test fun appendUsesMaximumPositionAndConcurrentAddsAreNotLost() = runBlocking {
        val p = repo.create("", PlaylistType.STANDARD)
        assertEquals("Untitled Playlist", p.name)
        db.customPlaylistDao().insertTracks(listOf(PlaylistTrackEntity("row", p.id, SourceType.PLEX, "a", 7, p.createdAt, "A", "Artist")))
        repo.addTrack(p.id, song("b"))
        assertEquals(listOf(7, 8), db.customPlaylistDao().tracks(p.id).map { it.position })
        coroutineScope { (1..20).map { async(Dispatchers.IO) { repo.addTrack(p.id, song("song-$it")) } }.awaitAll() }
        assertEquals(22, db.customPlaylistDao().get(p.id)?.trackCount)
        assertEquals(22, db.customPlaylistDao().tracks(p.id).size)
    }

    @Test fun removeReindexesAndReorderIgnoresUnknownIdsAndKeepsUnlistedOrder() = runBlocking {
        val p = repo.create("List", PlaylistType.STANDARD)
        listOf("a", "b", "c", "d").forEach { repo.addTrack(p.id, song(it)) }
        repo.removeTrackAt(p.id, 1)
        var tracks = db.customPlaylistDao().tracks(p.id)
        assertEquals(listOf("a", "c", "d"), tracks.map { it.trackId })
        assertEquals(listOf(0, 1, 2), tracks.map { it.position })
        repo.reorderTracks(p.id, listOf("missing", tracks[2].id, tracks[2].id))
        tracks = db.customPlaylistDao().tracks(p.id)
        assertEquals(listOf("d", "a", "c"), tracks.map { it.trackId })
        assertEquals(listOf(0, 1, 2), tracks.map { it.position })
        assertEquals(3, db.customPlaylistDao().get(p.id)?.trackCount)
    }

    @Test fun unionMaterializationKeepsSourceOrderIdentityDedupeAndNormalizedCache() = runBlocking {
        val standard = repo.create("Local", PlaylistType.STANDARD)
        repo.addTrack(standard.id, song("local"))
        val union = repo.create("Union", PlaylistType.UNION)
        catalog.values[SourceType.SPOTIFY to "abc"] = listOf(song("a", source = SourceType.SPOTIFY), song("same", "Same", SourceType.SPOTIFY))
        catalog.values[SourceType.PLEX to "remote"] = listOf(song("same", "Same"), song("local"))
        repo.replaceUnionSources(union.id, listOf(SourceType.SPOTIFY to "spotify:playlist:abc", SourceType.CUSTOM to standard.id, SourceType.PLEX to "remote"))
        assertEquals("abc", db.customPlaylistDao().sources(union.id).first().sourcePlaylistId)
        val tracks = repo.observeTracks(union.id).first()
        assertEquals(listOf("a", "same", "local", "same"), tracks.map { it.id })
        assertEquals(4, db.unionCacheDao().owner("u:${union.id}")?.trackCount)
        assertEquals(4, db.customPlaylistDao().get(union.id)?.trackCount)
        assertTrue(db.unionCacheDao().tracks("u:${union.id}").all { it.ownerKey == "u:${union.id}" })
        val progress = mutableListOf<String>()
        assertEquals(tracks, repo.materializeUnion(union.id, true, progress::add))
        assertEquals("Finalizing...", progress.last())
        assertTrue(catalog.requests.any { it.third })
    }

    @Test fun nestedUnionResolvesExactlyOneLevelAndSourceFailuresDoNotDiscardOthers() = runBlocking {
        val local = repo.create("Local", PlaylistType.STANDARD)
        repo.addTrack(local.id, song("a"))
        val nested = repo.create("Nested", PlaylistType.UNION)
        repo.replaceUnionSources(nested.id, listOf(SourceType.CUSTOM to local.id))
        val outer = repo.create("Outer", PlaylistType.UNION)
        repo.replaceUnionSources(outer.id, listOf(SourceType.CUSTOM to nested.id, SourceType.PLEX to "fail"))
        assertEquals(listOf("a"), repo.materializeUnion(outer.id).map { it.id })
        val tooDeep = repo.create("Too deep", PlaylistType.UNION)
        repo.replaceUnionSources(tooDeep.id, listOf(SourceType.CUSTOM to outer.id))
        assertTrue(repo.materializeUnion(tooDeep.id).isEmpty())
    }

    @Test fun deleteCascadesChildrenAndCacheButKeepsOtherUnionReferences() = runBlocking {
        val local = repo.create("Local", PlaylistType.STANDARD)
        repo.addTrack(local.id, song("a"))
        val union = repo.create("Union", PlaylistType.UNION)
        repo.replaceUnionSources(union.id, listOf(SourceType.CUSTOM to local.id))
        repo.delete(local.id)
        assertTrue(db.customPlaylistDao().tracks(local.id).isEmpty())
        assertEquals(local.id, db.customPlaylistDao().sources(union.id).single().sourcePlaylistId)
        repo.delete(union.id)
        assertTrue(db.customPlaylistDao().sources(union.id).isEmpty())
        assertNull(db.unionCacheDao().owner("u:${union.id}"))
        assertTrue(db.unionCacheDao().tracks("u:${union.id}").isEmpty())
    }

    @Test fun distinctPlaybackMapsClickedDuplicateToFirstOccurrenceForBothTypes() = runBlocking {
        val p = repo.create("List", PlaylistType.STANDARD)
        repo.addTrack(p.id, song("a", " First "))
        repo.addTrack(p.id, song("b", "Other"))
        repo.addTrack(p.id, song("c", "first"))
        assertEquals(2, repo.playbackSelection(p.id, 2).startIndex)
        repo.setDistinct(p.id, true)
        assertEquals(listOf("a", "b"), repo.playbackSelection(p.id, 2).tracks.map { it.id })
        assertEquals(0, repo.playbackSelection(p.id, 2).startIndex)
        assertEquals(1, repo.playbackSelection(p.id, 1).startIndex)
        assertEquals(0, repo.playbackSelection(p.id, 200).startIndex)
        val union = repo.create("Union", PlaylistType.UNION)
        repo.replaceUnionSources(union.id, listOf(SourceType.CUSTOM to p.id))
        repo.setDistinct(union.id, true)
        assertEquals(listOf("a", "b"), repo.playbackSelection(union.id, 2).tracks.map { it.id })
        assertEquals(0, repo.playbackSelection(union.id, 2).startIndex)
    }

    @Test fun parentUpsertAndRenameNeverCascadeDeleteChildren() = runBlocking {
        val p = repo.create("Original", PlaylistType.STANDARD)
        repo.addTrack(p.id, song("a"))
        db.customPlaylistDao().upsert(db.customPlaylistDao().get(p.id)!!.copy(name = "Updated"))
        repo.rename(p.id, "\t\n")
        assertEquals("Updated", db.customPlaylistDao().get(p.id)?.name)
        assertEquals(1, db.customPlaylistDao().tracks(p.id).size)
    }

    @Test fun unionSourceEditsUseMaximumPositionAndReindexWithoutChangingIds() = runBlocking {
        val union = repo.create("Union", PlaylistType.UNION)
        db.customPlaylistDao().insertSources(listOf(UnionPlaylistSourceEntity("source", union.id, SourceType.PLEX, "one", 7, union.createdAt)))
        catalog.values[SourceType.PLEX to "one"] = listOf(song("one"))
        catalog.values[SourceType.PLEX to "two"] = listOf(song("two"))
        repo.addUnionSource(union.id, SourceType.PLEX, "two")
        val rows = db.customPlaylistDao().sources(union.id)
        assertEquals(listOf(7, 8), rows.map { it.position })
        repo.reorderUnionSources(union.id, listOf("missing", rows[1].id, rows[1].id))
        assertEquals(listOf("two", "one"), repo.observeTracks(union.id).first().map { it.id })
        assertEquals(listOf(rows[1].id, "source"), db.customPlaylistDao().sources(union.id).map { it.id })
        repo.removeUnionSource(union.id, rows[1].id)
        assertEquals(0, db.customPlaylistDao().sources(union.id).single().position)
        assertEquals(listOf("one"), repo.observeTracks(union.id).first().map { it.id })
        assertEquals(1, db.customPlaylistDao().get(union.id)?.trackCount)
    }

    @Test fun failedChildReplacementRollsBackDeletion() = runBlocking {
        val p = repo.create("List", PlaylistType.STANDARD)
        repo.addTrack(p.id, song("original"))
        val original = db.customPlaylistDao().tracks(p.id).single()
        try {
            db.customPlaylistDao().replaceTracks(p.id, listOf(original, original))
            fail("Duplicate primary key must abort the whole transaction")
        } catch (_: android.database.sqlite.SQLiteConstraintException) { }
        assertEquals(listOf(original), db.customPlaylistDao().tracks(p.id))
        assertEquals(1, db.customPlaylistDao().get(p.id)?.trackCount)
    }

    @Test fun slowProviderFetchBlocksNoOtherMutationAndCancelledSourceEditIsKept() = runBlocking {
        val union = repo.create("Union", PlaylistType.UNION)
        val other = repo.create("Other", PlaylistType.STANDARD)
        catalog.gate("slow")
        val edit = launch(Dispatchers.IO) { repo.addUnionSource(union.id, SourceType.PLEX, "slow") }
        catalog.entered.getValue("slow").await()
        // The provider fetch is still pending: edits to this and other playlists must not queue behind it.
        withTimeout(5_000) {
            repo.addTrack(other.id, song("x"))
            repo.rename(union.id, "Renamed")
            assertEquals(listOf("x"), repo.playbackSelection(other.id).tracks.map { it.id })
        }
        assertEquals(listOf("slow"), db.customPlaylistDao().sources(union.id).map { it.sourcePlaylistId })
        edit.cancelAndJoin()
        assertEquals(listOf("slow"), db.customPlaylistDao().sources(union.id).map { it.sourcePlaylistId })
        assertEquals("Renamed", db.customPlaylistDao().get(union.id)?.name)
    }

    @Test fun materializationStartedBeforeASourceEditNeverOverwritesTheNewerResult() = runBlocking {
        val union = repo.create("Union", PlaylistType.UNION)
        catalog.values[SourceType.PLEX to "old"] = listOf(song("old"))
        catalog.values[SourceType.PLEX to "new"] = listOf(song("new"))
        repo.replaceUnionSources(union.id, listOf(SourceType.PLEX to "old"))
        catalog.gate("old")
        val stale = async(Dispatchers.IO) { repo.materializeUnion(union.id, true) }
        catalog.entered.getValue("old").await()
        repo.replaceUnionSources(union.id, listOf(SourceType.PLEX to "new"))
        assertEquals(listOf("new"), repo.observeTracks(union.id).first().map { it.id })
        catalog.gates.getValue("old").complete(Unit)
        assertEquals(listOf("new"), stale.await().map { it.id })
        assertEquals(listOf("new"), repo.observeTracks(union.id).first().map { it.id })
    }

    @Test fun playingAUnionDoesNotBumpUpdatedAtButSourceEditsDo() = runBlocking {
        val local = repo.create("Local", PlaylistType.STANDARD)
        repo.addTrack(local.id, song("a"))
        val union = repo.create("Union", PlaylistType.UNION)
        repo.replaceUnionSources(union.id, listOf(SourceType.CUSTOM to local.id))
        val old = "2020-01-01T00:00:00Z"
        db.customPlaylistDao().upsert(db.customPlaylistDao().get(union.id)!!.copy(updatedAt = old, trackCount = 0))
        repo.playbackSelection(union.id)
        repo.materializeUnion(union.id, true)
        assertEquals(old, db.customPlaylistDao().get(union.id)?.updatedAt)
        assertEquals(1, db.customPlaylistDao().get(union.id)?.trackCount)
        repo.addUnionSource(union.id, SourceType.PLEX, "remote")
        assertNotEquals(old, db.customPlaylistDao().get(union.id)?.updatedAt)
    }

    private suspend fun pairedPlaylist(vararg ids: String): CustomPlaylist {
        val p = repo.create("Pairs", PlaylistType.STANDARD)
        ids.forEach { repo.addTrack(p.id, song(it)) }
        return p
    }
    private fun key(id: String) = song(id).songKey()
    private fun link(first: String, second: String) = SongLink(key(first), key(second))

    @Test fun linksSurviveReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "links-reopen-test.db"
        context.deleteDatabase(name)
        val disk = AppDatabase.create(context, name)
        val r = RoomPlaylistRepository(disk, catalog)
        val p = r.create("Saved", PlaylistType.STANDARD)
        r.addTrack(p.id, song("a")); r.addTrack(p.id, song("b"))
        assertTrue(r.linkSongs(p.id, key("a"), key("b")))
        disk.close()
        val reopened = AppDatabase.create(context, name)
        try {
            assertEquals(listOf(link("a", "b")), RoomPlaylistRepository(reopened, catalog).observeLinks(p.id).first())
        } finally { reopened.close(); context.deleteDatabase(name) }
    }

    @Test fun removingLastCopyDeletesLinks() = runBlocking {
        val p = pairedPlaylist("a", "b")
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        repo.removeTrackAt(p.id, 0)
        assertTrue(repo.observeLinks(p.id).first().isEmpty())
    }

    @Test fun removingOneOfTwoCopiesKeepsLinks() = runBlocking {
        val p = pairedPlaylist("a", "a", "b")
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        repo.removeTrackAt(p.id, 0)
        assertEquals(listOf(link("a", "b")), repo.observeLinks(p.id).first())
    }

    @Test fun removingMiddleOfChainDoesNotJoinNeighbours() = runBlocking {
        val p = pairedPlaylist("a", "b", "c")
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        assertTrue(repo.linkSongs(p.id, key("b"), key("c")))
        repo.removeTrackAt(p.id, 1)
        assertTrue(repo.observeLinks(p.id).first().isEmpty())
    }

    @Test fun deletingPlaylistDeletesLinks() = runBlocking {
        val p = pairedPlaylist("a", "b")
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        repo.delete(p.id)
        assertTrue(db.customPlaylistDao().allLinks().isEmpty())
    }

    @Test fun unionLinkReturnsWhenSongReturns() = runBlocking {
        val p = repo.create("Union", PlaylistType.UNION)
        catalog.values[SourceType.PLEX to "source"] = listOf(song("a"), song("b"))
        repo.replaceUnionSources(p.id, listOf(SourceType.PLEX to "source"))
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        catalog.values[SourceType.PLEX to "source"] = listOf(song("a"))
        repo.materializeUnion(p.id, true)
        assertEquals(listOf(link("a", "b")), repo.observeLinks(p.id).first())
        assertTrue(repo.playbackSelection(p.id).links.isEmpty())
        catalog.values[SourceType.PLEX to "source"] = listOf(song("a"), song("b"))
        repo.materializeUnion(p.id, true)
        assertEquals(setOf(0), repo.playbackSelection(p.id).links)
    }

    @Test fun linkSongsRejectsVisibleLoopAndAcceptsHiddenOne() = runBlocking {
        val p = repo.create("Union", PlaylistType.UNION)
        catalog.values[SourceType.PLEX to "source"] = listOf(song("a"), song("b"), song("c"))
        repo.replaceUnionSources(p.id, listOf(SourceType.PLEX to "source"))
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        assertTrue(repo.linkSongs(p.id, key("b"), key("c")))
        assertFalse(repo.linkSongs(p.id, key("c"), key("a")))
        assertEquals(listOf(link("a", "b"), link("b", "c")), repo.observeLinks(p.id).first())
        catalog.values[SourceType.PLEX to "source"] = listOf(song("a"), song("c"))
        repo.materializeUnion(p.id, true)
        assertTrue(repo.linkSongs(p.id, key("c"), key("a")))
        assertEquals(listOf(link("a", "b"), link("c", "a")), repo.observeLinks(p.id).first())
    }

    @Test fun staleUnionPairCannotEvictHiddenLink() = runBlocking {
        val p = repo.create("Union", PlaylistType.UNION)
        catalog.values[SourceType.PLEX to "source"] = listOf(song("a"), song("b"))
        repo.replaceUnionSources(p.id, listOf(SourceType.PLEX to "source"))
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        catalog.values[SourceType.PLEX to "source"] = listOf(song("a"))
        repo.materializeUnion(p.id, true)
        val old = "2020-01-01T00:00:00Z"
        db.customPlaylistDao().upsert(db.customPlaylistDao().get(p.id)!!.copy(updatedAt = old))
        assertFalse(repo.linkSongs(p.id, key("a"), key("c")))
        assertEquals(listOf(link("a", "b")), repo.observeLinks(p.id).first())
        assertEquals(old, db.customPlaylistDao().get(p.id)?.updatedAt)
    }

    @Test fun unlinkPreservesUnrelatedLinksAndMissingSongDoesNotTouchPlaylist() = runBlocking {
        val p = pairedPlaylist("a", "b", "c", "d")
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        assertTrue(repo.linkSongs(p.id, key("c"), key("d")))
        repo.unlinkSong(p.id, key("a"))
        assertEquals(listOf(link("c", "d")), repo.observeLinks(p.id).first())
        val old = "2020-01-01T00:00:00Z"
        db.customPlaylistDao().upsert(db.customPlaylistDao().get(p.id)!!.copy(updatedAt = old))
        repo.unlinkSong(p.id, key("a"))
        assertEquals(old, db.customPlaylistDao().get(p.id)?.updatedAt)
        assertEquals(listOf(link("c", "d")), repo.observeLinks(p.id).first())
    }

    @Test fun spotifyKeysAreNormalizedForLinksAndRemoval() = runBlocking {
        val p = repo.create("Spotify", PlaylistType.STANDARD)
        repo.addTrack(p.id, song("spotify:track:abc", source = SourceType.SPOTIFY))
        repo.addTrack(p.id, song("abc", source = SourceType.SPOTIFY))
        repo.addTrack(p.id, song("xyz", source = SourceType.SPOTIFY))
        assertTrue(repo.linkSongs(p.id, SongKey(SourceType.SPOTIFY, "spotify:track:abc"), SongKey(SourceType.SPOTIFY, "xyz")))
        assertEquals(listOf(SongLink(SongKey(SourceType.SPOTIFY, "abc"), SongKey(SourceType.SPOTIFY, "xyz"))), repo.observeLinks(p.id).first())
        repo.removeTrackAt(p.id, 0)
        assertEquals(1, repo.observeLinks(p.id).first().size)
        repo.unlinkSong(p.id, SongKey(SourceType.SPOTIFY, "spotify:track:abc"))
        assertTrue(repo.observeLinks(p.id).first().isEmpty())
    }

    @Test fun samePairInTwoPlaylistsIsIndependent() = runBlocking {
        val p = pairedPlaylist("a", "b")
        val q = pairedPlaylist("a", "b")
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        assertTrue(repo.linkSongs(q.id, key("a"), key("b")))
        repo.unlinkSong(p.id, key("a"))
        assertTrue(repo.observeLinks(p.id).first().isEmpty())
        assertEquals(listOf(link("a", "b")), repo.observeLinks(q.id).first())
    }

    @Test fun linkingUpdatesUpdatedAt() = runBlocking {
        val p = pairedPlaylist("a", "b")
        val old = "2020-01-01T00:00:00Z"
        db.customPlaylistDao().upsert(db.customPlaylistDao().get(p.id)!!.copy(updatedAt = old))
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        assertNotEquals(old, db.customPlaylistDao().get(p.id)?.updatedAt)
        db.customPlaylistDao().upsert(db.customPlaylistDao().get(p.id)!!.copy(updatedAt = old))
        repo.unlinkSong(p.id, key("a"))
        assertNotEquals(old, db.customPlaylistDao().get(p.id)?.updatedAt)
    }

    @Test fun runningLinksCollectorSeesAHiddenLinkReplacedByOneWithTheSameFollower() = runBlocking {
        val p = repo.create("Union", PlaylistType.UNION)
        catalog.values[SourceType.PLEX to "source"] = listOf(song("a"), song("b"), song("c"))
        repo.replaceUnionSources(p.id, listOf(SourceType.PLEX to "source"))
        assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
        val seen = kotlinx.coroutines.channels.Channel<List<SongLink>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = launch(Dispatchers.IO) { repo.observeLinks(p.id).collect { seen.send(it) } }
        suspend fun awaitLinks(expected: List<SongLink>) = withTimeout(10_000) { while (seen.receive() != expected) Unit }
        awaitLinks(listOf(link("a", "b")))
        catalog.values[SourceType.PLEX to "source"] = listOf(song("b"), song("c"))
        repo.materializeUnion(p.id, true)
        assertTrue("a is hidden, so b is free for c", repo.linkSongs(p.id, key("c"), key("b")))
        awaitLinks(listOf(link("c", "b")))
        collector.cancelAndJoin()
    }

    @Test fun unlinkingAnEndOfAChainKeepsTheRest() = runBlocking {
        for ((song, left) in listOf("a" to link("b", "c"), "c" to link("a", "b"))) {
            val p = pairedPlaylist("a", "b", "c")
            assertTrue(repo.linkSongs(p.id, key("a"), key("b")))
            assertTrue(repo.linkSongs(p.id, key("b"), key("c")))
            repo.unlinkSong(p.id, key(song))
            assertEquals(song, listOf(left), repo.observeLinks(p.id).first())
        }
    }

    @Test fun removeEntryFollowsTheChosenCopyThroughASync() = runBlocking {
        val p = repo.create("Copies", PlaylistType.STANDARD)
        fun row(id: String, track: String, position: Int, second: Int) = PlaylistTrackEntity(id, p.id, SourceType.PLEX, track, position,
            "2026-01-01T00:00:0$second.123Z", track, "Artist")
        val dao = db.customPlaylistDao()
        dao.replaceTracks(p.id, listOf(row("1", "a", 0, 1), row("2", "b", 1, 2), row("3", "a", 2, 3)))
        val chosen = repo.observeRows(p.id).first()[2].entry!!
        // A sync writes new row ids, drops the milliseconds and brings another order.
        fun synced(id: String, track: String, second: Int) = row(id, track, 0, second).copy(addedAt = "2026-01-01T00:00:0${second}Z")
        dao.replaceTracks(p.id, listOf(synced("x", "a", 3), synced("y", "b", 2), synced("z", "a", 1)))
        assertTrue(repo.observeHasEntry(p.id, chosen).first())
        assertTrue(repo.removeEntry(p.id, chosen))
        assertEquals(listOf("y", "z"), dao.tracks(p.id).map { it.id })
        assertFalse(repo.observeHasEntry(p.id, chosen).first())
        assertFalse("the other copy stays", repo.removeEntry(p.id, chosen))
        assertEquals(listOf("y", "z"), dao.tracks(p.id).map { it.id })
        assertEquals(2, dao.get(p.id)?.trackCount)
    }

    /** Songs added together share the second, and only their row ids tell equal ones apart. */
    @Test fun removeEntryNeverGuessesBetweenCopiesOfTheSameSecond() = runBlocking {
        val p = repo.create("Copies", PlaylistType.STANDARD)
        val dao = db.customPlaylistDao()
        dao.replaceTracks(p.id, listOf("a", "a", "b").mapIndexed { i, id ->
            PlaylistTrackEntity("$i", p.id, SourceType.PLEX, id, i, "2026-01-01T00:00:01Z", id, "Artist")
        })
        val rows = repo.observeRows(p.id).first()
        dao.replaceTracks(p.id, dao.tracks(p.id).reversed().mapIndexed { i, row -> row.copy(position = i) })
        assertTrue("moved, but still the same row", repo.removeEntry(p.id, rows[1].entry!!))
        assertEquals(listOf("2", "0"), dao.tracks(p.id).map { it.id })
        assertFalse("removed only once", repo.removeEntry(p.id, rows[1].entry!!))
        dao.replaceTracks(p.id, listOf("a", "a", "b").mapIndexed { i, id ->
            PlaylistTrackEntity("$i", p.id, SourceType.PLEX, id, i, "2026-01-01T00:00:01Z", id, "Artist")
        })
        val chosen = repo.observeRows(p.id).first()
        val files = com.anyplayer.android.data.transfer.LegacyConfigFiles(com.anyplayer.android.data.transfer.PlaylistImporter(db), NoConnections)
        val synced = files.exportPlaylistsJson().jsonArray.single().jsonObject
        val tracks = synced.getValue("tracks").jsonArray.map { it.jsonObject }
        suspend fun restore(order: List<JsonObject>) {
            val reordered = order.mapIndexed { position, track -> JsonObject(track + ("position" to JsonPrimitive(position))) }
            val entry = JsonObject(synced + ("tracks" to JsonArray(reordered)))
            files.importJson(buildJsonObject {
                put("export_version", 1); put("custom_playlists", JsonArray(listOf(entry)))
                put("provider_configs", JsonObject(emptyMap()))
            },
                com.anyplayer.android.data.transfer.MergePolicy.REPLACE_ALL, false)
        }
        val uppercase = JsonObject(tracks[1] + ("track_source" to JsonPrimitive("PLEX")) + ("title" to JsonPrimitive("Other copy")))
        restore(listOf(tracks[0], uppercase, tracks[2]))
        val fromMixedImport = repo.observeRows(p.id).first()
        restore(listOf(uppercase, tracks[0], tracks[2]))
        assertEquals(3, dao.tracks(p.id).size)
        assertFalse(repo.observeHasEntry(p.id, chosen[0].entry!!).first())
        assertFalse("nobody can tell which copy it is", repo.removeEntry(p.id, fromMixedImport[0].entry!!))
        assertFalse("a second click is also refused", repo.removeEntry(p.id, fromMixedImport[0].entry!!))
        assertFalse("neither stale duplicate can remove the other", repo.removeEntry(p.id, fromMixedImport[1].entry!!))
        assertTrue("the only copy is still clear", repo.removeEntry(p.id, chosen[2].entry!!))
        assertEquals(listOf("a", "a"), dao.tracks(p.id).map { it.trackId })
    }

    private object NoConnections : com.anyplayer.android.data.auth.ConnectionStore {
        override val connections = MutableStateFlow<Map<SourceType, com.anyplayer.android.data.auth.StoredConnection>>(emptyMap())
        override suspend fun awaitLoaded() = connections.value
        override suspend fun update(source: SourceType,
            transform: (com.anyplayer.android.data.auth.StoredConnection?) -> com.anyplayer.android.data.auth.StoredConnection?) = Unit
    }

    @Test fun removeEntryWorksWithoutAReadableTime() = runBlocking {
        val p = repo.create("Imported", PlaylistType.STANDARD)
        val dao = db.customPlaylistDao()
        dao.replaceTracks(p.id, listOf("1", "2").mapIndexed { i, id ->
            PlaylistTrackEntity(id, p.id, SourceType.PLEX, "a", i, "yesterday", "a", "Artist")
        })
        assertTrue(repo.removeEntry(p.id, repo.observeRows(p.id).first()[1].entry!!))
        assertEquals(listOf("1"), dao.tracks(p.id).map { it.id })
    }

    private class FakeCatalog : CatalogRepository {
        val values = java.util.concurrent.ConcurrentHashMap<Pair<SourceType, String>, List<Track>>()
        val requests = java.util.Collections.synchronizedList(mutableListOf<Triple<SourceType, String, Boolean>>())
        val gates = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val entered = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        /** Fetches of [playlistId] signal [entered] and then suspend until the gate is completed. */
        fun gate(playlistId: String) {
            gates[playlistId] = CompletableDeferred()
            entered[playlistId] = CompletableDeferred()
        }
        override val playlists = flowOf(emptyList<Playlist>())
        override suspend fun refreshPlaylists() = emptyList<ProviderRefreshFailure>()
        override suspend fun tracks(source: SourceType, playlistId: String, forceRefresh: Boolean): List<Track> {
            requests.add(Triple(source, playlistId, forceRefresh))
            if (playlistId == "fail") error("source unavailable")
            entered[playlistId]?.complete(Unit)
            gates[playlistId]?.await()
            if (source == SourceType.SPOTIFY) delay(20)
            return values[source to playlistId].orEmpty()
        }
        override suspend fun cachedTracks(source: SourceType, playlistId: String) = values[source to playlistId].orEmpty()
        override suspend fun refreshAll(onProgress: (String) -> Unit) = emptyList<ProviderRefreshFailure>()
        override suspend fun search(query: String, source: SourceType, type: SearchType) = SearchResult()
        override suspend fun clearCache() { values.clear() }
        override suspend fun isDistinct(source: SourceType, playlistId: String) = false
        override suspend fun setDistinct(source: SourceType, playlistId: String, distinct: Boolean) = Unit
    }
}
