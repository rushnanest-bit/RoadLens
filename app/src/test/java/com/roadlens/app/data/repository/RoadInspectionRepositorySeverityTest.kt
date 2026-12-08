package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for severity null-defaulting, independent severity persistence,
 * and ReviewActionEntity severity audit history in RoadInspectionRepository.
 * Strictly under 200 lines per project engineering rules.
 */
class RoadInspectionRepositorySeverityTest {

    private class FakeSessionDao : ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flowOf(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override fun getTotalSessionsCount(): Flow<Int> = flowOf(0)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = Unit
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = Unit
        override suspend fun updateSessionStatus(sessionId: String, status: String) = Unit
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = Unit
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class FakeEventDao : DetectionEventDao {
        val events = mutableListOf<DetectionEventEntity>()
        override suspend fun insertEvent(event: DetectionEventEntity): Long {
            val id = events.size.toLong() + 1L
            events.add(event.copy(eventId = id))
            return id
        }
        override suspend fun insertEvents(events: List<DetectionEventEntity>) {
            events.forEach { insertEvent(it) }
        }
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> =
            flowOf(events.filter { it.sessionId == sessionId })
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
            events.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flowOf(events.toList())
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            flowOf(events.filter { it.reviewStatus == status })
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            flowOf(events.firstOrNull { it.eventId == eventId })
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            events.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(events.size)
        override fun getPotholesCount(): Flow<Int> = flowOf(events.count { it.classId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(events.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long
        ) {
            val idx = events.indexOfFirst { it.eventId == eventId }
            if (idx >= 0) {
                events[idx] = events[idx].copy(
                    reviewStatus = status, finalClassId = finalClassId, reviewerClass = reviewerClass,
                    notes = notes, reviewedAt = reviewedAt
                )
            }
        }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) {
            val idx = events.indexOfFirst { it.eventId == eventId }
            if (idx >= 0) events[idx] = events[idx].copy(severity = severity, reviewedAt = reviewedAt)
        }
        override suspend fun deleteEventById(eventId: Long) { events.removeAll { it.eventId == eventId } }
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events.toList()
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = events.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class FakeReviewActionDao : ReviewActionDao {
        val actions = MutableStateFlow<List<ReviewActionEntity>>(emptyList())
        override suspend fun insertAction(action: ReviewActionEntity): Long {
            val id = actions.value.size.toLong() + 1L
            actions.value = listOf(action.copy(actionId = id)) + actions.value
            return id
        }
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> =
            flowOf(actions.value.filter { it.eventId == eventId })
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> =
            actions.value.filter { it.eventId == eventId }
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = actions
    }

    @Test
    fun recordDetections_defaultsSeverityToNullEvenForHighConfidence() = runBlocking {
        val eventDao = FakeEventDao()
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(),
            injectedEventDao = eventDao,
            injectedReviewActionDao = FakeReviewActionDao()
        )
        val highConf = RoadDetection(3, "Pothole (D40)", 0.99f, 0f, 0f, 50f, 50f, 640, 480)
        val lowConf = RoadDetection(0, "Longitudinal Crack (D00)", 0.26f, 10f, 10f, 30f, 30f, 640, 480)

        repo.recordDetections("sess-1", listOf(highConf, lowConf), 1000L)

        assertEquals(2, eventDao.events.size)
        assertNull(eventDao.events[0].severity)
        assertNull(eventDao.events[1].severity)
    }

    @Test
    fun updateSeverity_persistsSeverityChangesIndependentlyAndLogsAuditHistory() = runBlocking {
        val eventDao = FakeEventDao()
        val actionDao = FakeReviewActionDao()
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(),
            injectedEventDao = eventDao,
            injectedReviewActionDao = actionDao
        )
        repo.recordDetections("sess-1", listOf(RoadDetection(3, "Pothole (D40)", 0.88f, 0f, 0f, 40f, 40f, 640, 480)), 1000L)
        val eventId = eventDao.events.single().eventId

        repo.updateSeverity(eventId, "HIGH", reviewerLabel = "Engineer-1", note = "Deep wheel-track pothole", reviewedAt = 2000L)
        val afterFirst = eventDao.getEventById(eventId)!!
        assertEquals("HIGH", afterFirst.severity)
        assertEquals("PENDING", afterFirst.reviewStatus)
        assertEquals(2000L, afterFirst.reviewedAt)
        assertEquals(3, afterFirst.classId)

        repo.updateSeverity(eventId, "critical", reviewerLabel = "Engineer-2", note = "Escalated", reviewedAt = 3000L)
        val afterSecond = eventDao.getEventById(eventId)!!
        assertEquals("CRITICAL", afterSecond.severity)

        val actions = repo.getReviewActionsForEvent(eventId).first()
        assertEquals(2, actions.size)
        assertEquals("SEVERITY_UPDATED", actions[0].action)
        assertEquals("HIGH", actions[0].previousSeverity)
        assertEquals("CRITICAL", actions[0].newSeverity)
        assertEquals("SEVERITY_UPDATED", actions[1].action)
        assertNull(actions[1].previousSeverity)
        assertEquals("HIGH", actions[1].newSeverity)
    }

    @Test(expected = IllegalArgumentException::class)
    fun updateSeverity_rejectsUnsupportedSeverityValue() {
        runBlocking {
            val repo = RoadInspectionRepository(
                injectedSessionDao = FakeSessionDao(),
                injectedEventDao = FakeEventDao(),
                injectedReviewActionDao = FakeReviewActionDao()
            )
            repo.updateSeverity(1L, "SEVERE")
        }
    }
}
