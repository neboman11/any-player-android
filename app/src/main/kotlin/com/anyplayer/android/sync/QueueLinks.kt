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
 * The `current_queue_index` sent next to `queue`: the position of the current entry in it. Only sent when
 * that queue holds the current song more than once; null otherwise.
 */
internal fun encodeCurrentIndex(queue: QueueState): Int? {
    val current = queue.current?.track ?: return null
    return queue.order[queue.cursor].takeIf { isRepeated(queue.entries.map { it.track }, current) }
}

/** The position of [current] in [queue] if the sender named a valid one; without it the first copy counts. */
internal fun decodeCurrentIndex(data: JsonObject, queue: List<Track>, current: Track?): Int? {
    if (current == null) return null
    val index = data["current_queue_index"].wholeNumber() ?: return null
    return index.takeIf { queue.getOrNull(it)?.let { track -> sameTrack(track, current) } == true && isRepeated(queue, current) }
}

private fun isRepeated(queue: List<Track>, track: Track): Boolean {
    val first = queue.indexOfFirst { sameTrack(it, track) }
    return first >= 0 && (first + 1 until queue.size).any { sameTrack(queue[it], track) }
}

/**
 * Ascending indices into [queue] that are linked to the next entry; null when the sender does not know links.
 * Items whose songs do not match [queue] are dropped: an older app may have replaced the queue under them.
 */
internal fun decodeQueueLinks(data: JsonObject, queue: List<Track>): Set<Int>? {
    val items = data["queue_links"] as? JsonArray ?: return null
    return items.mapNotNullTo(sortedSetOf<Int>()) { item ->
        val link = item as? JsonObject ?: return@mapNotNullTo null
        val index = link["index"].wholeNumber() ?: return@mapNotNullTo null
        val first = queue.getOrNull(index)?.songKey() ?: return@mapNotNullTo null
        val second = queue.getOrNull(index + 1)?.songKey() ?: return@mapNotNullTo null
        index.takeIf {
            link.text("first_source") == first.wireSource && link.text("first_track_id") == first.id &&
                link.text("second_source") == second.wireSource && link.text("second_track_id") == second.id
        }
    }
}

private val SongKey.wireSource get() = source.name.lowercase()

// Desktop reads these fields by the same rules: whole numbers without a fraction or exponent, and quoted text.
private val WHOLE_NUMBER = Regex("0|[1-9][0-9]*")
private fun JsonElement?.wholeNumber(): Int? =
    (this as? JsonPrimitive)?.takeIf { !it.isString && WHOLE_NUMBER.matches(it.content) }?.content?.toIntOrNull()
private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
