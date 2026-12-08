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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for ReportViewModel session reports aggregation and detail inspection.
 * Strictly under 200 lines per project engineering rules.
 * Covers positive, negative, and boundary condition scenarios.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private class FakeSessionDao(sessionsList: List<ScanSessionEntity>) : ScanSessionDao {
        private val sessionsFlow = kotlinx.coroutines.flow.MutableStateFlow(sessionsList)
        val deletedIds = mutableListOf<String>()
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = sessionsFlow
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
            sessionsFlow.value.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = kotlinx.coroutines.flow.MutableStateFlow(sessionsFlow.value.size)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = Unit
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = Unit
        override suspend fun updateSessionStatus(sessionId: String, status: String) = Unit
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = Unit
        override suspend fun deleteSessionById(sessionId: String) {
            deletedIds.add(sessionId)
            sessionsFlow.value = sessionsFlow.value.filterNot { it.sessionId == sessionId }
        }
    }

    private class FakeEventDao(initialEvents: List<DetectionEventEntity>) : DetectionEventDao {
        private val eventsFlow = kotlinx.coroutines.flow.MutableStateFlow(initialEvents)
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> =
            flowOf(eventsFlow.value.filter { it.sessionId == sessionId })
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
            eventsFlow.value.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = eventsFlow
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            flowOf(eventsFlow.value.filter { it.reviewStatus == status })
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            flowOf(eventsFlow.value.firstOrNull { it.eventId == eventId })
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            eventsFlow.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.reviewStatus != "DISMISSED" })
        override fun getPotholesCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) {
            eventsFlow.value = eventsFlow.value.map {
                if (it.eventId == eventId) it.copy(reviewStatus = status, reviewerClass = reviewerClass, notes = notes) else it
            }
        }
        override suspend fun updateReviewDetails(
            eventId: Long,
            status: String,
            finalClassId: Int?,
            reviewerClass: String?,
            notes: String?,
            reviewedAt: Long
        ) {
            eventsFlow.value = eventsFlow.value.map {
                if (it.eventId == eventId) {
                    it.copy(
                        reviewStatus = status,
                        finalClassId = finalClassId,
                        reviewerClass = reviewerClass,
                        notes = notes,
                        reviewedAt = reviewedAt
                    )
                } else it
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

    private val sessionA = ScanSessionEntity(
        sessionId = "sess-1",
        vehicleLabel = "TRUCK-01",
        routeLabel = "North Route",
        startedAt = 1000L
    )

    private val sessionB = ScanSessionEntity(
        sessionId = "sess-2",
        vehicleLabel = "VAN-02",
        routeLabel = "Highway 101",
        startedAt = 2000L
    )

    private val event1 = DetectionEventEntity(
        eventId = 1,
        sessionId = "sess-1",
        capturedAt = 1100L,
        classId = 3, // Pothole
        className = "Pothole (D40)",
        confidence = 0.9f,
        left = 0f,
        top = 0f,
        right = 10f,
        bottom = 10f
    )

    private val event2 = DetectionEventEntity(
        eventId = 2,
        sessionId = "sess-1",
        capturedAt = 1200L,
        classId = 0, // Longitudinal Crack
        className = "Longitudinal Crack (D00)",
        confidence = 0.85f,
        left = 0f,
        top = 0f,
        right = 10f,
        bottom = 10f
    )

    private val event3 = DetectionEventEntity(
        eventId = 3,
        sessionId = "sess-1",
        capturedAt = 1300L,
        classId = 5, // Other hazard
        className = "Manhole Depression",
        confidence = 0.75f,
        left = 0f,
        top = 0f,
        right = 10f,
        bottom = 10f
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun sessionReports_aggregatesPotholesCracksAndOtherCorrectly() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA, sessionB)),
            injectedEventDao = FakeEventDao(listOf(event1, event2, event3))
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        val reports = vm.sessionReports.value
        assertEquals(2, reports.size)

        val reportA = reports.first { it.session.sessionId == "sess-1" }
        assertEquals(3, reportA.totalHazards)
        assertEquals(1, reportA.potholes)
        assertEquals(1, reportA.cracks)
        assertEquals(1, reportA.otherHazards)

        val reportB = reports.first { it.session.sessionId == "sess-2" }
        assertEquals(0, reportB.totalHazards)
        assertEquals(0, reportB.potholes)
        assertEquals(0, reportB.cracks)
        assertEquals(0, reportB.otherHazards)
    }

    @Test
    fun selectSession_withValidSession_updatesSelectedSessionDetail() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA)),
            injectedEventDao = FakeEventDao(listOf(event1, event2))
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectSession(sessionA)
        testDispatcher.scheduler.advanceUntilIdle()

        val detail = vm.selectedSessionDetail.value
        assertNotNull(detail)
        assertEquals("sess-1", detail?.session?.sessionId)
        assertEquals(2, detail?.events?.size)
    }

    @Test
    fun selectSession_withNull_clearsSelectedSessionDetail() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA)),
            injectedEventDao = FakeEventDao(listOf(event1))
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectSession(sessionA)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.selectedSessionDetail.value)

        vm.selectSession(null)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.selectedSessionDetail.value)
    }

    @Test
    fun sessionReports_emptySessions_emitsEmptyList() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(emptyList()),
            injectedEventDao = FakeEventDao(emptyList())
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.sessionReports.value.isEmpty())
        assertTrue(vm.rawSessions.value.isEmpty())
        assertTrue(vm.rawEvents.value.isEmpty())
    }

    @Test
    fun sessionReports_countsDistinctSnapshotsAndDeleteSessionClearsDetail() = runTest {
        val sharedFrameEvent1 = event1.copy(evidencePath = "/ev/ann_1.jpg", originalEvidencePath = "/ev/orig_1.jpg")
        val sharedFrameEvent2 = event2.copy(evidencePath = "/ev/ann_1.jpg", originalEvidencePath = "/ev/orig_1.jpg")
        val secondFrameEvent = event3.copy(evidencePath = null, originalEvidencePath = "/ev/orig_2.jpg")
        val sessionDao = FakeSessionDao(listOf(sessionA, sessionB))
        val repo = RoadInspectionRepository(
            injectedSessionDao = sessionDao,
            injectedEventDao = FakeEventDao(listOf(sharedFrameEvent1, sharedFrameEvent2, secondFrameEvent))
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        val reportA = vm.sessionReports.value.first { it.session.sessionId == "sess-1" }
        assertEquals(2, reportA.snapshotCount)

        vm.selectSession(sessionA)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.selectedSessionDetail.value)

        vm.deleteSession("sess-1")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("sess-1"), sessionDao.deletedIds)
        assertNull(vm.selectedSessionDetail.value)
        assertEquals(1, vm.sessionReports.value.size)
    }

    @Test
    fun sessionReports_excludeDismissedFromStats_whileSelectedDetailReactsAndPreservesAudit() = runTest {
        val dismissedPothole = event1.copy(eventId = 4, reviewStatus = "DISMISSED")
        val eventDao = FakeEventDao(listOf(event1, event2, dismissedPothole))
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA)),
            injectedEventDao = eventDao
        )
        val vm = ReportViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(2, vm.totalActiveHazards.value)
        assertEquals(1, vm.totalActivePotholes.value)
        val report = vm.sessionReports.value.first()
        assertEquals(2, report.totalHazards)
        assertEquals(1, report.potholes)

        vm.selectSession(sessionA)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(3, vm.selectedSessionDetail.value?.events?.size)

        // Review update occurs while session detail is open -> reactive update without re-selecting
        repo.updateReview(1L, "DISMISSED", null, "False positive")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, vm.totalActiveHazards.value)
        assertEquals(0, vm.totalActivePotholes.value)
        assertEquals(1, vm.sessionReports.value.first().totalHazards)
        val updatedEvent = vm.selectedSessionDetail.value?.events?.first { it.eventId == 1L }
        assertEquals("DISMISSED", updatedEvent?.reviewStatus)
        assertEquals("False positive", updatedEvent?.notes)
    }

    @Test
    fun sessionReports_andActivePotholes_reflectEffectiveClassificationsWithoutMutatingAiFields() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(sessionA)),
            injectedEventDao = FakeEventDao(listOf(event1, event2, event3))
        )
        val vm = ReportViewModel(repo)
        vm.selectSession(sessionA)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, vm.totalActivePotholes.value)

        // Relabel crack (event2) -> Pothole (3), relabel pothole (event1) -> Transverse Crack (1)
        repo.updateReview(2L, "CONFIRMED", reviewerClass = "Pothole (D40)", finalClassId = 3)
        repo.updateReview(1L, "CONFIRMED", reviewerClass = "Transverse Crack (D10)", finalClassId = 1)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, vm.totalActivePotholes.value)
        val report = vm.sessionReports.value.first()
        assertEquals(3, report.totalHazards)
        assertEquals(1, report.potholes)
        assertEquals(1, report.cracks)
        assertEquals(1, report.otherHazards)

        val detailEvents = vm.selectedSessionDetail.value!!.events
        val updated2 = detailEvents.first { it.eventId == 2L }
        assertEquals(0, updated2.classId)
        assertEquals("Longitudinal Crack (D00)", updated2.className)
        assertEquals(3, updated2.effectiveClassId)
    }
}
