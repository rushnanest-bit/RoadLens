package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MapViewModelRelatedEventsTest {

    private val testDispatcher = StandardTestDispatcher()

    private class FakeEventDao(initialEvents: List<DetectionEventEntity>) : DetectionEventDao {
        private val eventsFlow = MutableStateFlow(initialEvents)
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = emptyList()
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = eventsFlow
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flowOf(null)
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            eventsFlow.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(eventsFlow.value.size)
        override fun getPotholesCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.effectiveClassId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long
        ) {
            eventsFlow.value = eventsFlow.value.map {
                if (it.eventId == eventId) {
                    it.copy(reviewStatus = status, finalClassId = finalClassId, reviewerClass = reviewerClass, notes = notes, reviewedAt = reviewedAt)
                } else it
            }
        }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = eventsFlow.value
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class FakeSessionDao : ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flowOf(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override fun getTotalSessionsCount(): Flow<Int> = flowOf(0)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun selectHazard_suppliesSameFrameSiblingsAcrossFiltersAndSessionsIsolatedAndClearsOnDismiss() = runTest {
        val primary = DetectionEventEntity(
            eventId = 1L, sessionId = "s1", capturedAt = 1000L, classId = 3, className = "Pothole",
            confidence = 0.92f, left = 10f, top = 10f, right = 80f, bottom = 80f,
            latitude = 12.9716, longitude = 77.5946, locationSource = "GPS",
            evidencePath = "/ev/s1/ann_1.jpg", originalEvidencePath = "/ev/s1/orig_1.jpg",
            reviewStatus = "PENDING"
        )
        val filteredOutSibling = DetectionEventEntity(
            eventId = 2L, sessionId = "s1", capturedAt = 1000L, classId = 0, className = "Longitudinal Crack",
            confidence = 0.85f, left = 100f, top = 20f, right = 180f, bottom = 90f,
            latitude = null, longitude = null, locationSource = "UNLOCATED",
            evidencePath = null, originalEvidencePath = "/ev/s1/orig_1.jpg",
            reviewStatus = "CONFIRMED"
        )
        val annotatedSibling = DetectionEventEntity(
            eventId = 3L, sessionId = "s1", capturedAt = 1000L, classId = 2, className = "Alligator Crack",
            confidence = 0.78f, left = 200f, top = 40f, right = 260f, bottom = 100f,
            latitude = 12.9716, longitude = 77.5946, locationSource = "GPS",
            evidencePath = "/ev/s1/ann_1.jpg", originalEvidencePath = null,
            reviewStatus = "DISMISSED"
        )
        val differentFrame = primary.copy(
            eventId = 4L, evidencePath = "/ev/s1/ann_2.jpg", originalEvidencePath = "/ev/s1/orig_2.jpg"
        )
        val differentSessionSamePath = primary.copy(eventId = 5L, sessionId = "s2")
        val blankPathEvent = primary.copy(eventId = 6L, evidencePath = " ", originalEvidencePath = "")

        val dao = FakeEventDao(listOf(primary, filteredOutSibling, annotatedSibling, differentFrame, differentSessionSamePath, blankPathEvent))
        val repo = RoadInspectionRepository(injectedEventDao = dao, injectedSessionDao = FakeSessionDao())
        val vm = MapViewModel(repo)
        vm.setDefectFilter(MapDefectFilter.POTHOLES)
        vm.setStatusFilter(MapStatusFilter.PENDING)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectHazard(primary)
        assertEquals(listOf(2L, 3L), vm.selectedRelatedEvents.value.map { it.eventId })

        // Sibling updates from Review propagate to selectedRelatedEvents
        repo.updateReview(2L, status = "CONFIRMED", reviewerClass = "Pothole (D40)", finalClassId = 3, reviewedAt = 2000L)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(
            "Pothole (D40)",
            vm.selectedRelatedEvents.value.first { it.eventId == 2L }.reviewerClass
        )

        // Clearing selection clears related events too
        vm.selectHazard(null)
        assertTrue(vm.selectedRelatedEvents.value.isEmpty())

        // Blank-path event matches nothing
        vm.selectHazard(blankPathEvent)
        assertTrue(vm.selectedRelatedEvents.value.isEmpty())
    }

    @Test
    fun selectHazard_exposesAndRefreshesPersistedReviewActionsForSelectedEventOnly() = runTest {
        val target = DetectionEventEntity(
            eventId = 10L, sessionId = "s1", capturedAt = 1000L, classId = 3, className = "Pothole",
            confidence = 0.9f, left = 10f, top = 10f, right = 80f, bottom = 80f,
            latitude = 12.9716, longitude = 77.5946, locationSource = "GPS", reviewStatus = "PENDING"
        )
        val other = target.copy(eventId = 11L)
        val dao = FakeEventDao(listOf(target, other))
        val actionDao = FakeReviewActionStoreDao()
        val repo = RoadInspectionRepository(injectedEventDao = dao, injectedSessionDao = FakeSessionDao(), injectedReviewActionDao = actionDao)
        val vm = MapViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectHazard(target)
        assertTrue(vm.selectedReviewActions.value.isEmpty())

        repo.updateReview(10L, status = "CONFIRMED", reviewerLabel = "Inspector-M", reviewedAt = 5000L)
        repo.updateReview(11L, status = "DISMISSED", reviewerLabel = "Other-Reviewer", reviewedAt = 6000L)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(10L), vm.selectedReviewActions.value.map { it.eventId })
        assertEquals("Inspector-M", vm.selectedReviewActions.value.single().reviewerLabel)

        vm.selectHazard(null)
        assertTrue(vm.selectedReviewActions.value.isEmpty())
    }
}
