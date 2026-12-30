package com.anyplayer.android.sync

import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SyncSignaturesTest {
    private val first = """{"first_source":"plex","first_track_id":"𐀀","second_source":"spotify","second_track_id":"b"}"""
    private val second = """{"first_source":"plex","first_track_id":"","second_source":"spotify","second_track_id":"c"}"""

    private fun playlistSignature(pairs: String? = null): String {
        val field = if (pairs == null) "" else """, "pairs": [$pairs]"""
        return playlistsSignature(Json.parseToJsonElement("""[{"playlist":{"id":"p"}$field}]"""))
    }

    @Test fun signatureIgnoresPairOrderAndEmptyList() {
        val expected = "94a404ac2fccf162eff9734bc7ce105c1473e719a483d6cf3dec2207ed5cd250"
        assertEquals(expected, playlistSignature("$first,$second"))
        assertEquals(expected, playlistSignature("$second,$first"))
        assertEquals(playlistSignature(), playlistSignature(""))
    }

    @Test fun signatureChangesWithPairs() {
        assertNotEquals(playlistSignature(), playlistSignature(first))
        assertNotEquals(playlistSignature(first), playlistSignature(second))
    }

    private fun track(id: String) = Track(id, "Title $id", "Artist", source = SourceType.SPOTIFY)

    @Test fun queueSignatureIncludesLinksOnlyWhenPresent() {
        val a = track("a")
        val queue = listOf(a, track("b"))
        val unpaired = "e22c961191f1027d4a002ba0a8ccd7fb34fe3e708a6f6110b91933890d92e131"
        assertEquals(unpaired, appStateSignature(a, queue, false, "off"))
        assertEquals(unpaired, appStateSignature(a, queue, false, "off", links = emptyList()))
        assertEquals("8f62e171efd607663926d9846eaa675b7e6307b2891025753a39fa95d05060fc",
            appStateSignature(a, queue, false, "off", links = listOf(0)))
    }

    @Test fun queueSignatureShiftsLinksWhenCurrentIsPrepended() {
        val current = track("z")
        val queue = listOf(track("a"), track("b"))
        val expected = "5b9e396eeee44a7cc286b13f0093f80acc957f95cedf60033e39f907d3703cd8"
        assertEquals(expected, appStateSignature(current, queue, false, "off", links = listOf(0)))
        assertEquals(expected, appStateSignature(current, listOf(current) + queue, false, "off", links = listOf(1)))
    }
}
