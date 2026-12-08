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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for MapViewModel optimistic review rollback, invalid-status guarding,
 * and pending optimistic status cleanup.
 * Strictly under 160 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MapViewModelRollbackTest {

    private val testDispatcher = StandardTestDispatcher()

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

    private class FailingCapableEventDao(initial: List<DetectionEventEntity>) : DetectionEventDao {
        val eventsFlow = MutableStateFlow(initial)
        var failOnUpdate = false

        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = emptyList()
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = eventsFlow
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            eventsFlow.map { l -> l.filter { it.reviewStatus == status } }
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            eventsFlow.map { l -> l.firstOrNull { it.eventId == eventId } }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            eventsFlow.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(eventsFlow.value.size)
        override fun getPotholesCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.effectiveClassId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long
        ) {
            if (failOnUpdate) throw IllegalStateException("Simulated DB write failure")
            eventsFlow.value = eventsFlow.value.map {
                if (it.eventId == eventId) it.copy(reviewStatus = status, finalClassId = finalClassId, reviewerClass = reviewerClass, notes = notes, reviewedAt = reviewedAt) else it
            }
        }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = eventsFlow.value
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = eventsFlow.value.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private val event = DetectionEventEntity(
        eventId = 1L, sessionId = "s1", capturedAt = 1000L, classId = 3, className = "Pothole (D40)",
        confidence = 0.9f, left = 0f, top = 0f, right = 10f, bottom = 10f,
        latitude = 12.97, longitude = 77.59, locationSource = "GPS", reviewStatus = "PENDING"
    )

    private lateinit var dao: FailingCapableEventDao
    private lateinit var repo: RoadInspectionRepository
    private lateinit var viewModel: MapViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        dao = FailingCapableEventDao(listOf(event))
        repo = RoadInspectionRepository(injectedSessionDao = FakeSessionDao(), injectedEventDao = dao)
        viewModel = MapViewModel(repo)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun updateReview_invalidStatus_doesNotApplyOptimisticStateOrCallRepository() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.selectHazard(event)

        viewModel.updateReview(1L, "NOT_A_STATUS")
        assertEquals("PENDING", viewModel.selectedHazard.value?.reviewStatus)

        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("PENDING", viewModel.selectedHazard.value?.reviewStatus)
        assertEquals("PENDING", dao.getEventById(1L)?.reviewStatus)
    }

    @Test
    fun updateReview_onRepositoryFailure_restoresPreviousStateAndCleansPendingOptimisticStatus() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.selectHazard(event)
        dao.failOnUpdate = true

        viewModel.updateReview(1L, "CONFIRMED")
        assertEquals("CONFIRMED", viewModel.selectedHazard.value?.reviewStatus)

        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("PENDING", viewModel.selectedHazard.value?.reviewStatus)

        // Verify pendingOptimisticStatuses was cleaned up: external DB change to DISMISSED propagates cleanly
        dao.failOnUpdate = false
        repo.updateReview(1L, "DISMISSED")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("DISMISSED", viewModel.selectedHazard.value?.reviewStatus)
    }

    @Test
    fun updateReview_lowercaseCanonicalStatus_reconcilesWithPersistedEvent() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.selectHazard(event)

        viewModel.updateReview(1L, "confirmed")
        assertEquals("CONFIRMED", viewModel.selectedHazard.value?.reviewStatus)

        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("CONFIRMED", viewModel.selectedHazard.value?.reviewStatus)
        assertEquals("CONFIRMED", dao.getEventById(1L)?.reviewStatus)
    }
}
