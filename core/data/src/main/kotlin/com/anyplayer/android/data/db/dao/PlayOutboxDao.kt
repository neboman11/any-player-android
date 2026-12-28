package com.anyplayer.android.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.anyplayer.android.data.db.entity.PlayOutboxEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PlayOutboxDao {
    @Upsert
    suspend fun save(play: PlayOutboxEntity)
    /** Completes plays left open by a killed process. */
    @Query("UPDATE play_outbox SET finished = 1 WHERE finished = 0")
    suspend fun finishAll()
    @Query("SELECT COUNT(*) FROM play_outbox WHERE finished = 1")
    fun observeFinishedCount(): Flow<Int>
    @Query("SELECT * FROM play_outbox WHERE finished = 1 ORDER BY startedAtMs, id LIMIT :limit")
    suspend fun finished(limit: Int): List<PlayOutboxEntity>
    @Query("DELETE FROM play_outbox WHERE id IN (:ids)")
    suspend fun delete(ids: List<String>)
    @Query("DELETE FROM play_outbox")
    suspend fun clear()
}
