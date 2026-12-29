package com.roadlens.app.data.repository

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.domain.util.GpsQualityHelper

internal data class DemoFixtureSessionSpec(
    val sessionId: String, val vehicleLabel: String, val routeLabel: String,
    val startedAt: Long, val endedAt: Long? = null, val status: String = "COMPLETED",
    val distanceM: Float = 0f, val validGpsFixCount: Int = 0, val totalAnalyzedFrames: Int = 0,
    val sourceMode: String = "VIDEO", val startLocation: String? = null, val stopLocation: String? = null,
    val operatorLabel: String? = null, val modelVersion: String? = null, val appVersion: String? = null
)

internal data class DemoFixtureDetectionSpec(
    val eventId: Long? = null, val sessionId: String, val capturedAt: Long,
    val classId: Int, val className: String? = null, val confidence: Float,
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val imageWidth: Int = 640, val imageHeight: Int = 480,
    val latitude: Double? = null, val longitude: Double? = null, val gpsAccuracyM: Float? = null,
    val locationSource: String = DemoInMemoryRepository.DEMO_FIXTURE_SOURCE,
    val evidencePath: String? = null, val originalEvidencePath: String? = null,
    val reviewStatus: String = "PENDING", val finalClassId: Int? = null, val reviewerClass: String? = null,
    val severity: String? = null, val notes: String? = null, val reviewerLabel: String? = null, val reviewedAt: Long? = null
)

internal data class DemoFixtureSeedResult(val sessionIds: List<String>, val eventIds: List<Long>, val clusterCount: Int)

internal data class StagedFixtureBatch(
    val newSessions: LinkedHashMap<String, ScanSessionEntity>,
    val insertedEventIds: List<Long>,
    val newActions: List<ReviewActionEntity>,
    val nextEventId: Long,
    val nextActionId: Long,
    val clustered: RecomputedClusterState
)

/** Pure transactional fixture validation and staging helper for [DemoInMemoryRepository]. */
internal object DemoInMemoryFixtureSeeding {

    fun stage(
        sessions: List<DemoFixtureSessionSpec>,
        detections: List<DemoFixtureDetectionSpec>,
        existingSessions: Map<String, ScanSessionEntity>,
        existingEvents: Map<Long, DetectionEventEntity>,
        startingEventId: Long,
        startingActionId: Long,
        defaultAppVersion: String,
        defaultModelVersion: String
    ): StagedFixtureBatch {
        val stagedSessions = LinkedHashMap<String, ScanSessionEntity>(sessions.size)
        for (spec in sessions) {
            val entity = buildSession(spec, existingSessions, stagedSessions, defaultAppVersion, defaultModelVersion)
            stagedSessions[entity.sessionId] = entity
        }
        val allocatedEventIds = allocateEventIds(detections, existingEvents, startingEventId)
        val stagedEvents = ArrayList<DetectionEventEntity>(existingEvents.size + detections.size).apply { addAll(existingEvents.values) }
        val stagedActions = mutableListOf<ReviewActionEntity>()
        var tentativeActionId = startingActionId
        detections.forEachIndexed { idx, spec ->
            val (event, actions, nextActId) = buildDetectionAndActions(spec, allocatedEventIds[idx], existingSessions, stagedSessions, tentativeActionId)
            tentativeActionId = nextActId
            stagedEvents.add(event)
            stagedActions.addAll(actions)
        }
        val maxAssignedId = allocatedEventIds.maxOrNull() ?: 0L
        val nextEventId = if (allocatedEventIds.isEmpty()) startingEventId else maxOf(startingEventId, maxAssignedId + 1L)
        require(nextEventId > 0L) { "Event ID overflow" }
        val clustered = DemoInMemoryClustering.recompute(stagedEvents)
        return StagedFixtureBatch(stagedSessions, allocatedEventIds, stagedActions, nextEventId, tentativeActionId, clustered)
    }

