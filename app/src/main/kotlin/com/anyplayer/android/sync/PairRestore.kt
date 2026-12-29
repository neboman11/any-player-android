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
    val oldBefore = playlistsSignature(config.exportPlaylistsWithCredentials(), withCredentials = true)
    config.importMissingPairs(snapshot["playlists"] ?: JsonArray(emptyList()))
    val after = playlistsSignature(config.exportPlaylistsJson())
    if (after == before) return
    val agreed = base.get(SyncBase.PLAYLISTS, target)
    // With unsynced edits the base stays, so they still count as a local change.
    if (agreed != null && (before == agreed.local || oldBefore == agreed.local)) base.set(SyncBase.PLAYLISTS, target, agreed.remote, after, pairs = true)
    // The user answered for these playlists; the restored pairs are no edit that asks for a new answer.
    base.answer(target)?.takeIf { it.local == before }?.let { base.setAnswer(target, it.copy(local = after)) }
}
