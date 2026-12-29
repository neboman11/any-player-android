package com.anyplayer.android.history

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.withoutCredentials
import com.anyplayer.android.data.db.entity.PlayOutboxEntity
import com.anyplayer.android.data.net.HttpFailure
import com.anyplayer.android.data.net.await
import com.anyplayer.android.data.net.normalizeSyncServerAuthToken
import com.anyplayer.android.data.net.normalizeSyncServerBaseUrl
import com.anyplayer.android.data.settings.SyncPreferences
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal enum class UploadResult { ACCEPTED, REJECTED, FAILED }

@Serializable
internal data class PlayUpload(@SerialName("client_id") val clientId: String, val plays: List<PlayWire>)

@Serializable
internal data class PlayWire(
    val id: String,
    val source: SourceType,
    @SerialName("track_id") val trackId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("started_at") val startedAt: String,
    @SerialName("ended_at") val endedAt: String,
    @SerialName("utc_offset_minutes") val utcOffsetMinutes: Int,
    @SerialName("listened_ms") val listenedMs: Long,
)

@Serializable
data class YearSong(val title: String, val artist: String, @SerialName("image_url") val imageUrl: String? = null,
    val plays: Int, @SerialName("listened_ms") val listenedMs: Long)

@Serializable
data class YearArtist(val name: String, @SerialName("image_url") val imageUrl: String? = null,
    val plays: Int, @SerialName("listened_ms") val listenedMs: Long)

@Serializable
data class YearGenre(val name: String, val plays: Int, @SerialName("listened_ms") val listenedMs: Long)

@Serializable
data class YearDiscovery(val month: Int, val count: Int, val name: String, val plays: Int)

@Serializable
data class YearReview(
    val year: Int,
    val years: List<Int> = emptyList(),
    val plays: Int = 0,
    @SerialName("listened_ms") val listenedMs: Long = 0,
    val songs: Int = 0,
    val artists: Int = 0,
    @SerialName("top_songs") val topSongs: List<YearSong> = emptyList(),
    @SerialName("top_artists") val topArtists: List<YearArtist> = emptyList(),
    @SerialName("top_genres") val topGenres: List<YearGenre> = emptyList(),
    @SerialName("genre_coverage") val genreCoverage: Double = 0.0,
    val months: List<Long> = emptyList(),
    val hours: List<Long> = emptyList(),
    val discoveries: List<YearDiscovery> = emptyList(),
)

/** The sync server's `/v1/plays` API. Everything but [upload] throws [IOException] ([HttpFailure] with a status). */
class PlaysClient @Inject constructor(private val http: OkHttpClient) {
    internal suspend fun upload(preferences: SyncPreferences, clientId: String, plays: List<PlayOutboxEntity>): UploadResult =
        withContext(Dispatchers.IO) {
            val body = AppJson.encodeToString(PlayUpload(clientId, plays.map(::wire)))
            try {
                http.newCall(request(preferences).post(body.toRequestBody(JSON)).build()).await().use { response ->
                    when {
                        response.isSuccessful -> UploadResult.ACCEPTED
                        // Only the server's own verdict may discard plays, never a proxy's or a wrong host's.
                        response.code == 400 && errorCode(response.body?.string()) == "bad_request" -> UploadResult.REJECTED
                        else -> UploadResult.FAILED
                    }
                }
            } catch (_: IOException) {
                UploadResult.FAILED
            }
        }

    suspend fun review(preferences: SyncPreferences, year: Int): YearReview =
        decode(send(request(preferences, "review", year).get().build()))

    suspend fun paused(preferences: SyncPreferences): Boolean =
        decode<PauseSetting>(send(request(preferences, "settings").get().build())).paused

    suspend fun setPaused(preferences: SyncPreferences, paused: Boolean): Boolean =
        decode<PauseSetting>(send(request(preferences, "settings")
            .put(AppJson.encodeToString(PauseSetting(paused)).toRequestBody(JSON)).build())).paused

    suspend fun clear(preferences: SyncPreferences) { send(request(preferences).delete().build()) }

    private suspend fun send(request: Request): String = withContext(Dispatchers.IO) {
        http.newCall(request).await().use { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code, "Sync server returned HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
    }

    private inline fun <reified T> decode(body: String): T = try { AppJson.decodeFromString<T>(body) } catch (e: IllegalArgumentException) {
        throw IOException("Unexpected response from the sync server", e)
    }

    private fun request(preferences: SyncPreferences, path: String? = null, year: Int? = null): Request.Builder {
        val base = "${normalizeSyncServerBaseUrl(preferences.serverTarget)}/v1/plays".toHttpUrlOrNull()
            ?: throw IOException("The sync server address is not valid")
        val url: HttpUrl = base.newBuilder().apply {
            path?.let { addPathSegment(it) }
            year?.let { addQueryParameter("year", "$it") }
        }.build()
        return Request.Builder().url(url).apply {
            normalizeSyncServerAuthToken(preferences.authToken).takeIf(String::isNotEmpty)?.let {
                // OkHttp rejects header values with control or non-ASCII characters (a mistyped token).
                try { header("Authorization", "Bearer $it") } catch (e: IllegalArgumentException) {
                    throw IOException("The sync auth token is not valid")
                }
            }
        }
    }

    private fun errorCode(body: String?): String? = try {
        val error = (AppJson.parseToJsonElement(body.orEmpty()) as? JsonObject)?.get("error") as? JsonObject
        (error?.get("code") as? JsonPrimitive)?.content
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun wire(play: PlayOutboxEntity) = PlayWire(play.id, play.source, play.trackId, play.title, play.artist, play.album,
        // The row can come from a version that did not clean addresses.
        play.durationMs, play.imageUrl?.let(::withoutCredentials), Instant.ofEpochMilli(play.startedAtMs).toString(), Instant.ofEpochMilli(play.endedAtMs).toString(),
        play.utcOffsetMinutes, play.listenedMs)

    // No default: AppJson omits defaults, and the server requires the field.
    @Serializable
    private data class PauseSetting(val paused: Boolean)

    companion object {
        internal const val MAX_BATCH = 200
        private val JSON = "application/json".toMediaType()
    }
}
