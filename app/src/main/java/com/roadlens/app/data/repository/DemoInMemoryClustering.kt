package com.roadlens.app.data.repository

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.EvaluatedGpsFix
import com.roadlens.app.domain.util.HazardTriageEvaluator
import com.roadlens.app.domain.util.SpatialClusterHelper

internal data class RecomputedClusterState(
    val eventsById: LinkedHashMap<Long, DetectionEventEntity>,
    val clustersById: LinkedHashMap<Long, HazardClusterEntity>
)

internal data class StagedDetectionsCommit(
    val nextEventId: Long,
    val clustered: RecomputedClusterState
)

internal data class StagedReviewCommit(
    val updatedEvent: DetectionEventEntity,
    val newActions: List<ReviewActionEntity>,
    val nextActionId: Long,
    val clustered: RecomputedClusterState?
)

internal data class StagedSeverityCommit(
    val action: ReviewActionEntity,
    val nextActionId: Long,
    val clustered: RecomputedClusterState
)

internal data class StagedSessionDeletionCommit(
    val removedEvidencePaths: List<String>,
    val removedSession: Boolean,
    val removedEventIds: Set<Long>,
    val removedActionIds: Set<Long>,
    val clustered: RecomputedClusterState?
)

/** Pure, synchronous transactional clustering and staging helpers for [DemoInMemoryRepository]. */
internal object DemoInMemoryClustering {

    fun recompute(
        events: Iterable<DetectionEventEntity>,
        radiusMeters: Double = SpatialClusterHelper.DEFAULT_CLUSTER_RADIUS_METERS
    ): RecomputedClusterState {
        require(radiusMeters.isFinite() && radiusMeters >= 0.0) { "Invalid cluster radius: $radiusMeters" }
        val normalizedById = LinkedHashMap<Long, DetectionEventEntity>()
        val eligibleInputs = mutableListOf<DetectionEventEntity>()
        for (event in events) {
            val reset = if (event.clusterId != null || event.observationCount != 1) {
                event.copy(clusterId = null, observationCount = 1)
            } else {
                event
            }
            normalizedById[reset.eventId] = reset
            if (SpatialClusterHelper.isClusterEligible(reset, allowDemoFixture = true)) eligibleInputs.add(reset)
        }
        val sortedEligible = SpatialClusterHelper.sortForDeterministicClustering(eligibleInputs)
        var nextClusterId = 1L
        val clustersById = LinkedHashMap<Long, HazardClusterEntity>()
        val membersByCluster = LinkedHashMap<Long, MutableList<DetectionEventEntity>>()
        for (event in sortedEligible) {
            val nearest = SpatialClusterHelper.findNearestCluster(event, clustersById.values, radiusMeters)
            if (nearest == null) {
                val clusterId = nextClusterId++
                val damageClass = HazardTriageEvaluator.canonicalDamageClass(event)
                val memberList = mutableListOf(event)
                membersByCluster[clusterId] = memberList
                clustersById[clusterId] = SpatialClusterHelper.buildClusterEntity(clusterId, damageClass, memberList)
            } else {
                val memberList = membersByCluster.getValue(nearest.clusterId)
                memberList.add(event)
                clustersById[nearest.clusterId] =
                    SpatialClusterHelper.buildClusterEntity(nearest.clusterId, nearest.damageClass, memberList)
            }
        }
        for ((clusterId, cluster) in clustersById) {
            val count = cluster.eventCount
            for (member in membersByCluster.getValue(clusterId)) {
                normalizedById[member.eventId] = member.copy(clusterId = clusterId, observationCount = count)
            }
        }
        return RecomputedClusterState(eventsById = normalizedById, clustersById = clustersById)
    }

    fun sortedClusters(clusters: Collection<HazardClusterEntity>): List<HazardClusterEntity> = clusters.sortedWith(
        compareByDescending<HazardClusterEntity> { it.eventCount }
            .thenByDescending { it.lastSeenAt }
            .thenBy { it.clusterId }
    )

