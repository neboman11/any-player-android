package com.anyplayer.android.data.transfer

import com.anyplayer.android.core.model.*
import org.junit.Assert.*
import org.junit.Test

class PlaylistImporterTest {
    private fun playlist(name: String = "local") = CustomPlaylist("p", name, createdAt = "2023-11-14T22:13:20Z", updatedAt = "2023-11-14T22:13:20Z", trackCount = 1, playlistType = PlaylistType.STANDARD)
    private fun track(parent: String = "p") = PlaylistTrack("row", parent, SourceType.PLEX, "song", 0, "2023-11-14T22:13:20Z", "Song", "Artist")

    @Test fun keepLocalRemapsChildrenAndCustomReferencesDeterministically() {
        val incoming = AnyPlayerStateData(listOf(playlist("incoming")), listOf(track()), listOf(UnionPlaylistSource("link", "p", SourceType.CUSTOM, "p", 0, "now")))
        val first = planPlaylistImport(incoming, listOf(playlist()), listOf(track()), emptyList(), MergePolicy.MERGE_KEEP_LOCAL, "import")
        val second = planPlaylistImport(incoming, listOf(playlist()), listOf(track()), emptyList(), MergePolicy.MERGE_KEEP_LOCAL, "import")
        assertEquals(first, second)
        assertTrue(first.data.customPlaylists.single().id.startsWith("p_import_"))
        assertNotEquals("row", first.data.playlistTracks.single().id)
        assertEquals(first.data.customPlaylists.single().id, first.data.playlistTracks.single().playlistId)
        assertEquals(first.data.customPlaylists.single().id, first.data.unionPlaylistSources.single().sourcePlaylistId)
        assertEquals(1, first.summary.tracksAdded)
    }

    @Test fun keepLocalAllocatesACopyOutsideTheFile() {
        val local = listOf(playlist())
        val original = playlist("incoming")
        fun plan(incoming: AnyPlayerStateData, library: List<CustomPlaylist>) =
            planPlaylistImport(incoming, library, emptyList(), emptyList(), MergePolicy.MERGE_KEEP_LOCAL, "import").data
        val legacyId = plan(AnyPlayerStateData(listOf(original)), local).customPlaylists.single().id
        val fromFile = original.copy(id = legacyId, name = "from file")
        val link = PlaylistSongLink("p", SourceType.PLEX, "song", SourceType.PLEX, "next")
        val incoming = AnyPlayerStateData(listOf(original, fromFile), listOf(track()), playlistLinks = listOf(link))
        val result = plan(incoming, local)
        val newId = result.customPlaylists.first().id
        assertFalse(newId in setOf("p", legacyId))
        assertEquals(fromFile, result.customPlaylists.last())
        assertEquals(newId, result.playlistTracks.single().playlistId)
        assertEquals(link.copy(playlistId = newId), result.playlistLinks.single())
    }

    @Test fun keepLocalImportOfTheSameFileReusesItsFixedCopy() {
        val incoming = AnyPlayerStateData(listOf(playlist("incoming")), listOf(track()))
        val first = planPlaylistImport(incoming, listOf(playlist()), listOf(track()), emptyList(), MergePolicy.MERGE_KEEP_LOCAL, "import").data
        val library = listOf(playlist()) + first.customPlaylists
        val again = planPlaylistImport(incoming, library, listOf(track()) + first.playlistTracks, emptyList(), MergePolicy.MERGE_KEEP_LOCAL, "import").data
        assertEquals("p_import_" + java.util.UUID.nameUUIDFromBytes("p".toByteArray()), first.customPlaylists.single().id)
        assertEquals(first, again)
    }

