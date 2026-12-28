package com.anyplayer.android.sync

import com.anyplayer.android.core.model.QueueState
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.songKey
import kotlinx.serialization.json.*

/** The `queue_links` list sent next to `queue`: each item's song at `index` is linked to the next entry. */
internal fun encodeQueueLinks(queue: QueueState): JsonArray = buildJsonArray {
    for (index in queue.links) {
        val first = queue.entries[index].track.songKey()
        val second = queue.entries[index + 1].track.songKey()
        addJsonObject {
            put("index", index)
            put("first_source", first.wireSource); put("first_track_id", first.id)
            put("second_source", second.wireSource); put("second_track_id", second.id)
        }
    }
}

/**
 * Ascending indices into [queue] that are linked to the next entry; null when the sender does not know links.
 * Items whose songs do not match [queue] are dropped: an older app may have replaced the queue under them.
 */
internal fun decodeQueueLinks(data: JsonObject, queue: List<Track>): Set<Int>? {
    val items = data["queue_links"] as? JsonArray ?: return null
    return items.mapNotNullTo(sortedSetOf<Int>()) { item ->
        val link = item as? JsonObject ?: return@mapNotNullTo null
        val index = (link["index"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNullTo null
        val first = queue.getOrNull(index)?.songKey() ?: return@mapNotNullTo null
        val second = queue.getOrNull(index + 1)?.songKey() ?: return@mapNotNullTo null
        index.takeIf {
            link.string("first_source") == first.wireSource && link.string("first_track_id") == first.id &&
                link.string("second_source") == second.wireSource && link.string("second_track_id") == second.id
        }
    }
}

private val SongKey.wireSource get() = source.name.lowercase()
