package com.anyplayer.android.dj

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

internal class PcmAudio(val samples: FloatArray, val sampleRate: Int)

/** Minimal RIFF/WAVE codec for server break audio: integer PCM (8/16/24/32-bit) and IEEE
 * float (32/64-bit), any channel count (downmixed to mono). Output is 16-bit mono PCM. */
internal object Wav {
    private const val PCM = 1
    private const val FLOAT = 3
    private const val EXTENSIBLE = 0xFFFE

    fun decode(bytes: ByteArray): PcmAudio {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 12 && tag(buffer, 0) == "RIFF" && tag(buffer, 8) == "WAVE") { "Not a WAVE file." }
        var format = -1; var channels = 0; var rate = 0; var bits = 0
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = tag(buffer, offset)
            val declared = buffer.getInt(offset + 4).toLong() and 0xFFFFFFFFL
            val body = offset + 8
            val size = minOf(declared, (bytes.size - body).toLong()).toInt()
            when (id) {
                "fmt " -> {
                    require(size >= 16) { "Truncated fmt chunk." }
                    format = buffer.getShort(body).toInt() and 0xFFFF
                    channels = buffer.getShort(body + 2).toInt() and 0xFFFF
                    rate = buffer.getInt(body + 4)
                    bits = buffer.getShort(body + 14).toInt() and 0xFFFF
                    if (format == EXTENSIBLE && size >= 26) format = buffer.getShort(body + 24).toInt() and 0xFFFF
                }
                "data" -> {
                    require(format >= 0) { "data chunk precedes fmt chunk." }
                    require(channels > 0 && rate > 0) { "Invalid WAVE format." }
                    // Streamed WAVs may declare 0 or 0xFFFFFFFF; the remainder of the body is the data.
                    val length = if (declared == 0L || declared == 0xFFFFFFFFL) bytes.size - body else size
                    return PcmAudio(samples(buffer, body, length, format, channels, bits), rate)
                }
            }
            offset = body + size + (size and 1)
        }
        throw IllegalArgumentException("WAVE file has no data chunk.")
    }

    private fun samples(buffer: ByteBuffer, start: Int, length: Int, format: Int, channels: Int, bits: Int): FloatArray {
        val width = bits / 8
        require(width > 0 && bits % 8 == 0) { "Unsupported sample width $bits." }
        val read: (Int) -> Float = when {
            format == PCM && bits == 8 -> { i -> ((buffer.get(i).toInt() and 0xFF) - 128) / 128f }
            format == PCM && bits == 16 -> { i -> buffer.getShort(i) / 32768f }
            format == PCM && bits == 24 -> { i ->
                val value = (buffer.get(i).toInt() and 0xFF) or ((buffer.get(i + 1).toInt() and 0xFF) shl 8) or (buffer.get(i + 2).toInt() shl 16)
                value / 8388608f
            }
            format == PCM && bits == 32 -> { i -> (buffer.getInt(i) / 2147483648.0).toFloat() }
            format == FLOAT && bits == 32 -> { i -> buffer.getFloat(i) }
            format == FLOAT && bits == 64 -> { i -> buffer.getDouble(i).toFloat() }
            else -> throw IllegalArgumentException("Unsupported WAVE encoding $format/$bits.")
        }
        val frame = width * channels
        val frames = length / frame
        return FloatArray(frames) { f ->
            val base = start + f * frame
            if (channels == 1) read(base) else {
                var sum = 0f
                for (c in 0 until channels) sum += read(base + c * width)
                sum / channels
            }
        }
    }

    fun encodePcm16(samples: FloatArray, sampleRate: Int): ByteArray {
        val data = samples.size * 2
        val buffer = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + data).put("WAVE".toByteArray(Charsets.US_ASCII))
            .put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(PCM.toShort()).putShort(1)
            .putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
            .put("data".toByteArray(Charsets.US_ASCII)).putInt(data)
        for (sample in samples) buffer.putShort((sample * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
        return buffer.array()
    }

    /** Duration of our PCM16 output, rounded up to preserve the vocal safety margin. */
    fun durationMs(file: File): Long = RandomAccessFile(file, "r").use { input ->
        val bytes = ByteArray(44).also(input::readFully)
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(tag(header, 0) == "RIFF" && tag(header, 8) == "WAVE" && tag(header, 36) == "data")
        val bytesPerSecond = header.getInt(28)
        val dataBytes = header.getInt(40)
        require(bytesPerSecond > 0 && dataBytes >= 0 && dataBytes <= input.length() - bytes.size)
        (dataBytes * 1000L + bytesPerSecond - 1) / bytesPerSecond
    }

    private fun tag(buffer: ByteBuffer, at: Int) =
        String(CharArray(4) { (buffer.get(at + it).toInt() and 0xFF).toChar() })
}
