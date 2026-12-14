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
    }

    @Test fun `short instrumental openings get a normal break`() {
        assertNull(talkOverWindowMs(6_499))
        assertEquals(5_000L, talkOverWindowMs(6_500))
        assertNull(planOverlay(2_000, 6_499))
        assertEquals(60_000L, talkOverWindowMs(90_000))
    }
}
