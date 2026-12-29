package com.anyplayer.android.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Written in the same transaction as an accepted server playlist import. */
@Entity(tableName = "playlist_import_receipts")
data class PlaylistImportReceipt(
    @PrimaryKey val target: String,
    val remote: String,
    val local: String,
    val pairs: Boolean,
    val version: Long?,
)
