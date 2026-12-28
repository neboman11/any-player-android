package com.anyplayer.android.sync

import com.anyplayer.android.data.transfer.ConfigFiles
import kotlinx.serialization.json.*

/**
 * App versions without song pairs imported playlists without their pairs, yet recorded them as in sync.
 * Copies those pairs from [snapshot], so that no merge or upload can erase them there. Runs in the caller's
 * playlist transaction, so that no edit can land between the two signatures. The caller marks [target] as
 * restored once that transaction is committed; until then repeating this is safe.
 */
internal suspend fun restorePairs(snapshot: JsonObject, target: String, base: SyncBaseStore, config: ConfigFiles) {
    val before = playlistsSignature(config.exportPlaylistsJson())
    config.importMissingPairs(snapshot["playlists"] ?: JsonArray(emptyList()))
    val agreed = base.get(SyncBase.PLAYLISTS, target)
    // With unsynced edits the base stays, so they still count as a local change.
    if (agreed != null && before == agreed.local) {
        base.set(SyncBase.PLAYLISTS, target, agreed.remote, playlistsSignature(config.exportPlaylistsJson()))
    }
}
