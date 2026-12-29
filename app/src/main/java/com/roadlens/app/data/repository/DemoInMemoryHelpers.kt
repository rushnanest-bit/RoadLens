package com.roadlens.app.data.repository

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.EvaluatedGpsFix
import com.roadlens.app.domain.util.GpsQualityHelper

internal object DemoInMemoryHelpers {

    const val DEMO_FIXTURE_SOURCE = "DEMO_FIXTURE"

    fun isMonotonicTelemetry(
        existing: ScanSessionEntity,
        distanceM: Float,
        validGpsFixCount: Int,
        totalAnalyzedFrames: Int
    ): Boolean =
        totalAnalyzedFrames > existing.totalAnalyzedFrames ||
            (totalAnalyzedFrames == existing.totalAnalyzedFrames &&
                (validGpsFixCount > existing.validGpsFixCount ||
                    (validGpsFixCount == existing.validGpsFixCount && distanceM >= existing.distanceM)))

    fun resolveLocation(
        gpsSnapshot: FrameGpsSnapshot?,
        lat: Double?,
        lon: Double?,
        accuracy: Float?,
        gpsTimestampMs: Long?,
        timestampMs: Long
    ): EvaluatedGpsFix {
        if (gpsSnapshot?.locationSource == DEMO_FIXTURE_SOURCE) {
            return if (!gpsSnapshot.isStale && GpsQualityHelper.areCoordinatesValid(gpsSnapshot.latitude, gpsSnapshot.longitude)) {
                EvaluatedGpsFix(gpsSnapshot.latitude, gpsSnapshot.longitude, gpsSnapshot.accuracyM, DEMO_FIXTURE_SOURCE, isStale = false)
            } else {
                EvaluatedGpsFix(null, null, gpsSnapshot.accuracyM, "UNLOCATED", isStale = gpsSnapshot.isStale)
            }
        }
        return GpsQualityHelper.resolveDetectionGps(gpsSnapshot, lat, lon, accuracy, gpsTimestampMs, timestampMs)
    }

    fun sortedSessions(sessions: Collection<ScanSessionEntity>): List<ScanSessionEntity> =
        sessions.sortedByDescending { it.startedAt }

    fun sortedEventsDesc(events: Collection<DetectionEventEntity>): List<DetectionEventEntity> =
        events.sortedWith(compareByDescending<DetectionEventEntity> { it.capturedAt }.thenByDescending { it.eventId })

    fun sortedActionsDesc(actions: Collection<ReviewActionEntity>): List<ReviewActionEntity> =
        actions.sortedWith(compareByDescending<ReviewActionEntity> { it.actionAt }.thenByDescending { it.actionId })

    fun buildFleetSnapshot(
        sessions: Collection<ScanSessionEntity>,
        events: Collection<DetectionEventEntity>,
        actions: Collection<ReviewActionEntity>
    ): ExportDataSnapshot = ExportDataSnapshot(
        sessions = sortedSessions(sessions),
        events = events.sortedWith(compareBy<DetectionEventEntity> { it.capturedAt }.thenBy { it.eventId }),
        reviewActions = sortedActionsDesc(actions)
    )

    fun buildSessionSnapshot(
        session: ScanSessionEntity?,
        events: Collection<DetectionEventEntity>,
        actions: Collection<ReviewActionEntity>
    ): ExportDataSnapshot? {
        if (session == null) return null
        val sessionEvents = events.filter { it.sessionId == session.sessionId }
            .sortedWith(compareBy<DetectionEventEntity> { it.capturedAt }.thenBy { it.eventId })
        val eventIds = sessionEvents.mapTo(HashSet()) { it.eventId }
        val sessionActions = sortedActionsDesc(actions.filter { it.eventId in eventIds })
        return ExportDataSnapshot(sessions = listOf(session), events = sessionEvents, reviewActions = sessionActions)
    }

