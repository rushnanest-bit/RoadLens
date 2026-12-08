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
import org.junit.Test

/**
 * Unit tests for Phase 2 repository capabilities: dynamic metadata, image dimensions,
 * immutable original AI prediction preservation, and review action audit logging.
 * Strictly under 200 lines per project engineering rules.
 */
class RoadInspectionRepositoryReviewTest {

    private class FakeSessionDao : ScanSessionDao {
        val sessions = mutableListOf<ScanSessionEntity>()
        override suspend fun insertSession(session: ScanSessionEntity) { sessions.add(session) }
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flowOf(sessions.toList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
            sessions.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = flowOf(sessions.size)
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
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(events.count { it.reviewStatus != "DISMISSED" })
        override fun getPotholesCount(): Flow<Int> = flowOf(events.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(events.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long,
            status: String,
            finalClassId: Int?,
            reviewerClass: String?,
            notes: String?,
            reviewedAt: Long
        ) {
            val idx = events.indexOfFirst { it.eventId == eventId }
            if (idx >= 0) {
                events[idx] = events[idx].copy(
                    reviewStatus = status,
                    finalClassId = finalClassId,
                    reviewerClass = reviewerClass,
                    notes = notes,
                    reviewedAt = reviewedAt
                )
            }
        }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) {
            val idx = events.indexOfFirst { it.eventId == eventId }
            if (idx >= 0) events[idx] = events[idx].copy(severity = severity, reviewedAt = reviewedAt)
        }
        override suspend fun deleteEventById(eventId: Long) {
            events.removeAll { it.eventId == eventId }
        }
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
    fun startSession_populatesDynamicVersionsAndOperatorLabel() = runBlocking {
        val sessionDao = FakeSessionDao()
        val repo = RoadInspectionRepository(
            injectedSessionDao = sessionDao,
            injectedEventDao = FakeEventDao(),
            injectedReviewActionDao = FakeReviewActionDao(),
            appVersion = "2.4.1",
            modelVersion = "yolo11n-v2.0"
        )

        val sessionId = repo.startSession(
            vehicleLabel = "TRUCK-9",
            routeLabel = "Outer Ring",
            sourceMode = "CAMERA",
            operatorLabel = "Inspector-A"
        )

        val saved = sessionDao.getSessionById(sessionId)!!
        assertEquals("2.4.1", saved.appVersion)
        assertEquals("yolo11n-v2.0", saved.modelVersion)
        assertEquals("Inspector-A", saved.operatorLabel)
        assertEquals(0, saved.validGpsFixCount)
        assertEquals(0, saved.totalAnalyzedFrames)
    }

    @Test
    fun recordDetections_persistsImageDimensionsAndPhase2Defaults() = runBlocking {
        val eventDao = FakeEventDao()
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(),
            injectedEventDao = eventDao,
            injectedReviewActionDao = FakeReviewActionDao()
        )
        val det = RoadDetection(3, "Pothole (D40)", 0.91f, 10f, 20f, 110f, 120f, 1280, 720)
        repo.recordDetections("sess-1", listOf(det), 1000L)

        val saved = eventDao.events.single()
        assertEquals(1280, saved.imageWidth)
        assertEquals(720, saved.imageHeight)
        assertEquals(1, saved.observationCount)
        assertNull(saved.finalClassId)
        assertNull(saved.reviewedAt)
        assertNull(saved.clusterId)
    }

    @Test
    fun updateReview_relabelPreservesOriginalAiPredictionAndRecordsAuditTrail() = runBlocking {
        val eventDao = FakeEventDao()
        val actionDao = FakeReviewActionDao()
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(),
            injectedEventDao = eventDao,
            injectedReviewActionDao = actionDao
        )
        val det = RoadDetection(3, "Pothole (D40)", 0.86f, 10f, 20f, 110f, 120f, 640, 480)
        repo.recordDetections("sess-1", listOf(det), 1000L)
        val eventId = eventDao.events.single().eventId

        repo.updateReview(
            eventId = eventId,
            status = "CONFIRMED",
            reviewerClass = "Alligator Crack (D20)",
            notes = "Relabelled after visual check",
            finalClassId = 2,
            reviewerLabel = "Lead Engineer",
            reviewedAt = 5000L
        )

        val updated = eventDao.getEventById(eventId)!!
        assertEquals(3, updated.classId)
        assertEquals("Pothole (D40)", updated.className)
        assertEquals(0.86f, updated.confidence, 0.0001f)
        assertEquals(2, updated.finalClassId)
        assertEquals("Alligator Crack (D20)", updated.reviewerClass)
        assertEquals("CONFIRMED", updated.reviewStatus)
        assertEquals(5000L, updated.reviewedAt)

        val actions = repo.getReviewActionsForEvent(eventId).first()
        assertEquals(listOf("NOTE_UPDATED", "CONFIRMED", "RELABELLED"), actions.map { it.action })
        val relabelAction = actions.first { it.action == "RELABELLED" }
        assertEquals(3, relabelAction.previousClassId)
        assertEquals("Pothole (D40)", relabelAction.previousClassName)
        assertEquals(2, relabelAction.newClassId)
        assertEquals("Alligator Crack (D20)", relabelAction.newClassName)
        assertEquals("Lead Engineer", relabelAction.reviewerLabel)
        assertEquals(5000L, relabelAction.actionAt)
        assertEquals("Relabelled after visual check", relabelAction.note)
    }
}