    fun stageDetections(
        existingEvents: Collection<DetectionEventEntity>,
        startingEventId: Long,
        sessionId: String,
        detections: List<RoadDetection>,
        timestampMs: Long,
        evaluatedGps: EvaluatedGpsFix,
        evidencePath: String?,
        originalEvidencePath: String?
    ): StagedDetectionsCommit {
        var nextId = startingEventId
        val stagedEvents = ArrayList<DetectionEventEntity>(existingEvents.size + detections.size).apply {
            addAll(existingEvents)
            for (det in detections) {
                add(DemoInMemoryHelpers.toDetectionEntity(nextId++, sessionId, det, timestampMs, evaluatedGps, evidencePath, originalEvidencePath))
            }
        }
        return StagedDetectionsCommit(nextEventId = nextId, clustered = recompute(stagedEvents))
    }

    fun stageReviewUpdate(
        existing: DetectionEventEntity,
        plan: ReviewUpdatePlan,
        reviewedAt: Long,
        existingEvents: Collection<DetectionEventEntity>,
        startingActionId: Long
    ): StagedReviewCommit {
        val updatedEvent = existing.copy(
            reviewStatus = plan.status, finalClassId = plan.finalClassId, reviewerClass = plan.reviewerClass,
            notes = plan.notes, severity = plan.severity, reviewedAt = reviewedAt
        )
        var nextId = startingActionId
        val newActions = plan.actions.map { action -> action.copy(actionId = nextId++) }
        val clusterRelevantChange = plan.status != existing.reviewStatus ||
            plan.finalClassId != existing.finalClassId ||
            plan.reviewerClass != existing.reviewerClass ||
            plan.severityChanged
        val clustered = if (clusterRelevantChange) {
            recompute(existingEvents.map { if (it.eventId == existing.eventId) updatedEvent else it })
        } else null
        return StagedReviewCommit(updatedEvent, newActions, nextId, clustered)
    }

    fun stageSeverityUpdate(
        existing: DetectionEventEntity,
        normalizedSeverity: String?,
        reviewerLabel: String?,
        note: String?,
        reviewedAt: Long,
        existingEvents: Collection<DetectionEventEntity>,
        startingActionId: Long
    ): StagedSeverityCommit {
        val updatedEvent = existing.copy(severity = normalizedSeverity, reviewedAt = reviewedAt)
        val action = ReviewAuditHelper.createSeverityAction(existing, normalizedSeverity, reviewerLabel, note, reviewedAt)
            .copy(actionId = startingActionId)
        val clustered = recompute(existingEvents.map { if (it.eventId == existing.eventId) updatedEvent else it })
        return StagedSeverityCommit(action = action, nextActionId = startingActionId + 1L, clustered = clustered)
    }

    fun stageSessionDeletion(
        sessionId: String,
        sessionsMap: Map<String, ScanSessionEntity>,
        eventsMap: Map<Long, DetectionEventEntity>,
        reviewActionsMap: Map<Long, ReviewActionEntity>
    ): StagedSessionDeletionCommit {
        val removedSession = sessionsMap.containsKey(sessionId)
        val sessionEvents = eventsMap.values.filter { it.sessionId == sessionId }
        val evidencePaths = sessionEvents.flatMap { listOfNotNull(it.evidencePath, it.originalEvidencePath) }
        val eventIds = sessionEvents.mapTo(HashSet()) { it.eventId }
        val actionIds = reviewActionsMap.values.filter { it.eventId in eventIds }.mapTo(HashSet()) { it.actionId }
        val clustered = if (eventIds.isNotEmpty()) recompute(eventsMap.values.filterNot { it.eventId in eventIds }) else null
        return StagedSessionDeletionCommit(evidencePaths, removedSession, eventIds, actionIds, clustered)
    }

    fun applyClusterState(
        eventsMap: MutableMap<Long, DetectionEventEntity>,
        clustersMap: MutableMap<Long, HazardClusterEntity>,
        recomputed: RecomputedClusterState
    ) {
        eventsMap.clear()
        eventsMap.putAll(recomputed.eventsById)
        clustersMap.clear()
        clustersMap.putAll(recomputed.clustersById)
    }
}
