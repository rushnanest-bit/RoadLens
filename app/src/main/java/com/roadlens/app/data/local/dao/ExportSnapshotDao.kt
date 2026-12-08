package com.roadlens.app.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity

/**
 * Read-only DAO queries used inside Room transactions to capture consistent export snapshots.
 * Strictly under 200 lines per project engineering rules.
 */
@Dao
interface ExportSnapshotDao {

    @Query("SELECT * FROM scan_sessions ORDER BY startedAt DESC")
    suspend fun getAllSessionsOnce(): List<ScanSessionEntity>

    @Query("SELECT * FROM review_actions ORDER BY actionAt DESC, actionId DESC")
    suspend fun getAllActionsOnce(): List<ReviewActionEntity>
}
