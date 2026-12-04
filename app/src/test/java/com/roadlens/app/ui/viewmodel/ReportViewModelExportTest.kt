package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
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
 * Unit tests for ReportViewModel full-data and single-session CSV export builders.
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
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = Unit
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = Unit
        override suspend fun updateSessionStatus(sessionId: String, status: String) = Unit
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
            eventId: Long,
            status: String,
            finalClassId: Int?,
            reviewerClass: String?,
            notes: String?,
            reviewedAt: Long
        ) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
    }

    private val sessionA = ScanSessionEntity("sess-a", "TRUCK-01", "Route A", 1000L)
    private val sessionB = ScanSessionEntity("sess-b", "VAN-02", "Route B", 2000L)
    private val sessionEmpty = ScanSessionEntity("sess-empty", "CAR-03", "Route C", 3000L)

    private val eventA1 = DetectionEventEntity(1L, "sess-a", 1100L, 3, "Pothole", 0.91f, 0f, 0f, 10f, 10f)
    private val eventA2 = DetectionEventEntity(2L, "sess-a", 1200L, 0, "Longitudinal Crack", 0.82f, 0f, 0f, 10f, 10f)
    private val eventB1 = DetectionEventEntity(3L, "sess-b", 2100L, 2, "Alligator Crack", 0.77f, 0f, 0f, 10f, 10f)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun generateAllSessionsCsv_exportsAllSessionsAndEvents() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA, sessionB)),
            injectedEventDao = FakeEventDao(listOf(eventA1, eventA2, eventB1))
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        val csv = vm.generateAllSessionsCsv()
        assertNotNull(csv)
        val lines = csv!!.trim().split("\n")
        assertEquals(4, lines.size)
        assertTrue(csv.contains("sess-a"))
        assertTrue(csv.contains("sess-b"))
        assertTrue(csv.contains("TRUCK-01"))
        assertTrue(csv.contains("VAN-02"))
    }

    @Test
    fun generateAllSessionsCsv_whenEmpty_returnsNull() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(emptyList()),
            injectedEventDao = FakeEventDao(emptyList())
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.generateAllSessionsCsv())
    }

    @Test
    fun generateSessionCsv_exportsOnlySelectedSessionEvents() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA, sessionB)),
            injectedEventDao = FakeEventDao(listOf(eventA1, eventA2, eventB1))
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        val csv = vm.generateSessionCsv(sessionA)
        val lines = csv.trim().split("\n")
        assertEquals(3, lines.size)
        assertTrue(csv.contains("1,sess-a,\"TRUCK-01\""))
        assertTrue(csv.contains("2,sess-a,\"TRUCK-01\""))
        assertFalse(csv.contains("sess-b"))
        assertFalse(csv.contains("VAN-02"))
        assertFalse(csv.contains("Alligator Crack"))
    }

    @Test
    fun generateSessionCsv_forSessionWithNoEvents_returnsHeaderOnly() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA, sessionEmpty)),
            injectedEventDao = FakeEventDao(listOf(eventA1))
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        val csv = vm.generateSessionCsv(sessionEmpty)
        assertTrue(csv.startsWith("Event ID,Session ID,Vehicle,Route,Timestamp,Hazard Type,Confidence,Latitude,Longitude,"))
        assertEquals(1, csv.trim().split("\n").size)
    }
}
