package com.anyplayer.android.sync

import android.content.Context
import androidx.core.content.edit
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.net.normalizeSyncServerAuthToken
import com.anyplayer.android.data.net.normalizeSyncServerBaseUrl
import com.anyplayer.android.data.settings.SyncPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/**
 * Sync domains with a merge base: the signature of what this device last pushed to, or applied from, a
 * sync target. Persisted so that local changes made while the server was unreachable (or before sync
 * started, e.g. under Android Auto) are still recognised as newer than the server copy after a restart,
 * and so that applying a remote copy is never echoed back as a local change.
 */
enum class SyncBase(internal val keyPrefix: String) {
    /** [appStateSignature]. URL-only bases need snapshot verification before adoption. */
    APP_STATE(""),
    /** [playlistsSignature] of the exported playlists JSON. */
    PLAYLISTS("playlists_"),
    /** [settingsSignature] of the settings namespace JSON. */
    SETTINGS("settings_"),
}

data class SyncSignatures(val remote: String, val local: String)

interface SyncBaseStore {
    /** [target] includes the normalized server URL and a one-way hash of its normalized credential. */
    suspend fun get(domain: SyncBase, target: String): SyncSignatures?
    suspend fun set(domain: SyncBase, target: String, signature: String, localSignature: String = signature)
    suspend fun version(target: String): Long?
    suspend fun recordVersion(target: String, version: Long)
    suspend fun clear(target: String)
    suspend fun legacyTargets(): Set<String>
    /** Whether [restorePairs] has finished for this account. Survives [clear]. */
    suspend fun pairsRestored(target: String): Boolean
    suspend fun markPairsRestored(target: String)
}

@Singleton
class SharedPreferencesSyncBaseStore @Inject constructor(@ApplicationContext private val context: Context) : SyncBaseStore {
    private val prefs by lazy { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
    override suspend fun get(domain: SyncBase, target: String): SyncSignatures? = withContext(Dispatchers.IO) {
        if (prefs.getString(domain.keyPrefix + KEY_TARGET, null) != target) return@withContext null
        val remote = prefs.getString(domain.keyPrefix + KEY_SIGNATURE, null) ?: return@withContext null
        val local = prefs.getString(domain.keyPrefix + KEY_LOCAL_SIGNATURE, null) ?: remote
        SyncSignatures(remote, local)
    }
    override suspend fun set(domain: SyncBase, target: String, signature: String, localSignature: String) = withContext(Dispatchers.IO) {
        prefs.edit().putString(domain.keyPrefix + KEY_TARGET, target)
            .putString(domain.keyPrefix + KEY_SIGNATURE, signature)
            .putString(domain.keyPrefix + KEY_LOCAL_SIGNATURE, localSignature).apply()
    }
    override suspend fun version(target: String): Long? = withContext(Dispatchers.IO) {
        prefs.getLong("version_$target", -1).takeIf { it >= 0 }
    }
    override suspend fun recordVersion(target: String, version: Long) = withContext(Dispatchers.IO) {
        prefs.edit().putLong("version_$target", version).apply()
    }
    override suspend fun clear(target: String) = withContext(Dispatchers.IO) {
        val editor = prefs.edit().remove("version_$target")
        SyncBase.entries.forEach { domain ->
            if (prefs.getString(domain.keyPrefix + KEY_TARGET, null) == target) {
                editor.remove(domain.keyPrefix + KEY_TARGET).remove(domain.keyPrefix + KEY_SIGNATURE)
                    .remove(domain.keyPrefix + KEY_LOCAL_SIGNATURE)
            }
        }
        editor.apply()
    }
    override suspend fun legacyTargets(): Set<String> = withContext(Dispatchers.IO) {
        SyncBase.entries.mapNotNull { prefs.getString(it.keyPrefix + KEY_TARGET, null) }
            .filterNot { '#' in it }.toSet()
    }
    override suspend fun pairsRestored(target: String): Boolean = withContext(Dispatchers.IO) {
        prefs.getBoolean("pairs_restored_$target", false)
    }
    override suspend fun markPairsRestored(target: String) = withContext(Dispatchers.IO) {
        prefs.edit { putBoolean("pairs_restored_$target", true) }
    }
    private companion object {
        // Retain legacy storage so the first snapshot can verify and re-key old agreements.
        const val FILE = "sync_app_state_base"
        const val KEY_TARGET = "target"
        const val KEY_SIGNATURE = "signature"
        const val KEY_LOCAL_SIGNATURE = "local_signature"
    }
}

internal fun syncBaseTarget(preferences: SyncPreferences): String =
    normalizeSyncServerBaseUrl(preferences.serverTarget) + "#" + sha256(normalizeSyncServerAuthToken(preferences.authToken))

internal fun sameTrack(a: Track, b: Track) = a.id == b.id && a.source == b.source

/**
 * Queue content only (current track, queue, shuffle, repeat, links), normalized the way remote state is
 * applied: a current track missing from the queue is prepended. [currentIndex] is the position of a
 * current track that [queue] holds more than once. Transport (state, position, volume) is excluded
 * because it changes continuously.
 */
internal fun appStateSignature(current: Track?, queue: List<Track>, shuffle: Boolean?, repeat: String, links: List<Int> = emptyList(),
    currentIndex: Int? = null): String {
    val prepended = current?.takeIf { track -> queue.none { sameTrack(it, track) } }
    return sha256(buildString {
        append(shuffle).append('\u0000').append(repeat).append('\u0000')
        if (current != null) append(current.source).append(':').append(current.id)
        if (prepended != null) append('\u0000').append(prepended.source).append(':').append(prepended.id)
        for (track in queue) append('\u0000').append(track.source).append(':').append(track.id)
        if (links.isNotEmpty()) {
            append("\u0000links:")
            val offset = if (prepended == null) 0 else 1
            links.forEachIndexed { index, link ->
                if (index != 0) append(',')
                append(link + offset)
            }
        }
        if (currentIndex != null) append("\u0000current_index:").append(currentIndex)
    })
}

/**
 * Playlists namespace content, independent of the exporting client's formatting: playlists ordered by id,
 * tracks and union sources by position, song pairs by endpoint, file-local row `id`s and null fields
 * dropped, keys sorted. Empty pairs are omitted. A missing namespace is the empty list.
 */
internal fun playlistsSignature(playlists: JsonElement?): String {
    fun rows(element: JsonElement?) = JsonArray((element as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .sortedBy { it.number("position") }.map { JsonObject(it - "id") })
    val entries = (playlists as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .map { entry ->
            val pairs = (entry["pairs"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            JsonObject(entry.toMutableMap().apply {
                put("tracks", rows(entry["tracks"]))
                put("union_sources", rows(entry["union_sources"]))
                if (pairs.isEmpty()) remove("pairs") else put("pairs", JsonArray(pairs.sortedWith(pairOrder)))
            })
        }
        .sortedBy { (it["playlist"] as? JsonObject)?.string("id") }
    return sha256(canonical(JsonArray(entries)).toString())
}

// SongLinks.ORDER expressed on wire values so unrecognized sources can still be signed.
private val pairOrder = compareBy<JsonObject>(
    { it.string("first_source") }, { it.string("first_track_id") },
    { it.string("second_source") }, { it.string("second_track_id") },
)

/** The settings namespace as this device pushes it. */
internal fun settingsJson(normalizationEnabled: Boolean, normalizationStrict: Boolean) = buildJsonObject {
    put("audio_normalization_enabled", normalizationEnabled)
    put("audio_normalization_strict_mode", normalizationStrict)
}

internal fun settingsSignature(settings: JsonElement): String = sha256(canonical(settings).toString())

private fun canonical(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.filterValues { it !is JsonNull }.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(element.map(::canonical))
    else -> element
}

private fun sha256(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
