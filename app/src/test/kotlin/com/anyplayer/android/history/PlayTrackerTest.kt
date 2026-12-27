package com.anyplayer.android.history

import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.db.entity.PlayOutboxEntity
import org.junit.Assert.*
import org.junit.Test

class PlayTrackerTest {
    private var ids = 0
    private val tracker = PlayTracker({ "play-${ids++}" }, { 60 })
    private val rows = mutableListOf<PlayOutboxEntity>()
    private var now = 0L

    private fun song(id: String, durationMs: Long? = 200_000, source: SourceType = SourceType.SPOTIFY, filler: Boolean = false) =
        Track(id, id, "Artist", durationMs = durationMs, source = source, imageUrl = "https://img/$id", isDjFiller = filler)

    private fun at(seconds: Long, track: Track?, position: Long, playing: Boolean = true, uid: Long = 1) {
        now = seconds * 1000
        rows += tracker.update(PlaySample(track, uid, playing, position * 1000, track?.durationMs, now, 1_000_000 + now))
    }
    private val finished get() = rows.filter { it.finished }

    @Test fun `a song counts after thirty seconds and is completed when it changes`() {
        at(0, song("a"), 0)
        assertEquals(30_000L, tracker.untilCounted())
        at(29, song("a"), 29); assertTrue(rows.isEmpty())
        at(30, song("a"), 30)
        assertFalse(rows.single().finished)
        assertNull(tracker.untilCounted())
        at(120, song("b"), 0)
        val play = finished.single()
        assertEquals("play-0", play.id)
        assertEquals(120_000L, play.listenedMs)
        assertEquals(1_000_000L, play.startedAtMs)
        assertEquals(1_120_000L, play.endedAtMs)
        assertEquals(60, play.utcOffsetMinutes)
    }

    @Test fun `short songs count at half and unknown lengths at thirty seconds`() {
        assertEquals(10_000L, PlayTracker.countsAtMs(20_000))
        assertEquals(30_000L, PlayTracker.countsAtMs(60_000))
        assertEquals(30_000L, PlayTracker.countsAtMs(null))
    }

    @Test fun `skipped songs are not recorded`() {
        at(0, song("a"), 0); at(20, song("b"), 0); at(25, null, 0, playing = false)
        assertTrue(rows.isEmpty())
    }

    @Test fun `pauses and seeks add no listened time`() {
        at(0, song("a"), 0)
        at(20, song("a"), 20, playing = false)
        at(500, song("a"), 20)
        at(505, song("a"), 100)
        assertTrue(rows.isEmpty())
        at(520, song("b"), 0)
        assertEquals(40_000L, finished.single().listenedMs)
    }

    @Test fun `repeating a song is a new play but restarting it midway is not`() {
        at(0, song("a"), 0)
        at(100, song("a"), 0)
        at(300, song("a"), 0)
        assertEquals(listOf(300_000L), finished.map { it.listenedMs })
        at(400, song("b"), 0)
        assertEquals(listOf("play-0", "play-1"), finished.map { it.id })
    }

    @Test fun `replaying after the queue ended is a new play`() {
        at(0, song("a"), 0); at(200, song("a"), 200, playing = false)
        assertEquals(1, finished.size)
        at(900, song("a"), 0, playing = false); at(901, song("a"), 0); at(1000, song("b"), 0)
        assertEquals(2, finished.size)
    }

    @Test fun `a queue replaced by sync keeps the same play`() {
        at(0, song("a"), 0)
        at(60, song("a"), 0, playing = false, uid = 7)
        at(61, song("a"), 60, uid = 7)
        at(100, song("b"), 0, uid = 8)
        assertEquals(99_000L, finished.single().listenedMs)
    }

    @Test fun `the same song queued twice counts twice when skipped to`() {
        at(0, song("a"), 0); at(60, song("a"), 0, uid = 2); at(120, song("b"), 0, uid = 3)
        assertEquals(listOf(60_000L, 60_000L), finished.map { it.listenedMs })
    }

    @Test fun `sleeping past the end of a song adds only what was left of it`() {
        at(0, song("a"), 0); at(150, song("a"), 150); at(7_200, song("b"), 0)
        val play = finished.single()
        assertEquals(200_000L, play.listenedMs)
        assertEquals(1_200_000L, play.endedAtMs)
    }

    @Test fun `DJ filler is never recorded and server artwork never leaves the device`() {
        at(0, song("dj", filler = true), 0); at(60, song("p", source = SourceType.PLEX), 0); at(120, song("s"), 0); at(180, null, 0)
        assertEquals(listOf("p", "s"), finished.map { it.trackId })
        assertEquals(listOf(null, "https://img/s"), finished.map { it.imageUrl })
    }
}
