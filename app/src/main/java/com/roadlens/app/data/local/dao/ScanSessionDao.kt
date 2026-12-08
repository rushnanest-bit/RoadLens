package com.roadlens.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.roadlens.app.data.local.entity.ScanSessionEntity
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for scan session operations.
 * Strictly under 200 lines per project engineering rules.
 */
@Dao
interface ScanSessionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: ScanSessionEntity)

    @Update
    suspend fun updateSession(session: ScanSessionEntity)

    @Query("SELECT * FROM scan_sessions ORDER BY startedAt DESC")
    fun getAllSessions(): Flow<List<ScanSessionEntity>>

    @Query("SELECT * FROM scan_sessions WHERE sessionId = :sessionId LIMIT 1")
    suspend fun getSessionById(sessionId: String): ScanSessionEntity?

    @Query("SELECT COUNT(*) FROM scan_sessions")
    fun getTotalSessionsCount(): Flow<Int>

    @Query("UPDATE scan_sessions SET status = :status, endedAt = :endedAt WHERE sessionId = :sessionId")
    suspend fun finishSession(sessionId: String, status: String, endedAt: Long): Int

    @Query("UPDATE scan_sessions SET status = :status, endedAt = :endedAt, stopLocation = :stopLocation WHERE sessionId = :sessionId")
    suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?): Int

    @Query("UPDATE scan_sessions SET status = :status WHERE sessionId = :sessionId AND status != 'COMPLETED'")
    suspend fun updateSessionStatus(sessionId: String, status: String): Int

    @Query(
        "UPDATE scan_sessions SET distanceM = :distanceM, validGpsFixCount = :validGpsFixCount, totalAnalyzedFrames = :totalAnalyzedFrames " +
            "WHERE sessionId = :sessionId AND status != 'COMPLETED' " +
            "AND (totalAnalyzedFrames < :totalAnalyzedFrames " +
            "OR (totalAnalyzedFrames = :totalAnalyzedFrames AND (validGpsFixCount < :validGpsFixCount " +
            "OR (validGpsFixCount = :validGpsFixCount AND distanceM <= :distanceM))))"
    )
    suspend fun updateSessionTelemetry(
        sessionId: String,
        distanceM: Float,
        validGpsFixCount: Int,
        totalAnalyzedFrames: Int
    ): Int

    @Query("DELETE FROM scan_sessions WHERE sessionId = :sessionId")
    suspend fun deleteSessionById(sessionId: String)
}
