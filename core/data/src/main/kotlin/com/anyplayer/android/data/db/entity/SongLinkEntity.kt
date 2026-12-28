package com.anyplayer.android.data.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.anyplayer.android.core.model.SourceType

@Entity(
    tableName = "playlist_song_links",
    primaryKeys = ["playlistId", "firstSource", "firstTrackId"],
    foreignKeys = [ForeignKey(entity = CustomPlaylistEntity::class, parentColumns = ["id"], childColumns = ["playlistId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["playlistId", "secondSource", "secondTrackId"], unique = true)],
)
data class SongLinkEntity(
    val playlistId: String,
    val firstSource: SourceType,
    val firstTrackId: String,
    val secondSource: SourceType,
    val secondTrackId: String,
)