    @Test fun receivedAddressesDoNotReplaceTheOnesThatWorkHere() {
        val url = "http://plex/parts/1.mp3"; val image = "http://plex/library/metadata/1/thumb/2"
        val token = "?X-Plex-Token=t"
        val here = track().copy(url = url + token, imageUrl = image + token)
        val received = track().copy(url = url, imageUrl = image)
        for (policy in listOf(MergePolicy.REPLACE_ALL, MergePolicy.MERGE_PREFER_IMPORT)) {
            fun imported(row: PlaylistTrack, picture: String?) = planPlaylistImport(AnyPlayerStateData(listOf(playlist().copy(imageUrl = picture)), listOf(row)),
                listOf(playlist().copy(imageUrl = image + token)), listOf(here), emptyList(), policy, "import", servers = listOf("http://plex")).data
            val same = imported(received, image)
            assertEquals(here, same.playlistTracks.single())
            assertEquals(image + token, same.customPlaylists.single().imageUrl)
            val changed = imported(received.copy(imageUrl = "$image/new"), null)
            assertEquals("$image/new", changed.playlistTracks.single().imageUrl)
            for (unusable in listOf(null, "http://192.168.1.5:32400/library/metadata/1/thumb/2"))
                assertEquals("$unusable", here, imported(received.copy(imageUrl = unusable), unusable).playlistTracks.single())
            assertEquals("a missing picture replaces none", image + token, changed.customPlaylists.single().imageUrl)
        }
    }

    @Test fun everyCopyOfASongKeepsItsOwnAddresses() {
        fun row(id: String, second: Int, picture: String?) = track().copy(id = id, addedAt = "2023-11-14T22:13:2${second}Z", position = second, imageUrl = picture)
        val here = listOf(row("1", 1, "http://plex/1?X-Plex-Token=t"), row("2", 2, "http://plex/2?X-Plex-Token=t"), row("3", 3, null)).map { it.copy(url = "http://plex/s?X-Plex-Token=t") }
        fun pictures(vararg received: PlaylistTrack) = planPlaylistImport(AnyPlayerStateData(listOf(playlist()), received.mapIndexed { i, row -> row.copy(id = "new$i", position = i) }),
            listOf(playlist()), here, emptyList(), MergePolicy.REPLACE_ALL, "cfg", servers = listOf("http://plex")).data.playlistTracks
            .onEach { assertEquals("http://plex/s?X-Plex-Token=t", it.url) }.map { it.imageUrl?.substringBefore('?')?.last() }
        assertEquals(listOf('1', '2', null), pictures(row("", 1, null), row("", 2, null), row("", 3, null)))
        assertEquals("in another order", listOf('2', null, '1'), pictures(row("", 2, null), row("", 3, null), row("", 1, null)))
        assertEquals("one was removed", listOf('2', null), pictures(row("", 2, null), row("", 3, null)))
        assertEquals("a new copy takes none from another", listOf('1', '2', null, null), pictures(row("", 1, null), row("", 2, null), row("", 3, null), row("", 5, null)))
    }

