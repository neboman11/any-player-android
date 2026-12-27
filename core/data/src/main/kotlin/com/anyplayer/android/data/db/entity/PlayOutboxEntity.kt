package com.anyplayer.android.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.anyplayer.android.core.model.SourceType

/**
 * A counted play waiting for the sync server, which is its only long-term store. Rows are written
 * when a play first counts, completed ([finished]) when the song ends, and deleted once accepted.
 */
@Entity(tableName = "play_outbox")
data class PlayOutboxEntity(
    @PrimaryKey val id: String,
    val source: SourceType,
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Long?,
    val imageUrl: String?,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val utcOffsetMinutes: Int,
    val listenedMs: Long,
    val finished: Boolean,
)