    fun commit(
        staged: StagedFixtureBatch,
        sessionsMap: MutableMap<String, ScanSessionEntity>,
        eventsMap: MutableMap<Long, DetectionEventEntity>,
        clustersMap: MutableMap<Long, HazardClusterEntity>,
        reviewActionsMap: MutableMap<Long, ReviewActionEntity>
    ): DemoFixtureSeedResult {
        sessionsMap.putAll(staged.newSessions)
        staged.newActions.forEach { reviewActionsMap[it.actionId] = it }
        DemoInMemoryClustering.applyClusterState(eventsMap, clustersMap, staged.clustered)
        return DemoFixtureSeedResult(staged.newSessions.keys.toList(), staged.insertedEventIds, clustersMap.size)
    }

    private fun buildSession(
        spec: DemoFixtureSessionSpec, existingSessions: Map<String, ScanSessionEntity>,
        stagedSessions: Map<String, ScanSessionEntity>, defaultAppVersion: String, defaultModelVersion: String
    ): ScanSessionEntity {
        require(spec.sessionId.isNotBlank()) { "Fixture sessionId must not be blank" }
        require(!existingSessions.containsKey(spec.sessionId) && !stagedSessions.containsKey(spec.sessionId)) { "Duplicate fixture sessionId: ${spec.sessionId}" }
        require(spec.vehicleLabel.isNotBlank() && spec.routeLabel.isNotBlank() && spec.sourceMode.isNotBlank()) { "Fixture session labels must not be blank" }
        require(spec.startedAt > 0L) { "Fixture startedAt must be positive: ${spec.startedAt}" }
        val normalizedStatus = spec.status.trim().uppercase()
        require(normalizedStatus in VALID_SESSION_STATUSES) { "Unsupported fixture session status: ${spec.status}" }
        if (normalizedStatus == "COMPLETED") require(spec.endedAt != null && spec.endedAt >= spec.startedAt) { "Completed fixture session requires endedAt >= startedAt" }
        else require(spec.endedAt == null) { "Non-completed fixture session must not specify endedAt" }
        require(spec.distanceM.isFinite() && spec.distanceM >= 0f) { "Invalid fixture distanceM: ${spec.distanceM}" }
        require(spec.validGpsFixCount >= 0 && spec.totalAnalyzedFrames >= 0) { "Negative fixture telemetry counts" }
        return ScanSessionEntity(
            sessionId = spec.sessionId, vehicleLabel = spec.vehicleLabel, routeLabel = spec.routeLabel,
            startedAt = spec.startedAt, endedAt = spec.endedAt, status = normalizedStatus, distanceM = spec.distanceM,
            modelVersion = spec.modelVersion?.takeIf { it.isNotBlank() } ?: defaultModelVersion,
            appVersion = spec.appVersion?.takeIf { it.isNotBlank() } ?: defaultAppVersion,
            sourceMode = spec.sourceMode, startLocation = spec.startLocation, stopLocation = spec.stopLocation,
            operatorLabel = spec.operatorLabel, validGpsFixCount = spec.validGpsFixCount, totalAnalyzedFrames = spec.totalAnalyzedFrames
        )
    }

    private fun allocateEventIds(detections: List<DemoFixtureDetectionSpec>, existingEvents: Map<Long, DetectionEventEntity>, startingEventId: Long): List<Long> {
        val reserved = HashSet<Long>()
        for (spec in detections) {
            val explicit = spec.eventId ?: continue
            require(explicit > 0L) { "Fixture eventId must be positive: $explicit" }
            require(explicit < Long.MAX_VALUE) { "Fixture eventId overflow: $explicit" }
            require(!existingEvents.containsKey(explicit) && reserved.add(explicit)) { "Duplicate fixture eventId: $explicit" }
        }
        var nextAuto = startingEventId
        return detections.map { spec ->
            spec.eventId ?: run {
                while (reserved.contains(nextAuto) || existingEvents.containsKey(nextAuto)) {
                    require(nextAuto < Long.MAX_VALUE) { "Event ID overflow during fixture allocation" }
                    nextAuto++
                }
                require(nextAuto < Long.MAX_VALUE) { "Event ID overflow during fixture allocation" }
                nextAuto.also { reserved.add(it); nextAuto++ }
            }
        }
    }