    /** The copy "Keep Local" makes of a playlist is the user's as soon as it was edited. */
    @Test fun keepLocalNeverOverwritesAnEditedCopy() {
        val link = PlaylistSongLink("p", SourceType.PLEX, "song", SourceType.PLEX, "next")
        val union = playlist("union").copy(id = "u", playlistType = PlaylistType.UNION)
        for (bringsACopy in listOf(false, true)) {
            val brought = if (bringsACopy) listOf(playlist("from file").copy(id = "p_import_" + java.util.UUID.nameUUIDFromBytes("p".toByteArray()))) else emptyList()
            val file = AnyPlayerStateData(listOf(playlist("incoming"), union) + brought, listOf(track(), track().copy(id = "row2", trackId = "next", position = 1)),
                listOf(UnionPlaylistSource("s", "u", SourceType.CUSTOM, "p", 0, "now")), playlistLinks = listOf(link))
            var library = AnyPlayerStateData(listOf(playlist(), union.copy(name = "local union")))
            fun import(): String {
                val plan = planPlaylistImport(file, library.customPlaylists, library.playlistTracks, library.unionPlaylistSources, MergePolicy.MERGE_KEEP_LOCAL,
                    "import", existingLinks = library.playlistLinks).data
                val ids = plan.customPlaylists.map { it.id }.toSet()
                library = AnyPlayerStateData(library.customPlaylists.filter { it.id !in ids } + plan.customPlaylists,
                    library.playlistTracks.filter { it.playlistId !in ids } + plan.playlistTracks,
                    library.unionPlaylistSources.filter { it.unionPlaylistId !in ids } + plan.unionPlaylistSources,
                    playlistLinks = library.playlistLinks.filter { it.playlistId !in ids } + plan.playlistLinks)
                return plan.customPlaylists.first().id
            }
            fun edit(id: String, change: (CustomPlaylist) -> CustomPlaylist) { library = library.copy(customPlaylists = library.customPlaylists.map { if (it.id == id) change(it) else it }) }
            val first = import()
            assertEquals(bringsACopy, first.endsWith("_1"))
            val before = library
            assertEquals("unchanged, so it is used again", first, import())
            assertEquals(before, library)
            edit(first) { it.copy(updatedAt = "2023-11-14T22:13:20.900Z") }
            assertEquals("a timestamp is not a content edit", first, import())
            edit(first) { it.copy(updatedAt = "2024-01-01T00:00:00Z") }
            assertEquals("even in another second", first, import())
            val edits = listOf<(String) -> Unit>(
                { id -> edit(id) { it.copy(name = "renamed") } },
                { id -> library = library.copy(playlistTracks = library.playlistTracks.filterNot { it.playlistId == id && it.trackId == "next" }) },
                { id -> library = library.copy(playlistLinks = library.playlistLinks.filterNot { it.playlistId == id }) },
            )
            for (change in edits) {
                val id = import()
                change(id)
                val edited = library.copy(customPlaylists = library.customPlaylists.filter { it.id == id }, playlistTracks = library.playlistTracks.filter { it.playlistId == id })
                val next = import()
                assertNotEquals(id, next)
                assertEquals("the edited copy stays", edited.customPlaylists, library.customPlaylists.filter { it.id == id })
                assertEquals(edited.playlistTracks, library.playlistTracks.filter { it.playlistId == id })
                assertEquals("and the new one is used again", next, import())
            }
        }
    }

    @Test fun changedCustomSourceInTheSameSecondProtectsAUnionCopy() {
        val union = playlist("incoming").copy(id = "u", playlistType = PlaylistType.UNION)
        val source = UnionPlaylistSource("s", "u", SourceType.CUSTOM, "p", 0, "now")
        val file = AnyPlayerStateData(listOf(union, playlist("incoming child")), unionPlaylistSources = listOf(source))
        val library = listOf(union.copy(name = "local"), playlist(), playlist().copy(id = "other"))
        fun imported(playlists: List<CustomPlaylist>, sources: List<UnionPlaylistSource>) =
            planPlaylistImport(file, playlists, emptyList(), sources, MergePolicy.MERGE_KEEP_LOCAL, "import").data
        val first = imported(library, emptyList())
        val copy = first.customPlaylists.first()
        val copiedSource = first.unionPlaylistSources.single()
        assertNotEquals("p", copiedSource.sourcePlaylistId)
        assertEquals(copy.id, imported(library + first.customPlaylists, listOf(copiedSource)).customPlaylists.first().id)
        for (edited in listOf(copiedSource.copy(sourcePlaylistId = "other"), copiedSource.copy(sourcePlaylistId = "p"))) {
            val next = imported(library + first.customPlaylists, listOf(edited))
            assertNotEquals(copy.id, next.customPlaylists.first().id)
            assertEquals(copiedSource.sourcePlaylistId, next.unionPlaylistSources.single().sourcePlaylistId)
        }
    }

