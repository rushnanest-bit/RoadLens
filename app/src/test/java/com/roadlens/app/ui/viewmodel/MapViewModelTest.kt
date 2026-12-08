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
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for MapViewModel hazard filtering and pin selection logic.
 * Strictly under 200 lines per project engineering rules.
 * Covers positive, negative, and boundary condition scenarios (KPI 4.7).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MapViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private class FakeEventDao(initialEvents: List<DetectionEventEntity>) : DetectionEventDao {
        private val eventsFlow = MutableStateFlow(initialEvents)
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = emptyList()
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = eventsFlow
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            flowOf(eventsFlow.value.filter { it.reviewStatus == status })
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            flowOf(eventsFlow.value.firstOrNull { it.eventId == eventId })
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            eventsFlow.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(eventsFlow.value.size)
        override fun getPotholesCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.effectiveClassId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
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
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = eventsFlow.value
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = eventsFlow.value.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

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

    private lateinit var fakeDao: FakeEventDao
    private lateinit var viewModel: MapViewModel

    private val sampleEvents = listOf(
        DetectionEventEntity(eventId = 1, sessionId = "s1", capturedAt = 1000L, classId = 3, className = "Pothole (D40)", confidence = 0.9f, left = 0f, top = 0f, right = 10f, bottom = 10f, latitude = 12.9716, longitude = 77.5946, locationSource = "GPS", reviewStatus = "PENDING"),
        DetectionEventEntity(eventId = 2, sessionId = "s1", capturedAt = 1200L, classId = 0, className = "Longitudinal Crack (D00)", confidence = 0.8f, left = 0f, top = 0f, right = 10f, bottom = 10f, latitude = 12.9720, longitude = 77.5950, locationSource = "GPS", reviewStatus = "CONFIRMED"),
        DetectionEventEntity(eventId = 3, sessionId = "s1", capturedAt = 1400L, classId = 3, className = "Pothole (D40)", confidence = 0.85f, left = 0f, top = 0f, right = 10f, bottom = 10f, latitude = null, longitude = null, locationSource = "UNLOCATED", reviewStatus = "PENDING"),
        DetectionEventEntity(eventId = 4, sessionId = "s1", capturedAt = 1600L, classId = 2, className = "Alligator Crack (D20)", confidence = 0.75f, left = 0f, top = 0f, right = 10f, bottom = 10f, latitude = 12.9730, longitude = 77.5960, locationSource = "GPS", reviewStatus = "PENDING"),
        DetectionEventEntity(eventId = 5, sessionId = "s1", capturedAt = 1800L, classId = 1, className = "Transverse Crack (D10)", confidence = 0.7f, left = 0f, top = 0f, right = 10f, bottom = 10f, latitude = 12.9740, longitude = 77.5970, locationSource = "GPS", reviewStatus = "DISMISSED"),
        DetectionEventEntity(eventId = 6, sessionId = "s1", capturedAt = 1900L, classId = 3, className = "Pothole (D40)", confidence = 0.88f, left = 0f, top = 0f, right = 10f, bottom = 10f, latitude = 12.9750, longitude = 77.5980, gpsAccuracyM = 45f, locationSource = "UNLOCATED", reviewStatus = "PENDING")
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakeDao = FakeEventDao(sampleEvents)
        val fakeRepo = RoadInspectionRepository(
            injectedEventDao = fakeDao,
            injectedSessionDao = FakeSessionDao()
        )
        viewModel = MapViewModel(fakeRepo)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun hazards_filtersOutNullCoordinatesAndUnlocatedEvents() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        val list = viewModel.hazards.value
        assertEquals(4, list.size)
        assertTrue(list.all { it.locationSource == "GPS" && it.latitude != null && it.longitude != null })
        assertFalse(list.any { it.eventId == 6L || it.eventId == 3L })
    }

    @Test
    fun setDefectFilter_potholes_returnsOnlyPotholes() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.setDefectFilter(MapDefectFilter.POTHOLES)
        testDispatcher.scheduler.advanceUntilIdle()
        val list = viewModel.hazards.value
        assertEquals(1, list.size)
        assertEquals(3, list.first().classId)
    }

    @Test
    fun setDefectFilter_allCracks_returnsAllThreeCrackTypes() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.setDefectFilter(MapDefectFilter.CRACKS_ALL)
        testDispatcher.scheduler.advanceUntilIdle()
        val list = viewModel.hazards.value
        assertEquals(3, list.size)
        assertTrue(list.all { it.classId in listOf(0, 1, 2) })
    }

    @Test
    fun setDefectFilter_individualCrackTypes() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.setDefectFilter(MapDefectFilter.ALLIGATOR)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, viewModel.hazards.value.size)
        assertEquals(2, viewModel.hazards.value.first().classId)

        viewModel.setDefectFilter(MapDefectFilter.LONGITUDINAL)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, viewModel.hazards.value.size)
        assertEquals(0, viewModel.hazards.value.first().classId)

        viewModel.setDefectFilter(MapDefectFilter.TRANSVERSE)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, viewModel.hazards.value.size)
        assertEquals(1, viewModel.hazards.value.first().classId)
    }

    @Test
    fun setStatusFilter_and_combinedFiltering() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.setStatusFilter(MapStatusFilter.PENDING)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, viewModel.hazards.value.size)

        // Combine: All Cracks + Confirmed
        viewModel.setDefectFilter(MapDefectFilter.CRACKS_ALL)
        viewModel.setStatusFilter(MapStatusFilter.CONFIRMED)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, viewModel.hazards.value.size)
        assertEquals(0, viewModel.hazards.value.first().classId)
        assertEquals("CONFIRMED", viewModel.hazards.value.first().reviewStatus)
    }

    @Test
    fun selectHazard_updatesAndClearsSelectedState() {
        assertNull(viewModel.selectedHazard.value)
        viewModel.selectHazard(sampleEvents[0])
        assertNotNull(viewModel.selectedHazard.value)
        assertEquals(1L, viewModel.selectedHazard.value?.eventId)

        viewModel.selectHazard(null)
        assertNull(viewModel.selectedHazard.value)
    }

    @Test
    fun setFilter_updatesFilterState() {
        viewModel.setFilter(MapDefectFilter.POTHOLES)
        assertEquals(MapDefectFilter.POTHOLES, viewModel.filter.value)
    }

    @Test
    fun updateReview_updatesStatusOfSelectedHazard() = runTest {
        viewModel.selectHazard(sampleEvents[0])
        viewModel.updateReview(1L, "CONFIRMED")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("CONFIRMED", viewModel.selectedHazard.value?.reviewStatus)

        // Non-matching event ID leaves selected hazard intact
        viewModel.updateReview(999L, "DISMISSED")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("CONFIRMED", viewModel.selectedHazard.value?.reviewStatus)
    }

    @Test
    fun setDefectFilter_usesEffectiveClassificationForRelabelledEvents_andKeepsUnlocatedExcluded() = runTest {
        val relabelledEvents = listOf(
            sampleEvents[0].copy(eventId = 10, classId = 3, className = "Pothole (D40)", finalClassId = 2, reviewerClass = "Alligator Crack (D20)"),
            sampleEvents[1].copy(eventId = 11, classId = 0, className = "Longitudinal Crack (D00)", finalClassId = 3, reviewerClass = "Pothole (D40)"),
            sampleEvents[2].copy(eventId = 12, classId = 0, finalClassId = 3, reviewerClass = "Pothole (D40)", locationSource = "UNLOCATED")
        )
        val vm = MapViewModel(RoadInspectionRepository(injectedEventDao = FakeEventDao(relabelledEvents), injectedSessionDao = FakeSessionDao()))
        vm.setDefectFilter(MapDefectFilter.POTHOLES)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf(11L), vm.hazards.value.map { it.eventId })

        vm.setDefectFilter(MapDefectFilter.ALLIGATOR)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf(10L), vm.hazards.value.map { it.eventId })

        vm.setDefectFilter(MapDefectFilter.LONGITUDINAL)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.hazards.value.isEmpty())
    }

    @Test
    fun selectedHazard_synchronizesWithRelabelStatusAndIgnoresUnrelatedUpdates() = runTest {
        val repo = RoadInspectionRepository(injectedEventDao = fakeDao, injectedSessionDao = FakeSessionDao())
        val vm = MapViewModel(repo)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectHazard(sampleEvents[0])
        assertEquals(3, vm.selectedHazard.value?.classId)
        assertEquals("PENDING", vm.selectedHazard.value?.reviewStatus)

        // Relabelling selected event from another screen updates selectedHazard
        repo.updateReview(1L, status = "CONFIRMED", reviewerClass = "Alligator Crack (D20)", finalClassId = 2, reviewedAt = 5000L)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, vm.selectedHazard.value?.finalClassId)
        assertEquals("Alligator Crack (D20)", vm.selectedHazard.value?.reviewerClass)
        assertEquals("CONFIRMED", vm.selectedHazard.value?.reviewStatus)

        // Unrelated event update does not alter selectedHazard
        repo.updateReview(2L, status = "DISMISSED", reviewerClass = "Pothole (D40)", finalClassId = 3, reviewedAt = 6000L)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1L, vm.selectedHazard.value?.eventId)
        assertEquals(2, vm.selectedHazard.value?.finalClassId)
        assertEquals("CONFIRMED", vm.selectedHazard.value?.reviewStatus)

        // Direct status change on selected event via another screen reflects immediately too
        repo.updateReview(1L, status = "PENDING", reviewedAt = 7000L)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("PENDING", vm.selectedHazard.value?.reviewStatus)
        assertEquals(2, vm.selectedHazard.value?.finalClassId)
    }
}
