package com.anyplayer.android.playback.backend

import com.anyplayer.android.core.model.BreakOverlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BreakOverlayPlaybackTest {
    private val overlay = BreakOverlay(targetUid = 42, voiceUri = "file:///voice.wav", voiceMs = 6_000, leadMs = 4_000, duckPercent = 30)

    @Test fun voiceUsesBreakPositionAndContinuesFromLeadOnTargetSong() {
        assertEquals(2_000L, overlayVoicePositionMs("break", overlay, ItemKey.Break("break"), 2_000))
        assertEquals(4_000L, overlayVoicePositionMs("break", overlay, ItemKey.Song(42), 0))
        assertEquals(6_000L, overlayVoicePositionMs("break", overlay, ItemKey.Song(42), 2_000))
    }

    @Test fun unrelatedItemsDoNotContinueTheVoice() {
        assertNull(overlayVoicePositionMs("break", overlay, ItemKey.Break("other"), 0))
        assertNull(overlayVoicePositionMs("break", overlay, ItemKey.Song(43), 0))
        assertNull(overlayVoicePositionMs("break", overlay, null, 0))
    }

    @Test fun onlyExplicitSeeksCanRewindVoicePastTheDriftTolerance() {
        assertFalse(shouldSeekOverlayVoice(targetMs = 4_000, voiceMs = 4_500, allowRewind = false))
        assertTrue(shouldSeekOverlayVoice(targetMs = 4_000, voiceMs = 4_500, allowRewind = true))
        assertFalse(shouldSeekOverlayVoice(targetMs = 4_000, voiceMs = 3_900, allowRewind = true))
        assertTrue(shouldSeekOverlayVoice(targetMs = 4_000, voiceMs = 3_700, allowRewind = false))
    }

    @Test fun mainVolumeDucksRelativeToUserVolumeThenRampsLinearly() {
        assertEquals(0.24f, overlayMainVolume(0.8f, 30, 0f), 0.0001f)
        assertEquals(0.52f, overlayMainVolume(0.8f, 30, 0.5f), 0.0001f)
        assertEquals(0.8f, overlayMainVolume(0.8f, 30, 1f), 0.0001f)
    }
}
