package com.anyplayer.android.dj

import com.anyplayer.android.core.model.BreakOverlay
import com.anyplayer.android.core.model.BreakSchedule
import com.anyplayer.android.data.settings.PlayerSettings
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DjBreakStateTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun saved(overlay: BreakOverlay? = null, lead: Boolean = overlay != null): SavedBreak {
        val voice = temporary.newFile().apply { writeText("voice") }
        val leadFile = if (lead) temporary.newFile().apply { writeText("lead") } else null
        return SavedBreak("break", 3, 2, Passages(emptyList()), AudioKey("track", listOf(1)), voice.absolutePath,
            leadFile?.absolutePath, overlay?.copy(voiceUri = voice.toURI().toString()),
            BreakShape(short = false, overPrevious = overlay != null && overlay.preRollMs > 0, overNext = overlay != null, voiceMs = 8_000))
    }
    private val talkOver = BreakOverlay(3, "", 8_000, 2_000, duckPercent = 30, previousUid = 2, preRollMs = 1_950)

    @Test fun `a ready break for the same songs plays as saved`() {
        val ready = saved(talkOver)
        val decision = restoreDecision(ready, 3, 2, PlayerSettings(djTalkOverSongVolume = 30)) as Restore.Play
        assertEquals(ready.overlay, decision.overlay)
        assertEquals(File(ready.leadPath!!).toURI().toString(), decision.audioUri)
    }

    @Test fun `a break moved to another song, after another song or with missing audio is discarded`() {
        val settings = PlayerSettings()
        assertEquals(Restore.Discard, restoreDecision(saved(), 4, 2, settings))
        assertEquals(Restore.Discard, restoreDecision(saved(), 3, 9, settings))
        val gone = saved().also { File(it.voicePath).delete() }
        assertEquals(Restore.Discard, restoreDecision(gone, 3, 2, settings))
        val leadGone = saved(talkOver).also { File(it.leadPath!!).delete() }
        assertEquals(Restore.Discard, restoreDecision(leadGone, 3, 2, settings))
    }

    @Test fun `talk-overs follow the current settings`() {
        // Song volume changed since the break was made.
        val louder = restoreDecision(saved(talkOver), 3, 2, PlayerSettings(djTalkOverSongVolume = 50)) as Restore.Play
        assertEquals(50, louder.overlay!!.duckPercent)
        // Talk-overs turned off: plays the voice as a normal break, with no overlay.
        val noBlend = saved(talkOver.copy(preRollMs = 0))
        val plain = restoreDecision(noBlend, 3, 2, PlayerSettings(djBlendIntros = false)) as Restore.Play
        assertNull(plain.overlay)
        assertEquals(File(noBlend.voicePath).toURI().toString(), plain.audioUri)
        // A head start over the previous song's fade after fade talk-overs were turned off.
        assertEquals(Restore.Discard, restoreDecision(saved(talkOver), 3, 2, PlayerSettings(djTalkOverFades = false)))
    }

    @Test fun `state survives a write and read and a damaged file reads as nothing`() {
        val file = File(temporary.root, "state.json")
        val state = SavedDjState(BreakSchedule(enabled = true, songsUntilBreak = 2, anchorOrderPos = 4, orderVersion = 7, targetUid = 3),
            saved(talkOver))
        DjStateFile(file).write(state)
        assertEquals(state, DjStateFile(file).read())
        file.writeText("{not json")
        assertNull(DjStateFile(file).read())
    }
}
