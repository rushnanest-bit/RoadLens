package com.roadlens.app.data.repository

import com.roadlens.app.BuildConfig
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Isolated in-memory [RoadInspectionDataSource] for Demo Mode; never accesses Room or production storage. */
class DemoInMemoryRepository(
    private val demoEvidenceStorage: DemoEvidenceStorage? = null,
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val modelVersion: String = BuildConfig.MODEL_VERSION
) : RoadInspectionDataSource {

    private val lifecycle = DemoRepositoryLifecycle()
    private val stateMutex = Mutex()
    private val sessionsMap = LinkedHashMap<String, ScanSessionEntity>()
    private val eventsMap = LinkedHashMap<Long, DetectionEventEntity>()
    private val clustersMap = LinkedHashMap<Long, HazardClusterEntity>()
    private val reviewActionsMap = LinkedHashMap<Long, ReviewActionEntity>()
    private var nextEventId = 1L
    private var nextActionId = 1L

    private val sessionsFlow = MutableStateFlow<List<ScanSessionEntity>>(emptyList())
    private val eventsFlow = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
    private val clustersFlow = MutableStateFlow<List<HazardClusterEntity>>(emptyList())
    private val reviewActionsFlow = MutableStateFlow<List<ReviewActionEntity>>(emptyList())

    override val totalSessions: Flow<Int> = guardedFlow(sessionsFlow.map { it.size })
    override val totalHazards: Flow<Int> = guardedFlow(eventsFlow.map { list -> list.count { it.reviewStatus != ReviewStatus.DISMISSED.name } })
    override val totalPotholes: Flow<Int> = guardedFlow(eventsFlow.map { list -> list.count { it.effectiveClassId == 3 && it.reviewStatus != ReviewStatus.DISMISSED.name } })
    override val pendingReviews: Flow<Int> = guardedFlow(eventsFlow.map { list -> list.count { it.reviewStatus == ReviewStatus.PENDING.name } })

    internal fun markRetired() = lifecycle.retire()
    internal fun isRetired(): Boolean = lifecycle.isRetired()

    override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String =
        withActiveStateLock {
            val sessionId = UUID.randomUUID().toString()
            sessionsMap[sessionId] = ScanSessionEntity(sessionId, vehicleLabel, routeLabel, System.currentTimeMillis(), modelVersion = modelVersion, appVersion = appVersion, sourceMode = sourceMode, startLocation = startLocation, operatorLabel = operatorLabel)
            publishStateLocked(); sessionId
        }

    override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int =
        withActiveStateLock {
            val existing = sessionsMap[sessionId] ?: return@withActiveStateLock 0
            if (existing.status == "COMPLETED" || !DemoInMemoryHelpers.isMonotonicTelemetry(existing, distanceM, validGpsFixCount, totalAnalyzedFrames)) return@withActiveStateLock 0
            sessionsMap[sessionId] = existing.copy(distanceM = distanceM, validGpsFixCount = validGpsFixCount, totalAnalyzedFrames = totalAnalyzedFrames)
            publishStateLocked(); 1
        }

    override suspend fun updateSessionStatus(sessionId: String, status: String): Int = withActiveStateLock {
        val existing = sessionsMap[sessionId] ?: return@withActiveStateLock 0
        if (existing.status == "COMPLETED") return@withActiveStateLock 0
        sessionsMap[sessionId] = existing.copy(status = status); publishStateLocked(); 1
    }

    override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) {
        withActiveStateLock {
            val existing = sessionsMap[sessionId]
            if (existing == null || existing.status == "COMPLETED" || !DemoInMemoryHelpers.isMonotonicTelemetry(existing, distanceM, validGpsFixCount, totalAnalyzedFrames)) {
                throw IllegalStateException("Final telemetry write failed or rejected for $sessionId")
            }
            sessionsMap[sessionId] = existing.copy(
                distanceM = distanceM, validGpsFixCount = validGpsFixCount, totalAnalyzedFrames = totalAnalyzedFrames,
                status = "COMPLETED", endedAt = System.currentTimeMillis(), stopLocation = stopLocation ?: existing.stopLocation
            )
            publishStateLocked()
        }
    }

    override suspend fun deleteSession(sessionId: String) {
        val filePaths = withActiveStateLock {
            val staged = DemoInMemoryClustering.stageSessionDeletion(sessionId, sessionsMap, eventsMap, reviewActionsMap)
            sessionsMap.remove(sessionId)
            staged.removedActionIds.forEach { reviewActionsMap.remove(it) }
            if (staged.clustered != null) DemoInMemoryClustering.applyClusterState(eventsMap, clustersMap, staged.clustered)
            else staged.removedEventIds.forEach { eventsMap.remove(it) }
            if (staged.removedSession || staged.removedEventIds.isNotEmpty()) publishStateLocked()
            staged.removedEvidencePaths
        }
        runCatching { demoEvidenceStorage?.deleteSessionEvidence(sessionId, filePaths) }
    }

    override fun getAllSessions(): Flow<List<ScanSessionEntity>> = guardedFlow(sessionsFlow)
    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = withActiveStateLock { sessionsMap[sessionId] }

    override suspend fun recordDetections(
        sessionId: String, detections: List<RoadDetection>, timestampMs: Long,
        lat: Double?, lon: Double?, accuracy: Float?,
        evidencePath: String?, originalEvidencePath: String?,
        gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?
    ) {
        currentCoroutineContext().ensureActive(); lifecycle.ensureActive()
        if (detections.isEmpty()) return
        val evaluatedGps = DemoInMemoryHelpers.resolveLocation(gpsSnapshot, lat, lon, accuracy, gpsTimestampMs, timestampMs)
        withActiveStateLock {
            require(detections.size.toLong() <= Long.MAX_VALUE - nextEventId) { "Event ID overflow" }
            val staged = DemoInMemoryClustering.stageDetections(
                eventsMap.values, nextEventId, sessionId, detections, timestampMs, evaluatedGps, evidencePath, originalEvidencePath
            )
            nextEventId = staged.nextEventId
            DemoInMemoryClustering.applyClusterState(eventsMap, clustersMap, staged.clustered)
            publishStateLocked()
        }
    }

    internal suspend fun seedFixtures(
        sessions: List<DemoFixtureSessionSpec> = emptyList(),
        detections: List<DemoFixtureDetectionSpec> = emptyList()
    ): DemoFixtureSeedResult = withActiveStateLock {
        if (sessions.isEmpty() && detections.isEmpty()) return@withActiveStateLock DemoFixtureSeedResult(emptyList(), emptyList(), clustersMap.size)
        val staged = DemoInMemoryFixtureSeeding.stage(sessions, detections, sessionsMap, eventsMap, nextEventId, nextActionId, appVersion, modelVersion)
        nextEventId = staged.nextEventId; nextActionId = staged.nextActionId
        DemoInMemoryFixtureSeeding.commit(staged, sessionsMap, eventsMap, clustersMap, reviewActionsMap).also { publishStateLocked() }
    }

    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = guardedFlow(eventsFlow)
    override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = guardedFlow(eventsFlow.map { l -> l.filter { it.reviewStatus == status.name } })
    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = guardedFlow(eventsFlow.map { l -> l.firstOrNull { it.eventId == eventId } })
    internal fun getAllClusters(): Flow<List<HazardClusterEntity>> = guardedFlow(clustersFlow)

    override suspend fun updateReview(
        eventId: Long, status: String, reviewerClass: String?, notes: String?,
        finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean
    ) {
        currentCoroutineContext().ensureActive(); lifecycle.ensureActive()
        val normalizedStatus = ReviewStatus.requireValid(status)
        val normalizedSeverity = DefectSeverity.normalizeOrNull(severity)
        if (clearSeverity && normalizedSeverity != null) throw IllegalArgumentException("Cannot provide severity while clearSeverity is true")
        ReviewAuditHelper.validateClassificationInputs(finalClassId, reviewerClass)
        withActiveStateLock {
            val existing = eventsMap[eventId] ?: return@withActiveStateLock
            val plan = ReviewAuditHelper.planUpdate(existing, normalizedStatus, reviewerClass, notes, finalClassId, reviewerLabel, reviewedAt, normalizedSeverity, clearSeverity)
            if (!plan.hasEventChanges) return@withActiveStateLock
            val staged = DemoInMemoryClustering.stageReviewUpdate(existing, plan, reviewedAt, eventsMap.values, nextActionId)
            nextActionId = staged.nextActionId
            staged.newActions.forEach { reviewActionsMap[it.actionId] = it }
            if (staged.clustered != null) DemoInMemoryClustering.applyClusterState(eventsMap, clustersMap, staged.clustered)
            else eventsMap[existing.eventId] = staged.updatedEvent
            publishStateLocked()
        }
    }

    override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) {
        currentCoroutineContext().ensureActive(); lifecycle.ensureActive()
        val normalized = DefectSeverity.normalizeOrNull(severity)
        withActiveStateLock {
            val existing = eventsMap[eventId] ?: return@withActiveStateLock
            if (normalized == existing.severity) return@withActiveStateLock
            val staged = DemoInMemoryClustering.stageSeverityUpdate(existing, normalized, reviewerLabel, note, reviewedAt, eventsMap.values, nextActionId)
            nextActionId = staged.nextActionId
            reviewActionsMap[staged.action.actionId] = staged.action
            DemoInMemoryClustering.applyClusterState(eventsMap, clustersMap, staged.clustered)
            publishStateLocked()
        }
    }

    override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = guardedFlow(reviewActionsFlow.map { l -> l.filter { it.eventId == eventId } })
    override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = guardedFlow(reviewActionsFlow)
    override suspend fun getFleetExportSnapshot(): ExportDataSnapshot = withActiveStateLock { DemoInMemoryHelpers.buildFleetSnapshot(sessionsMap.values, eventsMap.values, reviewActionsMap.values) }
    override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = withActiveStateLock { DemoInMemoryHelpers.buildSessionSnapshot(sessionsMap[sessionId], eventsMap.values, reviewActionsMap.values) }

    private suspend inline fun <T> withActiveStateLock(crossinline block: () -> T): T {
        currentCoroutineContext().ensureActive()
        lifecycle.ensureActive()
        return stateMutex.withLock { currentCoroutineContext().ensureActive(); lifecycle.runIfActive { block() } }
    }

    private fun <T> guardedFlow(upstream: Flow<T>): Flow<T> = flow { currentCoroutineContext().ensureActive(); lifecycle.ensureActive(); emitAll(upstream) }

    private fun publishStateLocked() {
        sessionsFlow.value = DemoInMemoryHelpers.sortedSessions(sessionsMap.values)
        eventsFlow.value = DemoInMemoryHelpers.sortedEventsDesc(eventsMap.values)
        clustersFlow.value = DemoInMemoryClustering.sortedClusters(clustersMap.values)
        reviewActionsFlow.value = DemoInMemoryHelpers.sortedActionsDesc(reviewActionsMap.values)
    }

    companion object { const val DEMO_FIXTURE_SOURCE = DemoInMemoryHelpers.DEMO_FIXTURE_SOURCE }
}
