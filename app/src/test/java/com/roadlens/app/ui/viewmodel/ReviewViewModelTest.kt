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
 * Unit tests for ReviewViewModel queue loading, filtering, selection, sibling resolution,
 * reactive updates, deleted-event handling, and rapid selection switching.
 * Strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReviewViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private val sess1 = ScanSessionEntity("s1", "KA-01-AA-1111", "Outer Ring", 1000L, startLocation = "Depot")
    private val sess2 = ScanSessionEntity("s2", "KA-02-BB-2222", "NH-44", 2000L, startLocation = "Hub")

    private val evPendingRelabelled = DetectionEventEntity(
        eventId = 1L, sessionId = "s1", capturedAt = 1000L, classId = 0, className = "Longitudinal Crack (D00)",
        confidence = 0.85f, left = 10f, top = 10f, right = 80f, bottom = 80f,
        reviewStatus = "PENDING", finalClassId = 3, reviewerClass = "Pothole (D40)", severity = "HIGH",
        evidencePath = "/ev/s1/ann1.jpg", originalEvidencePath = "/ev/s1/orig1.jpg"
    )
    private val evPendingSibling = DetectionEventEntity(
        eventId = 2L, sessionId = "s1", capturedAt = 1000L, classId = 2, className = "Alligator Crack (D20)",
        confidence = 0.78f, left = 120f, top = 20f, right = 220f, bottom = 120f,
        reviewStatus = "PENDING", evidencePath = "/ev/s1/ann1.jpg", originalEvidencePath = "/ev/s1/orig1.jpg"
    )
    private val evConfirmed = DetectionEventEntity(
        eventId = 3L, sessionId = "s2", capturedAt = 2500L, classId = 1, className = "Transverse Crack (D10)",
        confidence = 0.90f, left = 20f, top = 20f, right = 90f, bottom = 90f,
        reviewStatus = "CONFIRMED", severity = "CRITICAL",
        evidencePath = "/ev/s2/ann2.jpg", originalEvidencePath = "/ev/s1/orig1.jpg" // different session!
    )
    private val evDismissedNoEvidence = DetectionEventEntity(
        eventId = 4L, sessionId = "s1", capturedAt = 3000L, classId = 3, className = "Pothole (D40)",
        confidence = 0.62f, left = 5f, top = 5f, right = 45f, bottom = 45f, reviewStatus = "DISMISSED"
    )
    private val evOtherNoEvidence = DetectionEventEntity(
        eventId = 5L, sessionId = "s1", capturedAt = 3500L, classId = 0, className = "Longitudinal Crack (D00)",
        confidence = 0.71f, left = 15f, top = 15f, right = 55f, bottom = 55f, reviewStatus = "PENDING"
    )

    private lateinit var sessionDao: FakeReviewSessionDao
    private lateinit var eventDao: FakeReviewEventDao
    private lateinit var actionDao: FakeReviewActionStoreDao
    private lateinit var repo: RoadInspectionRepository
    private lateinit var vm: ReviewViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        sessionDao = FakeReviewSessionDao(listOf(sess1, sess2))
        eventDao = FakeReviewEventDao(listOf(evPendingRelabelled, evPendingSibling, evConfirmed, evDismissedNoEvidence, evOtherNoEvidence))
        actionDao = FakeReviewActionStoreDao()
        repo = RoadInspectionRepository(injectedSessionDao = sessionDao, injectedEventDao = eventDao, injectedReviewActionDao = actionDao)
        vm = ReviewViewModel(repo)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun queueAndFilters_defaultPending_counts_effectiveClass_severity_andEmptyQueue() = runTest {
        advanceUntilIdle()
        val initial = vm.uiState.value
        assertFalse(initial.isQueueLoading)
        assertEquals(ReviewFilter.PENDING, initial.statusFilter)
        assertEquals(3, initial.pendingCount)
        assertEquals(1, initial.confirmedCount)
        assertEquals(1, initial.dismissedCount)
        assertEquals(listOf(5L, 2L, 1L), initial.queue.map { it.eventId })

        // Effective classification filter: POTHOLE returns relabelled crack->pothole (event 1), not crack filter
        vm.setClassFilter(RoadDefectClass.POTHOLE)
        advanceUntilIdle()
        assertEquals(listOf(1L), vm.uiState.value.queue.map { it.eventId })

        vm.setClassFilter(RoadDefectClass.LONGITUDINAL_CRACK)
        advanceUntilIdle()
        assertEquals(listOf(5L), vm.uiState.value.queue.map { it.eventId })

        // Switch to CONFIRMED + CRITICAL severity
        vm.setStatusFilter(ReviewFilter.CONFIRMED)
        vm.setClassFilter(null)
        vm.setSeverityFilter(DefectSeverity.CRITICAL)
        advanceUntilIdle()
        assertEquals(listOf(3L), vm.uiState.value.queue.map { it.eventId })

        // DISMISSED and ALL keep dismissed detections accessible
        vm.clearFilters()
        vm.setStatusFilter(ReviewFilter.DISMISSED)
        advanceUntilIdle()
        assertEquals(listOf(4L), vm.uiState.value.queue.map { it.eventId })

        vm.setStatusFilter(ReviewFilter.ALL)
        advanceUntilIdle()
        assertEquals(listOf(5L, 4L, 3L, 2L, 1L), vm.uiState.value.queue.map { it.eventId })

        // Empty queue scenario
        val emptyVm = ReviewViewModel(RoadInspectionRepository(injectedSessionDao = sessionDao, injectedEventDao = FakeReviewEventDao(emptyList()), injectedReviewActionDao = actionDao))
        advanceUntilIdle()
        assertTrue(emptyVm.uiState.value.queue.isEmpty())
        assertFalse(emptyVm.uiState.value.isQueueLoading)
    }

    @Test
    fun selection_loadsSessionSiblingsWithoutCrossSessionOrMissingPathLeakage_andClearsCleanly() = runTest {
        advanceUntilIdle()
        vm.selectEvent(1L)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(1L, state.selectedEvent?.eventId)
        assertEquals("KA-01-AA-1111", state.selectedSession?.vehicleLabel)
        // Siblings: includes event 1 and same-session sibling event 2; excludes event 3 (different session) & no-evidence rows
        assertEquals(listOf(1L, 2L), state.sameFrameDetections.map { it.eventId })
        assertEquals(2, state.sameFrameDetections.distinctBy { it.eventId }.size)
        assertFalse(state.isDetailLoading)
        assertFalse(state.isAuditLoading)

        // Missing evidence path does not group unrelated missing-path rows
        vm.selectEvent(5L)
        advanceUntilIdle()
        assertEquals(listOf(5L), vm.uiState.value.sameFrameDetections.map { it.eventId })

        vm.clearSelection()
        assertNull(vm.uiState.value.selectedEvent)
        assertNull(vm.uiState.value.selectedSession)
        assertTrue(vm.uiState.value.sameFrameDetections.isEmpty())
    }

    @Test
    fun selection_reactsToUpdates_ignoresUnrelated_clearsOnDelete_andDropsStaleRapidSwitch() = runTest {
        advanceUntilIdle()
        vm.selectEvent(1L)
        advanceUntilIdle()

        // Unrelated event update keeps event 1 selected
        repo.updateReview(5L, status = "CONFIRMED")
        advanceUntilIdle()
        assertEquals(1L, vm.uiState.value.selectedEvent?.eventId)
        assertEquals(2, vm.uiState.value.pendingCount)

        // Repository update on selected event updates selectedEvent & reactive auditHistory
        repo.updateReview(1L, status = "CONFIRMED", notes = "Checked externally")
        advanceUntilIdle()
        assertEquals("CONFIRMED", vm.uiState.value.selectedEvent?.reviewStatus)
        assertEquals("Checked externally", vm.uiState.value.selectedEvent?.notes)
        assertEquals(listOf("NOTE_UPDATED", "CONFIRMED"), vm.uiState.value.auditHistory.map { it.action })

        // Deleting selected event clears selection cleanly
        eventDao.deleteEventById(1L)
        advanceUntilIdle()
        assertNull(vm.uiState.value.selectedEvent)
        assertNull(vm.uiState.value.selectedSession)
        assertFalse(vm.uiState.value.isDetailLoading)

        // Rapid selection switching cancels slow in-flight lookup for event 2 and lands on event 3
        val gate = CompletableDeferred<Unit>()
        sessionDao.sessionLookupGate = gate
        vm.selectEvent(2L)
        vm.selectEvent(3L)
        gate.complete(Unit)
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.selectedEvent)
        assertEquals(3L, vm.uiState.value.selectedEvent?.eventId)
        assertEquals("s2", vm.uiState.value.selectedSession?.sessionId)
    }
}
