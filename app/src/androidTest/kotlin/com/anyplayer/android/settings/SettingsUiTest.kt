package com.anyplayer.android.settings

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.media3.session.MediaController
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anyplayer.android.MainActivity
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.playlists.PlaylistRepository
import com.anyplayer.android.data.settings.*
import com.anyplayer.android.data.store.SecurePrefs
import com.anyplayer.android.data.sync.SyncEngine
import com.anyplayer.android.dj.*
import com.anyplayer.android.playback.PlaybackEngine
import com.anyplayer.android.sync.FakeSyncServer
import com.anyplayer.android.testing.Audio
import com.anyplayer.android.testing.Device
import com.anyplayer.android.testing.Device.awaitUntil
import com.anyplayer.android.testing.Device.onMain
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Real Compose settings, encrypted preferences, Room, sync socket and ExoPlayer.
 * Persistence checks read the app's own preference files through the injected [SecurePrefs] or
 * [Context.getSharedPreferences]; no extra store instances are built, because each one runs its own writer.
 * Activity recreation checks UI restoration from retained state, not process-death persistence. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class SettingsUiTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val notifications = Device.notificationPermission()
    @get:Rule(order = 2) val compose = createEmptyComposeRule()

    @Inject lateinit var engine: Provider<PlaybackEngine>
    @Inject lateinit var sync: Provider<SyncEngine>
    @Inject lateinit var syncSettings: SyncSettingsStore
    @Inject lateinit var playerSettings: PlayerSettingsStore
    @Inject lateinit var djSettings: DjSettingsStore
    @Inject lateinit var secure: SecurePrefs
    @Inject lateinit var playlists: PlaylistRepository
    @Inject lateinit var database: AppDatabase
    @Inject lateinit var dj: Provider<DjController>
    @Inject lateinit var transfer: com.anyplayer.android.data.transfer.StateTransfer
    @Inject lateinit var config: com.anyplayer.android.data.transfer.ConfigFiles
    @Inject lateinit var documents: com.anyplayer.android.ui.settings.SettingsDocuments
    @Inject lateinit var importStatus: com.anyplayer.android.sync.SyncImportStatus
    private lateinit var server: FakeSyncServer
    private var activity: ActivityScenario<MainActivity>? = null
    private var controller: MediaController? = null

    @Before fun setUp(): Unit = runBlocking {
        hilt.inject()
        server = FakeSyncServer()
        syncSettings.update { it.copy(serverTarget = server.target, authToken = "settings-token") }
        playerSettings.awaitLoaded()
        djSettings.awaitLoaded()
    }

    @After fun tearDown() {
        controller?.let { onMain { it.release() } }
        if (::engine.isInitialized) onMain { engine.get().pause() }
        activity?.close()
        if (::server.isInitialized) server.shutdown()
    }

    @Test fun imeDoneCommitsTargetAndTokenAndDomainChipsSurviveRecreation() = runBlocking {
        openSettings()
        compose.onNodeWithText("Sync Server Target").performTextReplacement(server.target + "/new")
        compose.onNodeWithText("Sync Server Target").performImeAction()
        awaitUntil { syncSettings.preferences.value.serverTarget == server.target + "/new" }
        compose.onNodeWithText("Sync Auth Token").performTextReplacement("saved-fixture")
        compose.onNodeWithText("Sync Auth Token").performImeAction()
        activity!!.onActivity { host ->
            (host.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(host.window.decorView.windowToken, 0)
        }
        awaitUntil { syncSettings.preferences.value.authToken == "saved-fixture" }
        listOf("app_state", "playlists", "provider_configuration", "settings").forEach { click(it) }
        awaitUntil { syncSettings.preferences.value.let { !it.syncAppState && !it.syncPlaylists && !it.syncProviderConfiguration && !it.syncSettings } }
        val persisted = secure.open(SecurePrefs.SYNC_PREFERENCES)
        awaitUntil {
            persisted.getString("sync_preferences_json", null)?.let { json ->
                AppJson.decodeFromString<SyncPreferences>(json).let {
                    it.serverTarget == server.target + "/new" && it.authToken == "saved-fixture" &&
                        !it.syncAppState && !it.syncPlaylists && !it.syncProviderConfiguration && !it.syncSettings
                }
            } == true
        }
        activity!!.recreate()
        listOf("app_state", "playlists", "provider_configuration", "settings").forEach {
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText(it) and isNotSelected()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(it).assertIsNotSelected()
        }
    }

    @Test fun emptyServerConnectPushesEverySelectedNamespace() = runBlocking {
        val song = server.track(1, "Local queue")
        engine.get().awaitRestored()
        onMain { engine.get().setQueue(listOf(song), autoPlay = false) }
        val local = playlists.create("Local collection", PlaylistType.STANDARD)
        playlists.addTrack(local.id, song)
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        listOf("app-state", "settings", "playlists", "provider-configuration").forEach { namespace ->
            assertTrue("Missing $namespace PUT", server.server.requestsTo("/v1/state/$namespace", "PUT").isNotEmpty())
        }
        assertEquals("car-1", FakeSyncServer.currentId(server.appState))
        assertTrue(server.namespaces.getValue("playlists").toString().contains("Local collection"))
        assertEquals("Bearer settings-token", server.server.requestsTo("/v1/snapshot").first().headers["Authorization"])
    }

    @Test fun conflictKeepThisDeviceOverwritesServerPlaylistsAndPlayback() = runBlocking {
        val local = playlists.create("Keep phone", PlaylistType.STANDARD)
        val song = server.track(1, "Phone song")
        engine.get().awaitRestored()
        onMain { engine.get().setQueue(listOf(song), autoPlay = false) }
        seedServerPlaylist("Discard server")
        openSettings()
        click("Connect")
        status("Sync server already has data")
        click("Keep This Device")
        status("Pushed local data to server.")
        assertEquals("car-1", FakeSyncServer.currentId(server.appState))
        assertTrue(server.namespaces.getValue("playlists").toString().contains(local.id))
        assertFalse(server.namespaces.getValue("playlists").toString().contains("Discard server"))
    }

    @Test fun conflictUseServerDataReplacesPlaylistsAndAppliesPlaybackAndNormalization() = runBlocking {
        playlists.create("Discard phone", PlaylistType.STANDARD)
        seedServerPlaylist("Server collection")
        val song = server.track(2, "Server song")
        server.appState = FakeSyncServer.appState(song, listOf(song), "paused")
        server.namespaces["settings"] = buildJsonObject { put("audio_normalization_enabled", true) }
        openSettings()
        click("Connect")
        status("Sync server already has data")
        click("Use Server Data")
        status("Sync pull complete.")
        assertEquals(listOf("Server collection"), playlists.customPlaylists.first().map { it.name })
        awaitUntil { engine.get().queue.value.current?.track?.id == song.id && engine.get().player.value.normalization }
        compose.onNodeWithTag("tab_NOW_PLAYING").performClick()
        status("Server song")
        assertFalse(engine.get().player.value.playRequested)
    }

    @Test fun cancellingConflictPreservesLocalDataAndReportsCancellation() = runBlocking {
        val local = playlists.create("Untouched phone", PlaylistType.STANDARD)
        seedServerPlaylist("Untouched server")
        openSettings()
        click("Connect")
        status("Sync server already has data")
        click("Cancel")
        status("Sync connect cancelled.")
        assertEquals(listOf(local.id), playlists.customPlaylists.first().map { it.id })
        assertTrue(server.server.log.none { it.method == "PUT" })
    }

    @Test fun cancellingConflictStopsRealtimeAndAutomaticPushes() = runBlocking {
        playlists.create("Untouched phone", PlaylistType.STANDARD)
        seedServerPlaylist("Untouched server")
        val song = server.track(1, "Phone song")
        engine.get().awaitRestored()
        openSettings()
        click("Connect")
        status("Sync server already has data")
        val socket = server.awaitSocket()
        click("Cancel")
        status("Sync connect cancelled.")
        val snapshots = server.server.requestsTo("/v1/snapshot").size
        onMain { engine.get().setQueue(listOf(song), autoPlay = false) }
        playlists.create("After cancel", PlaylistType.STANDARD)
        server.publishFromOtherClient(socket, "app_state")
        server.publishFromOtherClient(socket, "playlists")
        // Absence check: automatic pushes leave within the 2 s throttle and socket events fetch at once.
        kotlinx.coroutines.delay(5_000)
        assertEquals("No PUT after Cancel", emptyList<String>(), server.server.log.filter { it.method == "PUT" }.map { it.path })
        assertEquals("No snapshot GET after Cancel", snapshots, server.server.requestsTo("/v1/snapshot").size)
        assertTrue(server.server.requestsTo("/v1/state/app-state", "GET").isEmpty())
    }

    @Test fun forcePullCancelPreservesThenContinueReplacesLocalPlaylists() = runBlocking {
        val local = playlists.create("Local only", PlaylistType.STANDARD)
        seedServerPlaylist("Replacement")
        openSettings()
        click("Force Pull from Server")
        status(QUESTION)
        click("Cancel")
        absent(QUESTION)
        assertEquals(listOf(local.id), playlists.customPlaylists.first().map { it.id })
        assertEquals(1, server.server.requestsTo("/v1/snapshot").size)
        click("Force Pull from Server")
        status(QUESTION)
        click("Keep server playlists")
        status("Sync pull complete.")
        assertEquals(listOf("Replacement"), playlists.customPlaylists.first().map { it.name })
        // Each attempt checks the merge; only the answer performs the final, forced pull.
        assertEquals(3, server.server.requestsTo("/v1/snapshot").size)
        compose.onNodeWithTag("tab_PLAYLISTS").performClick()
        status("Replacement")
        absent("Local only")
    }

    @Test fun everyTabShowsExactlyOneOfTwoOpenQuestions() = runBlocking {
        val states = kotlinx.coroutines.flow.MutableStateFlow(com.anyplayer.android.data.sync.SyncUiState())
        val engine = object : SyncEngine {
            override val state = states
            override fun start() = Unit
            override fun connect() = Unit
            override fun pull() = Unit
            override fun resolveConflict(question: Long, useLocal: Boolean) = close(question)
            override fun dismissConflict(question: Long) = close(question)
            private fun close(question: Long) { states.value = states.value.run {
                copy(conflictQuestion = conflictQuestion.takeIf { it != question }, playlistQuestion = playlistQuestion.takeIf { it != question }) } }
        }
        openSettings()
        var id = 0L
        for (tab in listOf("GENERAL", "PROVIDERS", "AI_DJ")) for (answer in listOf("Cancel", "Keep This Device")) {
            activity!!.onActivity { host ->
                val general = com.anyplayer.android.ui.settings.GeneralSettingsViewModel(syncSettings, playerSettings, engine,
                    this@SettingsUiTest.engine.get(), transfer, config, documents, importStatus)
                host.setContent { com.anyplayer.android.ui.settings.SettingsScreen(general = general) }
            }
            compose.onNodeWithTag("settings_tab_$tab").performClick()
            states.value = states.value.copy(playlistQuestion = ++id, conflictQuestion = null)
            status(QUESTION)
            states.value = states.value.copy(conflictQuestion = ++id)
            status("Sync server already has data")
            absent(QUESTION)
            click(answer)
            status(QUESTION)
            absent("Sync server already has data")
            click("Keep server playlists")
            absent(QUESTION)
        }
    }

    /** Nothing of either question is out of reach with the largest text on a low screen. */
    @Test fun questionsCanBeReadAndAnsweredWithLargeTextOnALowScreen() = runBlocking {
        val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { String(it.readBytes()) }
        playlists.create("Phone mix", PlaylistType.STANDARD)
        seedServerPlaylist("Server mix")
        try {
            for (size in listOf("1080x1650", "1650x950")) {
                shell("settings put system font_scale 2.0"); shell("wm size $size")
                openSettings()
                compose.waitUntil(30_000) { Device.context.resources.configuration.fontScale == 2f }
                fun readable(buttons: List<String>, lastWords: String) {
                    for (button in buttons) compose.onNodeWithText(button).assertIsDisplayed().assertHasClickAction()
                    val text = compose.onNodeWithText(lastWords, substring = true)
                    // A long drag ends at the last line, whose glyphs must lie inside the visible part.
                    text.performScrollTo().assertIsDisplayed()
                    repeat(4) { text.performTouchInput { swipeUp() } }
                    compose.waitForIdle()
                    val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    val node = text.fetchSemanticsNode()
                    node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(layout)
                    val lastLineTop = node.positionInWindow.y + layout.single().getLineTop(layout.single().lineCount - 1)
                    val lastLineBottom = node.positionInWindow.y + layout.single().getLineBottom(layout.single().lineCount - 1)
                    assertTrue("$size: $lastLineTop..$lastLineBottom in ${node.boundsInWindow}",
                        lastLineTop >= node.boundsInWindow.top - 1 && lastLineBottom <= node.boundsInWindow.bottom + 1)
                }
                for (answer in listOf("Cancel", "Keep this device's playlists", "Keep server playlists")) {
                    seedServerPlaylist("Server mix $size $answer")
                    playlists.rename(playlists.customPlaylists.first().first().id, "Phone mix $size $answer")
                    click("Force Pull from Server")
                    status(QUESTION)
                    readable(listOf("Cancel", "Keep this device's playlists", "Keep server playlists"), "will be replaced.")
                    compose.onNodeWithText(answer).performClick()
                    absent(QUESTION)
                    awaitUntil { sync.get().state.value.run { !inProgress && playlistSyncPaused == (answer == "Cancel") } }
                }
                for (answer in listOf("Cancel", "Keep This Device", "Use Server Data")) {
                    seedServerPlaylist("Other $size $answer")
                    playlists.rename(playlists.customPlaylists.first().first().id, "Phone $size $answer")
                    click("Connect")
                    status("Sync server already has data")
                    readable(listOf("Cancel", "Keep This Device", "Use Server Data"), "(overwrites this device)?")
                    compose.onNodeWithText(answer).performClick()
                    absent("Sync server already has data")
                    awaitUntil { !sync.get().state.value.inProgress }
                }
                activity!!.close()
            }
        } finally {
            shell("wm size reset"); shell("settings put system font_scale 1.0")
        }
    }

    /** The dialog was read before the server changed, so its buttons must not decide about the new data. */
    @Test fun anAnswerToAnOutdatedDialogReplacesNothingAndAsksAgain() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncSettings = false) }
        playlists.create("Phone mix", PlaylistType.STANDARD)
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        val socket = server.awaitSocket()
        awaitUntil { sync.get().state.value.realtimeConnected }
        server.namespaces["playlists"] = JsonArray(emptyList())
        click("Force Pull from Server")
        status(QUESTION)
        val read = sync.get().state.value.playlistQuestion
        assertNotNull(read)
        seedServerPlaylist("Desktop meanwhile")
        val phone = playlists.customPlaylists.first().single()
        playlists.rename(phone.id, "Phone mix, edited")
        server.publishFromOtherClient(socket, "playlists")
        awaitUntil { sync.get().state.value.playlistQuestion.let { it != null && it != read } }
        val writes = server.server.log.count { it.method == "PUT" }
        for (answer in listOf("Keep server playlists", "Cancel")) {
            click(answer)
            if (answer == "Keep server playlists") compose.waitUntil(30_000) {
                compose.onAllNodesWithText("The data has changed since your last answer", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(listOf("Phone mix, edited"), playlists.customPlaylists.first().map { it.name })
        }
        absent(QUESTION)
        assertEquals(writes, server.server.log.count { it.method == "PUT" })
        assertTrue(server.namespaces["playlists"].toString().contains("Desktop meanwhile"))
    }

    @Test fun manualPullPreservesLocalOnlyEditsWithoutOverwriteDialog() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncSettings = false) }
        playlists.create("Agreed phone", PlaylistType.STANDARD)
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        val before = server.server.requestsTo("/v1/snapshot").size
        playlists.create("Unpushed phone edit", PlaylistType.STANDARD)
        click("Force Pull from Server")
        status("Sync pull complete.")
        absent(QUESTION)
        assertEquals(setOf("Agreed phone", "Unpushed phone edit"), playlists.customPlaylists.first().map { it.name }.toSet())
        assertTrue(server.server.requestsTo("/v1/snapshot").size > before)
        assertTrue(server.namespaces["playlists"].toString().contains("Unpushed phone edit"))
    }
    @Test fun resetServerPullKeepsLocalPlaylistsAndAsksForConfirmation() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncSettings = false) }
        playlists.create("Keep after reset", PlaylistType.STANDARD)
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        server.namespaces["playlists"] = JsonArray(emptyList())
        sync.get().pull()
        status("Sync cancelled: playlist overwrite requires confirmation.")
        assertEquals(listOf("Keep after reset"), playlists.customPlaylists.first().map { it.name })
        status(QUESTION)
        click("Cancel")
        absent(QUESTION)
        click("Force Pull from Server")
        status(QUESTION)
        assertEquals(listOf("Keep after reset"), playlists.customPlaylists.first().map { it.name })
        click("Cancel")
        assertEquals(listOf("Keep after reset"), playlists.customPlaylists.first().map { it.name })
    }


    @Test fun aQuestionFromAnotherDeviceIsAnnouncedAndWaitsInSettings() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncSettings = false) }
        playlists.create("Keep phone after reset", PlaylistType.STANDARD)
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        val socket = server.awaitSocket()
        awaitUntil { sync.get().state.value.realtimeConnected }
        compose.onNodeWithTag("settings_tab_PROVIDERS").performClick()
        compose.onNodeWithTag("tab_PLAYLISTS").performClick()
        server.namespaces["playlists"] = JsonArray(emptyList())
        server.publishFromOtherClient(socket, "playlists")
        status(PAUSED)
        absent(PAUSED)
        absent(QUESTION)
        compose.onNodeWithTag("tab_SEARCH").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(PAUSED).assertDoesNotExist()
        // Settings opens on the tab it was left on.
        compose.onNodeWithTag("tab_SETTINGS").performClick()
        status(QUESTION)
        click("Cancel")
        awaitUntil { !sync.get().state.value.playlistConfirmationRequired }
        assertTrue(sync.get().state.value.playlistSyncPaused)
        compose.onNodeWithTag("tab_PLAYLISTS").performClick()
        compose.onNodeWithTag("tab_SETTINGS").performClick()
        compose.onNodeWithTag("settings_tab_GENERAL").performClick()
        absent(QUESTION)
        click("Force Pull from Server")
        status(QUESTION)
        click("Cancel")
        awaitUntil { !sync.get().state.value.playlistConfirmationRequired }
        assertTrue(sync.get().state.value.playlistSyncPaused)
        compose.onNodeWithTag("tab_PLAYLISTS").performClick()
        compose.onNodeWithTag("tab_SETTINGS").performClick()
        absent(QUESTION)
        click("Force Pull from Server")
        status(QUESTION)
        click("Keep this device's playlists")
        status("Pushed local data to server.")
        absent(QUESTION)
        assertEquals(listOf("Keep phone after reset"), playlists.customPlaylists.first().map { it.name })
        assertTrue(server.namespaces["playlists"].toString().contains("Keep phone after reset"))
        assertFalse(sync.get().state.value.playlistSyncPaused)
    }

    @Test fun unreachableServerReportsExactStatusAndKeepsLocalPlaylist() = runBlocking {
        playlists.create("Offline safe", PlaylistType.STANDARD)
        server.goOffline()
        openSettings()
        click("Connect")
        status("Sync server unavailable.")
        assertEquals(listOf("Offline safe"), playlists.customPlaylists.first().map { it.name })
    }

    @Test fun realtimeOtherClientAddsPlaylistAndChangesNormalizationInUi() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false) }
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        val socket = server.awaitSocket()
        seedServerPlaylist("Desktop arrival")
        server.publishFromOtherClient(socket, "playlists")
        awaitUntil { runBlocking { playlists.customPlaylists.first().any { it.name == "Desktop arrival" } } }
        compose.onNodeWithTag("tab_PLAYLISTS").performClick()
        status("Desktop arrival")
        compose.onNodeWithTag("tab_SETTINGS").performClick()
        server.namespaces["settings"] = buildJsonObject { put("audio_normalization_enabled", true) }
        server.publishFromOtherClient(socket, "settings")
        awaitUntil { engine.get().player.value.normalization }
        selected("Normalize Audio Across Providers")
        awaitUntil { playerPrefs().getBoolean("normalizationEnabled", false) }
    }

    @Test fun normalizationChipPersistsAndUpdatesRealEngineBothWays() = runBlocking {
        openSettings()
        click("Normalize Audio Across Providers")
        awaitUntil { engine.get().player.value.normalization }
        awaitUntil { playerPrefs().getBoolean("normalizationEnabled", false) }
        activity!!.recreate()
        selected("Normalize Audio Across Providers")
        click("Normalize Audio Across Providers")
        awaitUntil { !engine.get().player.value.normalization }
        awaitUntil { !playerPrefs().getBoolean("normalizationEnabled", true) }
    }

    @Test fun localNormalizationChangePushesSettingsOverRealtime() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncPlaylists = false) }
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        server.awaitSocket()
        assertEquals(false, server.namespaces.getValue("settings").jsonObject.getValue("audio_normalization_enabled").jsonPrimitive.boolean)
        click("Normalize Audio Across Providers")
        awaitUntil(6_000, "settings PUT enabling normalization; settings=${server.namespaces["settings"]}") {
            server.namespaces["settings"]?.jsonObject?.get("audio_normalization_enabled")?.jsonPrimitive?.boolean == true
        }
    }

    @Test fun localPlaylistCreationPushesOverRealtime() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncSettings = false) }
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        server.awaitSocket()
        compose.onNodeWithTag("tab_PLAYLISTS").performClick()
        compose.onNodeWithTag("field_new_standard_playlist_name").performTextInput("New phone playlist")
        compose.onNodeWithTag("create_standard_playlist_button").performClick()
        status("New phone playlist")
        awaitUntil(6_000, "playlist PUT containing New phone playlist; wire=${server.server.log.map { it.method + it.path }}") {
            server.namespaces["playlists"].toString().contains("New phone playlist")
        }
    }

    @Test fun trackOnlyWritePushesWithoutTouchingParentPlaylist() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncSettings = false) }
        val playlist = playlists.create("Tracks", PlaylistType.STANDARD)
        playlists.addTrack(playlist.id, server.track(1, "Before edit"))
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        server.awaitSocket()
        awaitUntil { sync.get().state.value.realtimeConnected }
        // Drain initial subscription/socket-open checks behind the 2 s push throttle before the isolated child write.
        kotlinx.coroutines.delay(2_500)
        val dao = database.customPlaylistDao()
        val parent = dao.get(playlist.id)
        withContext(Dispatchers.IO) {
            database.withTransaction {
                database.openHelper.writableDatabase.execSQL("UPDATE playlist_tracks SET title = ? WHERE playlistId = ?", arrayOf("Track-only edit", playlist.id))
            }
        }
        assertEquals(parent, dao.get(playlist.id))
        awaitUntil(6_000, "track-only write must reach sync server") {
            server.namespaces["playlists"].toString().contains("Track-only edit")
        }
    }

    @Test fun sourceOnlyWritePushesWithoutTouchingParentPlaylist() = runBlocking {
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncSettings = false) }
        val first = playlists.create("First", PlaylistType.STANDARD)
        val second = playlists.create("Second", PlaylistType.STANDARD)
        val union = playlists.create("Union", PlaylistType.UNION)
        playlists.replaceUnionSources(union.id, listOf(SourceType.CUSTOM to first.id))
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        server.awaitSocket()
        awaitUntil { sync.get().state.value.realtimeConnected }
        // Drain initial subscription/socket-open checks behind the 2 s push throttle before the isolated child write.
        kotlinx.coroutines.delay(2_500)
        val dao = database.customPlaylistDao()
        val parent = dao.get(union.id)
        withContext(Dispatchers.IO) {
            database.withTransaction {
                database.openHelper.writableDatabase.execSQL("UPDATE union_playlist_sources SET sourcePlaylistId = ? WHERE unionPlaylistId = ?", arrayOf(second.id, union.id))
            }
        }
        assertEquals(parent, dao.get(union.id))
        awaitUntil(6_000, "source-only write must reach sync server") {
            server.namespaces["playlists"]?.jsonArray?.first { it.jsonObject["playlist"]?.jsonObject?.get("id")?.jsonPrimitive?.content == union.id }
                ?.jsonObject?.get("union_sources")?.jsonArray?.single()?.jsonObject?.get("source_playlist_id")?.jsonPrimitive?.content == second.id
        }
    }

    @Test fun otherClientCanReplaceAnExistingLocalPlaylist() = runBlocking {
        playlists.create("Old phone playlist", PlaylistType.STANDARD)
        syncSettings.update { it.copy(syncAppState = false, syncProviderConfiguration = false, syncSettings = false) }
        openSettings()
        click("Connect")
        status("Connected. Pushed local data to server.")
        val socket = server.awaitSocket()
        server.namespaces["playlists"] = AppJson.parseToJsonElement(
            server.namespaces.getValue("playlists").toString().replace("Old phone playlist", "Desktop edited playlist"))
        val before = server.server.requestsTo("/v1/snapshot").size
        server.publishFromOtherClient(socket, "playlists")
        awaitUntil { server.server.requestsTo("/v1/snapshot").size > before }
        awaitUntil { runBlocking { playlists.customPlaylists.first().map { it.name } == listOf("Desktop edited playlist") } }
        compose.onNodeWithTag("tab_PLAYLISTS").performClick()
        status("Desktop edited playlist")
        absent("Old phone playlist")
    }

    @Test fun aiDjTogglesPersistAcrossRecreation() = runBlocking {
        openSettings()
        compose.onNodeWithTag("settings_tab_AI_DJ").performClick()
        click("Enable AI DJ")
        click("Show DJ entries in queue")
        awaitUntil { playerSettings.settings.value.aiDjEnabled && playerSettings.settings.value.showDjEntriesInQueue }
        awaitUntil { playerPrefs().getBoolean("aiDjEnabled", false) && playerPrefs().getBoolean("showDjEntriesInQueue", false) }
        activity!!.recreate()
        selected("Enable AI DJ")
        selected("Show DJ entries in queue")
        click("Enable AI DJ")
        click("Show DJ entries in queue")
        awaitUntil { !playerSettings.settings.value.aiDjEnabled && !playerSettings.settings.value.showDjEntriesInQueue }
        awaitUntil { !playerPrefs().getBoolean("aiDjEnabled", true) && !playerPrefs().getBoolean("showDjEntriesInQueue", true) }
    }

    @Test fun aiDjUnauthorizedCatalogExplainsTokenAndLogsCanBeCleared(): Unit = runBlocking {
        server.server.json("GET", "/v1/dj-voice-models", 401) { "{}" }
        openSettings()
        compose.onNodeWithTag("settings_tab_AI_DJ").performClick()
        click("Enable AI DJ")
        status("Sync server rejected the auth token. Check the Sync Auth Token setting.")
        assertTrue(server.server.requestsTo("/v1/dj-voice-models").isNotEmpty())
        awaitUntil { dj.get().logs.value.isNotEmpty() }
        click("Enable AI DJ") // Collapse voice controls, keeping logs visible.
        click("Clear logs")
        status("No AI DJ logs yet.")
        assertTrue(dj.get().logs.value.isEmpty())
        compose.onNodeWithText("Clear logs").assertIsNotEnabled()
    }

    @Test fun selectedServerDjVoicePlaysBetweenCustomSongsAndPostsPassageReceipt() = runBlocking {
        server.server.json("GET", "/v1/dj-voice-models") {
            """{"default_id":"standard","voices":[{"id":"standard","name":"Standard"},{"id":"studio","name":"Studio"}]}"""
        }
        server.server.json("GET", "/v1/dj-passages") {
            """{"status":"ok","passages":[{"chunk_id":42,"text":"This song was recorded in a studio.","source":"Test archive"}]}"""
        }
        server.server.route("POST", "/v1/dj-breaks") {
            MockResponse().setHeader("Content-Type", "audio/wav").setBody(Buffer().write(breakWave()))
        }
        server.server.route("POST", "/v1/dj-passages/played") { MockResponse().setResponseCode(204) }
        val songs = (1..10).map { server.track(it, "DJ song $it", 3_000) }
        engine.get().awaitRestored()
        openSettings()
        compose.onNodeWithTag("settings_tab_AI_DJ").performClick()
        click("Enable AI DJ")
        click("Show DJ entries in queue")
        status("Selected voice: Standard")
        click("Studio")
        status("Selected voice: Studio")
        onMain { engine.get().setQueue(songs, autoPlay = false) }
        awaitUntil(30_000, "remote WAV normalized and ready; logs=${dj.get().logs.value}") { dj.get().preparationStatus.value == PreparationStatus.READY }
        val request = server.server.requestsTo("/v1/dj-breaks", "POST").single()
        val breakRequest = AppJson.parseToJsonElement(request.body).jsonObject
        assertEquals("studio", breakRequest.getValue("voice_id").jsonPrimitive.content)
        val targetTitle = breakRequest.getValue("title").jsonPrimitive.content
        assertTrue(targetTitle in songs.map { it.title })
        assertEquals("Bearer settings-token", request.headers["Authorization"])
        compose.onNodeWithTag("tab_NOW_PLAYING").performClick()
        // The DJ entry is inserted into the queue asynchronously after preparation; scroll once it exists.
        compose.waitUntil(30_000) {
            runCatching { compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("AnyPlayer DJ")) }.isSuccess
        }
        status("AnyPlayer DJ")
        controller = Device.connectController()
        onMain { controller!!.play() }
        awaitUntil(40_000, "DJ break plays; logs=${dj.get().logs.value}") { engine.get().player.value.activeBreak != null }
        val before = engine.get().queue.value.current!!.track
        assertEquals(songs[songs.indexOfFirst { it.title == targetTitle } - 1].id, before.id)
        awaitUntil { onMain { controller!!.mediaMetadata.title?.toString() == "AnyPlayer DJ" } }
        val receipt = server.server.awaitRequest { it.method == "POST" && it.path == "/v1/dj-passages/played" }
        val receiptBody = AppJson.parseToJsonElement(receipt.body).jsonObject
        assertEquals(listOf(42), receiptBody.getValue("chunk_ids").jsonArray.map { it.jsonPrimitive.int })
        assertTrue(receiptBody.getValue("event_id").jsonPrimitive.content.isNotBlank())
        awaitUntil(30_000) { engine.get().player.value.activeBreak == null && engine.get().queue.value.current?.track?.title == targetTitle }
        awaitUntil { onMain { controller!!.mediaMetadata.title?.toString() == targetTitle } }
        assertTrue(engine.get().player.value.playRequested)
    }

    // Speech normalization correctly discards all-silent input; use audible PCM, not the song fixture.
    private fun breakWave(): ByteArray = Audio.silentWav(6_000).also { bytes ->
        val pcm = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (sample in 0 until (bytes.size - 44) / 2) {
            pcm.putShort(44 + sample * 2, (8_000 * kotlin.math.sin(2 * Math.PI * 440 * sample / 8_000)).toInt().toShort())
        }
    }

    private fun openSettings() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.onNodeWithTag("tab_SETTINGS").performClick()
        status("Sync Server Target")
    }

    private fun click(text: String) {
        val node = compose.onNodeWithText(text)
        if (!node.isDisplayed()) node.performScrollTo()
        node.performClick()
    }
    private fun status(text: String) {
        compose.waitUntil(30_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(text)[0].assertExists()
    }
    private fun selected(text: String) {
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasText(text) and isSelected()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text).performScrollTo().assertIsSelected()
    }

    private fun absent(text: String) {
        compose.waitUntil(30_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText(text).assertDoesNotExist()
    }

    private fun playerPrefs() = Device.context.getSharedPreferences("player_settings", Context.MODE_PRIVATE)

    /** Server-only playlist: built directly as sync JSON so seeding never mutates (and auto-pushes) local Room. */
    private fun seedServerPlaylist(name: String) {
        val now = System.currentTimeMillis() / 1_000
        server.namespaces["playlists"] = buildJsonArray {
            addJsonObject {
                putJsonObject("playlist") {
                    put("id", java.util.UUID.randomUUID().toString()); put("name", name)
                    put("created_at", now); put("updated_at", now); put("track_count", 0)
                    put("playlist_type", "standard"); put("is_distinct", false)
                }
                putJsonArray("tracks") {}
                putJsonArray("union_sources") {}
            }
        }
    }

    private companion object {
        const val QUESTION = "Which playlists do you want to keep?"
        const val PAUSED = "Playlist sync is paused. Open Settings to choose which playlists to keep."
    }
}
