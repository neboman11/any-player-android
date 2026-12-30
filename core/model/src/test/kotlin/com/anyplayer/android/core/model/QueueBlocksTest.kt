package com.anyplayer.android.core.model

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueBlocksTest {
    private val tracks = listOf("x", "a", "b", "c", "y", "z").map { jf(it) }
    private val links = setOf(1, 2)

    private fun paired(cursor: Int, shuffle: Boolean = false) =
        QueueOps.replace(QueueState(shuffle = shuffle), tracks, cursor, Random(7),
            links = links, startAtBlockHead = false)

    private fun ids(s: QueueState) = s.order.map { s.entries[it].track.id }

    @Test fun startingOnAnySongStartsAtTheFirst() {
        for (i in 1..3) {
            val s = QueueOps.replace(QueueState(), tracks, i, Random(7), links = links)
            assertEquals("a", s.current!!.track.id)
        }
    }

    @Test fun exactStartResumesInsideBlock() {
        for (shuffle in listOf(false, true)) {
            val s = paired(2, shuffle)
            assertEquals("b", s.current!!.track.id)
            assertEquals("a", s.entryAt(s.cursor - 1).track.id)
            assertEquals("c", s.entryAt(s.cursor + 1).track.id)
            assertEquals(s.cursor - 1, s.blockStart(s.cursor))
            assertEquals(s.cursor + 1, s.blockEnd(s.cursor))
            assertTrue(s.isBlockStart(s.cursor - 1))
            assertFalse(s.isBlockStart(s.cursor))
        }
    }

    @Test fun shuffleMovesBlocksWhole() {
        repeat(200) { seed ->
            val s = QueueOps.replace(QueueState(shuffle = true), tracks, 0, Random(seed), links = links)
            val order = ids(s)
            val a = order.indexOf("a")
            assertTrue("seed=$seed order=$order", a >= 0 && order.drop(a).take(3) == listOf("a", "b", "c"))
        }
    }

    @Test fun randomStartNeverStartsInsideBlock() = checkRandomStarts(startAtBlockHead = true)

    @Test fun randomStartWinsOverExactStart() = checkRandomStarts(startAtBlockHead = false)

    private fun checkRandomStarts(startAtBlockHead: Boolean) {
        val starts = mutableSetOf<String>()
        repeat(200) { seed ->
            val s = QueueOps.replace(QueueState(shuffle = true), tracks, 0, Random(seed),
                randomStart = true, links = links, startAtBlockHead = startAtBlockHead)
            val id = s.current!!.track.id
            assertTrue("seed=$seed started at $id", id in setOf("x", "a", "y", "z"))
            starts += id
        }
        assertEquals(setOf("x", "a", "y", "z"), starts)
    }

    @Test fun shuffleOnMidBlockFinishesBlock() {
        val s = QueueOps.setShuffle(paired(2), true, Random(7))
        assertEquals(listOf("x", "a", "b", "c"), ids(s).take(4))
        assertEquals("b", s.current!!.track.id)
        assertEquals("c", QueueOps.advance(s)!!.current!!.track.id)
    }

    @Test fun shuffleOffRestoresPlaylistOrder() {
        val s = QueueOps.setShuffle(paired(2, shuffle = true), false, Random(7))
        assertEquals(listOf("x", "a", "b", "c", "y", "z"), ids(s))
        assertEquals("b", s.current!!.track.id)
    }

    @Test fun playNextLandsAfterBlockAndStacksAcrossItsSongs() {
        var s = QueueOps.playNext(paired(1), jf("p"))
        s = QueueOps.advance(s)!!
        s = QueueOps.playNext(s, jf("q"))
        assertEquals(listOf("x", "a", "b", "c", "p", "q", "y", "z"), ids(s))
    }

    @Test fun unpairedJumpToCurrentResetsPlayNextStack() {
        var s = QueueOps.replace(QueueState(), tracks, 1, Random(7))
        s = QueueOps.playNext(s, jf("p"))
        s = QueueOps.jumpToUid(s, s.current!!.uid)
        s = QueueOps.playNext(s, jf("q"))
        assertEquals(listOf("x", "a", "q", "p", "b", "c", "y", "z"), ids(s))
    }

    @Test fun exactMovesWithinBlockKeepStackButStartingByUidUsesHead() {
        var s = QueueOps.playNext(paired(1, shuffle = true), jf("p"))
        val b = s.entryAt(s.cursor + 1)
        val c = s.entryAt(s.cursor + 2)
        s = QueueOps.jumpToUid(s, b.uid)
        assertEquals("b", s.current!!.track.id)
        s = QueueOps.moveTo(s, s.cursor + 1)
        assertEquals("c", s.current!!.track.id)
        s = QueueOps.startAtUid(s, c.uid)
        assertEquals("a", s.current!!.track.id)
        s = QueueOps.playNext(s, jf("q"))
        assertEquals(listOf("a", "b", "c", "p", "q"), ids(s).take(5))
        assertEquals(listOf("x", "a", "b", "c", "p", "q", "y", "z"), s.entries.map { it.track.id })
    }

    @Test fun spreadUpcomingKeepsCurrentBlockAndPlayNextStack() {
        var s = QueueOps.playNext(paired(2, shuffle = true), jf("p"))
        s = QueueOps.playNext(s, jf("q"))
        s = QueueOps.spreadUpcoming(s, Random(7))
        assertEquals(listOf("a", "b", "c", "p", "q"), ids(s).take(5))
        assertEquals("b", s.current!!.track.id)
        assertEquals(setOf("x", "y", "z"), ids(s).drop(5).toSet())
    }

    @Test fun advanceWalksTheBlockAndSkipLeavesIt() {
        val s = paired(1)
        assertEquals("b", QueueOps.advance(s)!!.current!!.track.id)
        assertEquals("y", QueueOps.skip(s)!!.current!!.track.id)
    }

    @Test fun skipOnLastBlock() {
        val s = QueueOps.replace(QueueState(), listOf(jf("x"), jf("a"), jf("b")), 1, Random(7), links = setOf(1))
        assertNull(QueueOps.skip(s))
        val repeated = QueueOps.setRepeat(s, RepeatMode.ALL)
        assertEquals("x", QueueOps.skip(repeated)!!.current!!.track.id)
        assertNull(QueueOps.skip(repeated, wrap = false))
    }

    @Test fun replaceIgnoresLinkOnLastTrack() {
        val s = QueueOps.replace(QueueState(), tracks, 0, Random(7), links = setOf(1, 2, tracks.lastIndex))
        assertEquals(links, s.links)
        assertEquals(s.order.lastIndex, s.blockEnd(s.order.lastIndex))
    }

    @Test fun repeatAllOnOneBlockWrapsOnlyAfterItsLastSong() {
        val s = QueueOps.replace(QueueState(shuffle = true, repeat = RepeatMode.ALL),
            tracks.subList(1, 4), 1, Random(7), links = setOf(0, 1), startAtBlockHead = false)
        val end = QueueOps.ended(s)!!
        assertEquals("c", end.current!!.track.id)
        assertEquals("a", QueueOps.ended(end)!!.current!!.track.id)
        assertEquals("a", QueueOps.skip(s)!!.current!!.track.id)
    }

    @Test fun endedRepeatsWholeBlock() {
        var s = QueueOps.setRepeat(paired(1), RepeatMode.ONE)
        for (expected in listOf("b", "c", "a")) {
            s = QueueOps.ended(s)!!
            assertEquals(expected, s.current!!.track.id)
        }
        val missingC = tracks.map { if (it.id == "c") it.copy(url = null) else it }
        s = QueueOps.replace(s, missingC, 2, Random(7), links = links, startAtBlockHead = false)
        assertEquals("a", QueueOps.ended(s)!!.current!!.track.id)
        val missingA = tracks.map { if (it.id == "a") it.copy(url = null) else it }
        s = QueueOps.replace(s, missingA, 3, Random(7), links = links, startAtBlockHead = false)
        assertEquals("b", QueueOps.ended(s)!!.current!!.track.id)
    }

    @Test fun endedOnSingleSongWithRepeatOneMatchesAdvance() {
        val s = QueueOps.setRepeat(paired(0), RepeatMode.ONE)
        assertEquals(QueueOps.advance(s), QueueOps.ended(s))
        assertEquals("a", QueueOps.ended(s)!!.current!!.track.id)
        assertNull(QueueOps.ended(QueueOps.moveTo(s, s.order.lastIndex)))
    }

    @Test fun loopsCurrentSongOnlyForSingles() {
        assertFalse(QueueOps.loopsCurrentSong(paired(0)))
        assertTrue(QueueOps.loopsCurrentSong(QueueOps.setRepeat(paired(0), RepeatMode.ONE)))
        for (i in 1..3) {
            assertFalse(QueueOps.loopsCurrentSong(QueueOps.setRepeat(paired(i), RepeatMode.ONE)))
        }
        assertFalse(QueueOps.loopsCurrentSong(QueueState(repeat = RepeatMode.ONE)))
    }

    @Test fun previousRules() {
        assertEquals(1, QueueOps.previous(paired(3), 0))
        assertEquals(1, QueueOps.previous(paired(2), 9_000))
        assertNull(QueueOps.previous(paired(1), 3_001))
        assertEquals(0, QueueOps.previous(paired(1), 3_000))
        assertEquals(1, QueueOps.previous(paired(4), 0))
        assertNull(QueueOps.previous(paired(0), 0))
    }

    @Test fun previousSkipsUnplayableFirstSong() {
        val missingA = tracks.map { if (it.id == "a") it.copy(url = null) else it }
        val s = QueueOps.replace(QueueState(), missingA, 3, Random(7), links = links, startAtBlockHead = false)
        assertEquals(2, QueueOps.previous(s, 0))
        assertEquals(0, QueueOps.previous(QueueOps.moveTo(s, 2), 0))
        assertEquals(2, QueueOps.previous(QueueOps.moveTo(s, 4), 0))
    }

    @Test fun spreadComparesBlockEdges() {
        val mixed = listOf(jf("a", artist = "P"), jf("b", artist = "Q")) +
            List(20) { jf("other$it", artist = "Artist $it") } +
            List(3) { jf("p$it", artist = "P") } + List(3) { jf("q$it", artist = "Q") }
        repeat(100) { seed ->
            for (start in listOf(0, 2)) {
                val s = QueueOps.replace(QueueState(shuffle = true), mixed, start, Random(seed),
                    spreadArtists = true, links = setOf(0))
                for (pos in 1 until s.order.size) {
                    val left = s.entryAt(pos - 1)
                    val right = s.entryAt(pos)
                    assertTrue("seed=$seed start=$start: ${left.track.id} before ${right.track.id}",
                        left.linkedToNext || left.track.artist != right.track.artist)
                }
            }
        }
    }

    @Test fun spreadChoosesDifferentTailWhenDominantHeadsTie() {
        val songs = listOf(jf("x", artist = "X"), jf("p", artist = "P"),
            jf("a", artist = "P"), jf("b", artist = "Q"))
        repeat(100) { seed ->
            val s = QueueOps.replace(QueueState(shuffle = true), songs, 0, Random(seed),
                spreadArtists = true, links = setOf(2))
            assertEquals("seed=$seed", listOf("X", "P", "Q", "P"), s.order.map { s.entries[it].track.artist })
        }
    }

    @Test fun unpairedShuffleMatchesPlainShuffle() {
        val start = 2
        val random = Random(7)
        val expectedRandom = Random(7)
        val s = QueueOps.replace(QueueState(shuffle = true), tracks, start, random)
        assertEquals((tracks.indices - start).shuffled(expectedRandom), s.order.drop(1))
        assertEquals(expectedRandom.nextLong(), random.nextLong())
    }

    @Test fun randomOperationsKeepBlocksIntact() {
        repeat(500) { seed ->
            val random = Random(seed)
            val original = List(random.nextInt(1, 16)) { jf("song$it", artist = "Artist ${it % 3}") }
            val linked = (0 until original.lastIndex).filter { random.nextBoolean() }
            var s = QueueOps.replace(QueueState(shuffle = random.nextBoolean()), original,
                random.nextInt(original.size), random, links = linked.toSet(), startAtBlockHead = false)
            val originalLinks = linked.associate { s.entries[it].uid to s.entries[it + 1].uid }
            repeat(40) { step ->
                val op = random.nextInt(11)
                val context = "seed=$seed step=$step op=$op"
                try {
                    s = when (op) {
                        0 -> QueueOps.playNext(s, jf("insert$step"))
                        1 -> QueueOps.advance(s, random.nextBoolean()) ?: s
                        2 -> QueueOps.skip(s, random.nextBoolean()) ?: s
                        3 -> QueueOps.ended(s) ?: s
                        4 -> QueueOps.back(s) ?: s
                        5 -> QueueOps.jumpToUid(s, s.entries.random(random).uid)
                        6 -> QueueOps.startAtUid(s, s.entries.random(random).uid)
                        7 -> QueueOps.moveTo(s, random.nextInt(s.order.size))
                        8 -> QueueOps.setShuffle(s, !s.shuffle, random, random.nextBoolean())
                        9 -> QueueOps.spreadUpcoming(s, random)
                        else -> QueueOps.setRepeat(s, RepeatMode.entries.random(random))
                    }
                    assertEquals(s.entries.indices.toList(), s.order.sorted())
                    assertTrue(s.cursor in s.order.indices)
                    assertEquals(originalLinks, s.links.associate { s.entries[it].uid to s.entries[it + 1].uid })
                    val playUids = s.order.map { s.entries[it].uid }
                    for ((left, right) in originalLinks) {
                        assertEquals(right, playUids.getOrNull(playUids.indexOf(left) + 1))
                    }
                } catch (failure: Exception) {
                    throw AssertionError(context, failure)
                } catch (failure: AssertionError) {
                    throw AssertionError(context, failure)
                }
            }
        }
    }

    /** Counts reads, to catch transitions that walk the whole block at every step. */
    private class CountingEntries(private val entries: List<QueueEntry>) : AbstractList<QueueEntry>() {
        var reads = 0L
        override val size get() = entries.size
        override fun get(index: Int): QueueEntry { reads++; return entries[index] }
    }

    @Test fun walkingAVeryLongChainReadsEachSongAFewTimes() {
        val size = 2_000
        val chain = QueueOps.replace(QueueState(repeat = RepeatMode.ONE), List(size) { jf("t$it") }, 0, Random(1),
            links = (0 until size - 1).toSet())
        val counting = CountingEntries(chain.entries)
        var s = chain.copy(entries = counting, playNextOffset = 1)
        repeat(size - 1) { s = QueueOps.ended(s)!! }
        assertEquals(size - 1, s.cursor)
        assertEquals("the stack stays inside the block", 1, s.playNextOffset)
        repeat(size - 1) { s = QueueOps.back(s)!! }
        assertEquals(1, s.playNextOffset)
        assertTrue("${counting.reads} reads", counting.reads <= 20L * size)
        s = QueueOps.ended(QueueOps.moveTo(s, size - 1))!!
        assertEquals("the last song starts the block again", 0, s.cursor)
    }

    @Test fun movingToTheSameSongKeepsTheStackOnlyInAPair() {
        for (cursor in 1..3) {
            val s = QueueOps.playNext(paired(cursor), jf("p"))
            assertEquals(1, QueueOps.moveTo(s, cursor).playNextOffset)
            assertEquals(0, QueueOps.moveTo(s, 0).playNextOffset)
            assertEquals(0, QueueOps.moveTo(s, 4).playNextOffset)
        }
        assertEquals(0, QueueOps.moveTo(QueueOps.playNext(paired(0), jf("p")), 0).playNextOffset)
    }

    @Test fun spreadUpcomingSeparatesAnArtistThatEndsABlockFromTheNextBlock() {
        // The block a → b ends with P: a plain shuffle often puts a p right behind it.
        val songs = listOf(jf("now", artist = "N"), jf("a", artist = "A"), jf("b", artist = "P")) +
            List(4) { jf("p$it", artist = "P") } + List(20) { jf("other$it", artist = "Artist $it") }
        fun collides(s: QueueState) = (1 until s.order.size).any { pos ->
            !s.entryAt(pos - 1).linkedToNext && s.entryAt(pos - 1).track.artist == s.entryAt(pos).track.artist &&
                s.entryAt(pos - 1).track.id == "b"
        }
        val plain = (0 until 400).map { seed ->
            QueueOps.replace(QueueState(shuffle = true), songs, 0, Random(seed), links = setOf(1))
        }
        val collisions = plain.filter(::collides)
        assertTrue("the fixture must collide without spreading", collisions.size >= 20)
        for ((seed, s) in collisions.withIndex()) {
            val spread = QueueOps.spreadUpcoming(s, Random(seed))
            assertFalse("seed=$seed ${ids(spread)}", collides(spread))
            assertEquals("now", spread.current!!.track.id)
        }
    }
}
