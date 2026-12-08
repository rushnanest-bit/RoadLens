package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.domain.util.isRelabelled
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for Task 5.1 classification validation, combined audit severity snapshots,
 * explicit severity clearing, relabelling back to original AI prediction, and status queries.
 * Strictly under 200 lines per project engineering rules.
 */
class RoadInspectionRepositoryHardeningTest {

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
        val eventsFlow = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
        override suspend fun insertEvent(event: DetectionEventEntity): Long {
            val id = (eventsFlow.value.maxOfOrNull { it.eventId } ?: 0L) + 1L
            eventsFlow.value = eventsFlow.value + event.copy(eventId = id)
            return id
        }
        override suspend fun insertEvents(events: List<DetectionEventEntity>) { events.forEach { insertEvent(it) } }
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> =
            eventsFlow.map { list -> list.filter { it.sessionId == sessionId } }
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
            eventsFlow.value.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = eventsFlow
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            eventsFlow.map { list -> list.filter { it.reviewStatus == status }.sortedByDescending { it.capturedAt } }
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            eventsFlow.map { list -> list.firstOrNull { it.eventId == eventId } }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            eventsFlow.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = eventsFlow.map { l -> l.count { it.reviewStatus != "DISMISSED" } }
        override fun getPotholesCount(): Flow<Int> = eventsFlow.map { l -> l.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" } }
        override fun getPendingReviewCount(): Flow<Int> = eventsFlow.map { l -> l.count { it.reviewStatus == "PENDING" } }
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long
        ) {
            eventsFlow.value = eventsFlow.value.map {
                if (it.eventId == eventId) it.copy(reviewStatus = status, finalClassId = finalClassId, reviewerClass = reviewerClass, notes = notes, reviewedAt = reviewedAt) else it
            }
        }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) {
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

    private class FakeReviewActionDao : ReviewActionDao {
        val actions = MutableStateFlow<List<ReviewActionEntity>>(emptyList())
        override suspend fun insertAction(action: ReviewActionEntity): Long {
            val id = actions.value.size.toLong() + 1L
            actions.value = listOf(action.copy(actionId = id)) + actions.value
            return id
        }
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> =
            actions.map { list -> list.filter { it.eventId == eventId } }
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> =
            actions.value.filter { it.eventId == eventId }
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = actions
    }

    private lateinit var eventDao: FakeEventDao
    private lateinit var actionDao: FakeReviewActionDao
    private lateinit var repo: RoadInspectionRepository

    @Before
    fun setUp() = runBlocking {
        eventDao = FakeEventDao()
        actionDao = FakeReviewActionDao()
        repo = RoadInspectionRepository(injectedSessionDao = FakeSessionDao(), injectedEventDao = eventDao, injectedReviewActionDao = actionDao)
        repo.recordDetections("sess-1", listOf(RoadDetection(3, "Pothole (D40)", 0.91f, 0f, 0f, 40f, 40f, 640, 480)), 1000L)
    }

    @Test
    fun relabelBackToOriginalAiPrediction_recordsAuditAndPreservesOriginalAiFields() = runBlocking {
        val id = eventDao.eventsFlow.value.single().eventId
        repo.updateReview(id, status = "CONFIRMED", finalClassId = 2, reviewedAt = 2000L)
        val mid = eventDao.getEventById(id)!!
        assertTrue(mid.isRelabelled)
        assertEquals("Alligator Crack (D20)", mid.effectiveClassName)

        repo.updateReview(id, status = "CONFIRMED", finalClassId = 3, reviewedAt = 3000L)
        val reverted = eventDao.getEventById(id)!!
        assertFalse(reverted.isRelabelled)
        assertEquals(3, reverted.effectiveClassId)
        assertEquals("Pothole (D40)", reverted.effectiveClassName)
        assertEquals(3, reverted.classId)
        assertEquals("Pothole (D40)", reverted.className)
        assertEquals(0.91f, reverted.confidence, 0.0001f)

        val relabels = repo.getReviewActionsForEvent(id).first().filter { it.action == "RELABELLED" }
        assertEquals(2, relabels.size)
        assertEquals(2, relabels[0].previousClassId)
        assertEquals(3, relabels[0].newClassId)
    }

    @Test
    fun combinedUpdate_andExplicitSeverityClearing_recordConsistentSeverityAudit() = runBlocking {
        val id = eventDao.eventsFlow.value.single().eventId
        repo.updateReview(id, status = "CONFIRMED", finalClassId = 2, severity = "HIGH", notes = "Check slab", reviewedAt = 2000L)

        val actions = repo.getReviewActionsForEvent(id).first()
        assertEquals(listOf("NOTE_UPDATED", "SEVERITY_UPDATED", "CONFIRMED", "RELABELLED"), actions.map { it.action })
        val sevAction = actions.first { it.action == "SEVERITY_UPDATED" }
        assertNull(sevAction.previousSeverity)
        assertEquals("HIGH", sevAction.newSeverity)
        val noteAction = actions.first { it.action == "NOTE_UPDATED" }
        assertEquals("HIGH", noteAction.previousSeverity)
        assertEquals("HIGH", noteAction.newSeverity)

        // Normal update with severity = null preserves HIGH
        repo.updateReview(id, status = "CONFIRMED", notes = null, severity = null, reviewedAt = 2500L)
        assertEquals("HIGH", eventDao.getEventById(id)?.severity)
        assertEquals(4, repo.getReviewActionsForEvent(id).first().size)

        // Explicit severity clearing generates one SEVERITY_UPDATED(HIGH -> null)
        repo.updateReview(id, status = "CONFIRMED", clearSeverity = true, reviewedAt = 3000L)
        assertNull(eventDao.getEventById(id)?.severity)
        val afterClear = repo.getReviewActionsForEvent(id).first()
        assertEquals(5, afterClear.size)
        assertEquals("SEVERITY_UPDATED", afterClear[0].action)
        assertEquals("HIGH", afterClear[0].previousSeverity)
        assertNull(afterClear[0].newSeverity)

        // Clearing again when already null creates no audit entry
        repo.updateReview(id, status = "CONFIRMED", clearSeverity = true, reviewedAt = 3500L)
        assertEquals(5, repo.getReviewActionsForEvent(id).first().size)
    }

    @Test
    fun invalidClassificationInputs_andConflictingClearSeverity_areRejectedWithoutMutation() = runBlocking {
        val id = eventDao.eventsFlow.value.single().eventId
        listOf(
            suspend { repo.updateReview(id, "CONFIRMED", finalClassId = -1) },
            suspend { repo.updateReview(id, "CONFIRMED", finalClassId = 4) },
            suspend { repo.updateReview(id, "CONFIRMED", reviewerClass = "") },
            suspend { repo.updateReview(id, "CONFIRMED", reviewerClass = "Unknown (D99)") },
            suspend { repo.updateReview(id, "CONFIRMED", finalClassId = 3, reviewerClass = "Alligator Crack (D20)") },
            suspend { repo.updateReview(id, "CONFIRMED", severity = "LOW", clearSeverity = true) }
        ).forEach { call ->
            var threw = false
            try { call() } catch (_: IllegalArgumentException) { threw = true }
            assertTrue(threw)
        }
        assertEquals("PENDING", eventDao.getEventById(id)?.reviewStatus)
        assertTrue(repo.getReviewActionsForEvent(id).first().isEmpty())
    }

    @Test
    fun repositoryReactiveQueries_filterByStatusAndEmitSingleEventUpdates() = runBlocking {
        val id = eventDao.eventsFlow.value.single().eventId
        assertEquals(1, repo.getEventsByReviewStatus(ReviewStatus.PENDING).first().size)
        assertEquals(0, repo.getEventsByReviewStatus("confirmed").first().size)
        assertEquals("PENDING", repo.getEventByIdFlow(id).first()?.reviewStatus)

        repo.updateReview(id, status = "CONFIRMED", reviewedAt = 2000L)
        assertEquals(0, repo.getEventsByReviewStatus(ReviewStatus.PENDING).first().size)
        assertEquals(1, repo.getEventsByReviewStatus(ReviewStatus.CONFIRMED).first().size)
        assertEquals("CONFIRMED", repo.getEventByIdFlow(id).first()?.reviewStatus)
    }
}
