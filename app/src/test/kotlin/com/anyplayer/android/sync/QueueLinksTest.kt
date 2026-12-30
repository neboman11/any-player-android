package com.anyplayer.android.sync

import com.anyplayer.android.core.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class QueueLinksTest {
    private val spotify = Track("spotify:track:s", "S", "Artist", source = SourceType.SPOTIFY)
    private val tracks = listOf(song, secondSong, spotify, song)
    private fun state(links: Set<Int>) = QueueState(entries = tracks.mapIndexed { i, track -> QueueEntry(i + 1L, track, i in links) })
    private fun data(links: JsonElement) = buildJsonObject { put("queue_links", links) }
    private fun item(index: Int, first: String, second: String, secondSource: String = "jellyfin") = buildJsonObject {
        put("index", index)
        put("first_source", "jellyfin"); put("first_track_id", first)
        put("second_source", secondSource); put("second_track_id", second)
    }

    @Test fun queueLinksUseSongKeysAndSurviveARoundTrip() {
        val encoded = encodeQueueLinks(state(setOf(0, 1)))
        assertEquals(item(0, "one", "two"), encoded[0])
        assertEquals(item(1, "two", "s", "spotify"), encoded[1])
        assertEquals(2, encoded.size)
        assertEquals(setOf(0, 1), decodeQueueLinks(data(encoded), tracks))
    }

    @Test fun queueLinksDropItemsThatDoNotMatchQueue() {
        val links = buildJsonArray {
            add(item(1, "two", "s", "spotify"))
            add(item(0, "one", "two"))
            add(item(0, "two", "one")) // reversed
            add(item(2, "one", "two")) // moved
            add(item(1, "two", "s", "plex")) // other source
            add(item(3, "one", "two")) // no next entry
            add(item(-1, "one", "two"))
            add(item(9, "one", "two"))
            add(JsonPrimitive("broken"))
            add(JsonObject(item(2, "one", "two") - "index"))
        }
        assertEquals("Ascending, as signed", listOf(0, 1), decodeQueueLinks(data(links), tracks)?.toList())
        assertEquals(emptySet<Int>(), decodeQueueLinks(data(links), emptyList()))
    }

    @Test fun missingQueueLinksDifferFromEmptyOnes() {
        assertNull(decodeQueueLinks(JsonObject(emptyMap()), tracks))
        assertNull(decodeQueueLinks(data(JsonNull), tracks))
        assertEquals(emptySet<Int>(), decodeQueueLinks(data(JsonArray(emptyList())), tracks))
    }

    @Test fun numbersAndIdsOfTheWrongKindAreIgnored() {
        val numbered = listOf(song.copy(id = "7"), secondSong)
        fun links(index: String, id: String = "\"7\"", second: String = "\"two\"") = AppJson.parseToJsonElement("""{"queue_links":[
            {"index":$index,"first_source":"jellyfin","first_track_id":$id,"second_source":"jellyfin","second_track_id":$second}]}""").jsonObject
        assertEquals(setOf(0), decodeQueueLinks(links("0"), numbered))
        for (index in listOf("0.0", "0e0", "-0", "\"0\"", "null", "true", "99999999999"))
            assertEquals(index, emptySet<Int>(), decodeQueueLinks(links(index), numbered))
        assertEquals("a number is no id", emptySet<Int>(), decodeQueueLinks(links("0", id = "7"), numbered))
        assertEquals(emptySet<Int>(), decodeQueueLinks(links("0", id = "null"), listOf(song.copy(id = "null"), secondSong)))
        assertEquals(emptySet<Int>(), decodeQueueLinks(links("0", second = "true"), listOf(song.copy(id = "7"), song.copy(id = "true"))))
    }
}
