package com.anyplayer.android.core.model

import java.util.Locale

enum class BackendKind { EXO, SPOTIFY, UNPLAYABLE }

private val EXO_SCHEMES = setOf("http", "https", "file", "content", "android.resource")

/**
 * SPOTIFY source with a valid 22-char track id → SPOTIFY; an http/https/file/content/
 * android.resource url → EXO; anything else → UNPLAYABLE.
 */
fun backendFor(track: Track): BackendKind {
    if (track.source == SourceType.SPOTIFY) {
        return if (isValidSpotifyTrackId(track.id)) BackendKind.SPOTIFY else BackendKind.UNPLAYABLE
    }
    val scheme = track.url?.trim()?.substringBefore(':', missingDelimiterValue = "")
        ?.lowercase(Locale.ROOT)
    return if (scheme != null && scheme in EXO_SCHEMES) BackendKind.EXO else BackendKind.UNPLAYABLE
}

/** [backendFor] its track, except that a stream URL still to be looked up counts as there. */
fun backendFor(entry: QueueEntry): BackendKind = if (entry.lookUpStream) BackendKind.EXO else backendFor(entry.track)

/**
 * DJ voice played on a separate player, at the user's volume, around the break before [targetUid].
 *
 * The break item itself is [leadMs] of silence and the voice ([voiceUri], [voiceMs] long) follows
 * its clock, so the target song starts [leadMs] into the voice. The last [trimMs] of the song
 * [previousUid] is silence that is skipped: playback moves on to the break item there. With a
 * [preRollMs] head start the voice begins that long before that point (halfway through the song's
 * fade-out), and the break item then picks up where the voice already is. When that song was
 * skipped, the voice starts with the break item instead, which leaves out up to [slackMs] of its
 * silence: the target may start that much earlier in the voice without its vocals being talked over.
 *
 * The main player stays at [duckPercent] of the user's volume from the break item until the voice
 * ends, then ramps back up; the pre-rolled fade-out is never ducked. A talk-over voice continues
 * over the target's intro and the planner guarantees it ends before the song's vocals; a full
 * break has [leadMs] = [voiceMs] and [duckPercent] 100.
 */
@kotlinx.serialization.Serializable
data class BreakOverlay(
    val targetUid: Long,
    val voiceUri: String,
    val voiceMs: Long,
    val leadMs: Long,
    val duckPercent: Int,
    val previousUid: Long? = null,
    val preRollMs: Long = 0,
    val trimMs: Long = 0,
    val slackMs: Long = 0,
)

/** A DJ break that must play immediately before the entry [beforeUid]. */
data class PendingBreak(val beforeUid: Long, val breakId: String, val audioUri: String, val overlay: BreakOverlay? = null)

sealed interface PlanItem {
    data class Song(val entry: QueueEntry, val orderPos: Int) : PlanItem
    data class Break(val breakId: String, val audioUri: String, val overlay: BreakOverlay? = null) : PlanItem
}

/**
 * A play-order slice owned by one backend: [kind] is EXO or SPOTIFY, never UNPLAYABLE.
 * Break items only appear in EXO runs.
 *
 * [blockEndUid] is the run's last song of the block it starts in, or null when that block is a
 * single song. A run can start at a block's last song, where the items alone no longer show it.
 */
data class Run(val kind: BackendKind, val items: List<PlanItem>, val blockEndUid: Long? = null)

/** The single-item EXO run that plays [pendingBreak] at a SPOTIFY run boundary. */
fun breakRun(pendingBreak: PendingBreak): Run =
    Run(BackendKind.EXO, listOf(PlanItem.Break(pendingBreak.breakId, pendingBreak.audioUri, pendingBreak.overlay)))

/**
 * Plans the run starting at [fromOrderPos], without wrapping, extending [maxItems] to a block boundary.
 * UNPLAYABLE entries are skipped (also before the first item) and never end a run; the run's
 * kind is that of its first playable entry and it ends at the first playable entry of another
 * kind. Returns null when no playable entry exists at or after [fromOrderPos].
 *
 * With a [pendingBreak], an EXO run splices the break right before `beforeUid`; a SPOTIFY run
 * stops before `beforeUid` (unless it is the run's first item — the engine plays [breakRun]
 * before starting a run at the break target).
 *
 * [shouldSkip] leaves songs out; a run never goes on to a song of [stopAt], where playback has to pause.
 */
fun planRun(
    state: QueueState,
    fromOrderPos: Int,
    pendingBreak: PendingBreak?,
    maxItems: Int = 50,
    shouldSkip: (orderPos: Int) -> Boolean = { false },
    stopAt: (orderPos: Int) -> Boolean = { false },
): Run? {
    require(maxItems > 0) { "maxItems must be positive" }
    if (fromOrderPos < 0) return null
    var kind: BackendKind? = null
    val items = ArrayList<PlanItem>()
    var pos = fromOrderPos
    val blockEnd = if (fromOrderPos in state.order.indices) state.blockEnd(fromOrderPos) else -1
    val repeatEnd = if (state.repeat == RepeatMode.ONE && blockEnd > state.blockStart(fromOrderPos)) blockEnd else state.order.lastIndex
    while (pos < state.order.size && pos <= repeatEnd &&
        (items.size < maxItems || !state.isBlockStart(pos))) {
        if (items.isNotEmpty() && stopAt(pos)) break
        val entry = state.entryAt(pos)
        val entryKind = backendFor(entry)
        if (entryKind == BackendKind.UNPLAYABLE || shouldSkip(pos)) {
            pos++
            continue
        }
        if (kind == null) kind = entryKind else if (entryKind != kind) break
        if (pendingBreak != null && entry.uid == pendingBreak.beforeUid) {
            if (kind == BackendKind.EXO) {
                items.add(PlanItem.Break(pendingBreak.breakId, pendingBreak.audioUri, pendingBreak.overlay))
                if (items.size >= maxItems) break
            } else if (items.isNotEmpty()) {
                break
            }
        }
        items.add(PlanItem.Song(entry, pos))
        pos++
    }
    return kind?.let { Run(it, items, blockEndUid(state, items)) }
}

private fun blockEndUid(state: QueueState, items: List<PlanItem>): Long? {
    val first = items.firstNotNullOfOrNull { it as? PlanItem.Song } ?: return null
    val end = state.blockEnd(first.orderPos)
    if (state.blockStart(first.orderPos) == end) return null
    var last = first
    for (item in items) if (item is PlanItem.Song) {
        if (item.orderPos > end) break
        last = item
    }
    return last.entry.uid
}
