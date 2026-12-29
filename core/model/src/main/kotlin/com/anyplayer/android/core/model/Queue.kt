package com.anyplayer.android.core.model

import kotlin.random.Random

/**
 * One queue slot. [uid] is unique within the queue even when the same track appears twice.
 * [lookUpStream] marks a track without a stream URL whose server is asked for one when it plays. The mark is
 * not saved, and the URL found never enters the queue, because queues are synced and exported.
 */
data class QueueEntry(val uid: Long, val track: Track, val linkedToNext: Boolean = false, val lookUpStream: Boolean = false)

/**
 * The app-owned queue for every source mix.
 *
 * [entries] is insertion order, [order] holds indices into [entries] in play order and [cursor]
 * is a position in [order]. With shuffle off [order] is the identity permutation, except after another
 * device switched it off while a DJ break had announced what comes next: see [QueueOps.setShuffle].
 * `linkedToNext` joins consecutive entries; their play-order positions stay consecutive too.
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

    val links: Set<Int>
        get() = buildSet { entries.forEachIndexed { i, entry -> if (entry.linkedToNext) add(i) } }

    fun blockStart(orderPos: Int): Int {
        val index = order.getOrNull(orderPos) ?: return orderPos
        return orderPos - (index - firstEntry(entries, index))
    }

    fun blockEnd(orderPos: Int): Int {
        val index = order.getOrNull(orderPos) ?: return orderPos
        return orderPos + (lastEntry(entries, index) - index)
    }

    fun isBlockStart(orderPos: Int): Boolean =
        orderPos in order.indices && (orderPos == 0 || !entryAt(orderPos - 1).linkedToNext)

    fun upcoming(): List<QueueEntry> =
        if (cursor < 0) order.map(entries::get) else order.drop(cursor + 1).map(entries::get)

    fun history(): List<QueueEntry> = order.take(cursor.coerceAtLeast(0)).map(entries::get)

    fun orderPosOfUid(uid: Long): Int = order.indexOfFirst { entries[it].uid == uid }
}

private fun firstEntry(entries: List<QueueEntry>, index: Int): Int {
    var first = index
    while (first > 0 && entries[first - 1].linkedToNext) first--
    return first
}

private fun lastEntry(entries: List<QueueEntry>, index: Int): Int {
    var last = index
    while (entries[last].linkedToNext) last++
    return last
}

/** Pure queue transitions. */
object QueueOps {
    const val PREVIOUS_RESTART_THRESHOLD_MS = 3_000L

    /**
     * Starts the block at [startIndex], or resumes that exact song with [startAtBlockHead] off.
     * With shuffle on, the selected block comes first. [randomStart] with shuffle on and an
     * implicit start (`startIndex == 0`) picks a random block and starts it at its head.
     * [spreadArtists] avoids repeated artists across block boundaries where possible.
     */
    fun replace(
        s: QueueState,
        tracks: List<Track>,
        startIndex: Int,
        random: Random,
        randomStart: Boolean = false,
        spreadArtists: Boolean = false,
        links: Set<Int> = emptySet(),
        startAtBlockHead: Boolean = true,
    ): QueueState {
        val entries = tracks.mapIndexed { i, t -> QueueEntry(s.nextUid + i, t, i < tracks.lastIndex && i in links) }
        val base = s.copy(
            entries = entries,
            playNextOffset = 0,
            contentVersion = s.contentVersion + 1,
            nextUid = s.nextUid + tracks.size,
        )
        if (tracks.isEmpty()) return base.copy(order = emptyList(), cursor = -1)
        val exact = startIndex.coerceIn(0, tracks.lastIndex)
        val head = firstEntry(entries, exact)
        if (!s.shuffle) return base.copy(order = tracks.indices.toList(), cursor = if (startAtBlockHead) head else exact)

        val units = tracks.indices.filterTo(ArrayList()) { it == 0 || !entries[it - 1].linkedToNext }
        val pickRandom = randomStart && startIndex == 0
        val first = if (pickRandom && units.size > 1) units[random.nextInt(units.size)] else head
        val end = lastEntry(entries, first)
        units.remove(first)
        val rest = shuffleUnits(entries, units, end, random, spreadArtists)
        val order = buildList(entries.size) {
            for (i in first..end) add(i)
            addBlocks(entries, rest)
        }
        val cursor = if (startAtBlockHead || pickRandom) 0 else exact - head
        return base.copy(order = order, cursor = cursor)
    }

