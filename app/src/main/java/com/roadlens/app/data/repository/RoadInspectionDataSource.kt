package com.roadlens.app.data.repository

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.flow.Flow

/**
 * Abstraction for road inspection session, detection, review, and export persistence operations.
 */
interface RoadInspectionDataSource {
    val totalSessions: Flow<Int>
    val totalHazards: Flow<Int>
    val totalPotholes: Flow<Int>
    val pendingReviews: Flow<Int>

    suspend fun startSession(
        vehicleLabel: String,
        routeLabel: String,
        sourceMode: String,
        startLocation: String? = null,
        operatorLabel: String? = null
    ): String

    suspend fun updateSessionTelemetry(
        sessionId: String,
        distanceM: Float,
        validGpsFixCount: Int,
        totalAnalyzedFrames: Int
    ): Int

    suspend fun updateSessionStatus(sessionId: String, status: String): Int

    suspend fun finishSessionWithTelemetry(
        sessionId: String,
        distanceM: Float,
        validGpsFixCount: Int,
        totalAnalyzedFrames: Int,
        stopLocation: String? = null
    )

    suspend fun deleteSession(sessionId: String)

    fun getAllSessions(): Flow<List<ScanSessionEntity>>

    suspend fun getSessionById(sessionId: String): ScanSessionEntity?

    suspend fun recordDetections(
        sessionId: String,
        detections: List<RoadDetection>,
        timestampMs: Long,
        lat: Double? = null,
        lon: Double? = null,
        accuracy: Float? = null,
        evidencePath: String? = null,
        originalEvidencePath: String? = null,
        gpsTimestampMs: Long? = null,
        gpsSnapshot: FrameGpsSnapshot? = null
    )

    fun getAllEvents(): Flow<List<DetectionEventEntity>>

    fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>>

    fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?>

    suspend fun updateReview(
        eventId: Long,
        status: String,
        reviewerClass: String? = null,
        notes: String? = null,
        finalClassId: Int? = null,
        reviewerLabel: String? = null,
        reviewedAt: Long = System.currentTimeMillis(),
        severity: String? = null,
        clearSeverity: Boolean = false
    )

    suspend fun updateSeverity(
        eventId: Long,
        severity: String?,
        reviewerLabel: String? = null,
        note: String? = null,
        reviewedAt: Long = System.currentTimeMillis()
    )

    fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>>

    fun getAllReviewActions(): Flow<List<ReviewActionEntity>>

    suspend fun getFleetExportSnapshot(): ExportDataSnapshot

    suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot?
}
