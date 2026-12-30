package com.anyplayer.android.core.model

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class BreakScheduleTest {
    private fun queue(count: Int = 20): QueueState = QueueOps.replace(QueueState(), (0 until count).map {
        Track(id = "$it", title = "$it", artist = "Artist", source = SourceType.CUSTOM, url = "file:///song$it.wav")
    }, 0, Random(0))
    private fun enabled(q: QueueState) = reduce(BreakSchedule(), ScheduleEvent.Enabled(true), q, Random(9))
    private fun move(s: BreakSchedule, q: QueueState, cursor: Int) = reduce(s, ScheduleEvent.CursorMoved, q.copy(cursor = cursor), Random(0))

    private fun pairedQueue(): QueueState = QueueOps.replace(
        QueueState(), (0 until 6).map { Track(id = "$it", title = "$it", artist = "Artist", source = SourceType.CUSTOM, url = "file:///song$it.wav") },
        0, Random(0), links = setOf(1, 2),
    )

    @Test fun breakNeverTargetsInsideBlock() {
        val q = pairedQueue()
        val s = reduce(BreakSchedule(enabled = true, songsUntilBreak = 1, anchorOrderPos = 0, orderVersion = q.contentVersion), ScheduleEvent.CursorMoved, q, Random(0))
        assertEquals(q.entryAt(4).uid, s.targetUid)
        assertEquals(1, s.songsAway(q))
    }

    @Test fun blockCountsAsOneSong() {
        val q = pairedQueue()
        var s = BreakSchedule(enabled = true, songsUntilBreak = 3, anchorOrderPos = 1, orderVersion = q.contentVersion)
        s = move(s, q, 2)
        assertEquals(3, s.songsUntilBreak)
        s = move(s, q, 3)
        assertEquals(3, s.songsUntilBreak)
        s = move(s, q, 4)
        assertEquals(2, s.songsUntilBreak)
    }

    @Test fun unplayableBlockCountsOnce() {
        val original = pairedQueue()
        val q = original.copy(entries = original.entries.mapIndexed { i, e ->
            if (i in 1..3) e.copy(track = e.track.copy(url = null)) else e
        })
        val s = reduce(BreakSchedule(enabled = true, songsUntilBreak = 0, anchorOrderPos = 0, orderVersion = q.contentVersion), ScheduleEvent.CursorMoved, q, Random(0))
        assertEquals(q.entryAt(4).uid, s.targetUid)
        assertEquals(1, s.songsAway(q))
    }

    @Test fun unplayableFirstSongTargetsNextInBlock() {
        val original = pairedQueue()
        val q = original.copy(entries = original.entries.mapIndexed { i, e -> if (i == 1) e.copy(track = e.track.copy(url = null)) else e })
        val s = reduce(BreakSchedule(enabled = true, songsUntilBreak = 0, anchorOrderPos = 0, orderVersion = q.contentVersion), ScheduleEvent.CursorMoved, q, Random(0))
        assertEquals(q.entryAt(2).uid, s.targetUid)
        assertEquals(0, s.songsAway(q))
    }

    @Test fun `enable prepares future target immediately with random interval`() {
        val q = queue()
        for (seed in 0..100) {
            val s = reduce(BreakSchedule(), ScheduleEvent.Enabled(true), q, Random(seed))
            assertTrue(s.songsUntilBreak in 3..5)
            assertEquals(q.entryAt(s.songsUntilBreak + 1).uid, s.targetUid)
            assertEquals(s.songsUntilBreak, s.songsAway(q))
        }
    }
    @Test fun `forward jump counts every real song`() {
        val q = queue(); val s = enabled(q)
        val moved = move(s, q, 2)
        assertEquals(s.songsUntilBreak - 2, moved.songsUntilBreak)
        assertEquals(s.targetUid, moved.targetUid)
    }
    @Test fun `repeated cursor event does not count`() {
        val q = queue(); val s = enabled(q)
        assertEquals(s, move(s, q, 0))
    }
    @Test fun `backward movement reanchors without counting`() {
        val q = queue(); val s = move(enabled(q), q, 2)
        val back = move(s, q, 0)
        assertEquals(s.songsUntilBreak, back.songsUntilBreak)
        assertEquals(0, back.anchorOrderPos)
    }
    @Test fun `one song backward bounce preserves ready target and counts only new advances`() {
        val q = queue()
        val s = move(enabled(q), q, 2)
        val back = move(s, q, 1)
        assertEquals(s.targetUid, back.targetUid)
        assertEquals(s.anchorOrderPos, back.anchorOrderPos)
        assertEquals(s.songsUntilBreak, back.songsUntilBreak)
        assertEquals(s, move(back, q, 2))
        val forward = move(back, q, 3)
        assertEquals(s.targetUid, forward.targetUid)
        assertEquals(s.songsUntilBreak - 1, forward.songsUntilBreak)
    }
    private fun assertPreviousBlockBounce(backPos: Int) {
        val original = queue(8)
        val q = original.copy(entries = original.entries.mapIndexed { i, entry ->
            entry.copy(linkedToNext = i in 1..2)
        })
        val initial = BreakSchedule(enabled = true, songsUntilBreak = 4, anchorOrderPos = 0, orderVersion = q.contentVersion)
        val atY = move(initial, q, 4)
        assertEquals(2, atY.songsUntilBreak)
        assertEquals(q.entryAt(7).uid, atY.targetUid)
        val back = move(atY, q, backPos)
        assertEquals(atY.targetUid, back.targetUid)
        assertEquals(atY.anchorOrderPos, back.anchorOrderPos)
        assertEquals(atY.songsUntilBreak, back.songsUntilBreak)
        assertEquals(atY, move(back, q, 4))
    }

    @Test fun `backward bounce to middle of previous block preserves countdown`() = assertPreviousBlockBounce(2)

    @Test fun `backward bounce to start of previous block preserves countdown`() = assertPreviousBlockBounce(1)

    @Test fun `backward two blocks reanchors without counting`() {
        val original = queue(8)
        val q = original.copy(entries = original.entries.mapIndexed { i, entry ->
            entry.copy(linkedToNext = i in 1..2)
        })
        val atY = move(BreakSchedule(enabled = true, songsUntilBreak = 4, anchorOrderPos = 0, orderVersion = q.contentVersion), q, 4)
        val back = move(atY, q, 0)
        assertEquals(0, back.anchorOrderPos)
        assertEquals(atY.songsUntilBreak, back.songsUntilBreak)
        assertEquals(q.entryAt(5).uid, back.targetUid)
    }

    @Test fun `backward inside anchored block preserves schedule`() {
        val q = pairedQueue()
        val initial = BreakSchedule(enabled = true, songsUntilBreak = 2, anchorOrderPos = 0, orderVersion = q.contentVersion)
        val atC = move(initial, q, 3)
        val atB = move(atC, q, 2)
        val atA = move(atC, q, 1)
        assertEquals(atC, atB)
        assertEquals(atC, atA)
    }

    @Test fun `content edits reanchor without counting`() {
        val q = queue(); val s = enabled(q)
        val edited = q.copy(cursor = 2, contentVersion = q.contentVersion + 1)
        val result = reduce(s, ScheduleEvent.CursorMoved, edited, Random(0))
        assertEquals(s.songsUntilBreak, result.songsUntilBreak)
        assertEquals(edited.contentVersion, result.orderVersion)
    }
    @Test fun `DJ entries never count and are never targets`() {
        val q = queue(); val s = enabled(q)
        val entries = q.entries.mapIndexed { i, e -> if (i in 1..3) e.copy(track = e.track.copy(isDjFiller = true)) else e }
        val mixed = q.copy(entries = entries)
        val result = move(s, mixed, 3)
        assertEquals(s.songsUntilBreak, result.songsUntilBreak)
        assertFalse(mixed.entries.first { it.uid == result.targetUid }.track.isDjFiller)
    }
    @Test fun `unplayable entries are not break targets`() {
        val q = queue(); val s = enabled(q)
        val pos = q.orderPosOfUid(s.targetUid!!)
        val mixed = q.copy(entries = q.entries.mapIndexed { i, e -> if (i == pos) e.copy(track = e.track.copy(url = null)) else e })
        val result = reduce(s, ScheduleEvent.CursorMoved, mixed, Random(0))
        assertEquals(mixed.entryAt(pos + 1).uid, result.targetUid)
    }
    @Test fun `failed generation retries after three more real songs`() {
        val q = queue(); val failed = reduce(enabled(q), ScheduleEvent.GenerationFailed, q, Random(0))
        assertEquals(3, failed.songsUntilBreak); assertTrue(failed.failedOnCurrent)
        assertEquals(failed, move(failed, q, 0))
        val next = move(failed, q, 1)
        assertFalse(next.failedOnCurrent); assertEquals(2, next.songsUntilBreak)
    }
    @Test fun `missing due break resets to exactly three`() {
        val q = queue(); val s = enabled(q)
        val passed = move(s, q, s.songsUntilBreak + 1)
        assertEquals(3, passed.songsUntilBreak); assertTrue(passed.failedOnCurrent)
    }
    @Test fun `break start immediately schedules next break`() {
        val q = queue(); val s = enabled(q)
        val current = q.copy(cursor = s.songsUntilBreak)
        val next = reduce(s, ScheduleEvent.BreakStarted, current, Random(1))
        assertTrue(next.songsUntilBreak in 3..5)
        assertNotEquals(s.targetUid, next.targetUid)
    }
    @Test fun `disable clears target and UI distance`() {
        val q = queue(); val off = reduce(enabled(q), ScheduleEvent.Enabled(false), q, Random(0))
        assertNull(off.targetUid); assertNull(off.songsAway(q)); assertEquals(3, off.songsUntilBreak)
    }
    @Test fun `short queue has no target but retains schedule`() {
        val q = queue(2); val s = enabled(q)
        assertNull(s.targetUid); assertNotNull(s.songsAway(q))
    }
    @Test fun `duplicate track ids target unique queue slot`() {
        val q = queue().let { it.copy(entries = it.entries.map { e -> e.copy(track = e.track.copy(id = "duplicate")) }) }
        val s = enabled(q); assertEquals(q.entryAt(s.songsUntilBreak + 1).uid, s.targetUid)
    }
    @Test fun `queue replacement rerolls and clears failure`() {
        val q = queue(); val failed = reduce(enabled(q), ScheduleEvent.GenerationFailed, q, Random(0))
        val s = reduce(failed, ScheduleEvent.QueueReplaced, q, Random(2))
        assertTrue(s.songsUntilBreak in 3..5); assertFalse(s.failedOnCurrent)
    }

    private fun scheduleAt(q: QueueState, cursor: Int, songs: Int) =
        BreakSchedule(enabled = true, songsUntilBreak = songs, anchorOrderPos = cursor, orderVersion = q.contentVersion)
            .let { reduce(it, ScheduleEvent.CursorMoved, q.copy(cursor = cursor), Random(0)) }

    @Test fun `jump over a block counts it once`() {
        val q = pairedQueue()
        val s = scheduleAt(q, 0, 3)
        val after = move(s, q, 4)
        assertEquals("the block and the song reached", 1, after.songsUntilBreak)
        assertEquals("no song is left for the break", null, after.targetUid)
        val shorter = scheduleAt(q, 0, 2)
        assertEquals(q.entryAt(5).uid, shorter.targetUid)
        assertEquals(shorter.targetUid, move(shorter, q, 4).targetUid)
    }

    @Test fun `jump into the middle of a block and back out keeps the target`() {
        val q = pairedQueue()
        val s = scheduleAt(q, 0, 2)
        assertEquals(q.entryAt(5).uid, s.targetUid)
        val inside = move(s, q, 2)
        assertEquals("entering the block counts it once", 1, inside.songsUntilBreak)
        assertEquals(s.targetUid, inside.targetUid)
        assertEquals("the next block follows this one", 1, inside.songsAway(q.copy(cursor = 2)))
        val back = move(inside, q, 0)
        assertEquals(s.targetUid, back.targetUid)
        assertEquals(inside, move(back, q, 2))
    }

    @Test fun `DJ filler next to a block does not count`() {
        // Song 0 plays; the filler is right before the block or right behind it.
        for ((filler, links) in listOf(1 to setOf(2, 3), 4 to setOf(1, 2))) {
            val original = QueueOps.replace(QueueState(), queue(8).entries.map { it.track }, 0, Random(0), links = links)
            val q = original.copy(entries = original.entries.mapIndexed { i, e ->
                if (i == filler) e.copy(track = e.track.copy(isDjFiller = true)) else e
            })
            assertEquals("filler at $filler", q.entryAt(if (filler == 1) 2 else 1).uid, scheduleAt(q, 0, 0).targetUid)
            assertEquals("filler at $filler", q.entryAt(5).uid, scheduleAt(q, 0, 1).targetUid)
            val s = scheduleAt(q, 0, 2)
            assertEquals("filler at $filler", q.entryAt(6).uid, s.targetUid)
            assertEquals("filler at $filler", 2, s.songsAway(q))
            val inBlock = move(s, q, 3)
            assertEquals("filler at $filler", 1, inBlock.songsUntilBreak)
            assertEquals("filler at $filler", s.targetUid, inBlock.targetUid)
            assertEquals("filler at $filler", 1, inBlock.songsAway(q.copy(cursor = 3)))
        }
    }
}