    fun toDetectionEntity(
        eventId: Long,
        sessionId: String,
        det: RoadDetection,
        timestampMs: Long,
        gps: EvaluatedGpsFix,
        evidencePath: String?,
        originalEvidencePath: String?
    ): DetectionEventEntity = DetectionEventEntity(
        eventId = eventId, sessionId = sessionId, capturedAt = timestampMs,
        classId = det.classIndex, className = det.className, confidence = det.confidence,
        left = det.left, top = det.top, right = det.right, bottom = det.bottom,
        latitude = gps.latitude, longitude = gps.longitude,
        gpsAccuracyM = gps.accuracyM, locationSource = gps.locationSource,
        evidencePath = evidencePath, originalEvidencePath = originalEvidencePath,
        imageWidth = if (det.imageWidth > 1) det.imageWidth else 0,
        imageHeight = if (det.imageHeight > 1) det.imageHeight else 0
    )

    fun removeSessionData(
        sessionId: String,
        sessionsMap: MutableMap<String, ScanSessionEntity>,
        eventsMap: MutableMap<Long, DetectionEventEntity>,
        reviewActionsMap: MutableMap<Long, ReviewActionEntity>
    ): List<String> {
        val sessionEvents = eventsMap.values.filter { it.sessionId == sessionId }
        val paths = sessionEvents.flatMap { listOfNotNull(it.evidencePath, it.originalEvidencePath) }
        val eventIds = sessionEvents.mapTo(HashSet()) { it.eventId }
        sessionsMap.remove(sessionId)
        eventIds.forEach { eventsMap.remove(it) }
        val actionIds = reviewActionsMap.values.filter { it.eventId in eventIds }.map { it.actionId }
        actionIds.forEach { reviewActionsMap.remove(it) }
        return paths
    }

    fun applyReviewUpdate(
        existing: DetectionEventEntity,
        plan: ReviewUpdatePlan,
        reviewedAt: Long,
        eventsMap: MutableMap<Long, DetectionEventEntity>,
        reviewActionsMap: MutableMap<Long, ReviewActionEntity>,
        nextActionId: () -> Long
    ) {
        eventsMap[existing.eventId] = existing.copy(
            reviewStatus = plan.status, finalClassId = plan.finalClassId, reviewerClass = plan.reviewerClass,
            notes = plan.notes, severity = plan.severity, reviewedAt = reviewedAt
        )
        plan.actions.forEach { action ->
            val actionId = nextActionId()
            reviewActionsMap[actionId] = action.copy(actionId = actionId)
        }
    }

    fun applySeverityUpdate(
        existing: DetectionEventEntity,
        normalized: String?,
        reviewerLabel: String?,
        note: String?,
        reviewedAt: Long,
        eventsMap: MutableMap<Long, DetectionEventEntity>,
        reviewActionsMap: MutableMap<Long, ReviewActionEntity>,
        nextActionId: () -> Long
    ) {
        eventsMap[existing.eventId] = existing.copy(severity = normalized, reviewedAt = reviewedAt)
        val actionId = nextActionId()
        reviewActionsMap[actionId] =
            ReviewAuditHelper.createSeverityAction(existing, normalized, reviewerLabel, note, reviewedAt)
                .copy(actionId = actionId)
    }
}

/**
 * Thrown when an operation or Flow collection targets a retired [DemoInMemoryRepository].
 */
class DemoRepositoryRetiredException(
    message: String = "Demo repository has been retired and can no longer accept operations."
) : IllegalStateException(message)

internal class DemoRepositoryLifecycle {
    private val lock = Any()
    @Volatile
    private var retired: Boolean = false

    fun retire() {
        synchronized(lock) { retired = true }
    }

    fun isRetired(): Boolean = retired

    fun ensureActive() {
        if (retired) throw DemoRepositoryRetiredException()
    }

    fun <T> runIfActive(block: () -> T): T = synchronized(lock) {
        if (retired) throw DemoRepositoryRetiredException()
        block()
    }
}
