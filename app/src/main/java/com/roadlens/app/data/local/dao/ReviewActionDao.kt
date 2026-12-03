package com.roadlens.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.roadlens.app.data.local.entity.ReviewActionEntity
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for audit history of detection review actions.
 * Strictly under 200 lines per project engineering rules.
 */
@Dao
interface ReviewActionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAction(action: ReviewActionEntity): Long

    @Query("SELECT * FROM review_actions WHERE eventId = :eventId ORDER BY actionAt DESC, actionId DESC")
    fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>>

    @Query("SELECT * FROM review_actions WHERE eventId = :eventId ORDER BY actionAt DESC, actionId DESC")
    suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity>

    @Query("SELECT * FROM review_actions ORDER BY actionAt DESC, actionId DESC")
    fun getAllActions(): Flow<List<ReviewActionEntity>>
}
