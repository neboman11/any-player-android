package com.anyplayer.android.sync

import com.anyplayer.android.data.transfer.ConfigFiles
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** The [playlistsSignature]s around [restorePairs]; [oldBefore] as versions signed that did not remove credentials. */
data class PairRestore(val before: String, val oldBefore: String, val after: String)

/**
 * App versions without song pairs imported playlists without their pairs, yet recorded them as in sync.
 * Copies those pairs from [snapshot], so that no merge or upload can erase them there. Runs in the caller's
 * playlist transaction, so that no edit can land between the two signatures. Nothing else is changed here: the
 * agreement has to follow the commit, see [adopt].
 */
internal suspend fun restorePairs(snapshot: JsonObject, config: ConfigFiles): PairRestore {
    val before = playlistsSignature(config.exportPlaylistsJson())
    val oldBefore = playlistsSignature(config.exportPlaylistsWithCredentials(), withCredentials = true)
    config.importMissingPairs(snapshot["playlists"] ?: JsonArray(emptyList()))
    return PairRestore(before, oldBefore, playlistsSignature(config.exportPlaylistsJson()))
}

/** Counts [restored] playlists, once they are saved, as what they were before: the restored pairs are no edit of the user. */
internal suspend fun SyncBaseStore.adopt(restored: PairRestore, target: String) {
    val agreed = get(SyncBase.PLAYLISTS, target)
    // With unsynced edits the base stays, so they still count as a local change.
    if (agreed != null && (restored.before == agreed.local || restored.oldBefore == agreed.local)) {
        set(SyncBase.PLAYLISTS, target, agreed.remote, restored.after, pairs = true)
    }
    answer(target)?.takeIf { it.local == restored.before }?.let { setAnswer(target, it.copy(local = restored.after)) }
}
