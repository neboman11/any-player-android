package com.anyplayer.android.dj

import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.net.await
import com.anyplayer.android.data.settings.DjSettingsStore
import com.anyplayer.android.data.settings.SyncSettingsStore
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody

/** Asks the sync server to write and voice one break, then levels the returned speech locally. */
class RemoteBreakGenerator internal constructor(
    http: OkHttpClient, private val sync: SyncSettingsStore, private val settings: DjSettingsStore,
    private val diagnostics: DjDiagnostics, private val now: () -> ZonedDateTime = ZonedDateTime::now,
) {
    private val client = http.newBuilder().readTimeout(5, TimeUnit.MINUTES).callTimeout(6, TimeUnit.MINUTES).build()
    @Serializable private data class BodyPassage(@SerialName("chunk_id") val chunkId: Long, val text: String, val source: String)
    @Serializable private data class BodySong(val title: String, val artist: String, val passages: List<BodyPassage>)
    @Serializable private data class Body(val title: String, val artist: String, val passages: List<BodyPassage>,
        @SerialName("voice_id") val voiceId: String? = null,
        @SerialName("max_seconds") val maxSeconds: Float? = null,
        @SerialName("local_time") val localTime: String? = null,
        val previous: BodySong? = null)

    /** The song a full break comments on first; without [passages] the comment only names it. */
    data class Previous(val track: Track, val passages: Passages?)

    /**
     * [maxSeconds] asks for a short break that fits a song's instrumental opening; callers check the
     * result's length. Only a full break uses [previous].
     */
    suspend fun generate(track: Track, passages: Passages, file: File, maxSeconds: Float? = null,
        previous: Previous? = null): Boolean = try {
        val wave = fetch(track, passages, maxSeconds, previous)
        wave != null && finish(wave, file)
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        diagnostics.log("DjRemote", "Remote break generation failed", e); false
    }

    private fun Passages.body() = passages.map { BodyPassage(it.chunkId, it.text, it.source) }

    private suspend fun fetch(track: Track, passages: Passages, maxSeconds: Float?, previous: Previous?): ByteArray? = withContext(Dispatchers.IO) {
        val account = sync.djAccount()
        if (account.base.isBlank()) return@withContext null
        val body = Json.encodeToString(Body(track.title, track.artist, passages.body(), settings.awaitLoaded().selectedVoiceId,
            maxSeconds, LOCAL_TIME.format(now()),
            previous?.let { BodySong(it.track.title, it.track.artist, it.passages?.body().orEmpty()) }))
        client.newCall(account.request("v1/dj-breaks").post(body.toRequestBody(JSON)).build()).await().use { response ->
            when (response.code) {
                200 -> response.body?.bytes()
                204 -> { diagnostics.log("DjRemote", "Server fact-check rejected script"); null }
                else -> {
                    diagnostics.log("DjRemote", describeFailure(response.code, null,
                        "This sync server doesn't have AI DJ break generation configured yet. Ask the server admin."))
                    null
                }
            }
        }
    }

    /** Decodes, processes and re-encodes in memory so the file is written exactly once. */
    private suspend fun finish(wave: ByteArray, file: File): Boolean {
        val level = settings.awaitLoaded().voiceLevel.coerceIn(0.5f, 2f)
        val encoded = withContext(Dispatchers.Default) {
            val audio = try { Wav.decode(wave) } catch (e: IllegalArgumentException) {
                diagnostics.log("DjRemote", "Server audio could not be decoded", e); return@withContext null
            }
            VoiceProcessor.process(audio.samples, audio.sampleRate, level).takeIf { it.isNotEmpty() }
                ?.let { Wav.encodePcm16(it, audio.sampleRate) }
        } ?: return false
        withContext(Dispatchers.IO) { file.writeBytes(encoded) }
        return true
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        /** RFC 3339 with the phone's UTC offset, so the script knows the listener's day and time of day. */
        val LOCAL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT)
    }
}
