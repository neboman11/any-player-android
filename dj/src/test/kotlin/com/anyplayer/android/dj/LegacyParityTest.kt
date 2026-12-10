package com.anyplayer.android.dj

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class LegacyParityTest {
    @Test fun `DSP output matches ported legacy golden sample for sample`() {
        for (rate in listOf(16_000, 24_000, 48_000)) for (level in listOf(0.5f, 1f, 2f)) {
            val input = FloatArray(rate / 10) { i -> if (i < 100 || i > rate / 10 - 100) 0f else
                (0.3 * sin(2 * PI * 173 * i / rate) + 0.08 * sin(2 * PI * 2791 * i / rate)).toFloat() }
            val golden = LegacyVoiceProcessor.process(input, rate, level)
            val actual = VoiceProcessor.process(input, rate, level)
            assertArrayEquals("rate=$rate level=$level", golden, actual, 1e-7f)
        }
    }

    @Test fun `lookahead preserves output for clips shorter than its window and peaks near the tail`() {
        val rate = 48_000
        for (length in listOf(48, rate * 2)) {
            val input = FloatArray(length) { i ->
                if (i % 541 < 2 || i >= length - 2) 0.95f else (0.12 * sin(2 * PI * 173 * i / rate)).toFloat()
            }
            assertArrayEquals(
                "length=$length",
                LegacyVoiceProcessor.process(input, rate, 2f),
                VoiceProcessor.process(input, rate, 2f),
                1e-7f,
            )
        }
    }
    @Test fun `diagnostics ring caps at two hundred and honors debug flag`() {
        val logs = DjDiagnostics()
        logs.log("Backend", "debug-only", debug = true); assertTrue(logs.entries.value.isEmpty())
        logs.setDebugLogging(true); logs.log("Backend", "debug-only", debug = true)
        assertEquals(1, logs.entries.value.size)
        repeat(210) { logs.log("DjTest", "$it") }
        assertEquals(200, logs.entries.value.size); assertEquals("10", logs.entries.value.first().message)
        logs.clear(); assertTrue(logs.entries.value.isEmpty())
    }
}
