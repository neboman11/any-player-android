package com.anyplayer.android.sync

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.data.net.await
import com.anyplayer.android.data.net.normalizeSyncServerAuthToken
import com.anyplayer.android.data.net.normalizeSyncServerBaseUrl
import com.anyplayer.android.data.settings.SyncPreferences
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal data class SyncUpdate(val namespace: String, val version: Long?, val sourceClientId: String?)
internal sealed interface SocketMessage {
    data class Open(val epoch: Long) : SocketMessage
    data class Update(val event: SyncUpdate) : SocketMessage
}
internal sealed interface WriteResult {
    /** Accepted; [version] is the document version after the write, when the server reports it. */
    data class Stored(val version: Long?) : WriteResult
    /** PATCH could not apply against the expected version or within the merged-state size limit. */
    data object RetryFull : WriteResult
    /** The server does not support merge (`PATCH`) writes. */
    data object Unsupported : WriteResult
    /** The server moved past the expected version, so nothing was written. */
    data object Conflict : WriteResult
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

    /** The whole document, or null when it can't be read. */
    internal suspend fun snapshot(preferences: SyncPreferences): JsonObject? = safely { get(preferences, "/v1/snapshot") }

    /** The document if it is newer than [since], else null. Throws [IOException] when that can't be read. */
    internal suspend fun changes(preferences: SyncPreferences, since: Long): JsonObject? = get(preferences, "/v1/snapshot?since_version=$since")

    internal suspend fun appState(preferences: SyncPreferences): JsonObject? {
        val response = safely { get(preferences, "/v1/state/app-state") } ?: return null
        val data = response["data"] as? JsonObject ?: return null
        return buildJsonObject {
            response["version"]?.let { put("version", it) }
            put("app_state", data)
        }
    }

    /** Null for "not modified". */
    private suspend fun get(preferences: SyncPreferences, path: String): JsonObject? =
        http.newCall(request(preferences, path).get().build()).await().use { response ->
            when {
                response.code == 304 -> null
                !response.isSuccessful -> throw IOException("Sync HTTP ${response.code}")
                else -> (try { AppJson.parseToJsonElement(response.body?.string() ?: "") } catch (_: SerializationException) { null }) as? JsonObject
                    ?: throw IOException("Invalid sync response")
            }
        }

    internal suspend fun push(preferences: SyncPreferences, namespace: String, clientId: String, data: JsonElement): Boolean =
        write(preferences, namespace, clientId, data, merge = false, expectedVersion = null, readVersion = false) is WriteResult.Stored

    /** Full `PUT` that also reports the document version the server stored it at (null if the server didn't say). */
    internal suspend fun pushVersioned(preferences: SyncPreferences, namespace: String, clientId: String, data: JsonElement,
        readVersion: Boolean = true): WriteResult =
        write(preferences, namespace, clientId, data, merge = false, expectedVersion = null, readVersion = readVersion)

    /** `PUT` that only replaces the playlists while the server is still at [expectedVersion]. */
    internal suspend fun pushPlaylists(preferences: SyncPreferences, clientId: String, data: JsonElement, expectedVersion: Long): WriteResult =
        write(preferences, "playlists", clientId, data, merge = false, expectedVersion = expectedVersion, readVersion = false)

    /** `PATCH`: [data]'s top-level keys overwrite the stored object's, only while the document is still at [expectedVersion]. */
    internal suspend fun merge(preferences: SyncPreferences, namespace: String, clientId: String, data: JsonObject,
        expectedVersion: Long, register: (Call) -> Boolean): WriteResult =
        write(preferences, namespace, clientId, data, merge = true, expectedVersion = expectedVersion, readVersion = true, register = register)

    private suspend fun write(preferences: SyncPreferences, namespace: String, clientId: String, data: JsonElement,
        merge: Boolean, expectedVersion: Long?, readVersion: Boolean, register: ((Call) -> Boolean)? = null): WriteResult = safely {
        val body = buildJsonObject {
            expectedVersion?.let { put("expected_version", it) }
            put("client_id", clientId); put("data", data)
        }.toString().toRequestBody("application/json".toMediaType())
        val request = request(preferences, "/v1/state/$namespace").method(if (merge) "PATCH" else "PUT", body).build()
        val call = http.newCall(request)
        if (register != null && !register(call)) return@safely WriteResult.RetryFull
        val response = try {
            call.await()
        } catch (e: IOException) {
            if (merge && call.isCanceled()) return@safely WriteResult.RetryFull
            throw e
        }
        response.use {
            when {
                response.isSuccessful -> WriteResult.Stored(if (readVersion) response.body?.let(::responseVersion) else null)
                merge && (response.code == 409 || response.code == 413) -> WriteResult.RetryFull
                // Servers predating PATCH answer 405 (or 404/501 behind some proxies).
                merge && response.code in setOf(404, 405, 501) -> WriteResult.Unsupported
                response.code == 409 -> WriteResult.Conflict
                else -> WriteResult.Failed
            }
        }
    } ?: WriteResult.Failed

    // PUT still echoes the queue. Decode only the acknowledgement fields without a JSON tree.
    @OptIn(ExperimentalSerializationApi::class)
    private fun responseVersion(body: ResponseBody): Long? = try {
        AppJson.decodeFromStream<WriteAck>(body.byteStream()).version
    } catch (_: SerializationException) {
        null
    } catch (_: IOException) {
        // The server accepted the write; an unreadable acknowledgement only disables PATCH.
        null
    }

    @Serializable
    private data class WriteAck(val version: Long? = null)

    internal fun updates(preferences: SyncPreferences, onOpening: () -> Long, onDisconnected: () -> Unit): Flow<SocketMessage> = callbackFlow {
        val disconnected = AtomicBoolean()
        fun invalidate() {
            if (disconnected.compareAndSet(false, true)) onDisconnected()
        }
        val socket = http.newWebSocket(request(preferences, "/v1/ws").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { trySend(SocketMessage.Open(onOpening())) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try { AppJson.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return
                if (json.string("event_type") != "state_updated") return
                val namespace = json.string("namespace") ?: return
                trySend(SocketMessage.Update(SyncUpdate(namespace, json.number("version"), json.string("source_client_id"))))
                    .onFailure { invalidate(); webSocket.cancel(); close(IOException("Sync event buffer overflow")) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                invalidate()
                webSocket.close(code, reason)
                close()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { invalidate(); close() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { invalidate(); close(t) }
        })
        // Cancellation must not enqueue a close watchdog on an already abandoned socket.
        awaitClose { invalidate(); socket.cancel() }
    }

    private suspend fun <T> safely(block: suspend () -> T): T? = try { block() } catch (e: Exception) {
        if (e is CancellationException) throw e
        null
    }
}

internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.number(key: String): Long? = (get(key) as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
internal fun JsonObject.boolean(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull
