package com.anyplayer.android.ui.settings

import androidx.lifecycle.viewModelScope
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.settings.SyncPreferences
import com.anyplayer.android.data.transfer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelsTest {
    private val dispatcher = StandardTestDispatcher()
    private val viewModels = mutableListOf<androidx.lifecycle.ViewModel>()
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { viewModels.forEach { it.viewModelScope.cancel() }; Dispatchers.resetMain() }
    private fun general(settings: FakeSyncSettings = FakeSyncSettings(), sync: FakeSync = FakeSync(), transfer: FakeTransfer = FakeTransfer(), engine: FakeEngine = FakeEngine(),
        syncImports: com.anyplayer.android.sync.SyncImportStatus = com.anyplayer.android.sync.SyncImportStatus()): GeneralSettingsViewModel =
        GeneralSettingsViewModel(settings, FakePlayerSettings(), sync, engine, transfer, transfer, FakeDocuments(), syncImports).also { viewModels += it }
    private fun providers(auth: FakeAuth, catalog: FakeCatalog): ProvidersSettingsViewModel = ProvidersSettingsViewModel(auth, FakeConnections(), catalog,
        object : SpotifyRedirectSource { override val redirects = MutableSharedFlow<String>(); override fun consume(uri: String) = true },
        SpotifyLoginStatus(), FakeSpotifySessions()).also { viewModels += it }

    @Test fun syncFieldsPersistOnlyOnCommit() = runTest(dispatcher) {
        val settings = FakeSyncSettings()
        val vm = general(settings)
        runCurrent()
        vm.editTarget("https://sync.test")
        vm.editToken("secret")
        runCurrent()
        assertEquals(SyncPreferences(), settings.preferences.value)
        assertTrue(settings.writes.tryReceive().isFailure)
        vm.commitFields()
        val saved = settings.writes.receive()
        assertEquals("https://sync.test", saved.serverTarget)
        assertEquals("secret", saved.authToken)
    }
    @Test fun disposalCommitSurvivesViewModelCancellation() = runTest(dispatcher) {
        val settings = FakeSyncSettings()
        val vm = general(settings)
        runCurrent(); vm.editTarget("https://new.test"); vm.editToken("new-token")
        vm.commitFields()
        vm.viewModelScope.cancel()
        val saved = settings.writes.receive()
        assertEquals("https://new.test", saved.serverTarget)
        assertEquals("new-token", saved.authToken)
    }
    @Test fun syncImportResultReachesStateTransferStatusLine() = runTest(dispatcher) {
        val status = com.anyplayer.android.sync.SyncImportStatus()
        val vm = general(syncImports = status)
        runCurrent()
        status.publish("Sync import failed: invalid config")
        runCurrent()
        assertEquals("Sync import failed: invalid config", vm.state.value.transferStatus)
    }

    @Test fun spotifyCallbackShowsFinishingLoginUntilAuthenticationCompletes() = runTest(dispatcher) {
        val completion = CompletableDeferred<Unit>()
        val auth = FakeAuth().apply { onCompleteSpotify = { completion.await() } }
        val callbacks = MutableSharedFlow<String>()
        val vm = ProvidersSettingsViewModel(auth, FakeConnections(), FakeCatalog(),
            object : SpotifyRedirectSource { override val redirects = callbacks; override fun consume(uri: String) = true },
            SpotifyLoginStatus(), FakeSpotifySessions()).also { viewModels += it }
        runCurrent()
        callbacks.emit("anyplayer://spotify-callback?code=code")
        vm.state.first { it.feedback == "Finishing Spotify login..." }
        assertTrue(vm.state.value.busy)
        completion.complete(Unit)
        assertEquals("Spotify connected successfully.", vm.state.first { !it.busy }.feedback)
    }
    @Test fun connectCommitsDraftBeforeConnecting() = runTest(dispatcher) {
        val settings = FakeSyncSettings(); val sync = FakeSync(); val vm = general(settings, sync)
        runCurrent(); vm.editTarget("https://sync.test"); vm.connect()
        sync.connects.receive()
        assertEquals("https://sync.test", settings.preferences.value.serverTarget)
    }
    @Test fun domainChipsPersistImmediately() = runTest(dispatcher) {
        val settings = FakeSyncSettings(); val vm = general(settings)
        runCurrent(); vm.setDomain("playlists", false)
        assertFalse(settings.writes.receive().syncPlaylists)
    }
    @Test fun anOpenPlaylistQuestionIsShownWheneverSettingsIsOpen() = runTest(dispatcher) {
        val sync = FakeSync().apply { askAboutPlaylists() }
        val first = general(sync = sync); runCurrent()
        assertEquals("on opening Settings", sync.state.value.playlistQuestion, first.state.value.overwriteQuestion)
        assertFalse(first.state.value.askedAgain)
        first.viewModelScope.cancel()
        val second = general(sync = sync); runCurrent()
        assertEquals("not answered yet", sync.state.value.playlistQuestion, second.state.value.overwriteQuestion)
        second.cancelQuestion(second.state.value.overwriteQuestion!!); runCurrent()
        assertNull(second.state.value.overwriteQuestion)
        second.viewModelScope.cancel()
        val third = general(sync = sync); runCurrent()
        assertNull("cancelled", third.state.value.overwriteQuestion)
        sync.askAboutPlaylists(); runCurrent()
        assertEquals("while Settings is open", sync.state.value.playlistQuestion, third.state.value.overwriteQuestion)
        assertTrue(sync.answers.isEmpty() && sync.pulls == 0)
    }
    @Test fun onlyOneQuestionIsShownAtATime() = runTest(dispatcher) {
        for (playlistsFirst in listOf(true, false)) for (cancel in listOf(true, false)) {
            val name = "playlistsFirst=$playlistsFirst cancel=$cancel"
            val sync = FakeSync(); val vm = general(sync = sync); runCurrent()
            if (playlistsFirst) { sync.askAboutPlaylists(); runCurrent(); sync.askAboutEverything() } else { sync.askAboutEverything(); runCurrent(); sync.askAboutPlaylists() }
            runCurrent()
            val all = sync.state.value.conflictQuestion!!
            assertEquals(name, all to null, vm.state.value.run { conflictQuestion to overwriteQuestion })
            if (cancel) vm.cancelQuestion(all) else vm.resolveConflict(all, true)
            runCurrent()
            val playlists = sync.state.value.playlistQuestion!!
            assertEquals(name, null to playlists, vm.state.value.run { conflictQuestion to overwriteQuestion })
            assertFalse("it was open before the answer", vm.state.value.askedAgain)
            vm.resolveConflict(playlists, false); runCurrent()
            assertEquals(if (cancel) listOf(false) else listOf(true, false), sync.answers)
            assertNull(vm.state.value.overwriteQuestion)
            // One that comes up after the answer is about changed data.
            sync.askAboutPlaylists(); runCurrent()
            assertTrue(vm.state.value.askedAgain)
        }
    }

    /** The note belongs to a question that followed an answer, not to a conflict of another day. */
    @Test fun theNoteAboutChangedDataEndsWithTheAnswer() = runTest(dispatcher) {
        val sync = FakeSync(); val vm = general(sync = sync)
        for (settled in listOf(false, true)) {
            sync.state.value = sync.state.value.copy(playlistSyncPaused = true)
            sync.askAboutPlaylists(); runCurrent()
            vm.resolveConflict(vm.state.value.overwriteQuestion!!, true)
            sync.state.value = sync.state.value.copy(inProgress = true); runCurrent()
            sync.state.value = sync.state.value.copy(inProgress = false, playlistSyncPaused = !settled); runCurrent()
            sync.askAboutPlaylists(); runCurrent()
            assertEquals("settled=$settled", !settled, vm.state.value.askedAgain)
            vm.cancelQuestion(vm.state.value.overwriteQuestion!!); runCurrent()
        }
    }

    @Test fun keepDeviceChoiceDismissesPullDialog() = runTest(dispatcher) {
        val sync = FakeSync(); val vm = general(sync = sync)
        runCurrent(); vm.requestPull()
        sync.askAboutPlaylists()
        runCurrent()
        assertNotNull(vm.state.value.overwriteQuestion)
        vm.resolveConflict(vm.state.value.overwriteQuestion!!, true); runCurrent()
        assertNull(vm.state.value.overwriteQuestion)
        assertEquals("Keep must not issue a destructive pull", 1, sync.pulls)
        assertEquals(listOf(true), sync.answers)
    }

    @Test fun manualPlaylistPullRunsMergeBeforeAskingForConfirmation() = runTest(dispatcher) {
        val sync = FakeSync(); val vm = general(sync = sync)
        runCurrent(); vm.requestPull()
        assertNull(vm.state.value.overwriteQuestion)
        assertEquals(1, sync.pulls)
        assertEquals(1, sync.pulls)
    }
    @Test fun playlistDialogOnlyFollowsEngineConflictAndContinueForcesOverwrite() = runTest(dispatcher) {
        val sync = FakeSync(); val vm = general(sync = sync)
        runCurrent(); vm.requestPull()
        assertNull(vm.state.value.overwriteQuestion)
        sync.askAboutPlaylists()
        runCurrent()
        assertNotNull(vm.state.value.overwriteQuestion)
        vm.cancelQuestion(vm.state.value.overwriteQuestion!!)
        assertNull(vm.state.value.overwriteQuestion)
        assertEquals(1, sync.pulls)
        sync.askAboutPlaylists(false)
        runCurrent(); vm.requestPull()
        sync.askAboutPlaylists()
        runCurrent(); vm.resolveConflict(vm.state.value.overwriteQuestion!!, false)
        assertNull(vm.state.value.overwriteQuestion)
        assertEquals(2, sync.pulls)
        assertEquals("the answer belongs to the question that was shown", listOf(false), sync.answers)
        runCurrent()
        // Playlists changed since: the engine asks again, and so does the dialog.
        sync.askAboutPlaylists()
        runCurrent()
        assertNotNull(vm.state.value.overwriteQuestion)
    }
    /** The playlists change while the dialog is open: the user has not read about those. */
    @Test fun aClickInAnOutdatedDialogOnlyOpensTheCurrentQuestion() = runTest(dispatcher) {
        for (click in listOf<GeneralSettingsViewModel.(Long) -> Unit>({ resolveConflict(it, true) }, { resolveConflict(it, false) }, { cancelQuestion(it) }))
            for (all in listOf(false, true)) {
                val sync = FakeSync(); val vm = general(sync = sync)
                fun ask() = if (all) sync.askAboutEverything() else sync.askAboutPlaylists()
                fun shown() = vm.state.value.run { if (all) conflictQuestion else overwriteQuestion }
                runCurrent(); vm.requestPull()
                ask(); runCurrent()
                val read = shown()!!
                ask(); runCurrent()
                assertEquals("the open dialog does not silently become another one", read, shown())
                vm.click(read); runCurrent()
                assertTrue(sync.answers.isEmpty() && sync.dismissals.isEmpty())
                val current = shown()!!
                assertNotEquals(read, current)
                assertTrue("and says so", vm.state.value.askedAgain)
                vm.click(read); runCurrent()
                assertEquals("a second click on the old one", current, shown())
                assertTrue(sync.answers.isEmpty() && sync.dismissals.isEmpty())
                vm.click(current); vm.click(current); runCurrent()
                assertEquals("once", 1, sync.answers.size + sync.dismissals.size)
                assertNull(shown())
            }
    }
    @Test fun cancelUsesTheQuestionUp() = runTest(dispatcher) {
        val sync = FakeSync(); val vm = general(sync = sync)
        runCurrent(); vm.requestPull(); sync.askAboutPlaylists(); runCurrent()
        val question = vm.state.value.overwriteQuestion!!
        vm.cancelQuestion(question); vm.resolveConflict(question, true); runCurrent()
        assertTrue("a click that was already on its way", sync.answers.isEmpty())
        assertEquals(listOf(question), sync.dismissals)
        vm.requestPull(); sync.askAboutPlaylists(); runCurrent()
        assertNotEquals(question, vm.state.value.overwriteQuestion)
        vm.resolveConflict(question, true); runCurrent()
        assertTrue(sync.answers.isEmpty())
        assertNotNull(vm.state.value.overwriteQuestion)
    }
    @Test fun disabledPlaylistDomainPullsWithoutConfirmation() = runTest(dispatcher) {
        val settings = FakeSyncSettings().apply { preferences.value = SyncPreferences(syncPlaylists = false) }
        val sync = FakeSync(); val vm = general(settings, sync)
        runCurrent(); vm.requestPull()
        assertNull(vm.state.value.overwriteQuestion); assertEquals(1, sync.pulls)
    }
    @Test fun providerConnectUsesLegacyFeedback() = runTest(dispatcher) {
        val auth = FakeAuth(); val catalog = FakeCatalog().apply {
            playlists.value = listOf(Playlist("1", "List", "", 0, SourceType.JELLYFIN))
        }
        val vm = providers(auth, catalog)
        runCurrent(); vm.connect(SourceType.JELLYFIN)
        val connected = vm.state.first { !it.busy && it.feedback.isNotBlank() }
        assertEquals("Jellyfin connected. Loaded 1 provider playlist(s).", connected.feedback)
        auth.failure = "invalid token"
        vm.connect(SourceType.PLEX)
        assertEquals("Plex connection failed: invalid token", vm.state.first { !it.busy }.feedback)
    }
    @Test fun providerEmptyAndDisconnectFeedbackMatchesLegacy() = runTest(dispatcher) {
        val vm = providers(FakeAuth(), FakeCatalog())
        runCurrent(); vm.connect(SourceType.JELLYFIN)
        assertEquals("Connecting to Jellyfin...", vm.state.value.feedback)
        assertEquals("Jellyfin connected, but no provider playlists were returned.", vm.state.first { !it.busy }.feedback)
        vm.disconnect(SourceType.JELLYFIN)
        assertEquals("Disconnected jellyfin.", vm.state.first { !it.busy }.feedback)
    }
    @Test fun providerFailureAvoidsDoublePrefixAndHandlesBlankMessage() = runTest(dispatcher) {
        val auth = FakeAuth().apply { failure = "Plex connection failed: denied" }
        val vm = providers(auth, FakeCatalog())
        runCurrent(); vm.connect(SourceType.PLEX)
        assertEquals("Plex connection failed: denied", vm.state.first { !it.busy }.feedback)
        auth.failure = " "
        vm.connect(SourceType.PLEX)
        assertEquals("Plex connection failed.", vm.state.first { !it.busy }.feedback)
    }
    @Test fun missingSpotifyClientIdUsesSetupMessage() = runTest(dispatcher) {
        val auth = FakeAuth().apply { failure = "Spotify client ID is required" }
        val vm = providers(auth, FakeCatalog())
        runCurrent(); vm.linkSpotify()
        assertEquals(ProvidersSettingsViewModel.MISSING_CLIENT_ID, vm.state.first { !it.busy }.feedback)
    }
    @Test fun importSummariesUseEveryLegacyPrefix() = runTest(dispatcher) {
        val transfer = FakeTransfer(); val vm = general(transfer = transfer)
        for ((config, dryRun, prefix) in listOf(Triple(false, false, "Import"), Triple(false, true, "Dry run"), Triple(true, false, "Config import"), Triple(true, true, "Config dry run"))) {
            vm.import("content://test", MergePolicy.MERGE_KEEP_LOCAL, null, dryRun, config)
            assertEquals(transfer.summary.format(prefix), vm.state.first { !it.transferBusy }.transferStatus)
        }
        assertEquals("Import complete. playlists +2/~0, tracks +0/~3, union +0/~0, connections +0/skip 0, warning", transfer.summary.format("Import"))
    }
    @Test fun transferErrorsAreVisible() = runTest(dispatcher) {
        val transfer = FakeTransfer().apply { failure = "bad file" }; val vm = general(transfer = transfer)
        vm.import("content://test", MergePolicy.REPLACE_ALL, null, true, false)
        assertEquals("Dry run failed: bad file", vm.state.first { !it.transferBusy }.transferStatus)
    }
    @Test fun exportIncludesPlaybackInInsertionAndPlayOrder() = runTest(dispatcher) {
        val a = Track("a", "A", "Artist", source = SourceType.PLEX)
        val b = a.copy(id = "b")
        val engine = FakeEngine().apply { queue.value = QueueState(listOf(QueueEntry(1, a), QueueEntry(2, b)), listOf(1, 0), 0, shuffle = true) }
        val transfer = FakeTransfer(); val vm = general(transfer = transfer, engine = engine)
        vm.export("content://out", ExportMode.PORTABLE, null)
        vm.state.first { !it.transferBusy }
        assertEquals(listOf(a, b), transfer.exported?.queue)
        assertEquals(listOf(b, a), transfer.exported?.orderedQueue)
        assertEquals(b, transfer.exported?.currentTrack)
        assertEquals(123L, transfer.exported?.position)
    }
    @Test fun voiceLevelPersistsOnlyWhenSliderFinishes() = runTest(dispatcher) {
        val dj = FakeDj(); val vm = AiDjSettingsViewModel(dj).also { viewModels += it }
        runCurrent(); vm.editVoiceLevel(1.2f); vm.editVoiceLevel(1.5f)
        assertTrue(dj.levelWrites.isEmpty()); assertEquals(1.5f, vm.state.value.voiceLevel)
        vm.commitVoiceLevel(); vm.commitVoiceLevel()
        assertEquals(listOf(1.5f), dj.levelWrites)
    }
    @Test fun catalogsRefreshOncePerEnabledEntry() = runTest(dispatcher) {
        val dj = FakeDj(); val vm = AiDjSettingsViewModel(dj).also { viewModels += it }
        runCurrent(); vm.enter(); assertEquals(0, dj.refreshes)
        vm.setEnabled(true); runCurrent(); vm.enter(); assertEquals(1, dj.refreshes)
        vm.leave(); vm.enter(); assertEquals(2, dj.refreshes)
        vm.setEnabled(false); runCurrent(); vm.setEnabled(true); runCurrent(); assertEquals(2, dj.refreshes)
    }
    @Test fun providerCatalogFailureIsNotReportedAsSuccessfulConnection() = runTest(dispatcher) {
        val catalog = FakeCatalog().apply {
            failures = listOf(com.anyplayer.android.data.catalog.ProviderRefreshFailure(SourceType.PLEX, "offline"))
        }
        val vm = providers(FakeAuth(), catalog)
        runCurrent(); vm.connect(SourceType.PLEX)
        assertEquals("Plex connected, but playlist refresh failed: offline", vm.state.first { !it.busy }.feedback)
    }
    @Test fun pageSizeSavedFeedbackFollowsRepositoryCompletion() = runTest(dispatcher) {
        val auth = FakeAuth(); val vm = providers(auth, FakeCatalog())
        runCurrent(); vm.updatePageSize(SourceType.JELLYFIN, "450")
        assertFalse(vm.state.value.jellyfin.pageSizeSaved)
        vm.state.first { it.jellyfin.pageSizeSaved }
        assertEquals(450, auth.pageSize)
    }
    @Test fun talkOverSongVolumeCommitsRoundedAndClampedOnFinish() = runTest(dispatcher) {
        val dj = FakeDj(); val vm = AiDjSettingsViewModel(dj).also { viewModels += it }
        runCurrent(); vm.editTalkOverSongVolume(44.6f)
        dj.talkOverSongVolume.value = 10; runCurrent()
        assertEquals(45, vm.state.value.talkOverSongVolume); assertEquals(10, dj.talkOverSongVolume.value)
        vm.commitTalkOverSongVolume(); assertEquals(45, dj.talkOverSongVolume.value)
        vm.editTalkOverSongVolume(150f); vm.commitTalkOverSongVolume(); assertEquals(90, dj.talkOverSongVolume.value)
    }
    @Test fun voiceLevelIsClampedBeforeCommit() = runTest(dispatcher) {
        val dj = FakeDj(); val vm = AiDjSettingsViewModel(dj).also { viewModels += it }
        runCurrent(); vm.editVoiceLevel(9f); vm.commitVoiceLevel()
        assertEquals(listOf(2f), dj.levelWrites)
    }
    @Test fun stateImportAppliesReturnedPlaybackSettingsToEngine() = runTest(dispatcher) {
        val engine = FakeEngine()
        val transfer = FakeTransfer().apply { summary = ImportSummary(playbackSettings = ImportedPlaybackSettings(37, true, RepeatMode.ALL)) }
        val vm = general(transfer = transfer, engine = engine)
        vm.import("content://test", MergePolicy.REPLACE_ALL, null, false, false)
        assertEquals(transfer.summary.format("Import"), vm.state.first { !it.transferBusy }.transferStatus)
        assertEquals(37, engine.player.value.volume)
        assertTrue(engine.queue.value.shuffle)
        assertEquals(RepeatMode.ALL, engine.queue.value.repeat)
    }
    @Test fun importWithoutPlaybackSettingsLeavesEngineAlone() = runTest(dispatcher) {
        val engine = FakeEngine()
        val before = engine.player.value to engine.queue.value
        val vm = general(engine = engine)
        vm.import("content://test", MergePolicy.MERGE_KEEP_LOCAL, null, false, false)
        vm.state.first { !it.transferBusy }
        assertEquals(before, engine.player.value to engine.queue.value)
    }

    @Test fun theConnectionHintNeverShowsTheLoginInTheServerAddress() = assertEquals("Connected • https://media.example/plex",
        providerConnectionTooltip(ProviderConnectionProfile(SourceType.PLEX, true, serverUrl = "https://listener:invented@media.example/plex")))
}