    @Test fun renamedCopyKeepsItsPairs() {
        val link = PlaylistSongLink("p", SourceType.PLEX, "song", SourceType.PLEX, "next")
        val incoming = AnyPlayerStateData(
            listOf(playlist("incoming").copy(trackCount = 2)),
            listOf(track(), track().copy(id = "row2", trackId = "next", position = 1)),
            playlistLinks = listOf(link),
        )
        val plan = planPlaylistImport(incoming, listOf(playlist()), listOf(track()), emptyList(), MergePolicy.MERGE_KEEP_LOCAL, "import")
        val newId = plan.data.customPlaylists.single().id
        assertNotEquals("p", newId)
        assertEquals(listOf(link.copy(playlistId = newId)), plan.data.playlistLinks)
    }

    @Test fun pairCannotReferenceAPlaylistOutsideTheFile() {
        val incoming = AnyPlayerStateData(playlistLinks = listOf(PlaylistSongLink("p", SourceType.PLEX, "a", SourceType.PLEX, "b")))
        assertThrows(IllegalArgumentException::class.java) {
            planPlaylistImport(incoming, listOf(playlist()), emptyList(), emptyList(), MergePolicy.MERGE_PREFER_IMPORT, "import")
        }
        val local = listOf(playlist())
        val renamed = AnyPlayerStateData(customPlaylists = listOf(playlist("renamed")))
        val newId = planPlaylistImport(renamed, local, emptyList(), emptyList(), MergePolicy.MERGE_KEEP_LOCAL, "import")
            .data.customPlaylists.single().id
        val misdirected = renamed.copy(playlistLinks = listOf(incoming.playlistLinks.single().copy(playlistId = newId)))
        assertThrows(IllegalArgumentException::class.java) {
            planPlaylistImport(misdirected, local, emptyList(), emptyList(), MergePolicy.MERGE_KEEP_LOCAL, "import")
        }
    }

    @Test fun preferImportKeepsIdentityAndCountsUpdates() {
        val plan = planPlaylistImport(AnyPlayerStateData(listOf(playlist("incoming")), listOf(track())), listOf(playlist()), listOf(track()), emptyList(), MergePolicy.MERGE_PREFER_IMPORT, "import")
        assertEquals("p", plan.data.customPlaylists.single().id)
        assertEquals("incoming", plan.data.customPlaylists.single().name)
        assertEquals(1, plan.summary.playlistsUpdated)
        assertEquals(1, plan.summary.tracksUpdated)
    }

    @Test fun replaceAllAllowsEmptyUnion() {
        val plan = planPlaylistImport(AnyPlayerStateData(listOf(playlist().copy(playlistType = PlaylistType.UNION))), listOf(playlist()), emptyList(), emptyList(), MergePolicy.REPLACE_ALL, "import")
        assertEquals(PlaylistType.UNION, plan.data.customPlaylists.single().playlistType)
        assertTrue(plan.data.unionPlaylistSources.isEmpty())
    }

    @Test fun collidingAndGappedPositionsAreRenumberedInStableOrderInsteadOfAborting() {
        val tracks = listOf(track().copy(id = "a", position = 5), track().copy(id = "b", position = 2), track().copy(id = "c", position = 5))
        val sources = listOf(UnionPlaylistSource("s1", "p", SourceType.PLEX, "x", 3, "now"), UnionPlaylistSource("s2", "p", SourceType.PLEX, "y", 3, "now"),
            UnionPlaylistSource("s3", "p", SourceType.PLEX, "z", 0, "now"))
        val plan = planPlaylistImport(AnyPlayerStateData(listOf(playlist()), tracks, sources), emptyList(), emptyList(), emptyList(), MergePolicy.REPLACE_ALL, "import")
        assertEquals(listOf("b" to 0, "a" to 1, "c" to 2), plan.data.playlistTracks.map { it.id to it.position })
        assertEquals(listOf("s3" to 0, "s1" to 1, "s2" to 2), plan.data.unionPlaylistSources.map { it.id to it.position })
        assertEquals(3, plan.summary.tracksAdded)
    }
}
