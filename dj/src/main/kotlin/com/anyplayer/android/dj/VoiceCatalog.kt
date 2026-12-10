package com.anyplayer.android.dj

import com.anyplayer.android.data.net.await
import com.anyplayer.android.data.settings.SyncSettingsStore
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

/** A voice the sync server can speak DJ breaks with; its id is sent with each break request. */
@Serializable
data class DjVoice(val id: String, val name: String)

data class VoiceCatalogState(
    val items: List<DjVoice> = emptyList(), val defaultId: String? = null, val selectedId: String? = null,
    val loading: Boolean = false, val error: String? = null,
)

internal val SAFE_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
internal fun validVoices(items: List<DjVoice>, defaultId: String?): Boolean =
    items.all { SAFE_ID.matches(it.id) && it.name.isNotBlank() } &&
        items.distinctBy { it.id }.size == items.size && (defaultId == null || items.any { it.id == defaultId })

/** The sync server's `/v1/dj-voice-models` catalog. Only names and ids are used; voices are
 * never downloaded because the server synthesizes every break. */
class VoiceCatalog internal constructor(
    private val client: OkHttpClient,
    private val settings: SyncSettingsStore,
    private val diagnostics: DjDiagnostics,
) {
    @Serializable private data class Catalog(val voices: List<DjVoice> = emptyList(), @SerialName("default_id") val defaultId: String? = null)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutableCatalog = MutableStateFlow(VoiceCatalogState())
    val catalog = mutableCatalog.asStateFlow()
    private val mutex = Mutex()

    fun select(id: String?) {
        if (id != null && !SAFE_ID.matches(id)) return
        mutableCatalog.update { it.copy(selectedId = id) }
    }

    suspend fun refresh() = withContext(Dispatchers.IO) { mutex.withLock {
        mutableCatalog.update { it.copy(loading = true, error = null) }
        try {
            val account = settings.djAccount()
            check(account.base.isNotBlank()) { "Sync server target is not set." }
            val parsed = client.newCall(account.request("v1/dj-voice-models").build()).await().use { response ->
                check(response.isSuccessful) { describeFailure(response.code, null, NOT_CONFIGURED) }
                json.decodeFromString<Catalog>(checkNotNull(response.body).string())
            }
            check(validVoices(parsed.voices, parsed.defaultId)) { "Invalid AI DJ voice catalog." }
            mutableCatalog.update { it.copy(items = parsed.voices, defaultId = parsed.defaultId, loading = false) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val reason = when (e) {
                is IOException -> describeFailure(null, e, NOT_CONFIGURED)
                is kotlinx.serialization.SerializationException -> "Invalid AI DJ voice catalog."
                else -> e.message ?: "Invalid AI DJ voice catalog."
            }
            diagnostics.log("DjVoices", reason)
            mutableCatalog.update { it.copy(loading = false, error = reason) }
        }
    } }

    private companion object {
        const val NOT_CONFIGURED = "This sync server doesn't have an AI DJ voice catalog configured yet. Ask the server admin."
    }
}
