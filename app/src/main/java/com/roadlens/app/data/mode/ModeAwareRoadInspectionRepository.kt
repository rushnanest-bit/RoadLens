package com.roadlens.app.data.mode

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.flow.Flow

/**
 * Mode-aware [RoadInspectionDataSource] delegating suspend operations under generation leases
 * and switching reactive Flows across [DemoSessionManager] mode transitions.
 */
class ModeAwareRoadInspectionRepository(
    private val sessionManager: DemoSessionManager
) : RoadInspectionDataSource {

    override val totalSessions: Flow<Int> = sessionManager.observeModeFlow { it.totalSessions }
    override val totalHazards: Flow<Int> = sessionManager.observeModeFlow { it.totalHazards }
    override val totalPotholes: Flow<Int> = sessionManager.observeModeFlow { it.totalPotholes }
    override val pendingReviews: Flow<Int> = sessionManager.observeModeFlow { it.pendingReviews }

    override suspend fun startSession(
        vehicleLabel: String,
        routeLabel: String,
        sourceMode: String,
        startLocation: String?,
        operatorLabel: String?
    ): String = sessionManager.withRepository {
        it.startSession(vehicleLabel, routeLabel, sourceMode, startLocation, operatorLabel)
    }

    override suspend fun updateSessionTelemetry(
        sessionId: String,
        distanceM: Float,
        validGpsFixCount: Int,
        totalAnalyzedFrames: Int
    ): Int = sessionManager.withRepository {
        it.updateSessionTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames)
    }

    override suspend fun updateSessionStatus(sessionId: String, status: String): Int =
        sessionManager.withRepository { it.updateSessionStatus(sessionId, status) }

    override suspend fun finishSessionWithTelemetry(
        sessionId: String,
        distanceM: Float,
        validGpsFixCount: Int,
        totalAnalyzedFrames: Int,
        stopLocation: String?
    ) = sessionManager.withRepository {
        it.finishSessionWithTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames, stopLocation)
    }

    override suspend fun deleteSession(sessionId: String) =
        sessionManager.withRepository { it.deleteSession(sessionId) }

    override fun getAllSessions(): Flow<List<ScanSessionEntity>> =
        sessionManager.observeModeFlow { it.getAllSessions() }

    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
        sessionManager.withRepository { it.getSessionById(sessionId) }

    override suspend fun recordDetections(
        sessionId: String,
        detections: List<RoadDetection>,
        timestampMs: Long,
        lat: Double?,
        lon: Double?,
        accuracy: Float?,
        evidencePath: String?,
        originalEvidencePath: String?,
        gpsTimestampMs: Long?,
        gpsSnapshot: FrameGpsSnapshot?
    ) = sessionManager.withRepository {
        it.recordDetections(
            sessionId, detections, timestampMs, lat, lon, accuracy,
            evidencePath, originalEvidencePath, gpsTimestampMs, gpsSnapshot
        )
    }

    override fun getAllEvents(): Flow<List<DetectionEventEntity>> =
        sessionManager.observeModeFlow { it.getAllEvents() }

    override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> =
        sessionManager.observeModeFlow { it.getEventsByReviewStatus(status) }

    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
        sessionManager.observeModeFlow { it.getEventByIdFlow(eventId) }

    override suspend fun updateReview(
        eventId: Long,
        status: String,
        reviewerClass: String?,
        notes: String?,
        finalClassId: Int?,
        reviewerLabel: String?,
        reviewedAt: Long,
        severity: String?,
        clearSeverity: Boolean
    ) = sessionManager.withRepository {
        it.updateReview(eventId, status, reviewerClass, notes, finalClassId, reviewerLabel, reviewedAt, severity, clearSeverity)
    }

    override suspend fun updateSeverity(
        eventId: Long,
        severity: String?,
        reviewerLabel: String?,
        note: String?,
        reviewedAt: Long
    ) = sessionManager.withRepository {
        it.updateSeverity(eventId, severity, reviewerLabel, note, reviewedAt)
    }

    override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> =
        sessionManager.observeModeFlow { it.getReviewActionsForEvent(eventId) }

    override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> =
        sessionManager.observeModeFlow { it.getAllReviewActions() }

    override suspend fun getFleetExportSnapshot(): ExportDataSnapshot =
        sessionManager.withRepository { it.getFleetExportSnapshot() }

    override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? =
        sessionManager.withRepository { it.getSessionExportSnapshot(sessionId) }
}
