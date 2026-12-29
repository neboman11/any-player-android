package com.anyplayer.android.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.playlists.PlaybackSelection
import com.anyplayer.android.ui.components.*
import com.anyplayer.android.ui.playlists.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistViewModelsTest {
    private val dispatcher = StandardTestDispatcher()
    private val viewModels = mutableListOf<ViewModel>()
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { viewModels.forEach { it.viewModelScope.cancel() }; Dispatchers.resetMain() }

    @Test fun providerDuplicateGroupsKeepOriginalIndicesAndDistinctPlaySelectsFirstOccurrence() = runTest(dispatcher) {
        val first = track("first", "Song", "Artist")
        val tracks = listOf(first, track("other"), first.copy(id = "duplicate", title = " song ", artist = "artist"))
        val catalog = UiCatalog().apply { this.tracks = tracks; distinct = true }
        val engine = RecordingEngine()
        val vm = ProviderPlaylistViewModel(
            SavedStateHandle(mapOf("source" to SourceType.PLEX.name, "id" to "provider")),
            catalog, UiPlaylists(), engine, dispatcher,
        ).also { viewModels += it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        val group = vm.state.value.duplicates.single()
        assertEquals(0, group.kept.originalIndex)
        assertEquals(listOf(2), group.duplicates.map { it.originalIndex })
        vm.playFrom(2); runCurrent()
        assertEquals(listOf(first, tracks[1]), engine.selection?.tracks)
        assertEquals(0, engine.selection?.startIndex)
        vm.setDistinct(false); runCurrent()
        assertTrue(vm.state.value.duplicates.isEmpty())
        vm.playFrom(2); runCurrent()
        assertEquals(tracks, engine.selection?.tracks)
        assertEquals(2, engine.selection?.startIndex)
    }

    @Test fun tappingPairLeaderAtArrangedIndexZeroDoesNotStartRandomly() = runTest(dispatcher) {
        val (a, b, c) = listOf(track("a"), track("b"), track("c"))
        val playlists = object : com.anyplayer.android.data.playlists.PlaylistRepository by UiPlaylists() {
            override suspend fun playbackSelection(id: String, fromIndex: Int?): PlaybackSelection {
                // Stored order is [b, a, c]; both Play All and tapping saved row 1 map to index 0.
                assertTrue(fromIndex == null || fromIndex == 1)
                return PlaybackSelection(listOf(a, b, c), 0, links = setOf(0))
            }
        }
        val engine = RecordingEngine()
        engine.queue.value = QueueState(shuffle = true)
        assertTrue(playCustomPlaylist(playlists, engine, "p", fromIndex = 1))
        assertEquals("a", engine.queue.value.current?.track?.id)
        assertTrue(playCustomPlaylist(playlists, engine, "p"))
        assertEquals("c", engine.queue.value.current?.track?.id)
    }

    @Test fun startingSelectionPassesPairsToEngine() {
        val engine = RecordingEngine()
        val selection = PlaybackSelection(listOf(track("a"), track("b"), track("c")), 1, links = setOf(0))
        assertTrue(engine.startSelection(selection))
        assertEquals(selection, engine.selection)
    }

    @Test fun customDetailsRemoveUsingUnsortedIndexAndFilterSortPersistInSavedState() = runTest(dispatcher) {
        val playlists = UiPlaylists()
        val item = playlists.create("Standard", PlaylistType.STANDARD)
        playlists.setDistinct(item.id, true)
        playlists.tracks.value = listOf(track("z", "Zulu"), track("a", "Alpha"), track("a", "Alpha"))
        val handle = SavedStateHandle(mapOf("id" to item.id))
        val vm = CustomPlaylistViewModel(handle, UiCatalog(), playlists, RecordingEngine(), dispatcher).also { viewModels += it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        assertEquals(listOf(2), vm.state.value.duplicates.single().duplicates.map { it.originalIndex })
        vm.toggleSort(TrackSortColumn.TITLE); vm.setFilter("Alpha"); runCurrent()
        assertEquals(listOf(1, 2), vm.state.value.table.rows.map { it.originalIndex })
        assertEquals("Alpha", handle.get<String>("playlist_custom_track_filter"))
        val row = vm.state.value.table.rows.last()
        val entry = vm.entryAt(row.originalIndex, row.track.songKey())!!
        assertNull("another song took the row", vm.entryAt(0, row.track.songKey()))
        vm.remove(entry); runCurrent()
        assertEquals(listOf(2), playlists.removals)
        vm.toggleSort(TrackSortColumn.TITLE); runCurrent()
        assertFalse(vm.state.value.table.sort.ascending)
        vm.toggleSort(TrackSortColumn.TITLE); runCurrent()
        assertNull(vm.state.value.table.sort.column)
    }

    private suspend fun TestScope.pairedDetails(playlists: UiPlaylists, tracks: List<Track>): CustomPlaylistViewModel {
        val item = playlists.create("Pairs", PlaylistType.STANDARD)
        playlists.tracks.value = tracks
        val vm = CustomPlaylistViewModel(SavedStateHandle(mapOf("id" to item.id)), UiCatalog(), playlists, RecordingEngine(), dispatcher)
            .also { viewModels += it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        return vm
    }

    @Test fun pairAndUnpairCallRepository() = runTest(dispatcher) {
        val playlists = UiPlaylists()
        val (z, a, m) = listOf(track("z", "Zulu"), track("a", "Alpha"), track("m", "Mike"))
        val vm = pairedDetails(playlists, listOf(z, a, m))
        vm.toggleSort(TrackSortColumn.TITLE); vm.setFilter("Zulu"); runCurrent()
        val row = vm.state.value.table.rows.single()
        assertTrue(row.originalIndex in vm.state.value.pairs.canLink)
        val choices = vm.pairChoices(row.track.songKey()).first()
        assertEquals(listOf("Alpha", "Mike"), choices.map { it.title })
        vm.pair(row.track.songKey(), choices.last()); runCurrent()
        assertEquals(listOf(Triple("p0", z.songKey(), m.songKey())), playlists.linkCalls)
        assertEquals(mapOf(0 to listOf("then: Mike"), 2 to listOf("after: Zulu")), vm.state.value.pairs.notes)
        vm.unpair(m.songKey()); runCurrent()
        assertEquals(listOf("p0" to m.songKey()), playlists.unlinkCalls)
        assertEquals(PairsUi(canLink = setOf(0, 1, 2)), vm.state.value.pairs)
    }

    @Test fun reorderedPlaylistStillPairsTheTappedSong() = runTest(dispatcher) {
        val playlists = UiPlaylists()
        val (a, b, c) = listOf(track("a"), track("b"), track("c"))
        val vm = pairedDetails(playlists, listOf(a, b, c))
        val choice = vm.pairChoices(a.songKey()).first().single { it.song == b.songKey() }
        playlists.tracks.value = listOf(c, b, a); runCurrent()
        vm.pair(a.songKey(), choice); runCurrent()
        assertEquals(listOf(SongLink(a.songKey(), b.songKey())), playlists.links.value)
        assertEquals(mapOf(2 to listOf("then: b"), 1 to listOf("after: a")), vm.state.value.pairs.notes)
    }

    @Test fun pairingARemovedSongWritesNothingAndSaysSo() = runTest(dispatcher) {
        val playlists = UiPlaylists()
        val (a, b, c) = listOf(track("a"), track("b"), track("c"))
        val vm = pairedDetails(playlists, listOf(a, b, c))
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.messages.collect { messages += it } }
        val choice = vm.pairChoices(a.songKey()).first().single { it.song == b.songKey() }
        playlists.tracks.value = listOf(a, c); runCurrent()
        vm.pair(a.songKey(), choice); runCurrent()
        assertEquals(listOf("Could not pair these songs"), messages)
        playlists.tracks.value = listOf(b, c); runCurrent()
        vm.pair(a.songKey(), choice); runCurrent()
        assertEquals(List(2) { "Could not pair these songs" }, messages)
        assertEquals(emptyList<SongLink>(), playlists.links.value)
    }

    @Test fun unionSourcesAreNormalizedOrderedAndSavedViaRepository() = runTest(dispatcher) {
        val playlists = UiPlaylists()
        val union = playlists.create("Union", PlaylistType.UNION)
        val standard = playlists.create("Local source", PlaylistType.STANDARD)
        val catalog = UiCatalog().apply {
            this.playlists.value = listOf(Playlist("remote", "Remote source", "", 2, SourceType.PLEX))
        }
        playlists.sources.value = listOf(UnionPlaylistSource("s", union.id, SourceType.PLEX, "remote", 0, "now"))
        val vm = CustomPlaylistViewModel(SavedStateHandle(mapOf("id" to union.id)), catalog, playlists, RecordingEngine(), dispatcher)
            .also { viewModels += it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        runCurrent()
        assertEquals(listOf("Remote source (plex)"), vm.state.value.sourceLabels)
        assertEquals(setOf("PLEX:remote", "CUSTOM:${standard.id}"), vm.state.value.sourceCandidates.map { it.key }.toSet())
        vm.saveUnionSources(listOf("CUSTOM:${standard.id}", "PLEX:remote")); runCurrent()
        assertEquals(listOf(SourceType.CUSTOM to standard.id, SourceType.PLEX to "remote"), playlists.replacementSources)
        vm.materialize(); runCurrent()
        assertFalse(vm.state.value.refresh.inProgress)
        assertEquals("Union playlist materialized successfully!", vm.state.value.refresh.status)
    }

    @Test fun tableSortIsStableAndClipboardSanitizesEmbeddedSeparators() {
        val tracks = listOf(track("a", "Same"), track("a", "Same"), track("b", "Beta"))
        assertEquals(listOf(2, 0, 1), TrackTables.buildRows(tracks, TrackSort(TrackSortColumn.TITLE), "").map { it.originalIndex })
        assertEquals(listOf(0, 1, 2), TrackTables.buildRows(tracks, TrackSort(TrackSortColumn.TITLE, false), "").map { it.originalIndex })
        assertEquals("Title line\tArtist name\tAlbum", TrackTables.clipboardText(listOf(track(title = "Title\nline", artist = "Artist\tname").copy(album = "Album"))))
    }

    @Test fun durationAndQualityLabelsMatchFormatterOutput() {
        assertEquals("0:00", formatDuration(null))
        assertEquals("0:09", formatDuration(9_999))
        assertEquals("12:05", formatDuration(725_000))
        assertEquals("1:00:00", formatDuration(3_600_000))
        assertEquals("10:07:03", formatDuration(36_423_000))
        fun quality(hz: Int?, kbps: Int? = null) = qualityLabel(track("q", "Q").copy(sampleRateHz = hz, bitrateKbps = kbps))
        assertNull(quality(null))
        assertEquals("320 kbps • 44.1 kHz", quality(44_100, 320))
        assertEquals("48 kHz", quality(48_000))
        assertEquals("22.1 kHz", quality(22_050))
        assertEquals("11.0 kHz", quality(11_025))
        assertEquals("0.1 kHz", quality(50))
    }

    @Test fun listCreateDeleteAndRefreshUseRepositoryFlows() = runTest(dispatcher) {
        val playlists = UiPlaylists()
        val vm = PlaylistsViewModel(UiCatalog(), playlists, RecordingEngine(), dispatcher).also { viewModels += it }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.create("", PlaylistType.STANDARD); vm.create("Union", PlaylistType.UNION); runCurrent()
        assertEquals(listOf("Untitled Playlist", "Union"), vm.state.value.customPlaylists.map { it.name })
        vm.delete(vm.state.value.customPlaylists.first().id); vm.refresh(); runCurrent()
        assertEquals(listOf("Union"), vm.state.value.customPlaylists.map { it.name })
        assertFalse(vm.state.value.refresh.inProgress)
        assertEquals("Playlist data refreshed successfully!", vm.state.value.refresh.status)
    }
}
