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
        assertEquals("importing the file again replaces that copy", result, plan(incoming, local + result.customPlaylists))
        assertEquals("also after the user renamed it", newId,
            plan(incoming, local + result.customPlaylists.map { it.copy(name = "renamed") }).customPlaylists.first().id)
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
                listOf(playlist().copy(imageUrl = image + token)), listOf(here), emptyList(), policy, "import").data
            val same = imported(received, image)
            assertEquals(here, same.playlistTracks.single())
            assertEquals(image + token, same.customPlaylists.single().imageUrl)
            val changed = imported(received.copy(imageUrl = "$image/new"), null)
            assertEquals("$image/new", changed.playlistTracks.single().imageUrl)
            assertNull("a removed picture", changed.customPlaylists.single().imageUrl)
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
