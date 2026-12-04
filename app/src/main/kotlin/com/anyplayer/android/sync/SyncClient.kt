package com.anyplayer.android.sync

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.data.net.await
import com.anyplayer.android.data.net.normalizeSyncServerAuthToken
import com.anyplayer.android.data.net.normalizeSyncServerBaseUrl
import com.anyplayer.android.data.settings.SyncPreferences
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal data class SyncUpdate(val namespace: String, val version: Long?, val sourceClientId: String?)
internal sealed interface SocketMessage {
    data object Open : SocketMessage
    data class Update(val event: SyncUpdate) : SocketMessage
}
internal sealed interface WriteResult {
    /** Accepted; [version] is the document version after the write, when the server reports it. */
    data class Stored(val version: Long?) : WriteResult
    /** PATCH could not apply against the expected version or within the merged-state size limit. */
    data object RetryFull : WriteResult
    /** The server does not support merge (`PATCH`) writes. */
    data object Unsupported : WriteResult
    data object Failed : WriteResult
}

/** HTTP bodies are consumed on the caller's IO dispatcher; cancellation also cancels the call. */
class SyncClient @Inject constructor(private val http: OkHttpClient) {
    private fun request(preferences: SyncPreferences, path: String): Request.Builder {
        val base = normalizeSyncServerBaseUrl(preferences.serverTarget)
        require(base.isNotEmpty()) { "Sync server target is not set." }
        return Request.Builder().url("$base$path").apply {
            normalizeSyncServerAuthToken(preferences.authToken).takeIf(String::isNotEmpty)?.let { header("Authorization", "Bearer $it") }
        }
    }

    internal suspend fun snapshot(preferences: SyncPreferences, since: Long? = null): JsonObject? =
        get(preferences, "/v1/snapshot" + (since?.let { "?since_version=$it" } ?: ""))

    internal suspend fun appState(preferences: SyncPreferences): JsonObject? {
        val response = get(preferences, "/v1/state/app-state") ?: return null
        val data = response["data"] as? JsonObject ?: return null
        return buildJsonObject {
            response["version"]?.let { put("version", it) }
            put("app_state", data)
        }
    }

    private suspend fun get(preferences: SyncPreferences, path: String): JsonObject? = safely {
        http.newCall(request(preferences, path).get().build()).await().use { response ->
            when {
                response.code == 304 -> null
                !response.isSuccessful -> throw IOException("Sync HTTP ${response.code}")
                else -> AppJson.parseToJsonElement(response.body?.string() ?: "") as? JsonObject
                    ?: throw IOException("Invalid sync response")
            }
        }
    }

    internal suspend fun push(preferences: SyncPreferences, namespace: String, clientId: String, data: JsonElement): Boolean =
        write(preferences, namespace, clientId, data, merge = false, expectedVersion = null, readVersion = false) is WriteResult.Stored

    /** Full `PUT` that also reports the document version the server stored it at (null if the server didn't say). */
    internal suspend fun pushVersioned(preferences: SyncPreferences, namespace: String, clientId: String, data: JsonElement): WriteResult =
        write(preferences, namespace, clientId, data, merge = false, expectedVersion = null, readVersion = true)

    /** `PATCH`: [data]'s top-level keys overwrite the stored object's, only while the document is still at [expectedVersion]. */
    internal suspend fun merge(preferences: SyncPreferences, namespace: String, clientId: String, data: JsonObject, expectedVersion: Long): WriteResult =
        write(preferences, namespace, clientId, data, merge = true, expectedVersion = expectedVersion, readVersion = true)

    private suspend fun write(preferences: SyncPreferences, namespace: String, clientId: String, data: JsonElement,
        merge: Boolean, expectedVersion: Long?, readVersion: Boolean): WriteResult = safely {
        val body = buildJsonObject {
            expectedVersion?.let { put("expected_version", it) }
            put("client_id", clientId); put("data", data)
        }.toString().toRequestBody("application/json".toMediaType())
        val request = request(preferences, "/v1/state/$namespace").method(if (merge) "PATCH" else "PUT", body).build()
        http.newCall(request).await().use { response ->
            when {
                response.isSuccessful -> WriteResult.Stored(if (readVersion) response.body?.string()?.let(::responseVersion) else null)
                merge && (response.code == 409 || response.code == 413) -> WriteResult.RetryFull
                // Servers predating PATCH answer 405 (or 404/501 behind some proxies).
                merge && response.code in setOf(404, 405, 501) -> WriteResult.Unsupported
                else -> WriteResult.Failed
            }
        }
    } ?: WriteResult.Failed

    private fun responseVersion(body: String): Long? =
        (try { AppJson.parseToJsonElement(body) } catch (_: Exception) { null } as? JsonObject)?.number("version")

    internal fun updates(preferences: SyncPreferences): Flow<SocketMessage> = callbackFlow {
        val socket = http.newWebSocket(request(preferences, "/v1/ws").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { trySend(SocketMessage.Open) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try { AppJson.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return
                if (json.string("event_type") != "state_updated") return
                val namespace = json.string("namespace") ?: return
                trySend(SocketMessage.Update(SyncUpdate(namespace, json.number("version"), json.string("source_client_id"))))
                    .onFailure { webSocket.cancel(); close(IOException("Sync event buffer overflow")) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason); close() }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { close() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { close(t) }
        })
        // Cancellation must not enqueue a close watchdog on an already abandoned socket.
        awaitClose { socket.cancel() }
    }

    private suspend fun <T> safely(block: suspend () -> T): T? = try { block() } catch (e: Exception) {
        if (e is CancellationException) throw e
        null
    }
}

internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.number(key: String): Long? = (get(key) as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
internal fun JsonObject.boolean(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull
