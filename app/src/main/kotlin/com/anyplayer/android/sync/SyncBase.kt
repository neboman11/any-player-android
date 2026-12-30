package com.anyplayer.android.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.withoutCredentials
import com.anyplayer.android.data.db.entity.PlaylistImportReceipt
import com.anyplayer.android.data.net.normalizeSyncServerAuthToken
import com.anyplayer.android.data.net.normalizeSyncServerBaseUrl
import com.anyplayer.android.data.settings.SyncPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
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

/** [pairs]: either copy of the agreed playlists had song pairs. */
data class SyncSignatures(val remote: String, val local: String, val pairs: Boolean = false)

internal const val LOST_AGREEMENT = "lost"

interface SyncBaseStore {
    /** [target] includes the normalized server URL and a one-way hash of its normalized credential. */
    suspend fun get(domain: SyncBase, target: String): SyncSignatures?
    /** With [version], the document version that has this agreement, both are stored together; it never lowers the known one. */
    suspend fun set(domain: SyncBase, target: String, signature: String, localSignature: String = signature, pairs: Boolean = false, version: Long? = null)
    suspend fun version(target: String): Long?
    suspend fun recordVersion(target: String, version: Long)
    suspend fun clear(target: String)
    suspend fun recordRollback(target: String, version: Long)
    suspend fun finishImport(receipt: PlaylistImportReceipt)
    suspend fun legacyTargets(): Set<String>
    /** Whether [restorePairs] has finished for this account. Survives [clear]. */
    suspend fun pairsRestored(target: String): Boolean
    suspend fun markPairsRestored(target: String)
    /**
     * Written right before restored pairs are saved, to recognise them if the app dies right after. It means nothing
     * while the playlists are not as [PairRestore.after]. Gone with [markPairsRestored].
     */
    suspend fun restoring(target: String): PairRestore?
    suspend fun setRestoring(target: String, restore: PairRestore)
    /**
     * The last question about playlists and what the user said to it, from when it comes up until the next agreement.
     * [PlaylistChoice.OPEN] also stands for a stored value that this version cannot read.
     */
    suspend fun answer(target: String): PlaylistAnswer?
    suspend fun setAnswer(target: String, answer: PlaylistAnswer?)
    /** The signature of the playlists last sent, until the server is known to have them. */
    suspend fun sentPlaylists(target: String): String?
    suspend fun setSentPlaylists(target: String, signature: String?)
}

