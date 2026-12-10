package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

internal class FakeReviewSessionDao(
    initialSessions: List<ScanSessionEntity> = emptyList()
) : ScanSessionDao {
    private val sessionsFlow = MutableStateFlow(initialSessions)
    var sessionLookupGate: CompletableDeferred<Unit>? = null
    val perSessionGates: MutableMap<String, CompletableDeferred<Unit>> = mutableMapOf()
    var failOnLookupForSessionId: String? = null

    override suspend fun insertSession(session: ScanSessionEntity) {
        sessionsFlow.value = listOf(session) + sessionsFlow.value
    }
    override suspend fun updateSession(session: ScanSessionEntity) = Unit
    override fun getAllSessions(): Flow<List<ScanSessionEntity>> = sessionsFlow
    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? {
        perSessionGates[sessionId]?.await()
        sessionLookupGate?.await()
        if (failOnLookupForSessionId == sessionId) error("Session lookup failed")
        return sessionsFlow.value.firstOrNull { it.sessionId == sessionId }
    }
    override fun getTotalSessionsCount(): Flow<Int> = sessionsFlow.map { it.size }
    override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
    override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
    override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
    override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
    override suspend fun deleteSessionById(sessionId: String) {
        sessionsFlow.value = sessionsFlow.value.filterNot { it.sessionId == sessionId }
    }
}

internal class FakeReviewEventDao(
    initialEvents: List<DetectionEventEntity> = emptyList()
) : DetectionEventDao {
    val eventsFlow = MutableStateFlow(initialEvents)
    var updateGate: CompletableDeferred<Unit>? = null
    var failOnUpdate: Boolean = false
    var failOnGetAllEvents: Boolean = false
    var updateCallsCount: Int = 0

    override suspend fun insertEvent(event: DetectionEventEntity): Long {
        val nextId = (eventsFlow.value.maxOfOrNull { it.eventId } ?: 0L) + 1L
        eventsFlow.value = eventsFlow.value + event.copy(eventId = nextId)
        return nextId
    }
    override suspend fun insertEvents(events: List<DetectionEventEntity>) { events.forEach { insertEvent(it) } }
    override suspend fun updateEvent(event: DetectionEventEntity) = Unit
    override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> =
        eventsFlow.map { l -> l.filter { it.sessionId == sessionId } }
    override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
        eventsFlow.value.filter { it.sessionId == sessionId }
    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flow {
        if (failOnGetAllEvents) error("Simulated queue load failure")
        emitAll(eventsFlow)
    }
    override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
        eventsFlow.map { l -> l.filter { it.reviewStatus == status }.sortedWith(compareByDescending<DetectionEventEntity> { it.capturedAt }.thenByDescending { it.eventId }) }
    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
        eventsFlow.map { l -> l.firstOrNull { it.eventId == eventId } }
    override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
        eventsFlow.value.firstOrNull { it.eventId == eventId }
    override fun getTotalHazardsCount(): Flow<Int> = eventsFlow.map { l -> l.count { it.reviewStatus != "DISMISSED" } }
    override fun getPotholesCount(): Flow<Int> = eventsFlow.map { l -> l.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" } }
    override fun getPendingReviewCount(): Flow<Int> = eventsFlow.map { l -> l.count { it.reviewStatus == "PENDING" } }
    override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
    override suspend fun updateReviewDetails(
        eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long
    ) {
        updateCallsCount++
        updateGate?.await()
        if (failOnUpdate) throw IllegalStateException("Simulated repository write failure")
        eventsFlow.value = eventsFlow.value.map {
            if (it.eventId == eventId) {
                it.copy(reviewStatus = status, finalClassId = finalClassId, reviewerClass = reviewerClass, notes = notes, reviewedAt = reviewedAt)
            } else it
        }
    }
    override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) {
        if (failOnUpdate) throw IllegalStateException("Simulated severity write failure")
        eventsFlow.value = eventsFlow.value.map {
            if (it.eventId == eventId) it.copy(severity = severity, reviewedAt = reviewedAt) else it
        }
    }
    override suspend fun deleteEventById(eventId: Long) {
        eventsFlow.value = eventsFlow.value.filterNot { it.eventId == eventId }
    }
    override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = eventsFlow.value
    override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = eventsFlow.value.filter { it.clusterId == clusterId }
    override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
    override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
}

internal class FakeReviewActionStoreDao(
    initialActions: List<ReviewActionEntity> = emptyList()
) : ReviewActionDao {
    private val actionsFlow = MutableStateFlow(initialActions)

    override suspend fun insertAction(action: ReviewActionEntity): Long {
        val nextId = (actionsFlow.value.maxOfOrNull { it.actionId } ?: 0L) + 1L
        actionsFlow.value = listOf(action.copy(actionId = nextId)) + actionsFlow.value
        return nextId
    }
    override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> =
        actionsFlow.map { l -> l.filter { it.eventId == eventId } }
    override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> =
        actionsFlow.value.filter { it.eventId == eventId }
    override fun getAllActions(): Flow<List<ReviewActionEntity>> = actionsFlow
}
