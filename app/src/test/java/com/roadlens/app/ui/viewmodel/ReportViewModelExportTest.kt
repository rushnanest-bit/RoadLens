package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for ReportViewModel full-data and single-session CSV & PDF export builders.
 * Strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelExportTest {

    private val testDispatcher = StandardTestDispatcher()

    private class FakeSessionDao(private val sessions: List<ScanSessionEntity>) : ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flowOf(sessions)
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
            sessions.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = flowOf(sessions.size)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class FakeEventDao(private val events: List<DetectionEventEntity>) : DetectionEventDao {
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> =
            flowOf(events.filter { it.sessionId == sessionId })
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
            events.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flowOf(events)
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            flowOf(events.filter { it.reviewStatus == status })
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            flowOf(events.firstOrNull { it.eventId == eventId })
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            events.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(events.size)
        override fun getPotholesCount(): Flow<Int> = flowOf(events.count { it.effectiveClassId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(events.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long
        ) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = events.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class FakeReviewActionDao(private val actions: List<ReviewActionEntity>) : ReviewActionDao {
        override suspend fun insertAction(action: ReviewActionEntity): Long = action.actionId
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> =
            flowOf(actions.filter { it.eventId == eventId })
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> =
            actions.filter { it.eventId == eventId }
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = flowOf(actions)
    }

    private val sessionA = ScanSessionEntity("sess-a", "TRUCK-01", "Route A", 1000L)
    private val sessionB = ScanSessionEntity("sess-b", "VAN-02", "Route B", 2000L)
    private val sessionEmpty = ScanSessionEntity("sess-empty", "CAR-03", "Route C", 3000L)

    private val eventA1 = DetectionEventEntity(
        1L, "sess-a", 1100L, 3, "Pothole", 0.91f, 0f, 0f, 10f, 10f,
        reviewStatus = "CONFIRMED", severity = "HIGH", reviewedAt = 1500L
    )
    private val eventA2 = DetectionEventEntity(2L, "sess-a", 1200L, 0, "Longitudinal Crack", 0.82f, 0f, 0f, 10f, 10f)
    private val eventB1 = DetectionEventEntity(
        3L, "sess-b", 2100L, 2, "Alligator Crack", 0.77f, 0f, 0f, 10f, 10f,
        reviewStatus = "DISMISSED", severity = "LOW", reviewedAt = 2500L
    )

    private val actionA1 = ReviewActionEntity(10L, 1L, "CONFIRMED", reviewerLabel = "Lead-1", actionAt = 1500L)
    private val actionB1 = ReviewActionEntity(11L, 3L, "DISMISSED", reviewerLabel = "Lead-2", actionAt = 2500L)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun generateAllSessionsCsv_exportsSeverityAndReviewAuditFields() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA, sessionB)),
            injectedEventDao = FakeEventDao(listOf(eventA1, eventA2, eventB1)),
            injectedReviewActionDao = FakeReviewActionDao(listOf(actionA1, actionB1))
        )
        val vm = ReportViewModel(repo, testDispatcher)
        testDispatcher.scheduler.advanceUntilIdle()

        val csv = vm.generateAllSessionsCsv()
        assertNotNull(csv)
        val lines = csv!!.trim().split("\n")
        assertEquals(10, lines.size)
        assertTrue(csv.contains("CONFIRMED,HIGH,"))
        assertTrue(csv.contains(",1,CONFIRMED,Lead-1,"))
        assertTrue(csv.contains("DISMISSED,LOW,"))
        assertTrue(csv.contains(",1,DISMISSED,Lead-2,"))
    }

    @Test
    fun generateAllSessionsCsv_whenEmpty_returnsNull() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(emptyList()),
            injectedEventDao = FakeEventDao(emptyList())
        )
        val vm = ReportViewModel(repo, testDispatcher)
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.generateAllSessionsCsv())
        assertNull(vm.buildAllSessionsPdfReport())
    }

    @Test
    fun generateSessionCsv_andBuildSessionPdfReport_scopeToSelectedSessionWithAuditData() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA, sessionB)),
            injectedEventDao = FakeEventDao(listOf(eventA1, eventA2, eventB1)),
            injectedReviewActionDao = FakeReviewActionDao(listOf(actionA1, actionB1))
        )
        val vm = ReportViewModel(repo, testDispatcher)
        testDispatcher.scheduler.advanceUntilIdle()

        val csv = vm.generateSessionCsv(sessionA)
        assertEquals(8, csv.trim().split("\n").size)
        assertTrue(csv.contains("CONFIRMED,HIGH,"))
        assertTrue(csv.contains("Lead-1"))
        assertFalse(csv.contains("sess-b"))
        assertFalse(csv.contains("Lead-2"))

        val sessionPdf = vm.buildSessionPdfReport(sessionA, generatedAtMs = 5000L)
        assertTrue(sessionPdf.isSingleSession)
        assertEquals(1, sessionPdf.sessions.size)
        assertEquals(2, sessionPdf.defects.size)
        assertEquals(1, sessionPdf.summary.highCount)
        assertEquals(1, sessionPdf.summary.totalAuditActions)

        val fleetPdf = vm.buildAllSessionsPdfReport(generatedAtMs = 5000L)!!
        assertFalse(fleetPdf.isSingleSession)
        assertEquals(2, fleetPdf.sessions.size)
        assertEquals(3, fleetPdf.defects.size)
        assertEquals(2, fleetPdf.summary.totalAuditActions)
    }

    @Test
    fun generateSessionCsv_forSessionWithNoEvents_returnsSessionSummaryAndEventHeader() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA, sessionEmpty)),
            injectedEventDao = FakeEventDao(listOf(eventA1))
        )
        val vm = ReportViewModel(repo, testDispatcher)
        testDispatcher.scheduler.advanceUntilIdle()

        val csv = vm.generateSessionCsv(sessionEmpty)
        val lines = csv.trim().split("\n")
        assertEquals(6, lines.size)
        assertTrue(lines[2].startsWith("sess-empty,"))
        assertTrue(lines[5].startsWith("Event ID,Session ID,Vehicle,Route,Timestamp,Hazard Type,Confidence,Latitude,Longitude,"))
    }
}
