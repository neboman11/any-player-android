package com.anyplayer.android.dj

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.net.await
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.playback.backend.StreamHeaders
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

fun introTrackKey(track: Track): String = "${AppJson.encodeToJsonElement(SourceType.serializer(), track.source).jsonPrimitive.content}:${track.id}"

@Serializable
data class IntroInfo(
    @SerialName("track_key") val trackKey: String,
    val excluded: Boolean,
    @SerialName("vocal_onset_ms") val vocalOnsetMs: Long? = null,
)

@Serializable
data class IntroExclusion(
    @SerialName("track_key") val trackKey: String,
    val title: String,
    val artist: String,
)

class IntroRepository internal constructor(
    http: OkHttpClient,
    private val sync: SyncSettingsStore,
    private val connections: ConnectionStore,
    private val streamHeaders: StreamHeaders,
    private val diagnostics: DjDiagnostics,
) {
    private val client = http.newBuilder().readTimeout(2, TimeUnit.MINUTES).callTimeout(2, TimeUnit.MINUTES)
        .followRedirects(false).build()

    @Serializable private data class Lookup(
        @SerialName("track_key") val trackKey: String,
        val title: String,
        val artist: String,
        val url: String?,
        val headers: Map<String, String>,
    )

    suspend fun lookup(track: Track): IntroInfo? = request("lookup") { account ->
        val url = track.url?.trim()?.let(::parseUri)?.takeIf {
            it.rawAuthority != null && (it.scheme.equals("http", true) || it.scheme.equals("https", true))
        }
        // The server fetches the audio itself, with the same credentials the app's player uses.
        val headers = url?.let { connections.awaitLoaded(); streamHeaders.forUrl(it.toString()) }.orEmpty()
        val body = Json.encodeToString(Lookup(introTrackKey(track), track.title, track.artist, url?.toString(), headers))
        client.newCall(account.request("v1/dj-intros/lookup").post(body.toRequestBody(JSON)).build()).await().use {
            it.decode<IntroInfo>()
        }
    }

    suspend fun exclusions(): List<IntroExclusion>? = request("list exclusions") { account ->
        client.newCall(account.request(EXCLUSIONS).build()).await().use { it.decode<List<IntroExclusion>>() }
    }

    suspend fun exclude(track: Track): Boolean = request("exclude track") { account ->
        val body = AppJson.encodeToString(IntroExclusion(introTrackKey(track), track.title, track.artist))
        client.newCall(account.request(EXCLUSIONS).put(body.toRequestBody(JSON)).build()).await().use { it.updated() }
    } == true

    suspend fun include(trackKey: String): Boolean = request("include track") { account ->
        val url = "${account.base}/$EXCLUSIONS".toHttpUrl().newBuilder().addQueryParameter("track_key", trackKey).build()
        client.newCall(account.request(EXCLUSIONS).url(url).delete().build()).await().use { it.updated() }
    } == true

    private suspend fun <T> request(operation: String, block: suspend (DjAccount) -> T?): T? = withContext(Dispatchers.IO) {
        try {
            val account = sync.djAccount()
            if (account.base.isBlank() || account.token.isEmpty()) null else block(account)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostics.log("DjIntros", "Could not $operation", e)
            null
        }
    }

    private inline fun <reified T> Response.decode(): T? {
        if (code != 200) { logFailure(); return null }
        return body?.string()?.let { AppJson.decodeFromString<T>(it) }
    }
    private fun Response.updated(): Boolean = (code == 204).also { if (!it) logFailure() }
    private fun Response.logFailure() = diagnostics.log("DjIntros", describeFailure(code, null,
        "This sync server doesn't support AI DJ intros yet."))

    private companion object {
        const val EXCLUSIONS = "v1/dj-intros/exclusions"
        val JSON = "application/json".toMediaType()
        fun parseUri(value: String): URI? = runCatching { URI(value) }.getOrNull()
    }
}