    /**
     * Inserts [track] after the current block and its queued "play next" songs in both
     * insertion and play order. An empty queue becomes a single current entry.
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
        val end = s.blockEnd(s.cursor)
        val orderInsert = (end + 1 + s.playNextOffset).coerceIn(0, s.order.size)
        val entryInsert = ((s.order.getOrNull(end) ?: -1) + 1 + s.playNextOffset).coerceIn(0, s.entries.size)
        val entries = s.entries.toMutableList().apply { add(entryInsert, entry) }
        val order = buildList(s.order.size + 1) {
            for ((pos, index) in s.order.withIndex()) {
                if (pos == orderInsert) add(entryInsert)
                add(if (index >= entryInsert) index + 1 else index)
            }
            if (orderInsert == s.order.size) add(entryInsert)
        }
        return s.copy(
            entries = entries,
            order = order,
            playNextOffset = s.playNextOffset + 1,
            contentVersion = s.contentVersion + 1,
            nextUid = s.nextUid + 1,
        )
    }

    /**
     * The pair at [orderPos] started although an edit had just put other songs between the current single song
     * and it. Moves those songs behind the pair, as if the edit came after its start; null when that did not
     * happen. The result is at [orderPos]'s song. Songs added to play next are recognised by
     * [QueueState.playNextOffset]; [shuffled] tells that shuffle was switched on while this pair was next.
     * With [afterPair] the current song may also be the last one of a pair.
     */
    fun startOvertakingBlock(s: QueueState, orderPos: Int, shuffled: Boolean, afterPair: Boolean = false): QueueState? {
        if (s.cursor !in s.order.indices || orderPos !in s.order.indices) return null
        if (s.staysInPair(s.cursor) && !(afterPair && s.blockEnd(s.cursor) == s.cursor)) return null
        val first = s.cursor + 1
        val start = s.blockStart(orderPos)
        val end = s.blockEnd(orderPos)
        val count = start - first
        val added = count == s.playNextOffset
        if (start == end || count <= 0 || !(added || shuffled)) return null
        var entries = s.entries
        var order = s.order.subList(0, first) + s.order.subList(start, end + 1) + s.order.subList(first, start) +
            s.order.subList(end + 1, s.order.size)
        if (added) {
            // Songs added to play next also follow the current block in the playlist order.
            val songs = s.order.subList(first, start)
            val moved = songs.toHashSet()
            val sequence = ArrayList<Int>(entries.size)
            for (index in entries.indices) {
                if (index !in moved) sequence += index
                if (index == s.order[end]) sequence += songs
            }
            val newIndex = IntArray(entries.size).also { for ((new, old) in sequence.withIndex()) it[old] = new }
            entries = sequence.map(s.entries::get)
            order = order.map { newIndex[it] }
        }
        return s.copy(entries = entries, order = order, cursor = orderPos - count,
            playNextOffset = if (added) count else 0, contentVersion = s.contentVersion + 1)
    }

    /** Moves to the next play-order position; repeat ALL wraps when [wrap]. Null at the end. */
    fun advance(s: QueueState, wrap: Boolean = true): QueueState? =
        advanceFrom(s, s.cursor, wrap)

    /** Leaves the current block; repeat ALL wraps when [wrap]. */
    fun skip(s: QueueState, wrap: Boolean = true): QueueState? =
        advanceFrom(s, s.blockEnd(s.cursor), wrap)

