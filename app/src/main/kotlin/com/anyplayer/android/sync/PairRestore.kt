package com.anyplayer.android.sync

import com.anyplayer.android.data.transfer.ConfigFiles
import kotlinx.serialization.json.*

/**
 * App versions without song pairs imported playlists without their pairs, yet recorded them as in sync. Once
 * per account, copies those pairs from [snapshot] before a merge or upload could erase them there. Runs in the
 * caller's playlist transaction, so that no edit can land between the two signatures.
 */
internal suspend fun restorePairs(snapshot: JsonObject, target: String, base: SyncBaseStore, config: ConfigFiles) {
    if (base.pairsRestored(target)) return
    val before = playlistsSignature(config.exportPlaylistsJson())
    config.importMissingPairs(snapshot["playlists"] ?: JsonArray(emptyList()))
    val agreed = base.get(SyncBase.PLAYLISTS, target)
    // With unsynced edits the base stays, so they still count as a local change.
    if (agreed != null && before == agreed.local) {
        base.set(SyncBase.PLAYLISTS, target, agreed.remote, playlistsSignature(config.exportPlaylistsJson()))
    }
    base.markPairsRestored(target)
}
