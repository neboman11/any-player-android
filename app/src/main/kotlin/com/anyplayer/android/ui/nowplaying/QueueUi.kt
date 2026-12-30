package com.anyplayer.android.ui.nowplaying

import androidx.compose.runtime.Immutable
import com.anyplayer.android.core.model.QueueEntry
import com.anyplayer.android.core.model.QueueState
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.dj.BreakShape
import com.anyplayer.android.dj.PreparationStatus
import com.anyplayer.android.ui.components.formatDuration
import com.anyplayer.android.ui.components.qualityLabel

/** [THEN] is the rest of the block that is playing. */
enum class QueueRowKind { SONGS, THEN, DJ }

/**
 * One "Up Next"/history row (subtitle: artist • quality). [uid] is the song a tap starts; it is null
 * for rows that cannot be tapped. [key] is unique within the queue. [isBlock] marks a row for linked
 * songs. [labels] describe how a ready DJ break will play.
 */
@Immutable
data class QueueRowUi(
    val key: String,
    val uid: Long?,
    val title: String,
    val subtitle: String,
    val source: SourceType?,
    val durationText: String,
    val imageUrl: String?,
    val djStatus: PreparationStatus? = null,
    val labels: List<String> = emptyList(),
    val kind: QueueRowKind = QueueRowKind.SONGS,
    val isBlock: Boolean = false,
) {
    val isDj: Boolean get() = kind == QueueRowKind.DJ
}

@Immutable
data class QueueUi(
    val upcoming: List<QueueRowUi> = emptyList(),
    val history: List<QueueRowUi> = emptyList(),
    val loaded: Boolean = false,
    /** Songs in [history], where a block is one row. */
    val playedTracks: Int = 0,
) {
    val isEmpty: Boolean get() = !loaded
}

internal const val DJ_TITLE = "AnyPlayer DJ"
internal const val DJ_ROW_KEY = "dj_break"
internal const val THEN_ROW_KEY = "then"

object QueueUiBuilder {
    /** One row per block in play order; reusable across cursor moves while the content is unchanged. */
    fun rows(queue: QueueState): List<QueueRowUi> = buildList {
        var start = 0
        while (start < queue.order.size) {
            val end = queue.blockEnd(start)
            val first = queue.entryAt(start)
            add(if (start == end) row(first) else blockRow(queue, start..end, "uid_${first.uid}", first.uid))
            start = end + 1
        }
    }

    /**
     * Rows after the current block and before it, in play order. The songs of that block still to
     * come are the first upcoming row; its played songs are in neither list.
     */
    fun build(queue: QueueState, hint: DjQueueHint, rows: List<QueueRowUi> = rows(queue)): QueueUi {
        val played = queue.blockStart(queue.cursor).coerceIn(0, queue.order.size)
        val historyRows = (0 until played).count(queue::isBlockStart)
        val upcomingStart = if (queue.current != null) historyRows + 1 else historyRows
        val then = thenRow(queue)
        val songsAway = hint.songsAway.takeIf { queue.entries.isNotEmpty() && hint.showEntries }
        val later = rows.subList(upcomingStart, rows.size)
        val upcoming = if (then == null && songsAway == null) later else {
            ArrayList<QueueRowUi>(later.size + 2).apply {
                then?.let(::add)
                addAll(later)
                if (songsAway != null) {
                    // The DJ counts blocks after the current one, so its rest moves the DJ row down.
                    val position = songsAway + if (then != null) 1 else 0
                    add(position.coerceIn(0, size), djRow(hint.preparationStatus, hint.shape))
                }
            }
        }
        return QueueUi(
            upcoming = upcoming,
            history = rows.subList(0, historyRows),
            loaded = queue.entries.isNotEmpty(),
            playedTracks = played,
        )
    }

    /** The songs of the current block after the playing one, or null when there are none. */
    private fun thenRow(queue: QueueState): QueueRowUi? {
        val rest = queue.cursor + 1..queue.blockEnd(queue.cursor)
        if (rest.isEmpty()) return null
        val row = blockRow(queue, rest, THEN_ROW_KEY, uid = null)
        return row.copy(title = "then: ${row.title}", kind = QueueRowKind.THEN)
    }

    /** One row for the linked songs at play-order [positions], which must not be empty. */
    private fun blockRow(queue: QueueState, positions: IntRange, key: String, uid: Long?): QueueRowUi {
        val tracks = positions.map { queue.entryAt(it).track }
        val first = tracks.first()
        return QueueRowUi(
            key = key,
            uid = uid,
            title = tracks.joinToString(" → ") { it.title },
            subtitle = tracks.map { it.artist }.filter(String::isNotBlank).distinct().joinToString(", ").ifEmpty { "—" },
            source = first.source.takeIf { source -> tracks.all { it.source == source } },
            durationText = formatDuration(tracks.sumOf { (it.durationMs ?: 0L).coerceAtLeast(0L) }),
            imageUrl = first.imageUrl,
            isBlock = true,
        )
    }

    private fun row(entry: QueueEntry): QueueRowUi {
        val track = entry.track
        return QueueRowUi(
            key = "uid_${entry.uid}",
            uid = entry.uid,
            title = track.title,
            subtitle = listOfNotNull(track.artist.ifBlank { "—" }, qualityLabel(track)).joinToString(" • "),
            source = track.source,
            durationText = formatDuration(track.durationMs),
            imageUrl = track.imageUrl,
        )
    }

    private fun djRow(status: PreparationStatus?, shape: BreakShape?): QueueRowUi {
        val ready = shape?.takeIf { status == PreparationStatus.READY }
        return QueueRowUi(
            key = DJ_ROW_KEY,
            uid = null,
            kind = QueueRowKind.DJ,
            title = DJ_TITLE,
            subtitle = when (status) {
                PreparationStatus.NOT_STARTED, null -> "Not started"
                PreparationStatus.PROCESSING -> "Processing"
                PreparationStatus.READY -> "Ready for playback"
            },
            source = null,
            durationText = ready?.let { formatDuration(it.voiceMs) } ?: "—",
            imageUrl = null,
            djStatus = status ?: PreparationStatus.NOT_STARTED,
            labels = ready?.let(::labels).orEmpty(),
        )
    }

    internal fun labels(shape: BreakShape) = listOfNotNull(
        if (shape.short) "Short fill" else "Long fill",
        "Overlaps previous song".takeIf { shape.overPrevious },
        "Overlaps next song".takeIf { shape.overNext },
    )
}
