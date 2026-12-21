package com.anyplayer.android.dj

import android.content.Context
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.settings.*
import com.anyplayer.android.playback.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.*

@OptIn(ExperimentalCoroutinesApi::class)
class DjLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private class PlayerPrefs : PlayerSettingsStore {
        override val settings = MutableStateFlow(PlayerSettings(aiDjEnabled = true))
        override suspend fun awaitLoaded() = settings.value
        override fun update(transform: (PlayerSettings) -> PlayerSettings) { settings.value = transform(settings.value) }
    }
    private class DjPrefs : DjSettingsStore {
        override val settings = MutableStateFlow(DjSettings())
        var failWrites = false
        override suspend fun awaitLoaded() = settings.value
        override suspend fun update(transform: (DjSettings) -> DjSettings) {
            if (failWrites) throw IOException("prefs disk full")
            settings.value = transform(settings.value)
        }
    }

    @Test fun `startup reclaims removed on-device model and voice files but keeps passages`() = runTest {
        val files = temporary.root
        File(files, "dj_models/gemma/1.task").apply { parentFile!!.mkdirs(); writeText("model") }
        File(files, "dj_tts/voice/active-voice.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        File(files, "dj_filler/stale.wav").apply { parentFile!!.mkdirs(); writeText("wav") }
        val context = mock(Context::class.java)
        `when`(context.filesDir).thenReturn(files)
        val engine = mock(PlaybackEngine::class.java)
        val events = MutableSharedFlow<EngineEvent>()
        `when`(engine.queue).thenReturn(MutableStateFlow(QueueState()))
        `when`(engine.player).thenReturn(MutableStateFlow(PlayerState()))
        `when`(engine.events).thenReturn(events)
        DjCoordinator(context, engine, PlayerPrefs(), mock(PassageRepository::class.java),
            mock(RemoteBreakGenerator::class.java), mock(IntroRepository::class.java), DjDiagnostics(), backgroundScope)
        events.subscriptionCount.first { it > 0 }
        assertFalse(File(files, "dj_models").exists())
        assertFalse(File(files, "dj_tts").exists())
        assertTrue(File(files, "dj_filler").isDirectory)
        assertFalse(File(files, "dj_filler/stale.wav").exists())
    }

    private fun song(uid: Long) = QueueEntry(uid, Track("t$uid", "Song $uid", "Artist", url = "https://music/$uid", source = SourceType.JELLYFIN))
    /** Starts a coordinator over a 4-song queue paused on the first song, with [state] saved by the last run. */
    private suspend fun TestScope.restart(files: File, state: SavedDjState?): Pair<PlaybackEngine, CompletableDeferred<PendingBreak>> {
        File(files, "dj_filler").mkdirs()
        state?.let { DjStateFile(File(files, "dj_filler/state.json")).write(it) }
        val context = mock(Context::class.java)
        `when`(context.filesDir).thenReturn(files)
        val engine = mock(PlaybackEngine::class.java)
        val events = MutableSharedFlow<EngineEvent>()
        val entries = (1L..4L).map(::song)
        `when`(engine.queue).thenReturn(MutableStateFlow(QueueState(entries, entries.indices.toList(), cursor = 0, contentVersion = 7)))
        `when`(engine.player).thenReturn(MutableStateFlow(PlayerState()))
        `when`(engine.events).thenReturn(events)
        val handed = CompletableDeferred<PendingBreak>()
        doAnswer { invocation -> invocation.getArgument<PendingBreak?>(0)?.let(handed::complete); null }
            .`when`(engine).setPendingBreak(any())
        DjCoordinator(context, engine, PlayerPrefs(), mock(PassageRepository::class.java),
            mock(RemoteBreakGenerator::class.java), mock(IntroRepository::class.java), DjDiagnostics(), backgroundScope)
        events.subscriptionCount.first { it > 0 }
        return engine to handed
    }
    private val schedule = BreakSchedule(enabled = true, songsUntilBreak = 1, anchorOrderPos = 0, orderVersion = 7, targetUid = 3)
    private fun ready(files: File, targetUid: Long, previousUid: Long): SavedBreak {
        val voice = File(files, "dj_filler/b.wav").apply { writeText("voice") }
        val lead = File(files, "dj_filler/b-lead.wav").apply { writeText("lead") }
        val overlay = BreakOverlay(targetUid, voice.toURI().toString(), 8_000, 2_000, DEFAULT_TALK_OVER_SONG_VOLUME, previousUid, 1_950)
        return SavedBreak("b", targetUid, previousUid, Passages(emptyList()), AudioKey("t$targetUid", listOf(1)),
            voice.absolutePath, lead.absolutePath, overlay, BreakShape(false, true, true, 8_000), System.currentTimeMillis())
    }

    @Test fun `a break ready before a restart is handed back to playback before the same song`() = runTest {
        val files = temporary.root
        File(files, "dj_filler").mkdirs()
        val saved = ready(files, targetUid = 3, previousUid = 2)
        restart(files, SavedDjState(schedule, saved)).second.await().let { handed ->
            assertEquals(PendingBreak(3, "b", File(saved.leadPath!!).toURI().toString(), saved.overlay), handed)
        }
        assertTrue(File(saved.voicePath).isFile)
        assertTrue(File(saved.leadPath!!).isFile)
    }

    @Test fun `a saved break that no longer fits its song is deleted`() = runTest {
        val files = temporary.root
        File(files, "dj_filler").mkdirs()
        // Saved for after song 1, but song 2 now plays first.
        val saved = ready(files, targetUid = 3, previousUid = 1)
        val (engine, handed) = restart(files, SavedDjState(schedule, saved))
        withContext(Dispatchers.Default) { while (File(saved.voicePath).exists()) delay(10) }
        assertFalse(File(saved.leadPath!!).exists())
        assertFalse(handed.isCompleted)
        verify(engine, never()).setPendingBreak(argThat { it?.breakId == "b" })
    }

    @Test fun `persisted voice selection failures are logged not uncaught`() = runTest {
        val voices = mock(VoiceCatalog::class.java)
        `when`(voices.catalog).thenReturn(MutableStateFlow(VoiceCatalogState(items = listOf(DjVoice("voice", "Voice")))))
        val coordinator = mock(DjCoordinator::class.java)
        `when`(coordinator.songsAway).thenReturn(MutableStateFlow(null))
        `when`(coordinator.preparationStatus).thenReturn(MutableStateFlow(PreparationStatus.NOT_STARTED))
        val prefs = DjPrefs().apply { failWrites = true }
        val logs = DjDiagnostics()
        val controller = DefaultDjController(PlayerPrefs(), prefs, coordinator, voices, mock(IntroRepository::class.java), logs, backgroundScope)
        runCurrent()
        controller.selectVoice("voice")
        controller.setVoiceLevel(1.5f)
        runCurrent()
        assertEquals(2, logs.entries.value.size)
        assertTrue(logs.entries.value.all { it.message.startsWith("DJ action failed") })
    }
}
