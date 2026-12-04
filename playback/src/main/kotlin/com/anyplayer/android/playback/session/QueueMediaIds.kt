package com.anyplayer.android.playback.session

import com.anyplayer.android.core.model.QueueEntry
import com.anyplayer.android.core.model.QueueState
import com.anyplayer.android.core.model.normalizeSpotifyTrackId

/** Resolves Media3 media ids against one queue snapshot: a queue uid first, else the first entry whose
 * track id matches (legacy track-id ids). Indices are built lazily once, so resolving m ids is O(n + m). */
internal class QueueMediaIds(private val queue: QueueState) {
    private val byUid by lazy(LazyThreadSafetyMode.NONE) { queue.entries.associateBy { it.uid } }
    private val byTrackId by lazy(LazyThreadSafetyMode.NONE) {
        HashMap<String, QueueEntry>(queue.entries.size * 2).apply {
            for (entry in queue.entries) putIfAbsent(normalizeSpotifyTrackId(entry.track.id), entry)
        }
    }
    fun resolve(mediaId: String): QueueEntry? =
        mediaId.toLongOrNull()?.takeIf { it.toString() == mediaId }?.let(byUid::get)
            ?: byTrackId[normalizeSpotifyTrackId(mediaId)]
}
