package com.roadlens.app.data.repository

import androidx.room.withTransaction
import com.roadlens.app.BuildConfig
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ExportSnapshotDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.GpsQualityHelper
import com.roadlens.app.domain.util.HazardTriageEvaluator
import com.roadlens.app.domain.util.TriageAssessment
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Repository orchestrating local Room persistence for sessions, detections, clusters, and review actions.
 * Strictly under 200 lines per project engineering rules.
 */
open class RoadInspectionRepository(
    private val database: RoadLensDatabase? = null,
    injectedSessionDao: ScanSessionDao? = null,
    injectedEventDao: DetectionEventDao? = null,
    private val evidenceStorage: EvidenceStorage? = null,
    injectedReviewActionDao: ReviewActionDao? = null,
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val modelVersion: String = BuildConfig.MODEL_VERSION,
    injectedClusterDao: HazardClusterDao? = null,
    injectedExportSnapshotDao: ExportSnapshotDao? = null
) : RoadInspectionDataSource {
    private val sessionDao = injectedSessionDao ?: database?.scanSessionDao() ?: error("Database or DAO required")
    private val eventDao = injectedEventDao ?: database?.detectionEventDao() ?: error("Database or DAO required")
    private val reviewActionDao = injectedReviewActionDao ?: database?.reviewActionDao()
    private val clusterDao = injectedClusterDao ?: database?.hazardClusterDao()
    private val exportSnapshotDao = injectedExportSnapshotDao ?: database?.exportSnapshotDao()
    private val clusteringEngine = clusterDao?.let { HazardClusteringEngine(eventDao, it) }
    private val reviewMutex = Mutex()

    override val totalSessions: Flow<Int> = sessionDao.getTotalSessionsCount()
    override val totalHazards: Flow<Int> = eventDao.getTotalHazardsCount()
    override val totalPotholes: Flow<Int> = eventDao.getPotholesCount()
    override val pendingReviews: Flow<Int> = eventDao.getPendingReviewCount()

    override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String {
        val sessionId = UUID.randomUUID().toString()
        sessionDao.insertSession(ScanSessionEntity(sessionId, vehicleLabel, routeLabel, System.currentTimeMillis(), modelVersion = modelVersion, appVersion = appVersion, sourceMode = sourceMode, startLocation = startLocation, operatorLabel = operatorLabel))
        return sessionId
    }

    override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int =
        sessionDao.updateSessionTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames)

    suspend fun finishSession(sessionId: String, stopLocation: String? = null): Int {
        val endedAt = System.currentTimeMillis()
        return if (stopLocation != null) sessionDao.finishSessionWithLocation(sessionId, "COMPLETED", endedAt, stopLocation)
        else sessionDao.finishSession(sessionId, "COMPLETED", endedAt)
    }

    override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) {
        runInTransaction {
            if (sessionDao.updateSessionTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames) <= 0) {
                throw IllegalStateException("Final telemetry write failed or rejected for $sessionId")
            }
            if (finishSession(sessionId, stopLocation) <= 0) throw IllegalStateException("Session completion failed or rejected for $sessionId")
        }
    }

    override suspend fun updateSessionStatus(sessionId: String, status: String): Int = sessionDao.updateSessionStatus(sessionId, status)

    override suspend fun recordDetections(
        sessionId: String, detections: List<RoadDetection>, timestampMs: Long,
        lat: Double?, lon: Double?, accuracy: Float?,
        evidencePath: String?, originalEvidencePath: String?,
        gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?
    ) {
        if (detections.isEmpty()) return
        val evaluatedGps = GpsQualityHelper.resolveDetectionGps(gpsSnapshot, lat, lon, accuracy, gpsTimestampMs, timestampMs)
        val entities = detections.map { det ->
            DetectionEventEntity(
                sessionId = sessionId, capturedAt = timestampMs, classId = det.classIndex, className = det.className,
                confidence = det.confidence, left = det.left, top = det.top, right = det.right, bottom = det.bottom,
                latitude = evaluatedGps.latitude, longitude = evaluatedGps.longitude, gpsAccuracyM = evaluatedGps.accuracyM,
                locationSource = evaluatedGps.locationSource, evidencePath = evidencePath, originalEvidencePath = originalEvidencePath,
                imageWidth = if (det.imageWidth > 1) det.imageWidth else 0, imageHeight = if (det.imageHeight > 1) det.imageHeight else 0
            )
        }
        reviewMutex.withLock {
            runInTransaction {
                eventDao.insertEvents(entities)
                clusteringEngine?.clusterUnassignedForSession(sessionId)
            }
        }
    }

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
    ) {
        val normalizedStatus = ReviewStatus.requireValid(status)
        val normalizedSeverity = DefectSeverity.normalizeOrNull(severity)
        if (clearSeverity && normalizedSeverity != null) throw IllegalArgumentException("Cannot provide severity while clearSeverity is true")
        ReviewAuditHelper.validateClassificationInputs(finalClassId, reviewerClass)
        reviewMutex.withLock {
            runInTransaction {
                val existing = eventDao.getEventById(eventId) ?: return@runInTransaction
                val plan = ReviewAuditHelper.planUpdate(
                    existing = existing, normalizedStatus = normalizedStatus, reviewerClass = reviewerClass,
                    notes = notes, finalClassId = finalClassId, reviewerLabel = reviewerLabel,
                    reviewedAt = reviewedAt, normalizedSeverity = normalizedSeverity, clearSeverity = clearSeverity
                )
                if (!plan.hasEventChanges) return@runInTransaction
                eventDao.updateReviewDetails(eventId, plan.status, plan.finalClassId, plan.reviewerClass, plan.notes, reviewedAt)
                if (plan.severityChanged) eventDao.updateSeverity(eventId, plan.severity, reviewedAt)
                reviewActionDao?.let { dao -> plan.actions.forEach { dao.insertAction(it) } }
                clusteringEngine?.reconcileEventAfterChange(eventId)
            }
        }
    }

    override suspend fun updateSeverity(
        eventId: Long,
        severity: String?,
        reviewerLabel: String?,
        note: String?,
        reviewedAt: Long
    ) {
        val normalized = DefectSeverity.normalizeOrNull(severity)
        reviewMutex.withLock {
            runInTransaction {
                val existing = eventDao.getEventById(eventId) ?: return@runInTransaction
                if (normalized == existing.severity) return@runInTransaction
                eventDao.updateSeverity(eventId, normalized, reviewedAt)
                reviewActionDao?.insertAction(ReviewAuditHelper.createSeverityAction(existing, normalized, reviewerLabel, note, reviewedAt))
                clusteringEngine?.reconcileEventAfterChange(eventId)
            }
        }
    }

    override suspend fun deleteSession(sessionId: String) {
        val filePaths = eventDao.getEventsForSessionOnce(sessionId).flatMap { listOfNotNull(it.evidencePath, it.originalEvidencePath) }
        reviewMutex.withLock {
            runInTransaction {
                sessionDao.deleteSessionById(sessionId)
                clusteringEngine?.reconcileAfterSessionDeletion()
            }
        }
        runCatching { evidenceStorage?.deleteSessionEvidence(sessionId, filePaths) }
    }

    suspend fun mergeHazardClusters(targetClusterId: Long, sourceClusterIds: List<Long>): HazardClusterEntity? =
        reviewMutex.withLock { runInTransaction { clusteringEngine?.mergeClusters(targetClusterId, sourceClusterIds) } }

    suspend fun splitHazardCluster(clusterId: Long, eventIdsToMove: List<Long>): Long? =
        reviewMutex.withLock { runInTransaction { clusteringEngine?.splitCluster(clusterId, eventIdsToMove) } }

    suspend fun reclusterAllHazards(radiusMeters: Double = HazardClusteringEngine.DEFAULT_CLUSTER_RADIUS_METERS): List<HazardClusterEntity> =
        reviewMutex.withLock { runInTransaction { clusteringEngine?.reclusterAll(radiusMeters) ?: emptyList() } }

    fun explainClusterTriage(cluster: HazardClusterEntity, events: List<DetectionEventEntity>): TriageAssessment =
        HazardTriageEvaluator.evaluate(cluster.damageClass, events.filter { it.clusterId == cluster.clusterId && HazardClusteringEngine.isClusterEligible(it) })

    private suspend fun <T> runInTransaction(block: suspend () -> T): T = if (database != null) database.withTransaction(block) else block()

    override suspend fun getFleetExportSnapshot(): ExportDataSnapshot = runInTransaction { ExportSnapshotLoader.loadFleet(sessionDao, eventDao, reviewActionDao, exportSnapshotDao) }
    override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = runInTransaction { ExportSnapshotLoader.loadSession(sessionId, sessionDao, eventDao, reviewActionDao) }
    override fun getAllSessions(): Flow<List<ScanSessionEntity>> = sessionDao.getAllSessions()
    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = sessionDao.getSessionById(sessionId)
    fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = eventDao.getEventsForSession(sessionId)
    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = eventDao.getAllEvents()
    fun getEventsByReviewStatus(status: String): Flow<List<DetectionEventEntity>> = eventDao.getEventsByReviewStatus(ReviewStatus.requireValid(status))
    override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = eventDao.getEventsByReviewStatus(status.name)
    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = eventDao.getEventByIdFlow(eventId)
    override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = reviewActionDao?.getActionsForEvent(eventId) ?: emptyFlow()
    override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = reviewActionDao?.getAllActions() ?: emptyFlow()
    fun getAllClusters(): Flow<List<HazardClusterEntity>> = clusterDao?.getAllClusters() ?: emptyFlow()
    suspend fun getClusterById(clusterId: Long): HazardClusterEntity? = clusterDao?.getClusterById(clusterId)
}
