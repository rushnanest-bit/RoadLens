package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

/**
 * Shared mutable fake DAOs for [ReportViewModelSessionDetailTelemetryTest].
 * Strictly under 200 lines per project engineering rules.
 */
internal class MutableFakeSessionDao(
    initial: List<ScanSessionEntity>? = emptyList()
) : ScanSessionDao {
    private val stateFlow = MutableStateFlow(initial ?: emptyList())
    private val delayedFlow = if (initial == null) MutableSharedFlow<List<ScanSessionEntity>>(replay = 1) else null

    suspend fun emitSessions(sessions: List<ScanSessionEntity>) {
        stateFlow.value = sessions
        delayedFlow?.emit(sessions)
    }

    override suspend fun insertSession(session: ScanSessionEntity) = Unit
    override suspend fun updateSession(session: ScanSessionEntity) = Unit
    override fun getAllSessions(): Flow<List<ScanSessionEntity>> = delayedFlow ?: stateFlow
    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = stateFlow.value.firstOrNull { it.sessionId == sessionId }
    override fun getTotalSessionsCount(): Flow<Int> = flowOf(stateFlow.value.size)
    override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
    override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
    override suspend fun updateSessionStatus(sessionId: String, status: String) = 1

    override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int {
        stateFlow.value = stateFlow.value.map {
            if (it.sessionId == sessionId) it.copy(distanceM = distanceM, validGpsFixCount = validGpsFixCount, totalAnalyzedFrames = totalAnalyzedFrames) else it
        }
        delayedFlow?.emit(stateFlow.value)
        return 1
    }

    override suspend fun deleteSessionById(sessionId: String) {
        stateFlow.value = stateFlow.value.filterNot { it.sessionId == sessionId }
        delayedFlow?.emit(stateFlow.value)
    }
}

internal class MutableFakeEventDao(initial: List<DetectionEventEntity>) : DetectionEventDao {
    val flow = MutableStateFlow(initial)
    override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
    override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
    override suspend fun updateEvent(event: DetectionEventEntity) = Unit
    override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(flow.value.filter { it.sessionId == sessionId })
    override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = flow.value.filter { it.sessionId == sessionId }
    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flow
    override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = flowOf(flow.value.filter { it.reviewStatus == status })
    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flowOf(flow.value.firstOrNull { it.eventId == eventId })
    override suspend fun getEventById(eventId: Long): DetectionEventEntity? = flow.value.firstOrNull { it.eventId == eventId }
    override fun getTotalHazardsCount(): Flow<Int> = flowOf(flow.value.count { it.reviewStatus != "DISMISSED" })
    override fun getPotholesCount(): Flow<Int> = flowOf(flow.value.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" })
    override fun getPendingReviewCount(): Flow<Int> = flowOf(flow.value.count { it.reviewStatus == "PENDING" })
    override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
    override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) {
        flow.value = flow.value.map {
            if (it.eventId == eventId) it.copy(reviewStatus = status, finalClassId = finalClassId, reviewerClass = reviewerClass, notes = notes, reviewedAt = reviewedAt) else it
        }
    }
    override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
    override suspend fun deleteEventById(eventId: Long) = Unit
    override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = flow.value
    override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
    override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
    override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
}
