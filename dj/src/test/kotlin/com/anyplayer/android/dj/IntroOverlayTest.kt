package com.anyplayer.android.dj

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IntroOverlayTest {
    @Test fun `voice starts with the song and must end before the vocal safety gap`() {
        // Song starts 50 ms into the voice; the voice must end 1.5 s before vocals at 12 s.
        assertEquals(50L, planOverlay(10_550, 12_000))
        assertNull(planOverlay(10_551, 12_000))
        assertEquals(50L, planOverlay(2_000, 12_000))
        assertNull(planOverlay(2_000, 6_499))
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