    private fun advanceFrom(s: QueueState, from: Int, wrap: Boolean): QueueState? {
        if (s.order.isEmpty()) return null
        return when {
            from < s.order.lastIndex -> moveTo(s, from + 1)
            wrap && s.repeat == RepeatMode.ALL -> moveTo(s, 0)
            else -> null
        }
    }

    /**
     * Naturally ending a song repeats its linked block, not the individual song. [isPlayable] tells whether
     * the song at a play-order position can play.
     */
    fun ended(s: QueueState, isPlayable: (Int) -> Boolean = { hasBackend(s, it) }): QueueState? {
        if (s.repeat == RepeatMode.ONE && s.cursor in s.order.indices) {
            // Reads only up to the next playable song, so that playing through a long block stays cheap.
            var end = s.cursor
            while (s.entryAt(end).linkedToNext) if (isPlayable(++end)) return advance(s)
            val start = s.blockStart(s.cursor)
            if (start < end) firstPlayable(start..end, isPlayable)?.let { return moveTo(s, it) }
        }
        return advance(s)
    }

    fun loopsCurrentSong(s: QueueState): Boolean =
        s.repeat == RepeatMode.ONE && s.isBlockStart(s.cursor) && !s.entryAt(s.cursor).linkedToNext

    /** Returns the previous target in play order, or null to restart the current song. [isPlayable] as in [ended]. */
    fun previous(s: QueueState, positionMs: Long, isPlayable: (Int) -> Boolean = { hasBackend(s, it) }): Int? {
        if (s.cursor !in s.order.indices) return null
        val start = s.blockStart(s.cursor)
        firstPlayable(start until s.cursor, isPlayable)?.let { return it }
        if (positionMs > PREVIOUS_RESTART_THRESHOLD_MS) return null

        var end = start - 1
        while (end >= 0) {
            val head = s.blockStart(end)
            firstPlayable(head..end, isPlayable)?.let { return it }
            end = head - 1
        }
        return null
    }

    private fun hasBackend(s: QueueState, pos: Int) = backendFor(s.entryAt(pos)) != BackendKind.UNPLAYABLE

    /** The first of the play-order [positions] whose song can play. */
    inline fun firstPlayable(positions: IntRange, isPlayable: (Int) -> Boolean): Int? {
        for (pos in positions) if (isPlayable(pos)) return pos
        return null
    }

    /** Moves to the previous play-order position; null at the start. */
    fun back(s: QueueState): QueueState? =
        if (s.cursor > 0) moveTo(s, s.cursor - 1) else null

    /** Makes the entry with [uid] current; unknown uid → unchanged state. */
    fun jumpToUid(s: QueueState, uid: Long): QueueState = moveTo(s, s.orderPosOfUid(uid))

    /** Starts the block containing [uid]; unknown uid → unchanged state. */
    fun startAtUid(s: QueueState, uid: Long): QueueState =
        moveTo(s, s.blockStart(s.orderPosOfUid(uid)))

    /**
     * On: history and the entire current block stay put; the remaining blocks are shuffled.
     * Off: order becomes the identity and the cursor follows the current entry.
     * [spreadArtists] as in [replace]. The next [settled] songs stay next in both directions, so that after
     * switching off [order] can differ from the identity: see [takeOverOrder].
     */
    fun setShuffle(s: QueueState, on: Boolean, random: Random, spreadArtists: Boolean = false, settled: Int = 0): QueueState {
        if (on == s.shuffle) return s
        val currentEntry = if (s.cursor in s.order.indices) s.order[s.cursor] else -1
        val end = s.blockEnd(s.cursor)
        val keep = maxOf(end, s.cursor + settled) + 1
        val order = if (on) {
            shuffleUpcoming(s, keep, unitHeads(s, keep), random, spreadArtists)
        } else if (currentEntry < 0 || keep == end + 1) {
            s.entries.indices.toList()
        } else {
            val next = s.order.subList(end + 1, keep)
            val moved = next.toHashSet()
            buildList(s.entries.size) {
                for (index in s.entries.indices) {
                    if (index !in moved) add(index)
                    if (index == s.order[end]) addAll(next)
                }
            }
        }
        return s.copy(
            shuffle = on,
            order = order,
            cursor = if (on) s.cursor else order.indexOf(currentEntry),
            playNextOffset = 0,
            contentVersion = s.contentVersion + 1,
        )
    }

