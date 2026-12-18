package com.anyplayer.android.ui.nowplaying

import androidx.compose.runtime.Immutable
import com.anyplayer.android.core.model.QueueEntry
import com.anyplayer.android.core.model.QueueState
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.dj.BreakShape
import com.anyplayer.android.dj.PreparationStatus
import com.anyplayer.android.ui.components.formatDuration
import com.anyplayer.android.ui.components.qualityLabel

/**
 * One "Up Next"/history row (subtitle: artist • quality). [uid] is null for the DJ entry; [key] is
 * unique within the queue. [labels] describe how a ready DJ break will play.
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
) {
    val isDj: Boolean get() = uid == null
}

@Immutable
data class QueueUi(
    val upcoming: List<QueueRowUi> = emptyList(),
    val history: List<QueueRowUi> = emptyList(),
    val loaded: Boolean = false,
) {
    val isEmpty: Boolean get() = !loaded
}

internal const val DJ_TITLE = "AnyPlayer DJ"
internal const val DJ_ROW_KEY = "dj_break"

object QueueUiBuilder {
    /** One row per play-order position; reusable across cursor moves while the content is unchanged. */
    fun rows(queue: QueueState): List<QueueRowUi> = queue.order.map { row(queue.entries[it]) }

    /** Play-order rows after the cursor (with the DJ entry inserted) and before it. */
    fun build(queue: QueueState, hint: DjQueueHint, rows: List<QueueRowUi> = rows(queue)): QueueUi {
        val upcomingStart = (queue.cursor + 1).coerceIn(0, rows.size)
        val history = rows.subList(0, queue.cursor.coerceIn(0, rows.size))
        val songsAway = hint.songsAway
        val upcoming = if (queue.entries.isNotEmpty() && hint.showEntries && songsAway != null) {
            ArrayList<QueueRowUi>(rows.size - upcomingStart + 1).apply {
                addAll(rows.subList(upcomingStart, rows.size))
                add(songsAway.coerceIn(0, size), djRow(hint.preparationStatus, hint.shape))
            }
        } else rows.subList(upcomingStart, rows.size)
        return QueueUi(upcoming = upcoming, history = history, loaded = queue.entries.isNotEmpty())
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