@Singleton
class SharedPreferencesSyncBaseStore @Inject constructor(@ApplicationContext private val context: Context) : SyncBaseStore {
    private val prefs by lazy { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
    override suspend fun get(domain: SyncBase, target: String): SyncSignatures? = withContext(Dispatchers.IO) {
        if (prefs.getString(domain.keyPrefix + KEY_TARGET, null) != target) return@withContext null
        val remote = prefs.getString(domain.keyPrefix + KEY_SIGNATURE, null) ?: return@withContext null
        val local = prefs.getString(domain.keyPrefix + KEY_LOCAL_SIGNATURE, null) ?: remote
        SyncSignatures(remote, local, prefs.getBoolean(domain.keyPrefix + KEY_PAIRS, false))
    }
    override suspend fun set(domain: SyncBase, target: String, signature: String, localSignature: String, pairs: Boolean, version: Long?) = withContext(Dispatchers.IO) {
        val editor = prefs.edit()
        if (version != null) editor.keepVersion(target, version)
        editor.agreement(domain, target, signature, localSignature, pairs)
        if (version != null && domain == SyncBase.PLAYLISTS) {
            if (!editor.commit()) throw IOException("Could not save the playlist agreement")
        } else editor.apply()
    }
    override suspend fun version(target: String): Long? = withContext(Dispatchers.IO) {
        prefs.getLong("version_$target", -1).takeIf { it >= 0 }
    }
    override suspend fun recordVersion(target: String, version: Long) = withContext(Dispatchers.IO) {
        prefs.edit().keepVersion(target, version).apply()
    }

    private fun SharedPreferences.Editor.keepVersion(target: String, version: Long) =
        putLong("version_$target", maxOf(version, prefs.getLong("version_$target", -1)))

    private fun SharedPreferences.Editor.agreement(domain: SyncBase, target: String, signature: String, local: String, pairs: Boolean) =
        putString(domain.keyPrefix + KEY_TARGET, target).putString(domain.keyPrefix + KEY_SIGNATURE, signature)
            .putString(domain.keyPrefix + KEY_LOCAL_SIGNATURE, local).putBoolean(domain.keyPrefix + KEY_PAIRS, pairs)

    override suspend fun finishImport(receipt: PlaylistImportReceipt) = withContext(Dispatchers.IO) {
        val (target, remote, local, pairs, version) = receipt
        val editor = prefs.edit().agreement(SyncBase.PLAYLISTS, target, remote, local, pairs)
            .remove("answer_$target").remove("sent_$target")
        if (version != null) editor.keepVersion(target, version)
        if (!editor.commit()) throw IOException("Could not save the playlist agreement")
    }

    override suspend fun recordRollback(target: String, version: Long) = withContext(Dispatchers.IO) {
        val hadPlaylists = prefs.getString(SyncBase.PLAYLISTS.keyPrefix + KEY_TARGET, null) == target
        val editor = clearAccount(target).putLong("version_$target", version)
        if (hadPlaylists) editor.agreement(SyncBase.PLAYLISTS, target, LOST_AGREEMENT, LOST_AGREEMENT, false)
        if (!editor.commit()) throw IOException("Could not save the server rollback")
    }

    override suspend fun clear(target: String) = withContext(Dispatchers.IO) { clearAccount(target).apply() }

    private fun clearAccount(target: String): SharedPreferences.Editor {
        val editor = prefs.edit().remove("version_$target").remove("answer_$target").remove("sent_$target")
        SyncBase.entries.forEach { domain ->
            if (prefs.getString(domain.keyPrefix + KEY_TARGET, null) == target) {
                editor.remove(domain.keyPrefix + KEY_TARGET).remove(domain.keyPrefix + KEY_SIGNATURE)
                    .remove(domain.keyPrefix + KEY_LOCAL_SIGNATURE).remove(domain.keyPrefix + KEY_PAIRS)
            }
        }
        return editor
    }
    override suspend fun legacyTargets(): Set<String> = withContext(Dispatchers.IO) {
        SyncBase.entries.mapNotNull { prefs.getString(it.keyPrefix + KEY_TARGET, null) }
            .filterNot { '#' in it }.toSet()
    }
    override suspend fun pairsRestored(target: String): Boolean = withContext(Dispatchers.IO) {
        prefs.getBoolean("pairs_restored_$target", false)
    }
    override suspend fun markPairsRestored(target: String) = withContext(Dispatchers.IO) {
        prefs.edit { putBoolean("pairs_restored_$target", true).remove("restoring_$target") }
    }
    override suspend fun restoring(target: String): PairRestore? = withContext(Dispatchers.IO) {
        prefs.getString("restoring_$target", null)?.split(' ')?.takeIf { it.size == 3 }?.let { (before, old, after) -> PairRestore(before, old, after) }
    }
    override suspend fun setRestoring(target: String, restore: PairRestore) = withContext(Dispatchers.IO) {
        // On disk before the playlists are.
        prefs.edit(commit = true) { putString("restoring_$target", restore.run { "$before $oldBefore $after" }) }
    }
    override suspend fun answer(target: String): PlaylistAnswer? = withContext(Dispatchers.IO) {
        val fields = prefs.getString("answer_$target", null)?.split(' ') ?: return@withContext null
        val choice = PlaylistChoice.entries.firstOrNull { it.name == fields[0] && fields.size in 3..4 } ?: PlaylistChoice.OPEN
        PlaylistAnswer(fields.getOrElse(1) { "" }, fields.getOrElse(2) { "" }, choice, fields.getOrNull(3)?.toLongOrNull())
    }
    override suspend fun setAnswer(target: String, answer: PlaylistAnswer?) = withContext(Dispatchers.IO) {
        val editor = prefs.edit().putString("answer_$target", answer?.run { "$choice $local $remote" + (importVersion?.let { " $it" } ?: "") })
        if (answer?.choice == PlaylistChoice.SERVER) {
            if (!editor.commit()) throw IOException("Could not journal the accepted playlist import")
        } else editor.apply()
    }
    override suspend fun sentPlaylists(target: String): String? = withContext(Dispatchers.IO) { prefs.getString("sent_$target", null) }
    override suspend fun setSentPlaylists(target: String, signature: String?) = withContext(Dispatchers.IO) {
        prefs.edit { putString("sent_$target", signature) }
    }
    private companion object {
        // Retain legacy storage so the first snapshot can verify and re-key old agreements.
        const val FILE = "sync_app_state_base"
        const val KEY_TARGET = "target"
        const val KEY_SIGNATURE = "signature"
        const val KEY_LOCAL_SIGNATURE = "local_signature"
        const val KEY_PAIRS = "pairs"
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
 * dropped, keys sorted. Empty pairs are omitted. A missing namespace is the empty list. Credentials in
 * addresses are left out, as some devices still send them; older versions signed them too ([withCredentials]).
 */
internal fun playlistsSignature(playlists: JsonElement?, withCredentials: Boolean = false): String {
    fun rows(element: JsonElement?) = JsonArray((element as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .sortedBy { it.number("position") }.map { JsonObject(it - "id") })
    val entries = ((if (withCredentials) playlists else playlists?.withoutCredentials()) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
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

/**
 * Whether both are the same playlists. Every device counts the songs of a combined playlist itself, also when it only
 * plays it, so copies that differ in nothing but these counts are the same.
 */
internal fun samePlaylists(a: JsonElement, b: JsonElement): Boolean =
    playlistsSignature(a) == playlistsSignature(b) || playlistsSignature(a.withoutCombinedCounts()) == playlistsSignature(b.withoutCombinedCounts())

private fun JsonElement.withoutCombinedCounts(): JsonElement = if (this !is JsonArray) this else JsonArray(map { entry ->
    val playlist = (entry as? JsonObject)?.get("playlist") as? JsonObject
    if (playlist?.string("playlist_type")?.trim()?.lowercase() == "union") JsonObject(entry + ("playlist" to JsonObject(playlist - "track_count"))) else entry
})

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
