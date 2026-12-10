package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.RoadDefectClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReviewViewModelNavigationTest {

    private val testDispatcher = StandardTestDispatcher()
    private val sess = ScanSessionEntity("s-nav", "Truck-7", "NH-44", 1000L)
    private val sessSlow = ScanSessionEntity("s-slow", "Truck-8", "Ring Rd", 1500L)

    private val pending1 = DetectionEventEntity(
        eventId = 10L, sessionId = "s-nav", capturedAt = 1000L, classId = 0,
        className = "Longitudinal Crack (D00)", confidence = 0.82f,
        left = 10f, top = 10f, right = 50f, bottom = 50f, reviewStatus = "PENDING"
    )
    private val pending2 = DetectionEventEntity(
        eventId = 20L, sessionId = "s-slow", capturedAt = 2000L, classId = 1,
        className = "Transverse Crack (D10)", confidence = 0.91f,
        left = 20f, top = 20f, right = 60f, bottom = 60f, reviewStatus = "PENDING"
    )
    private val confirmed3 = DetectionEventEntity(
        eventId = 30L, sessionId = "s-nav", capturedAt = 3000L, classId = 3,
        className = "Pothole (D40)", confidence = 0.95f,
        left = 30f, top = 30f, right = 90f, bottom = 90f, reviewStatus = "CONFIRMED"
    )

    private lateinit var sessionDao: FakeReviewSessionDao
    private lateinit var eventDao: FakeReviewEventDao
    private lateinit var repo: RoadInspectionRepository
    private lateinit var vm: ReviewViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        sessionDao = FakeReviewSessionDao(listOf(sess, sessSlow))
        eventDao = FakeReviewEventDao(listOf(pending1, pending2, confirmed3))
        repo = RoadInspectionRepository(
            injectedSessionDao = sessionDao,
            injectedEventDao = eventDao,
            injectedReviewActionDao = FakeReviewActionStoreDao()
        )
        vm = ReviewViewModel(repo)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun openDefectForReview_selectsExactEventAmongOthersAndPreservesExistingFilters() = runTest {
        vm.setStatusFilter(ReviewFilter.CONFIRMED)
        vm.setClassFilter(RoadDefectClass.POTHOLE)
        vm.setSeverityFilter(DefectSeverity.CRITICAL)
        advanceUntilIdle()

        vm.openDefectForReview(20L)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(20L, state.selectedEvent?.eventId)
        assertEquals("Transverse Crack (D10)", state.selectedEvent?.className)
        assertNull(state.feedbackMessage)
        assertNull(state.errorMessage)
        assertEquals(ReviewFilter.CONFIRMED, state.statusFilter)
        assertEquals(RoadDefectClass.POTHOLE, state.classFilter)
        assertEquals(DefectSeverity.CRITICAL, state.severityFilter)
    }

    @Test
    fun openDefectForReview_nonPendingEvent_surfacesNoticeWithoutPendingAction() = runTest {
        advanceUntilIdle()

        vm.openDefectForReview(30L)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(30L, state.selectedEvent?.eventId)
        assertEquals("CONFIRMED", state.selectedEvent?.reviewStatus)
        assertTrue(state.feedbackMessage?.contains("already Confirmed") == true)
        assertNull(state.errorMessage)
    }

    @Test
    fun openDefectForReview_missingEvent_clearsSelectionAndShowsAvailabilityMessage() = runTest {
        advanceUntilIdle()

        vm.openDefectForReview(999L)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertNull(state.selectedEvent)
        assertFalse(state.isDetailLoading)
        assertTrue(state.feedbackMessage?.contains("no longer available") == true)
        assertNull(state.errorMessage)
    }

    @Test
    fun clearSelection_clearsSuccessAndErrorFeedbackAfterClosingDetail() = runTest {
        advanceUntilIdle()
        vm.selectEvent(10L)
        advanceUntilIdle()

        vm.confirmDetection()
        advanceUntilIdle()
        assertEquals("Detection confirmed.", vm.uiState.value.feedbackMessage)

        vm.clearSelection()
        advanceUntilIdle()
        val afterClose = vm.uiState.value
        assertNull(afterClose.selectedEvent)
        assertFalse(afterClose.isDetailLoading)
        assertNull(afterClose.feedbackMessage)
        assertNull(afterClose.errorMessage)
    }

    @Test
    fun switchingSelectionFromAToB_clearsPreviousEventImmediatelyWhileLoadingB() = runTest {
        advanceUntilIdle()
        vm.selectEvent(10L)
        advanceUntilIdle()
        assertEquals(10L, vm.uiState.value.selectedEvent?.eventId)

        val gateB = CompletableDeferred<Unit>()
        sessionDao.perSessionGates["s-slow"] = gateB
        vm.openDefectForReview(20L)
        runCurrent()

        val loadingState = vm.uiState.value
        assertNull(loadingState.selectedEvent)
        assertNull(loadingState.selectedSession)
        assertTrue(loadingState.sameFrameDetections.isEmpty())
        assertTrue(loadingState.auditHistory.isEmpty())
        assertTrue(loadingState.isDetailLoading)

        gateB.complete(Unit)
        advanceUntilIdle()

        val loadedState = vm.uiState.value
        assertEquals(20L, loadedState.selectedEvent?.eventId)
        assertEquals("s-slow", loadedState.selectedSession?.sessionId)
        assertFalse(loadedState.isDetailLoading)
    }

    @Test
    fun switchingFromSelectedEventToMissingEvent_clearsSelectionAndResolvesLoadingState() = runTest {
        advanceUntilIdle()
        vm.selectEvent(10L)
        advanceUntilIdle()
        assertEquals(10L, vm.uiState.value.selectedEvent?.eventId)

        vm.openDefectForReview(999L)
        runCurrent()
        assertNull(vm.uiState.value.selectedEvent)

        advanceUntilIdle()
        val state = vm.uiState.value
        assertNull(state.selectedEvent)
        assertFalse(state.isDetailLoading)
        assertFalse(state.isAuditLoading)
        assertTrue(state.feedbackMessage?.contains("no longer available") == true)
        assertNull(state.errorMessage)
    }

    @Test
    fun rapidConsecutiveSelections_cannotAllowStaleAsyncResultToOverwriteLatestSelection() = runTest {
        advanceUntilIdle()
        val slowGate = CompletableDeferred<Unit>()
        sessionDao.perSessionGates["s-slow"] = slowGate

        vm.openDefectForReview(20L)
        runCurrent()
        assertNull(vm.uiState.value.selectedEvent)
        assertTrue(vm.uiState.value.isDetailLoading)

        // Rapidly switch to 30L before 20L completes
        vm.openDefectForReview(30L)
        advanceUntilIdle()
        assertEquals(30L, vm.uiState.value.selectedEvent?.eventId)
        assertFalse(vm.uiState.value.isDetailLoading)
        assertTrue(vm.uiState.value.feedbackMessage?.contains("already Confirmed") == true)

        // Completing slow lookup for stale 20L must not overwrite 30L
        slowGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(30L, vm.uiState.value.selectedEvent?.eventId)
        assertEquals("s-nav", vm.uiState.value.selectedSession?.sessionId)
        assertFalse(vm.uiState.value.isDetailLoading)
        assertTrue(vm.uiState.value.feedbackMessage?.contains("already Confirmed") == true)
    }
}
