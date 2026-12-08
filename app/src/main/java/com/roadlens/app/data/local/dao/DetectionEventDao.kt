package com.roadlens.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.ReviewStatus
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for detection events and human review workflows.
 * Strictly under 200 lines per project engineering rules.
 */
@Dao
interface DetectionEventDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: DetectionEventEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvents(events: List<DetectionEventEntity>)

    @Update
    suspend fun updateEvent(event: DetectionEventEntity)

    @Query("SELECT * FROM detection_events WHERE sessionId = :sessionId ORDER BY capturedAt ASC")
    fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>>

    @Query("SELECT * FROM detection_events WHERE sessionId = :sessionId")
    suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity>

    @Query("SELECT * FROM detection_events ORDER BY capturedAt DESC")
    fun getAllEvents(): Flow<List<DetectionEventEntity>>

    @Query("SELECT * FROM detection_events WHERE reviewStatus = :status ORDER BY capturedAt DESC, eventId DESC")
    fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>>

    fun getEventsByReviewStatus(status: String): Flow<List<DetectionEventEntity>> =
        getEventsByReviewStatusRaw(ReviewStatus.requireValid(status))

    @Query("SELECT * FROM detection_events WHERE eventId = :eventId LIMIT 1")
    fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?>

    @Query("SELECT * FROM detection_events WHERE eventId = :eventId LIMIT 1")
    suspend fun getEventById(eventId: Long): DetectionEventEntity?

    @Query("SELECT COUNT(*) FROM detection_events WHERE reviewStatus != 'DISMISSED'")
    fun getTotalHazardsCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM detection_events WHERE COALESCE(finalClassId, classId) = 3 AND reviewStatus != 'DISMISSED'")
    fun getPotholesCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM detection_events WHERE reviewStatus = 'PENDING'")
    fun getPendingReviewCount(): Flow<Int>

    @Query("UPDATE detection_events SET reviewStatus = :status, reviewerClass = :reviewerClass, notes = :notes WHERE eventId = :eventId")
    suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?)

    @Query("UPDATE detection_events SET reviewStatus = :status, finalClassId = :finalClassId, reviewerClass = :reviewerClass, notes = :notes, reviewedAt = :reviewedAt WHERE eventId = :eventId")
    suspend fun updateReviewDetails(
        eventId: Long,
        status: String,
        finalClassId: Int?,
        reviewerClass: String?,
        notes: String?,
        reviewedAt: Long
    )

    @Query("UPDATE detection_events SET severity = :severity, reviewedAt = :reviewedAt WHERE eventId = :eventId")
    suspend fun updateSeverity(
        eventId: Long,
        severity: String?,
        reviewedAt: Long
    )

    @Query("DELETE FROM detection_events WHERE eventId = :eventId")
    suspend fun deleteEventById(eventId: Long)

    @Query("SELECT * FROM detection_events ORDER BY capturedAt ASC, eventId ASC")
    suspend fun getAllEventsOnce(): List<DetectionEventEntity>

    @Query("SELECT * FROM detection_events WHERE clusterId = :clusterId ORDER BY capturedAt ASC, eventId ASC")
    suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity>

    @Query("UPDATE detection_events SET clusterId = :clusterId, observationCount = :observationCount WHERE eventId = :eventId")
    suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int)

    @Query("UPDATE detection_events SET clusterId = :newClusterId, observationCount = :observationCount WHERE clusterId = :oldClusterId")
    suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int)
}
