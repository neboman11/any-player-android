package com.anyplayer.android.dj

import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.settings.DjSettings
import com.anyplayer.android.data.settings.DjSettingsStore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteBreakGeneratorTest {
    @get:Rule val temporary = TemporaryFolder()
    private val server = MockWebServer()
    private val logs = DjDiagnostics()
    private class Prefs : DjSettingsStore {
        override val settings = MutableStateFlow(DjSettings(selectedVoiceId = "amy"))
        override suspend fun awaitLoaded() = settings.value
        override suspend fun update(transform: (DjSettings) -> DjSettings) { settings.value = transform(settings.value) }
    }
    private lateinit var generator: RemoteBreakGenerator
    private val track = Track("id", "Song", "Artist", source = SourceType.CUSTOM)
    private val passages = Passages(listOf(Passage(7, "Recorded in 1990.", "wikipedia-en")))
    @Before fun setup() {
        server.start()
        generator = RemoteBreakGenerator(OkHttpClient(), FakeSync(server.url("/").toString()), Prefs(), logs) {
            ZonedDateTime.of(2026, 12, 13, 19, 42, 0, 0, ZoneId.of("America/Chicago"))
        }
    }
    @After fun close() { server.shutdown() }

    /** Interleaved stereo float WAV with an extensible header and an odd-sized chunk before data. */
    private fun stereoFloatWave(rate: Int, seconds: Double): ByteArray {
        val frames = (rate * seconds).toInt()
        val data = frames * 2 * 4
        val buffer = ByteBuffer.allocate(12 + 8 + 40 + 8 + 4 + 8 + data).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(buffer.capacity() - 8).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(40).putShort(0xFFFE.toShort()).putShort(2).putInt(rate).putInt(rate * 8)
            .putShort(8).putShort(32).putShort(22).putShort(32).putInt(3).putShort(3).put(ByteArray(14))
        buffer.put("LIST".toByteArray()).putInt(3).put(byteArrayOf(1, 2, 3, 0))
        buffer.put("data".toByteArray()).putInt(data)
        for (i in 0 until frames) {
            val s = if (i < rate / 10) 0f else (0.4 * sin(2 * PI * 220 * i / rate)).toFloat()
            buffer.putFloat(s).putFloat(s)
        }
        return buffer.array()
    }

    @Test fun `server wave is decoded, leveled and written as mono PCM16`() = runBlocking {
        server.enqueue(MockResponse().setBody(Buffer().write(stereoFloatWave(24_000, 1.0))))
        val file = temporary.newFile("break.wav")
        assertTrue(generator.generate(track, passages, file))
        val request = server.takeRequest()
        assertEquals("/v1/dj-breaks", request.path)
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"voice_id\":\"amy\""))
        // Seconds are always present (RFC 3339), with the phone's offset.
        assertTrue(body.contains("\"local_time\":\"2026-12-13T19:42:00-06:00\""))
        assertFalse(body.contains("max_seconds"))
        assertFalse(body.contains("previous"))
        server.enqueue(MockResponse().setBody(Buffer().write(stereoFloatWave(24_000, 1.0))))
        assertTrue(generator.generate(track, passages, temporary.newFile("full.wav"),
            previous = RemoteBreakGenerator.Previous(track.copy(title = "Before"), Passages(listOf(Passage(9, "A demo.", "genius"))))))
        assertTrue(server.takeRequest().body.readUtf8().contains(
            "\"previous\":{\"title\":\"Before\",\"artist\":\"Artist\",\"passages\":[{\"chunk_id\":9,\"text\":\"A demo.\",\"source\":\"genius\"}]}"))
        server.enqueue(MockResponse().setBody(Buffer().write(stereoFloatWave(24_000, 1.0))))
        assertTrue(generator.generate(track, passages, temporary.newFile("short.wav"), 8.5f))
        assertTrue(server.takeRequest().body.readUtf8().contains("\"max_seconds\":8.5"))
        val decoded = Wav.decode(file.readBytes())
        assertEquals(24_000, decoded.sampleRate)
        val loudness = VoiceProcessor.integratedLoudness(DoubleArray(decoded.samples.size) { decoded.samples[it].toDouble() }, 24_000.0)
        assertEquals(VoiceProcessor.TARGET_LUFS, loudness, 1.5)
        val header = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, header.getShort(22).toInt()) // mono
        assertEquals(16, header.getShort(34).toInt())
    }

    @Test fun `fact-check rejection and undecodable audio fail without leaving output`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setBody("not a wave"))
        val file = temporary.root.resolve("break.wav")
        assertFalse(generator.generate(track, passages, file))
        assertFalse(generator.generate(track, passages, file))
        assertFalse(file.exists())
        assertEquals(listOf("Server fact-check rejected script", "Server audio could not be decoded: IllegalArgumentException"),
            logs.entries.value.map { it.message })
    }

    @Test fun `wav duration rounds up a partial millisecond to preserve the vocal safety gap`() {
        val file = temporary.newFile("voice.wav")
        file.writeBytes(Wav.encodePcm16(FloatArray(8001), 8000))
        assertEquals(1001L, Wav.durationMs(file))
    }

    @Test fun `pcm16 round trip stays within one quantization step`() {
        val samples = FloatArray(1000) { (0.9 * sin(it / 10.0)).toFloat() }
        val decoded = Wav.decode(Wav.encodePcm16(samples, 16_000))
        assertEquals(16_000, decoded.sampleRate)
        assertEquals(samples.size, decoded.samples.size)
        for (i in samples.indices) assertTrue(abs(samples[i] - decoded.samples[i]) <= 1f / 32_767)
    }
}
