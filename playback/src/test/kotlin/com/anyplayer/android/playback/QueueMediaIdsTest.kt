package com.anyplayer.android.playback

import com.anyplayer.android.core.model.*
import com.anyplayer.android.playback.session.QueueMediaIds
import org.junit.Assert.*
import org.junit.Test

class QueueMediaIdsTest {
    private val spotify = "4uLU6hMCjMI75M1A2tKUQC"
    private fun track(id: String) = Track(id, id, "Artist", source = SourceType.SPOTIFY)
    private val queue = QueueState(
        entries = listOf(QueueEntry(7, track("7")), QueueEntry(8, track("spotify:track:$spotify")), QueueEntry(9, track(spotify))),
        order = listOf(0, 1, 2), cursor = 0,
    )

    @Test fun `uids win, then the first entry whose track id matches across Spotify formats`() {
        val ids = QueueMediaIds(queue)
        assertEquals(9L, ids.resolve("9")?.uid)
        assertEquals(7L, ids.resolve("7")?.uid)
        assertEquals(8L, ids.resolve(spotify)?.uid)
        assertEquals(8L, ids.resolve("spotify:track:$spotify")?.uid)
    }

    @Test fun `non-canonical numbers are track ids, not uids`() {
        val ids = QueueMediaIds(queue)
        assertNull(ids.resolve("007"))
        assertNull(ids.resolve("+9"))
        assertNull(ids.resolve("missing"))
    }
}
