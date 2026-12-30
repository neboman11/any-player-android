package com.anyplayer.android.dj

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.songKey
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.net.await
import com.anyplayer.android.data.providers.StreamLookup
import com.anyplayer.android.data.settings.PlayerSettingsStore
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.playback.backend.StreamHeaders
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

fun introTrackKey(track: Track): String = "${AppJson.encodeToJsonElement(SourceType.serializer(), track.source).jsonPrimitive.content}:${track.id}"

@Serializable
data class IntroInfo(
    @SerialName("track_key") val trackKey: String,
    val excluded: Boolean,
    /** The manual vocal start when [manual], otherwise the analyzed one. */
    @SerialName("vocal_onset_ms") val vocalOnsetMs: Long? = null,
    val manual: Boolean = false,
    @SerialName("analyzed_onset_ms") val analyzedOnsetMs: Long? = null,
    /** How long before the song ends its fade-out is half done; null when it doesn't fade out. */
    @SerialName("outro_ms") val outroMs: Long? = null,
    /** The silence at the end of the song (part of [outroMs]); null when not measured. */
    @SerialName("tail_silence_ms") val tailSilenceMs: Long? = null,
)

/** A vocal start the listener set by hand; the server uses it instead of its analysis. */
@Serializable
data class ManualOnset(
    @SerialName("track_key") val trackKey: String,
    val title: String,
    val artist: String,
    @SerialName("vocal_onset_ms") val vocalOnsetMs: Long,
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
    private val streams: StreamLookup,
    private val player: PlayerSettingsStore,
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

    /**
     * This is the only request that gives the sync server credentials of a music server: the server fetches
     * the audio itself, with the same credentials the app's player uses. It only gets them while the AI DJ is
     * on; without them it can still answer for songs it has analysed before.
     */
    suspend fun lookup(track: Track): IntroInfo? = request("lookup") { account ->
        if (!player.awaitLoaded().aiDjEnabled) send(account, track, null, emptyMap())
        else whileAllowed(account) {
            val url = address(track)
            val headers = url?.let { connections.awaitLoaded(); streamHeaders.forUrl(it.toString()) }.orEmpty()
            // All of this can take a while, so what the user wants is asked again right before it is sent.
            if (isAllowed(account)) send(account, track, url, headers) else null
        }
    }

    private suspend fun send(account: DjAccount, track: Track, url: URI?, headers: Map<String, String>): IntroInfo? {
        val body = Json.encodeToString(Lookup(introTrackKey(track), track.title, track.artist, url?.toString(), headers))
        return client.newCall(account.request("v1/dj-intros/lookup").post(body.toRequestBody(JSON)).build()).await().use {
            it.decode<IntroInfo>()
        }
    }

    /** Whether [account] may still get credentials: the AI DJ is on, and it is the sync server the user has set. */
    private suspend fun isAllowed(account: DjAccount) = player.settings.value.aiDjEnabled && sync.djAccount() == account

    /** Cancels [lookup], also when it waits for an answer, as soon as it is not allowed any more. Null then. */
    private suspend fun whileAllowed(account: DjAccount, lookup: suspend () -> IntroInfo?): IntroInfo? = coroutineScope {
        val work = async { lookup() }
        val watch = launch {
            merge(player.settings, sync.preferences).first { !isAllowed(account) }
            work.cancel()
        }
        try { work.await() } catch (e: CancellationException) { ensureActive(); null } finally { watch.cancel() }
    }

    /** Songs from other devices have no address that works here, so it comes from this device's own connection. */
    private suspend fun address(track: Track): URI? {
        val url = if (!streams.needsLookup(track)) track.url else
            try { streams.url(track.songKey()) } catch (_: IOException) { null }
        // The login of a proxy in front of Plex, which queues of older versions can hold, is not for the sync server.
        val address = if (track.source == SourceType.PLEX) url?.trim()?.toHttpUrlOrNull()?.newBuilder()?.username("")?.password("")?.build()?.toString() else url
        return address?.trim()?.let(::parseUri)?.takeIf {
            it.rawAuthority != null && (it.scheme.equals("http", true) || it.scheme.equals("https", true))
        }
    }

    suspend fun exclusions(): List<IntroExclusion>? = request("list exclusions") { account ->
        client.newCall(account.request(EXCLUSIONS).build()).await().use { it.decode<List<IntroExclusion>>() }
    }

    suspend fun exclude(track: Track): Boolean = request("exclude track") { account ->
        val body = AppJson.encodeToString(IntroExclusion(introTrackKey(track), track.title, track.artist))
        client.newCall(account.request(EXCLUSIONS).put(body.toRequestBody(JSON)).build()).await().use { it.updated() }
    } == true

    suspend fun include(trackKey: String): Boolean = delete("include track", EXCLUSIONS, trackKey)

    suspend fun manualOnsets(): List<ManualOnset>? = request("list vocal starts") { account ->
        client.newCall(account.request(ONSETS).build()).await().use { it.decode<List<ManualOnset>>() }
    }

    suspend fun setManualOnset(onset: ManualOnset): Boolean = request("set vocal start") { account ->
        client.newCall(account.request(ONSETS).put(AppJson.encodeToString(onset).toRequestBody(JSON)).build())
            .await().use { it.updated() }
    } == true

    suspend fun clearManualOnset(trackKey: String): Boolean = delete("clear vocal start", ONSETS, trackKey)

    private suspend fun delete(operation: String, path: String, trackKey: String): Boolean = request(operation) { account ->
        val url = "${account.base}/$path".toHttpUrl().newBuilder().addQueryParameter("track_key", trackKey).build()
        client.newCall(account.request(path).url(url).delete().build()).await().use { it.updated() }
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
        const val ONSETS = "v1/dj-intros/onsets"
        val JSON = "application/json".toMediaType()
        fun parseUri(value: String): URI? = runCatching { URI(value) }.getOrNull()
    }
}
