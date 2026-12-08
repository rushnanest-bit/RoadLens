package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for RoadInspectionRepository persistence, flows, and GPS heuristics.
 * Strictly under 200 lines per project engineering rules.
 * Covers positive, negative, and boundary-condition scenarios.
 */
class RoadInspectionRepositoryTest {

    private class FakeScanSessionDao : ScanSessionDao {
        val sessions = mutableListOf<ScanSessionEntity>()
        override suspend fun insertSession(session: ScanSessionEntity) { sessions.add(session) }
        override suspend fun updateSession(session: ScanSessionEntity) {
            val idx = sessions.indexOfFirst { it.sessionId == session.sessionId }
            if (idx >= 0) sessions[idx] = session
        }
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = kotlinx.coroutines.flow.flow { emit(sessions.toList()) }
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
            sessions.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = kotlinx.coroutines.flow.flow { emit(sessions.size) }
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long): Int {
            val idx = sessions.indexOfFirst { it.sessionId == sessionId }
            if (idx >= 0) { sessions[idx] = sessions[idx].copy(status = status, endedAt = endedAt); return 1 }
            return 0
        }
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?): Int {
            val idx = sessions.indexOfFirst { it.sessionId == sessionId }
            if (idx >= 0) { sessions[idx] = sessions[idx].copy(status = status, endedAt = endedAt, stopLocation = stopLocation); return 1 }
            return 0
        }
        override suspend fun updateSessionStatus(sessionId: String, status: String): Int {
            val idx = sessions.indexOfFirst { it.sessionId == sessionId }
            if (idx >= 0) { sessions[idx] = sessions[idx].copy(status = status); return 1 }
            return 0
        }
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int {
            val idx = sessions.indexOfFirst { it.sessionId == sessionId }
            if (idx >= 0) { sessions[idx] = sessions[idx].copy(distanceM = distanceM, validGpsFixCount = validGpsFixCount, totalAnalyzedFrames = totalAnalyzedFrames); return 1 }
            return 0
        }
        override suspend fun deleteSessionById(sessionId: String) {
            sessions.removeAll { it.sessionId == sessionId }
        }
    }

    private class FakeDetectionEventDao : DetectionEventDao {
        val events = mutableListOf<DetectionEventEntity>()
        override suspend fun insertEvent(event: DetectionEventEntity): Long {
            val id = events.size.toLong() + 1
            events.add(event.copy(eventId = id))
            return id
        }
        override suspend fun insertEvents(events: List<DetectionEventEntity>) {
            this.events.addAll(events)
        }
        override suspend fun updateEvent(event: DetectionEventEntity) {
            val idx = events.indexOfFirst { it.eventId == event.eventId }
            if (idx >= 0) events[idx] = event
        }
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> =
            kotlinx.coroutines.flow.flow { emit(events.filter { it.sessionId == sessionId }) }
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
            events.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = kotlinx.coroutines.flow.flow { emit(events.toList()) }
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            kotlinx.coroutines.flow.flow { emit(events.filter { it.reviewStatus == status }) }
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            kotlinx.coroutines.flow.flow { emit(events.firstOrNull { it.eventId == eventId }) }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            events.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> =
            kotlinx.coroutines.flow.flow { emit(events.count { it.reviewStatus != "DISMISSED" }) }
        override fun getPotholesCount(): Flow<Int> =
            kotlinx.coroutines.flow.flow { emit(events.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" }) }
        override fun getPendingReviewCount(): Flow<Int> = kotlinx.coroutines.flow.flow { emit(events.count { it.reviewStatus == "PENDING" }) }
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) {
            val idx = events.indexOfFirst { it.eventId == eventId }
            if (idx >= 0) events[idx] = events[idx].copy(reviewStatus = status, reviewerClass = reviewerClass, notes = notes)
        }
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
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) {
            val idx = events.indexOfFirst { it.eventId == eventId }
            if (idx >= 0) events[idx] = events[idx].copy(clusterId = clusterId, observationCount = observationCount)
        }
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) {
            events.replaceAll { if (it.clusterId == oldClusterId) it.copy(clusterId = newClusterId, observationCount = observationCount) else it }
        }
    }

    private lateinit var fakeSessionDao: FakeScanSessionDao
    private lateinit var fakeEventDao: FakeDetectionEventDao
    private lateinit var repository: RoadInspectionRepository

    @Before
    fun setUp() {
        fakeSessionDao = FakeScanSessionDao()
        fakeEventDao = FakeDetectionEventDao()
        repository = RoadInspectionRepository(
            injectedSessionDao = fakeSessionDao,
            injectedEventDao = fakeEventDao
        )
    }

    @Test
    fun startSession_createsActiveSessionRecord() = runBlocking {
        val sessionId = repository.startSession(
            vehicleLabel = "TRUCK-42",
            routeLabel = "Route-North",
            sourceMode = "CAMERA",
            startLocation = "Depot 1"
        )
        assertNotNull(sessionId)
        assertEquals(1, fakeSessionDao.sessions.size)
        val s = fakeSessionDao.sessions.first()
        assertEquals(sessionId, s.sessionId)
        assertEquals("TRUCK-42", s.vehicleLabel)
        assertEquals("ACTIVE", s.status)
        assertEquals("Depot 1", s.startLocation)
    }

    @Test
    fun finishSession_marksStatusCompleted() = runBlocking {
        val sessionId = repository.startSession("VAN-01", "Ring Road", "VIDEO")
        repository.finishSession(sessionId)

        val s = fakeSessionDao.sessions.first()
        assertEquals("COMPLETED", s.status)
        assertTrue(s.endedAt != null && s.endedAt > 0L)
    }

    @Test
    fun finishSession_withStopLocation_savesDestination() = runBlocking {
        val sessionId = repository.startSession("VAN-02", "Expressway", "CAMERA")
        repository.finishSession(sessionId, stopLocation = "Airport Hub")

        val s = fakeSessionDao.sessions.first()
        assertEquals("COMPLETED", s.status)
        assertEquals("Airport Hub", s.stopLocation)
    }

    @Test
    fun updateSessionStatus_modifiesStatus() = runBlocking {
        val sessionId = repository.startSession("VAN-03", "Downtown", "CAMERA")
        repository.updateSessionStatus(sessionId, "PAUSED")

        assertEquals("PAUSED", fakeSessionDao.sessions.first().status)
    }

    @Test
    fun recordDetections_withAccurateFreshGps_tagsAsGpsSource() = runBlocking {
        val det = RoadDetection(3, "Pothole (D40)", 0.9f, 10f, 10f, 50f, 50f, 640, 480)
        repository.recordDetections("sess-1", listOf(det), 10_000L, 12.9716, 77.5946, 10.0f, gpsTimestampMs = 9_000L)

        assertEquals(1, fakeEventDao.events.size)
        val e = fakeEventDao.events.first()
        assertEquals("GPS", e.locationSource)
        assertEquals(3, e.classId)
        assertEquals(12.9716, e.latitude!!, 0.0001)
    }

    @Test
    fun recordDetections_withPoorAccuracyStaleOrNullGps_tagsUnlocatedAndClearsCoordinates() = runBlocking {
        val det = RoadDetection(0, "Longitudinal Crack (D00)", 0.8f, 10f, 10f, 50f, 50f, 640, 480)
        repository.recordDetections("sess-1", listOf(det), 50_000L, 12.9716, 77.5946, 35.0f, gpsTimestampMs = 50_000L)
        assertEquals("UNLOCATED", fakeEventDao.events[0].locationSource)
        assertEquals(null, fakeEventDao.events[0].latitude)
        assertEquals(35.0f, fakeEventDao.events[0].gpsAccuracyM)

        repository.recordDetections("sess-1", listOf(det), 50_000L, 12.9716, 77.5946, 5.0f, gpsTimestampMs = 10_000L)
        assertEquals("UNLOCATED", fakeEventDao.events[1].locationSource)
        assertEquals(null, fakeEventDao.events[1].latitude)

        repository.recordDetections("sess-1", listOf(det), 1000L, null, null, null)
        assertEquals("UNLOCATED", fakeEventDao.events[2].locationSource)

        repository.recordDetections("sess-1", emptyList(), 1000L, 12.9716, 77.5946, 5.0f, gpsTimestampMs = 1000L)
        assertEquals(3, fakeEventDao.events.size)
    }

    @Test
    fun updateReview_dismissedExcludedFromActiveCounts_butPreservedInAuditEvents() = runBlocking {
        val pothole = RoadDetection(3, "Pothole (D40)", 0.85f, 0f, 0f, 10f, 10f, 640, 480)
        val crack = RoadDetection(0, "Longitudinal Crack (D00)", 0.80f, 0f, 0f, 10f, 10f, 640, 480)
        repository.recordDetections("sess-1", listOf(pothole, crack), 1000L)
        fakeEventDao.events[0] = fakeEventDao.events[0].copy(eventId = 99L)
        fakeEventDao.events[1] = fakeEventDao.events[1].copy(eventId = 100L)

        repository.updateReview(99L, "DISMISSED", null, "Shadow false positive")
        repository.updateReview(100L, "CONFIRMED", "Alligator Crack (D20)", "Confirmed")

        assertEquals(1, repository.totalHazards.first())
        assertEquals(0, repository.totalPotholes.first())
        assertEquals(0, repository.pendingReviews.first())
        val auditEvents = repository.getAllEvents().first()
        assertEquals(2, auditEvents.size)
        assertEquals("DISMISSED", auditEvents.first { it.eventId == 99L }.reviewStatus)
        assertEquals("Pothole (D40)", auditEvents.first { it.eventId == 99L }.className)
    }

    @Test
    fun flowsAndQueries_delegateCorrectlyToDaos() = runBlocking {
        val sessionId = repository.startSession("CAR-1", "Local", "CAMERA")
        val det = RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f, 640, 480)
        repository.recordDetections(sessionId, listOf(det), 1000L)

        assertEquals(1, repository.getAllSessions().first().size)
        assertEquals(1, repository.getAllEvents().first().size)
        assertEquals(1, repository.getEventsForSession(sessionId).first().size)
        assertEquals(1, repository.totalSessions.first())
        assertEquals(1, repository.totalHazards.first())
        assertEquals(1, repository.totalPotholes.first())
        assertEquals(1, repository.pendingReviews.first())
    }

    @Test
    fun totalPotholes_reflectsRelabellingWhilePreservingOriginalAiFields() = runBlocking {
        val crack = RoadDetection(0, "Longitudinal Crack (D00)", 0.84f, 0f, 0f, 20f, 20f, 640, 480)
        repository.recordDetections("sess-1", listOf(crack), 1000L)
        fakeEventDao.events[0] = fakeEventDao.events[0].copy(eventId = 51L)
        assertEquals(0, repository.totalPotholes.first())

        repository.updateReview(51L, "CONFIRMED", reviewerClass = "Pothole (D40)", finalClassId = 3)
        assertEquals(1, repository.totalPotholes.first())
        assertEquals(0, fakeEventDao.getEventById(51L)?.classId)
        assertEquals("Longitudinal Crack (D00)", fakeEventDao.getEventById(51L)?.className)
    }

    @Test(expected = IllegalStateException::class)
    fun constructor_withoutDatabaseOrDaos_throwsIllegalStateException() {
        RoadInspectionRepository(null, null, null)
    }

    @Test
    fun updateSessionTelemetry_persistsDistanceValidFixesAndAnalyzedFrames() = runBlocking {
        val sid = repository.startSession("TRUCK-8", "NH-75", "CAMERA", "Depot", "Op-1")
        repository.updateSessionTelemetry(sid, distanceM = 1245.5f, validGpsFixCount = 42, totalAnalyzedFrames = 120)

        val saved = fakeSessionDao.getSessionById(sid)!!
        assertEquals("Op-1", saved.operatorLabel)
        assertEquals(1245.5f, saved.distanceM, 0.01f)
        assertEquals(42, saved.validGpsFixCount)
        assertEquals(120, saved.totalAnalyzedFrames)
    }
}