    private fun buildDetectionAndActions(
        spec: DemoFixtureDetectionSpec, assignedId: Long, existingSessions: Map<String, ScanSessionEntity>,
        stagedSessions: Map<String, ScanSessionEntity>, startingActionId: Long
    ): Triple<DetectionEventEntity, List<ReviewActionEntity>, Long> {
        require(spec.sessionId.isNotBlank() && (existingSessions.containsKey(spec.sessionId) || stagedSessions.containsKey(spec.sessionId))) {
            "Unknown sessionId for fixture detection: ${spec.sessionId}"
        }
        require(spec.capturedAt > 0L) { "Fixture capturedAt must be positive: ${spec.capturedAt}" }
        val defectClass = RoadDefectClass.requireValidClassId(spec.classId)
        if (spec.className != null) require(RoadDefectClass.requireValidClassName(spec.className) == defectClass) { "Mismatched classId/className" }
        require(spec.confidence.isFinite() && spec.confidence in 0f..1f) { "Invalid fixture confidence: ${spec.confidence}" }
        require(spec.left.isFinite() && spec.top.isFinite() && spec.right.isFinite() && spec.bottom.isFinite() &&
            spec.left >= 0f && spec.top >= 0f && spec.right >= spec.left && spec.bottom >= spec.top &&
            spec.imageWidth > 0 && spec.imageHeight > 0) { "Invalid fixture bounding box or image dimensions" }
        val source = spec.locationSource.trim()
        require(source in VALID_PROVENANCES) { "Unsupported fixture locationSource: ${spec.locationSource}" }
        if (source == "UNLOCATED") require(spec.latitude == null && spec.longitude == null) { "UNLOCATED fixture must not include coordinates" }
        else require(GpsQualityHelper.areCoordinatesValid(spec.latitude, spec.longitude)) { "Invalid coordinates for $source" }
        if (spec.gpsAccuracyM != null) require(spec.gpsAccuracyM.isFinite() && spec.gpsAccuracyM >= 0f) { "Invalid gpsAccuracyM: ${spec.gpsAccuracyM}" }
        val normalizedStatus = ReviewStatus.requireValid(spec.reviewStatus)
        val normalizedSeverity = DefectSeverity.normalizeOrNull(spec.severity)
        ReviewAuditHelper.validateClassificationInputs(spec.finalClassId, spec.reviewerClass)
        if (spec.reviewedAt != null) require(spec.reviewedAt >= spec.capturedAt) { "Fixture reviewedAt must be >= capturedAt" }

        val base = DetectionEventEntity(
            eventId = assignedId, sessionId = spec.sessionId, capturedAt = spec.capturedAt,
            classId = defectClass.classId, className = defectClass.label, confidence = spec.confidence,
            left = spec.left, top = spec.top, right = spec.right, bottom = spec.bottom,
            latitude = spec.latitude, longitude = spec.longitude, gpsAccuracyM = spec.gpsAccuracyM,
            locationSource = source, evidencePath = spec.evidencePath, originalEvidencePath = spec.originalEvidencePath,
            imageWidth = spec.imageWidth, imageHeight = spec.imageHeight
        )
        val plan = ReviewAuditHelper.planUpdate(
            base, normalizedStatus, spec.reviewerClass, spec.notes, spec.finalClassId, spec.reviewerLabel,
            spec.reviewedAt ?: spec.capturedAt, normalizedSeverity
        )
        if (!plan.hasEventChanges) {
            require(spec.reviewedAt == null) { "Unreviewed PENDING fixture must not specify reviewedAt" }
            return Triple(base, emptyList(), startingActionId)
        }
        val reviewedAt = requireNotNull(spec.reviewedAt) { "Pre-reviewed fixture requires explicit reviewedAt" }
        var nextActionId = startingActionId
        val actions = plan.actions.map { action ->
            require(nextActionId < Long.MAX_VALUE) { "Action ID overflow during fixture staging" }
            action.copy(actionId = nextActionId++)
        }
        val finalEvent = base.copy(
            reviewStatus = plan.status, finalClassId = plan.finalClassId, reviewerClass = plan.reviewerClass,
            notes = plan.notes, severity = plan.severity, reviewedAt = reviewedAt
        )
        return Triple(finalEvent, actions, nextActionId)
    }

    private val VALID_SESSION_STATUSES = setOf("ACTIVE", "PAUSED", "COMPLETED")
    private val VALID_PROVENANCES = setOf(DemoInMemoryRepository.DEMO_FIXTURE_SOURCE, "GPS", "UNLOCATED")
}
