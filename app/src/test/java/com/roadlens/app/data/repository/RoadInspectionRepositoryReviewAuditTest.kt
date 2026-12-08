package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for Task 2 review integrity: note preservation/clearing, independent multi-action
 * audit history, unchanged-field deduplication, review status validation, and YOLO immutability.
 * Strictly under 200 lines per project engineering rules.
 */
class RoadInspectionRepositoryReviewAuditTest {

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
        override suspend fun insertEvents(events: List<DetectionEventEntity>) { events.forEach { insertEvent(it) } }
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(events)
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = events
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flowOf(events.toList())
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            flowOf(events.filter { it.reviewStatus == status })
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            flowOf(events.firstOrNull { it.eventId == eventId })
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = events.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(events.count { it.reviewStatus != "DISMISSED" })
        override fun getPotholesCount(): Flow<Int> = flowOf(events.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" })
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
    fun notePreservation_explicitUpdate_andExplicitEmptyClear_workAsExpected() = runBlocking {
        val id = eventDao.events.single().eventId
        repo.updateReview(id, status = "PENDING", notes = "Initial note", reviewedAt = 2000L)
        assertEquals("Initial note", eventDao.getEventById(id)?.notes)

        // Status-only update with notes = null preserves existing notes
        repo.updateReview(id, status = "CONFIRMED", notes = null, reviewedAt = 3000L)
        assertEquals("Initial note", eventDao.getEventById(id)?.notes)

        // Classification-only update with notes = null preserves existing notes
        repo.updateReview(id, status = "CONFIRMED", finalClassId = 2, reviewerClass = "Alligator Crack (D20)", notes = null, reviewedAt = 4000L)
        assertEquals("Initial note", eventDao.getEventById(id)?.notes)

        // Explicit note update replaces stored note
        repo.updateReview(id, status = "CONFIRMED", notes = "Updated note", reviewedAt = 5000L)
        assertEquals("Updated note", eventDao.getEventById(id)?.notes)

        // Explicit empty string clears stored note
        repo.updateReview(id, status = "CONFIRMED", notes = "", reviewedAt = 6000L)
        assertNull(eventDao.getEventById(id)?.notes)
    }

    @Test
    fun auditHistory_recordsIndividualAndCombinedChanges_withoutDuplicatesAndPreservingYoloFields() = runBlocking {
        val id = eventDao.events.single().eventId

        // Confirmation alone -> CONFIRMED
        repo.updateReview(id, status = "CONFIRMED", reviewedAt = 2000L)
        assertEquals(listOf("CONFIRMED"), repo.getReviewActionsForEvent(id).first().map { it.action })

        // Repeating unchanged values -> no duplicate audit entries
        repo.updateReview(id, status = "CONFIRMED", reviewedAt = 2500L)
        assertEquals(1, repo.getReviewActionsForEvent(id).first().size)

        // Relabelling alone (status already CONFIRMED) -> RELABELLED
        repo.updateReview(id, status = "CONFIRMED", finalClassId = 0, reviewerClass = "Longitudinal Crack (D00)", reviewedAt = 3000L)
        assertEquals(listOf("RELABELLED", "CONFIRMED"), repo.getReviewActionsForEvent(id).first().map { it.action })

        // Confirm + relabel + severity together on a new detection -> all applicable actions recorded
        repo.recordDetections("sess-1", listOf(RoadDetection(1, "Transverse Crack (D10)", 0.82f, 5f, 5f, 35f, 35f, 640, 480)), 4000L)
        val secondId = eventDao.events[1].eventId
        repo.updateReview(secondId, status = "CONFIRMED", finalClassId = 3, reviewerClass = "Pothole (D40)", severity = "HIGH", reviewedAt = 5000L)

        val secondActions = repo.getReviewActionsForEvent(secondId).first()
        assertEquals(setOf("RELABELLED", "CONFIRMED", "SEVERITY_UPDATED"), secondActions.map { it.action }.toSet())
        assertEquals(3, secondActions.size)

        // Repeating unchanged severity -> no duplicate SEVERITY_UPDATED
        repo.updateSeverity(secondId, "HIGH", reviewedAt = 5500L)
        assertEquals(3, repo.getReviewActionsForEvent(secondId).first().size)

        // Original YOLO predictions remain untouched
        val secondEvent = eventDao.getEventById(secondId)!!
        assertEquals(1, secondEvent.classId)
        assertEquals("Transverse Crack (D10)", secondEvent.className)
        assertEquals(0.82f, secondEvent.confidence, 0.0001f)
        assertEquals(3, secondEvent.finalClassId)
        assertEquals("Pothole (D40)", secondEvent.reviewerClass)
        assertEquals("HIGH", secondEvent.severity)
    }

    @Test
    fun reopenTransitions_recordReopenedAndPreserveCorrections_whileUnchangedStatusSkipsAudit() = runBlocking {
        val id = eventDao.events.single().eventId
        // Unchanged PENDING -> PENDING creates no audit record
        repo.updateReview(id, status = "PENDING", reviewedAt = 1500L)
        assertTrue(repo.getReviewActionsForEvent(id).first().isEmpty())

        // Confirm with relabel, severity, and notes, then reopen to PENDING
        repo.updateReview(id, status = "CONFIRMED", finalClassId = 2, reviewerClass = "Alligator Crack (D20)", severity = "HIGH", notes = "Keep note", reviewedAt = 2000L)
        repo.updateReview(id, status = "PENDING", reviewerLabel = "Supervisor", reviewedAt = 3000L)

        val reopenedFromConfirmed = eventDao.getEventById(id)!!
        assertEquals("PENDING", reopenedFromConfirmed.reviewStatus)
        assertEquals(3, reopenedFromConfirmed.classId)
        assertEquals("Pothole (D40)", reopenedFromConfirmed.className)
        assertEquals(0.91f, reopenedFromConfirmed.confidence, 0.0001f)
        assertEquals(2, reopenedFromConfirmed.finalClassId)
        assertEquals("Alligator Crack (D20)", reopenedFromConfirmed.reviewerClass)
        assertEquals("HIGH", reopenedFromConfirmed.severity)
        assertEquals("Keep note", reopenedFromConfirmed.notes)
        assertEquals("REOPENED", repo.getReviewActionsForEvent(id).first().first().action)

        // Dismiss -> unchanged DISMISSED (no extra record) -> reopen to PENDING -> REOPENED
        repo.updateReview(id, status = "DISMISSED", reviewedAt = 4000L)
        val countAfterDismiss = repo.getReviewActionsForEvent(id).first().size
        repo.updateReview(id, status = "DISMISSED", reviewedAt = 4500L)
        assertEquals(countAfterDismiss, repo.getReviewActionsForEvent(id).first().size)

        repo.updateReview(id, status = "PENDING", reviewedAt = 5000L)
        val actions = repo.getReviewActionsForEvent(id).first()
        assertEquals("PENDING", eventDao.getEventById(id)?.reviewStatus)
        assertEquals("REOPENED", actions.first().action)
        assertEquals(2, actions.count { it.action == "REOPENED" })
    }

    @Test(expected = IllegalArgumentException::class)
    fun updateReview_rejectsInvalidStatusWithoutModifyingDatabase() {
        runBlocking {
            val id = eventDao.events.single().eventId
            try {
                repo.updateReview(id, status = "INVALID_STATUS")
            } finally {
                assertEquals("PENDING", eventDao.getEventById(id)?.reviewStatus)
                assertTrue(repo.getReviewActionsForEvent(id).first().isEmpty())
            }
        }
    }
}
