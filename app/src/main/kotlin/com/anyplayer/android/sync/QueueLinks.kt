package com.anyplayer.android.sync

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.QueueState
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.songKey
import com.anyplayer.android.core.model.withoutCredentials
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

/**
 * The queue in a received app state. Entries this version can't read are left out of [tracks], while the sender's
 * indices count them. Addresses are cleaned: older versions send them with credentials, which are not for this device.
 */
internal class RemoteQueue(private val data: JsonObject) {
    val current: Track? = decodeTrack(data["current_track"])
    private val sent: List<Track?> = (data["queue"] as? JsonArray)?.map(::decodeTrack).orEmpty()
    val tracks: List<Track> = sent.filterNotNull()

    /** The position in [tracks] of the copy of [current] the sender plays, if it named one; without it the first copy counts. */
    val currentIndex: Int? get() {
        val index = data["current_queue_index"].wholeNumber() ?: return null
        val named = sent.getOrNull(index) ?: return null
        return position(index).takeIf { current != null && sameTrack(named, current) && isRepeated(tracks, current) }
    }

    /**
     * Ascending indices into [tracks] that are linked to the next entry; null when the sender does not know links.
     * Items whose songs do not match the queue are dropped: an older app may have replaced the queue under them.
     */
    val links: Set<Int>? get() {
        val items = data["queue_links"] as? JsonArray ?: return null
        return items.mapNotNullTo(sortedSetOf<Int>()) { item ->
            val link = item as? JsonObject ?: return@mapNotNullTo null
            val index = link["index"].wholeNumber() ?: return@mapNotNullTo null
            val first = sent.getOrNull(index)?.songKey() ?: return@mapNotNullTo null
            val second = sent.getOrNull(index + 1)?.songKey() ?: return@mapNotNullTo null
            position(index).takeIf {
                link.text("first_source") == first.wireSource && link.text("first_track_id") == first.id &&
                    link.text("second_source") == second.wireSource && link.text("second_track_id") == second.id
            }
        }
    }

    private fun position(sentIndex: Int) = if (sent.size == tracks.size) sentIndex else sent.subList(0, sentIndex).count { it != null }
}

private fun decodeTrack(element: JsonElement?): Track? = try {
    element?.let { AppJson.decodeFromJsonElement(Track.serializer(), it) }?.withoutCredentials()
} catch (_: Exception) { null }

private fun isRepeated(queue: List<Track>, track: Track): Boolean {
    val first = queue.indexOfFirst { sameTrack(it, track) }
    return first >= 0 && (first + 1 until queue.size).any { sameTrack(queue[it], track) }
}

private val SongKey.wireSource get() = source.name.lowercase()

// Desktop reads these fields by the same rules: whole numbers without a fraction or exponent, and quoted text.
private val WHOLE_NUMBER = Regex("0|[1-9][0-9]*")
private fun JsonElement?.wholeNumber(): Int? =
    (this as? JsonPrimitive)?.takeIf { !it.isString && WHOLE_NUMBER.matches(it.content) }?.content?.toIntOrNull()
private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

/** This received song with what only [local] knows about it: other apps and versions send fewer details. */
internal fun Track.keepingDetailsOf(local: Track): Track = copy(album = album ?: local.album, durationMs = durationMs ?: local.durationMs,
    bitrateKbps = bitrateKbps ?: local.bitrateKbps, sampleRateHz = sampleRateHz ?: local.sampleRateHz, enriched = enriched ?: local.enriched)