    /** Makes the play order the insertion order, which is the one that other devices get. */
    fun takeOverOrder(s: QueueState): QueueState =
        if (s.order.withIndex().all { (pos, index) -> pos == index }) s
        else s.copy(entries = s.order.map(s.entries::get), order = s.order.indices.toList())

    /** Other details of the same songs, by insertion order. Null when nothing changes. */
    fun updateTracks(s: QueueState, tracks: List<Track>): QueueState? {
        require(tracks.size == s.entries.size)
        if (s.entries.indices.all { s.entries[it].track == tracks[it] }) return null
        return s.copy(entries = s.entries.mapIndexed { i, entry -> if (entry.track == tracks[i]) entry else entry.copy(track = tracks[i]) },
            contentVersion = s.contentVersion + 1)
    }

    /**
     * Re-shuffles the upcoming blocks with artist spreading. History, the current block,
     * stacked "play next" entries and the next [settled] songs keep their positions. No-op with shuffle off.
     */
    fun spreadUpcoming(s: QueueState, random: Random, settled: Int = 0): QueueState {
        if (!s.shuffle) return s
        val keep = maxOf(s.blockEnd(s.cursor) + 1 + s.playNextOffset, s.cursor + 1 + settled).coerceIn(0, s.order.size)
        if (s.order.size - keep < 2) return s
        val units = unitHeads(s, keep)
        if (units.size < 2) return s
        val order = shuffleUpcoming(s, keep, units, random, spread = true)
        return if (order == s.order) s else s.copy(order = order, contentVersion = s.contentVersion + 1)
    }

    fun setRepeat(s: QueueState, mode: RepeatMode): QueueState =
        if (mode == s.repeat) s else s.copy(repeat = mode)

    /** Moves to an exact play-order position without changing [QueueState.contentVersion]. */
    fun moveTo(s: QueueState, orderPos: Int): QueueState {
        if (orderPos !in s.order.indices) return s
        val offset = if (s.playNextOffset != 0 && s.staysInPair(orderPos)) s.playNextOffset else 0
        return s.copy(cursor = orderPos, playNextOffset = offset)
    }

    /** Whether [orderPos] and the cursor are in the same block of two or more songs. */
    private fun QueueState.staysInPair(orderPos: Int): Boolean = when {
        cursor !in order.indices -> false
        orderPos == cursor -> entryAt(cursor).linkedToNext || !isBlockStart(cursor)
        else -> (minOf(cursor, orderPos) until maxOf(cursor, orderPos)).all { entryAt(it).linkedToNext }
    }

    private fun unitHeads(s: QueueState, from: Int): MutableList<Int> {
        val heads = ArrayList<Int>()
        var pos = from
        while (pos < s.order.size) {
            heads += s.order[pos]
            pos = s.blockEnd(pos) + 1
        }
        return heads
    }

    private fun shuffleUpcoming(
        s: QueueState,
        keep: Int,
        units: List<Int>,
        random: Random,
        spread: Boolean,
    ): List<Int> {
        val heads = shuffleUnits(s.entries, units, s.order.getOrNull(keep - 1), random, spread)
        if (heads.size == s.order.size) return heads
        return buildList(s.order.size) {
            addAll(s.order.subList(0, keep))
            addBlocks(s.entries, heads)
        }
    }

