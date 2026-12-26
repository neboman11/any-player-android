package com.anyplayer.android.playback.backend

import com.anyplayer.android.core.model.BreakOverlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BreakOverlayPlaybackTest {
    private val overlay = BreakOverlay(targetUid = 42, voiceUri = "file:///voice.wav", voiceMs = 6_000, leadMs = 4_000, duckPercent = 30)

    /** Starts 3 s before the end of song 7, halfway through its fade-out; 50 ms of silence follow. */
    private val preRolled = overlay.copy(leadMs = 3_050, previousUid = 7, preRollMs = 3_000)

    @Test fun voiceUsesBreakPositionAndContinuesFromLeadOnTargetSong() {
        assertEquals(2_000L, overlayVoicePositionMs("break", overlay, ItemKey.Break("break"), 2_000, 0))
        assertEquals(4_000L, overlayVoicePositionMs("break", overlay, ItemKey.Song(42), 0, 0))
        assertEquals(6_000L, overlayVoicePositionMs("break", overlay, ItemKey.Song(42), 2_000, 0))
    }

    @Test fun unrelatedItemsDoNotContinueTheVoice() {
        assertNull(overlayVoicePositionMs("break", overlay, ItemKey.Break("other"), 0, 0))
        assertNull(overlayVoicePositionMs("break", overlay, ItemKey.Song(43), 0, 0))
        assertNull(overlayVoicePositionMs("break", overlay, null, 0, 0))
        // Without a head start the song before the break never carries the voice.
        assertNull(overlayVoicePositionMs("break", overlay.copy(previousUid = 7), ItemKey.Song(7), 59_000, 60_000))
    }

    @Test fun preRolledVoiceStartsItsHeadStartBeforeThePreviousSongEnds() {
        assertNull(overlayVoicePositionMs("break", preRolled, ItemKey.Song(7), 56_999, 60_000))
        assertEquals(0L, overlayVoicePositionMs("break", preRolled, ItemKey.Song(7), 57_000, 60_000))
        assertEquals(2_500L, overlayVoicePositionMs("break", preRolled, ItemKey.Song(7), 59_500, 60_000))
        // An unknown duration can't place the head start.
        assertNull(overlayVoicePositionMs("break", preRolled, ItemKey.Song(7), 59_500, 0))
        // The target keeps its timing whether or not the head start played.
        assertEquals(3_550L, overlayVoicePositionMs("break", preRolled, ItemKey.Song(42), 500, 0))
    }

    @Test fun headStartCountsBackFromTheSkippedTrailingSilence() {
        // 2 s of silence at the end of the 60 s song is skipped, so the music ends at 58 s.
        val trimmed = preRolled.copy(trimMs = 2_000)
        assertNull(overlayVoicePositionMs("break", trimmed, ItemKey.Song(7), 54_999, 60_000))
        assertEquals(0L, overlayVoicePositionMs("break", trimmed, ItemKey.Song(7), 55_000, 60_000))
        assertEquals(2_900L, overlayVoicePositionMs("break", trimmed, ItemKey.Song(7), 57_900, 60_000))
        // If the silence plays anyway, the voice waits at the end of its head start instead of
        // running ahead of the next song's intro.
        assertEquals(3_000L, overlayVoicePositionMs("break", trimmed, ItemKey.Song(7), 59_500, 60_000))
    }

    @Test fun breakItemContinuesWhereThePreRolledVoiceIs() {
        // Natural end of the fade: the break item jumps to the voice's position.
        assertEquals(2_990L, preRollHandoffMs(preRolled, voicePositionMs = 2_990, breakPositionMs = 0))
        // A voice that already finished still takes up its whole head start.
        assertEquals(3_000L, preRollHandoffMs(preRolled, voicePositionMs = null, breakPositionMs = 0))
        // Already in step (e.g. after the jump itself): no further seek.
        assertNull(preRollHandoffMs(preRolled, voicePositionMs = 3_000, breakPositionMs = 2_900))
        // Never past the end of the silent item.
        assertEquals(3_049L, preRollHandoffMs(preRolled, voicePositionMs = 3_400, breakPositionMs = 0))
    }

    @Test fun aLateVoiceDropsHeadStartOnlyAsFarAsTheVocalsAllow() {
        val slack = preRolled.copy(slackMs = 2_000)
        assertEquals(0L, lateStartMs(slack, scheduledMs = 20, onBreakItem = false))
        assertEquals(1_200L, lateStartMs(slack, scheduledMs = 1_200, onBreakItem = false))
        // Too late to start over the previous song: wait for the break item, entered 2 s in.
        assertNull(lateStartMs(slack, scheduledMs = 2_500, onBreakItem = false))
        assertEquals(2_000L, lateStartMs(slack, scheduledMs = 0, onBreakItem = true))
        // A full break has no slack: the song waits for the whole voice.
        assertEquals(0L, lateStartMs(preRolled, scheduledMs = 0, onBreakItem = true))
        // The break item picks a late voice up where the head start would be.
        assertEquals(2_990L, preRollHandoffMs(slack, voicePositionMs = 1_790, breakPositionMs = 0, lateMs = 1_200))
    }

    @Test fun seeksMoveTheVoiceOnlyPastTheDriftTolerance() {
        assertTrue(voiceDrifted(targetMs = 4_000, voiceMs = 4_500))
        assertFalse(voiceDrifted(targetMs = 4_000, voiceMs = 3_900))
        assertTrue(voiceDrifted(targetMs = 4_000, voiceMs = 3_700))
    }

    @Test fun aLaggingVoiceMovesItsScheduleInsteadOfLosingWords() {
        val slack = preRolled.copy(slackMs = 1_000)
        fun on(key: ItemKey, lagMs: Long, lateMs: Long = 0, mayHold: Boolean = true) = catchUp(slack, key, lagMs, lateMs, mayHold)
        assertEquals(CatchUp(), on(ItemKey.Song(7), 150))
        // Room before the vocals: it just ends later. Without room, the break item picks it up where it is.
        assertEquals(CatchUp(absorbMs = 600), on(ItemKey.Song(7), 600))
        assertEquals(CatchUp(absorbMs = 200), on(ItemKey.Song(7), 900, lateMs = 800))
        // On the break item the silence waits for what the slack can't take, but not forever.
        assertEquals(CatchUp(absorbMs = 200, holdMs = 700), on(ItemKey.Break("break"), 900, lateMs = 800))
        assertEquals(CatchUp(absorbMs = 200), on(ItemKey.Break("break"), 900, lateMs = 800, mayHold = false))
        // Over the intro up to 1 s fits the margin before the vocals; more would talk over them.
        assertEquals(CatchUp(), on(ItemKey.Song(42), 1_000))
        assertEquals(CatchUp(skipVoice = true), on(ItemKey.Song(42), 1_001))
    }

    @Test fun mainVolumeDucksRelativeToUserVolumeThenRampsLinearly() {
        assertEquals(0.24f, overlayMainVolume(0.8f, 30, 0f), 0.0001f)
        assertEquals(0.52f, overlayMainVolume(0.8f, 30, 0.5f), 0.0001f)
        assertEquals(0.8f, overlayMainVolume(0.8f, 30, 1f), 0.0001f)
    }
}
