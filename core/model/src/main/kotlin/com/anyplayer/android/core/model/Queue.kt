package com.anyplayer.android.core.model

import kotlin.random.Random

/** One queue slot. [uid] is unique within the queue even when the same track appears twice. */
data class QueueEntry(val uid: Long, val track: Track)

/**
 * The app-owned queue for every source mix.
 *
 * [entries] is insertion order, [order] holds indices into [entries] in play order and [cursor]
 * is a position in [order]. With shuffle off [order] is always the identity permutation.
 * [contentVersion] bumps only when [entries] or [order] change; cursor moves do not bump it.
 */
data class QueueState(
    val entries: List<QueueEntry> = emptyList(),
    val order: List<Int> = emptyList(),
    val cursor: Int = -1,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF,
    val playNextOffset: Int = 0,
    val contentVersion: Long = 0,
    val nextUid: Long = 1,
) {
    val current: QueueEntry?
        get() = if (cursor in order.indices) entries[order[cursor]] else null

    fun entryAt(orderPos: Int): QueueEntry = entries[order[orderPos]]

    fun upcoming(): List<QueueEntry> =
        if (cursor < 0) order.map(entries::get) else order.drop(cursor + 1).map(entries::get)

    fun history(): List<QueueEntry> = order.take(cursor.coerceAtLeast(0)).map(entries::get)

    fun orderPosOfUid(uid: Long): Int = order.indexOfFirst { entries[it].uid == uid }
}

/** Pure queue transitions. */
object QueueOps {

    /**
     * Replaces the queue with [tracks], current = `tracks[startIndex]`. With shuffle on the
     * current entry is placed first and the rest shuffled. [randomStart] (user-initiated play
     * with `startIndex == 0`) picks a random start when shuffle is on and there is more than
     * one track; restore/sync paths keep the given start. [spreadArtists] orders the shuffle so
     * the same artist never plays twice in a row where the mix allows it.
     */
    fun replace(
        s: QueueState,
        tracks: List<Track>,
        startIndex: Int,
        random: Random,
        randomStart: Boolean = false,
        spreadArtists: Boolean = false,
    ): QueueState {
        val entries = tracks.mapIndexed { i, t -> QueueEntry(s.nextUid + i, t) }
        val base = s.copy(
            entries = entries,
            playNextOffset = 0,
            contentVersion = s.contentVersion + 1,
            nextUid = s.nextUid + tracks.size,
        )
        if (tracks.isEmpty()) return base.copy(order = emptyList(), cursor = -1)
        val start = if (randomStart && s.shuffle && startIndex == 0 && tracks.size > 1) {
            random.nextInt(tracks.size)
        } else {
            startIndex.coerceIn(0, tracks.lastIndex)
        }
        return if (s.shuffle) {
            val rest = tracks.indices.filter { it != start }
            val order = listOf(start) + shuffleRest(entries, rest, start, random, spreadArtists)
            base.copy(order = order, cursor = 0)
        } else {
            base.copy(order = tracks.indices.toList(), cursor = start)
        }
    }

    /**
     * Inserts [track] after the current entry + [QueueState.playNextOffset] in insertion order
     * and after the cursor + offset in play order, so consecutive "play next" calls stack in
     * call order. An empty queue becomes a single current entry.
     */
    fun playNext(s: QueueState, track: Track): QueueState {
        val entry = QueueEntry(s.nextUid, track)
        if (s.entries.isEmpty()) {
            return s.copy(
                entries = listOf(entry),
                order = listOf(0),
                cursor = 0,
                playNextOffset = 0,
                contentVersion = s.contentVersion + 1,
                nextUid = s.nextUid + 1,
            )
        }
        val orderInsert = (s.cursor + 1 + s.playNextOffset).coerceIn(0, s.order.size)
        val currentEntryIndex = if (s.cursor in s.order.indices) s.order[s.cursor] else -1
        val entryInsert = (currentEntryIndex + 1 + s.playNextOffset).coerceIn(0, s.entries.size)
        val entries = s.entries.toMutableList().apply { add(entryInsert, entry) }
        val order = s.order.map { if (it >= entryInsert) it + 1 else it }.toMutableList()
            .apply { add(orderInsert, entryInsert) }
        return s.copy(
            entries = entries,
            order = order,
            playNextOffset = s.playNextOffset + 1,
            contentVersion = s.contentVersion + 1,
            nextUid = s.nextUid + 1,
        )
    }

    /** Moves to the next play-order position; repeat ALL wraps when [wrap]. Null at the end. */
    fun advance(s: QueueState, wrap: Boolean = true): QueueState? {
        if (s.order.isEmpty()) return null
        val next = when {
            s.cursor + 1 < s.order.size -> s.cursor + 1
            wrap && s.repeat == RepeatMode.ALL -> 0
            else -> return null
        }
        return moveCursor(s, next)
    }

    /** Moves to the previous play-order position; null at the start. */
    fun back(s: QueueState): QueueState? =
        if (s.cursor > 0) moveCursor(s, s.cursor - 1) else null

    /** Makes the entry with [uid] current; unknown uid → unchanged state. */
    fun jumpToUid(s: QueueState, uid: Long): QueueState {
        val pos = s.orderPosOfUid(uid)
        return if (pos < 0) s else moveCursor(s, pos)
    }