    private fun shuffleUnits(
        entries: List<QueueEntry>,
        units: List<Int>,
        previous: Int?,
        random: Random,
        spread: Boolean,
    ): List<Int> = if (spread) spreadShuffle(entries, units, previous, random) else units.shuffled(random)

    private fun MutableList<Int>.addBlocks(entries: List<QueueEntry>, heads: List<Int>) {
        for (head in heads) for (index in head..lastEntry(entries, head)) add(index)
    }

    /**
     * Random permutation of [indices] (block heads) that spreads out artists across block
     * boundaries, including from [previous] to the first block. Blank
     * artists never conflict. Artists compare trimmed and case-insensitively.
     *
     * Greedily favors an artist that heads more than half of the remaining blocks, provided it
     * differs from the last artist played. In that group, prefer a block that ends with a
     * different artist. Otherwise, pick a random block with a nonconflicting head if possible.
     * O(n) expected.
     */
    internal fun spreadShuffle(entries: List<QueueEntry>, indices: List<Int>, previous: Int?, random: Random): List<Int> {
        val size = indices.size
        if (size == 0 || size == 1 && previous == null) return indices.toList()
        val groupIds = HashMap<String, Int>()
        val groupOf = IntArray(size) { i -> artistKey(entries[indices[i]].track)?.let { groupIds.getOrPut(it) { groupIds.size } } ?: -1 }
        var groups = groupIds.size
        for (i in 0 until size) if (groupOf[i] < 0) groupOf[i] = groups++
        // Per-group members and the remaining pool, both with O(1) swap-removal.
        val groupSize = IntArray(groups).also { c -> groupOf.forEach { c[it]++ } }
        val members = Array(groups) { IntArray(groupSize[it]) }
        val posInGroup = IntArray(size)
        IntArray(groups).let { fill -> for (i in 0 until size) { val g = groupOf[i]; posInGroup[i] = fill[g]; members[g][fill[g]++] = i } }

        fun swapGroupMembers(g: Int, a: Int, b: Int) {
            val first = members[g][a]
            val second = members[g][b]
            members[g][a] = second
            members[g][b] = first
            posInGroup[first] = b
            posInGroup[second] = a
        }

        // Each group's live prefix begins with blocks that end with a different artist.
        var preferredCounts: IntArray? = null
        var tailGroups: IntArray? = null
        for (i in 0 until size) {
            val head = indices[i]
            if (!entries[head].linkedToNext) continue
            val g = groupOf[i]
            val tailArtist = artistKey(entries[lastEntry(entries, head)].track)
            val tailGroup = if (tailArtist == null && g >= groupIds.size) g else groupIds[tailArtist] ?: -1
            if (tailGroup == g) continue
            val tails = tailGroups ?: groupOf.copyOf().also { tailGroups = it }
            val counts = preferredCounts ?: IntArray(groups).also { preferredCounts = it }
            tails[i] = tailGroup
            swapGroupMembers(g, posInGroup[i], counts[g]++)
        }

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
            val counts = preferredCounts
            if (counts != null && posInGroup[i] < counts[g]) {
                swapGroupMembers(g, posInGroup[i], --counts[g])
            }
            val gp = posInGroup[i]; val movedG = members[g][groupSize[g] - 1]; members[g][gp] = movedG; posInGroup[movedG] = gp
            freq[groupSize[g]]--; groupSize[g]--; freq[groupSize[g]]++
            if (freq[maxCount] == 0) maxCount--
            out += indices[i]
            last = tailGroups?.get(i) ?: g
        }

        while (remaining > 0) {
            if (maxCount > remaining / 2) {
                // At most one group can hold more than half of what is left.
                if (top < 0 || groupSize[top] != maxCount) top = (0 until groups).first { groupSize[it] == maxCount }
                if (top != last) {
                    val preferred = preferredCounts?.get(top) ?: 0
                    val choices = if (preferred > 0) preferred else groupSize[top]
                    take(members[top][random.nextInt(choices)])
                    continue
                }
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
