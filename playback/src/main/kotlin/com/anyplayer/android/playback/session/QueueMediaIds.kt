package com.anyplayer.android.playback.session

import com.anyplayer.android.core.model.QueueEntry
import com.anyplayer.android.core.model.QueueState
import com.anyplayer.android.core.model.normalizeSpotifyTrackId

/** Resolves Media3 media ids against one queue snapshot: a queue uid first, else the first entry whose
 * track id matches (legacy track-id ids). Indices are built lazily once, so resolving m ids is O(n + m). */
internal class QueueMediaIds(private val queue: QueueState) {
    private val byUid by lazy(LazyThreadSafetyMode.NONE) { queue.entries.associateBy { it.uid } }
    private val byTrackId by lazy(LazyThreadSafetyMode.NONE) {
        HashMap<String, QueueEntry>(queue.entries.size * 2).apply {
            for (entry in queue.entries) putIfAbsent(normalizeSpotifyTrackId(entry.track.id), entry)
        }
    }
    fun resolve(mediaId: String): QueueEntry? =
        mediaId.toLongOrNull()?.takeIf { it.toString() == mediaId }?.let(byUid::get)
            ?: byTrackId[normalizeSpotifyTrackId(mediaId)]
}

/** [entries] to play from [startIndex]; [links] holds each index in [entries] paired with the next one. */
internal data class BlockSelection(val entries: List<QueueEntry>, val startIndex: Int, val links: Set<Int>)

/**
 * Replaces each of the [matches] (at least one) with its whole block, adding a block only once, and
 * starts at the first song of the block of `matches[startIndex]`. A queue without pairs keeps
 * [matches] as they are.
 */
internal fun QueueState.withWholeBlocks(matches: List<QueueEntry>, startIndex: Int): BlockSelection {
    val selected = startIndex.coerceIn(matches.indices)
    if (entries.none { it.linkedToNext }) return BlockSelection(matches, selected, emptySet())
    val orderPositions = HashMap<Long, Int>(order.size * 2)
    order.forEachIndexed { position, index -> orderPositions[entries[index].uid] = position }
    val expanded = ArrayList<QueueEntry>()
    val blockStarts = HashMap<Int, Int>()
    fun startOf(match: QueueEntry) = blockStart(orderPositions.getValue(match.uid))
    for (match in matches) {
        val start = startOf(match)
        if (start in blockStarts) continue
        blockStarts[start] = expanded.size
        for (position in start..blockEnd(start)) expanded += entryAt(position)
    }
    return BlockSelection(
        entries = expanded,
        startIndex = blockStarts.getValue(startOf(matches[selected])),
        links = expanded.indices.filterTo(HashSet()) { expanded[it].linkedToNext },
    )
}

/** The start position to use when [positionMs] was asked for in [requested]: 0 if its block starts with another song. */
internal fun BlockSelection.positionFor(requested: QueueEntry, positionMs: Long): Long =
    if (entries[startIndex].uid == requested.uid) positionMs else 0

/** What a seek to a queue item does: stay in the current song, or start the block of the chosen one. */
internal enum class ItemSeek { SEEK, PLAY_ENTRY, PLAY_ENTRY_THEN_SEEK }

/** During a break no song is playing, so choosing the current one starts it like any other. */
internal fun QueueState.itemSeek(uid: Long, positionMs: Long?, breakActive: Boolean): ItemSeek {
    val startsBlock = isBlockStart(orderPosOfUid(uid))
    return when {
        uid == current?.uid && !breakActive -> if (positionMs == null && !startsBlock) ItemSeek.PLAY_ENTRY else ItemSeek.SEEK
        startsBlock -> ItemSeek.PLAY_ENTRY_THEN_SEEK
        else -> ItemSeek.PLAY_ENTRY
    }
}