    /**
     * On: the current entry stays current and keeps its play-order position; history entries
     * before the cursor are kept, every other entry is shuffled after it.
     * Off: order becomes the identity and the cursor follows the current entry.
     * [spreadArtists] as in [replace].
     */
    fun setShuffle(s: QueueState, on: Boolean, random: Random, spreadArtists: Boolean = false): QueueState {
        if (on == s.shuffle) return s
        val currentEntry = if (s.cursor in s.order.indices) s.order[s.cursor] else -1
        val order = if (on) {
            if (currentEntry < 0) {
                shuffleRest(s.entries, s.entries.indices.toList(), null, random, spreadArtists)
            } else {
                s.order.take(s.cursor) + currentEntry +
                    shuffleRest(s.entries, s.order.drop(s.cursor + 1), currentEntry, random, spreadArtists)
            }
        } else {
            s.entries.indices.toList()
        }
        return s.copy(
            shuffle = on,
            order = order,
            cursor = if (currentEntry < 0) -1 else order.indexOf(currentEntry),
            playNextOffset = 0,
            contentVersion = s.contentVersion + 1,
        )
    }

    /**
     * Re-shuffles the upcoming entries with artist spreading. History, the current entry and
     * stacked "play next" entries keep their positions. No-op with shuffle off.
     */
    fun spreadUpcoming(s: QueueState, random: Random): QueueState {
        if (!s.shuffle) return s
        val keep = (s.cursor + 1 + s.playNextOffset).coerceIn(0, s.order.size)
        if (s.order.size - keep < 2) return s
        val order = s.order.take(keep) +
            spreadShuffle(s.entries, s.order.drop(keep), s.order.getOrNull(keep - 1), random)
        return if (order == s.order) s else s.copy(order = order, contentVersion = s.contentVersion + 1)
    }

    fun setRepeat(s: QueueState, mode: RepeatMode): QueueState =
        if (mode == s.repeat) s else s.copy(repeat = mode)

    /** Cursor moves reset the "play next" stacking and never bump [QueueState.contentVersion]. */
    private fun moveCursor(s: QueueState, pos: Int): QueueState = s.copy(cursor = pos, playNextOffset = 0)

    private fun shuffleRest(entries: List<QueueEntry>, indices: List<Int>, previous: Int?, random: Random, spread: Boolean) =
        if (spread) spreadShuffle(entries, indices, previous, random) else indices.shuffled(random)

    /**
     * Random permutation of [indices] (entry indices) in which no two neighbours, nor the
     * [previous] entry and the first, share an artist whenever such an order exists. When it
     * does not (one artist dominates), repeats are kept to the unavoidable minimum. Blank
     * artists never conflict. Artists compare trimmed and case-insensitively.
     *
     * Greedy with a feasibility guard: with `n` tracks left, an artist holding more than `n / 2`
     * of them must play now or adjacency becomes unavoidable; otherwise a uniformly random
     * remaining track by a different artist than the last one is taken. O(n) expected.
     */
    internal fun spreadShuffle(entries: List<QueueEntry>, indices: List<Int>, previous: Int?, random: Random): List<Int> {
        val size = indices.size
        if (size < 2 && previous == null) return indices.toList()
        val groupIds = HashMap<String, Int>()
        val groupOf = IntArray(size) { i -> artistKey(entries[indices[i]].track)?.let { groupIds.getOrPut(it) { groupIds.size } } ?: -1 }
        var groups = groupIds.size
        for (i in 0 until size) if (groupOf[i] < 0) groupOf[i] = groups++
        // Per-group members and the remaining pool, both with O(1) swap-removal.
        val groupSize = IntArray(groups).also { c -> groupOf.forEach { c[it]++ } }
        val members = Array(groups) { IntArray(groupSize[it]) }
        val posInGroup = IntArray(size)
        IntArray(groups).let { fill -> for (i in 0 until size) { val g = groupOf[i]; posInGroup[i] = fill[g]; members[g][fill[g]++] = i } }
        val pool = IntArray(size) { it }
        val posInPool = IntArray(size) { it }
        var remaining = size
        // freq[c] = number of groups with c tracks left; maxCount only ever drops by one per take.
        val freq = IntArray(size + 1).also { f -> groupSize.forEach { f[it]++ } }
        var maxCount = groupSize.maxOrNull() ?: 0
        var top = -1
        var last = previous?.let { artistKey(entries[it].track) }?.let(groupIds::get) ?: -1
        val out = ArrayList<Int>(size)

        fun take(i: Int) {
            val g = groupOf[i]
            val pp = posInPool[i]; val movedP = pool[remaining - 1]; pool[pp] = movedP; posInPool[movedP] = pp; remaining--
            val gp = posInGroup[i]; val movedG = members[g][groupSize[g] - 1]; members[g][gp] = movedG; posInGroup[movedG] = gp
            freq[groupSize[g]]--; groupSize[g]--; freq[groupSize[g]]++
            if (freq[maxCount] == 0) maxCount--
            out += indices[i]
            last = g
        }

        while (remaining > 0) {
            if (maxCount > remaining / 2) {
                // At most one group can hold more than half of what is left.
                if (top < 0 || groupSize[top] != maxCount) top = (0 until groups).first { groupSize[it] == maxCount }
                if (top != last) { take(members[top][random.nextInt(groupSize[top])]); continue }
            }
            var pick = -1
            repeat(16) { if (pick < 0) pool[random.nextInt(remaining)].let { if (groupOf[it] != last) pick = it } }
            if (pick < 0) {
                val offset = random.nextInt(remaining)
                pick = pool[offset]
                for (k in 0 until remaining) {
                    val candidate = pool[(offset + k) % remaining]
                    if (groupOf[candidate] != last) { pick = candidate; break }
                }
            }
            take(pick)
        }
        return out
    }

    private fun artistKey(track: Track): String? = track.artist.trim().lowercase().takeIf(String::isNotEmpty)
}
