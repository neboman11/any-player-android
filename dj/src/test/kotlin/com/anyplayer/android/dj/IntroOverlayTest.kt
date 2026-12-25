package com.anyplayer.android.dj

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IntroOverlayTest {
    @Test fun `voice starts with the song and must end before the vocal safety gap`() {
        // Song starts 50 ms into the voice; the voice must end 1.5 s before vocals at 12 s.
        assertEquals(OverlayPlan(50, 0, talkOver = true), planOverlay(10_550, 12_000, 0))
        assertNull(planOverlay(10_551, 12_000, 0))
        assertEquals(OverlayPlan(50, 0, talkOver = true), planOverlay(2_000, 12_000, 0))
        assertNull(planOverlay(2_000, 6_499, 0))
    }

    @Test fun `a fade-out head start lengthens the talk-over by the same amount`() {
        // Voice starts 4 s before the previous song ends, so the song starts 4.05 s into it.
        assertEquals(OverlayPlan(4_050, 4_000, talkOver = true), planOverlay(14_550, 12_000, 4_000))
        // Too long for the intro: still starts in the fade-out, as a full break that the song follows.
        assertEquals(OverlayPlan(14_551, 4_000, talkOver = false), planOverlay(14_551, 12_000, 4_000))
        assertEquals(OverlayPlan(20_000, 4_000, talkOver = false), planOverlay(20_000, null, 4_000))
        assertNull(planOverlay(20_000, null, 0))
    }

    @Test fun `a talk-over starts a short way into an available fade-out, or earlier only when it must`() {
        // 8.2 s voice, vocals at 7.7 s, 6.5 s of fade: 1.95 s would do, but it still bridges 3 s of the fade.
        // Skipping the previous song may drop 1.05 s of that: the voice then ends exactly 1.5 s before the vocals.
        assertEquals(OverlayPlan(3_050, 3_000, talkOver = true, slackMs = 1_050), planOverlay(8_200, 7_700, 6_500))
        // 5.1 s voice, vocals at 64.2 s, 2.5 s of fade: fits the intro alone but still starts over the fade.
        assertEquals(OverlayPlan(2_550, 2_500, talkOver = true, slackMs = 2_500), planOverlay(5_100, 64_200, 2_500))
        // A short voice spends at most half of itself over the fade.
        assertEquals(OverlayPlan(1_550, 1_500, talkOver = true, slackMs = 1_500), planOverlay(3_000, 12_000, 8_000))
        // A long voice and a late vocal need more than 3 s of the fade.
        assertEquals(OverlayPlan(5_050, 5_000, talkOver = true), planOverlay(15_550, 12_000, 6_500))
    }

    @Test fun `the head start counts toward the talk-over window`() {
        // Vocals at 8 s leave 6.5 s; a 4 s head start makes that 10.5 s, enough for an informational talk-over.
        assertEquals(10_500L, talkOverWindowMs(8_000, 10_000, fullBreakPercent = 100, roll = 0, preRollMs = 4_000))
        // Vocals at 2 s leave no intro room, but a 6 s head start alone fits a short fill.
        assertEquals(6_500L, talkOverWindowMs(2_000, 10_000, fullBreakPercent = 0, roll = 0, preRollMs = 6_000))
    }

    @Test fun `intros with enough room always get an informational talk-over`() {
        // 10 s minimum: vocals at 11.5 s leave exactly 10 s, even when every short fill would become a full break.
        assertEquals(10_000L, talkOverWindowMs(11_500, 10_000, fullBreakPercent = 100, roll = 99))
        assertEquals(60_000L, talkOverWindowMs(90_000, 10_000, fullBreakPercent = 100, roll = 0))
    }

    @Test fun `shorter intros get a short fill only when the roll clears the full-break percent`() {
        // 75 %: rolls 0..74 play a full break, 75..99 a short fill sized to the room.
        assertNull(talkOverWindowMs(11_499, 10_000, fullBreakPercent = 75, roll = 74))
        assertEquals(9_999L, talkOverWindowMs(11_499, 10_000, fullBreakPercent = 75, roll = 75))
        assertNull(talkOverWindowMs(8_000, 10_000, fullBreakPercent = 100, roll = 99))
        assertEquals(6_500L, talkOverWindowMs(8_000, 10_000, fullBreakPercent = 0, roll = 0))
    }

    @Test fun `intros under the short-fill floor always get a full break`() {
        assertNull(talkOverWindowMs(6_499, 5_000, fullBreakPercent = 0, roll = 99))
        assertEquals(5_000L, talkOverWindowMs(6_500, 5_000, fullBreakPercent = 100, roll = 0))
    }
}
