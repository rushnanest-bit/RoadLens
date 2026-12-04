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
 * Unit tests for ReviewViewModel review actions, concurrency guards,
 * repository error handling, and AI field immutability.
 * Strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReviewViewModelActionsTest {

    private val testDispatcher = StandardTestDispatcher()

    private val initialEvent = DetectionEventEntity(
        eventId = 10L, sessionId = "s-act", capturedAt = 5000L, classId = 0, className = "Longitudinal Crack (D00)",
        confidence = 0.87f, left = 0f, top = 0f, right = 50f, bottom = 50f, reviewStatus = "PENDING"
    )

    private lateinit var eventDao: FakeReviewEventDao
    private lateinit var actionDao: FakeReviewActionStoreDao
    private lateinit var repo: RoadInspectionRepository
    private lateinit var vm: ReviewViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        eventDao = FakeReviewEventDao(listOf(initialEvent))
        actionDao = FakeReviewActionStoreDao()
        repo = RoadInspectionRepository(
            injectedSessionDao = FakeReviewSessionDao(listOf(ScanSessionEntity("s-act", "VAN-9", "Route-9", 4000L))),
            injectedEventDao = eventDao,
            injectedReviewActionDao = actionDao
        )
        vm = ReviewViewModel(repo)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun reviewActions_confirmDismissReopenRelabelSeverityAndNotes_delegateAndPreserveAiFields() = runTest {
        advanceUntilIdle()
        vm.selectEvent(10L)
        advanceUntilIdle()

        vm.relabelDetection(RoadDefectClass.POTHOLE)
        advanceUntilIdle()
        assertEquals(3, vm.uiState.value.selectedEvent?.finalClassId)
        assertEquals("Pothole (D40)", vm.uiState.value.selectedEvent?.reviewerClass)
        assertEquals("PENDING", vm.uiState.value.selectedEvent?.reviewStatus)

        vm.assignSeverity(DefectSeverity.HIGH)
        advanceUntilIdle()
        assertEquals("HIGH", vm.uiState.value.selectedEvent?.severity)

        vm.updateNotes("Deep edge pothole")
        advanceUntilIdle()
        assertEquals("Deep edge pothole", vm.uiState.value.selectedEvent?.notes)

        vm.confirmDetection()
        advanceUntilIdle()
        assertEquals("CONFIRMED", vm.uiState.value.selectedEvent?.reviewStatus)
        assertEquals("Deep edge pothole", vm.uiState.value.selectedEvent?.notes)

        vm.clearSeverity()
        advanceUntilIdle()
        assertNull(vm.uiState.value.selectedEvent?.severity)

        vm.clearNotes()
        advanceUntilIdle()
        assertNull(vm.uiState.value.selectedEvent?.notes)

        vm.dismissDetection()
        advanceUntilIdle()
        assertEquals("DISMISSED", vm.uiState.value.selectedEvent?.reviewStatus)

        vm.reopenDetection()
        advanceUntilIdle()
        val reopened = vm.uiState.value.selectedEvent!!
        assertEquals("PENDING", reopened.reviewStatus)
        assertEquals(0, reopened.classId)
        assertEquals("Longitudinal Crack (D00)", reopened.className)
        assertEquals(0.87f, reopened.confidence, 0.0001f)

        val actions = vm.uiState.value.auditHistory.map { it.action }
        assertTrue(actions.containsAll(listOf("RELABELLED", "SEVERITY_UPDATED", "NOTE_UPDATED", "CONFIRMED", "DISMISSED", "REOPENED")))
    }

    @Test
    fun concurrentSaveForSameEvent_isBlockedWhileInFlight_andFailureResetsIsSaving() = runTest {
        advanceUntilIdle()
        vm.selectEvent(10L)
        advanceUntilIdle()

        val gate = CompletableDeferred<Unit>()
        eventDao.updateGate = gate
        vm.confirmDetection()
        assertTrue(vm.uiState.value.isSaving)

        // Second save for same event while in flight must be ignored
        vm.dismissDetection()
        gate.complete(Unit)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isSaving)
        assertEquals(1, eventDao.updateCallsCount)
        assertEquals("CONFIRMED", vm.uiState.value.selectedEvent?.reviewStatus)

        // Repository exception resets isSaving and exposes errorMessage
        eventDao.failOnUpdate = true
        vm.reopenDetection()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isSaving)
        assertNotNull(vm.uiState.value.errorMessage)
        assertEquals("CONFIRMED", vm.uiState.value.selectedEvent?.reviewStatus)

        vm.clearMessages()
        assertNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun actionWithoutSelection_setsErrorMessageWithoutSaving() = runTest {
        advanceUntilIdle()
        vm.confirmDetection()
        assertFalse(vm.uiState.value.isSaving)
        assertEquals("No detection selected.", vm.uiState.value.errorMessage)
    }

    @Test
    fun retryQueueLoad_recoversFromTransientLoadErrorAndClearsErrorMessage() = runTest {
        val failingDao = FakeReviewEventDao(listOf(initialEvent)).apply { failOnGetAllEvents = true }
        val failingRepo = RoadInspectionRepository(
            injectedSessionDao = FakeReviewSessionDao(),
            injectedEventDao = failingDao,
            injectedReviewActionDao = actionDao
        )
        val retryVm = ReviewViewModel(failingRepo)
        advanceUntilIdle()

        assertEquals("Simulated queue load failure", retryVm.uiState.value.errorMessage)
        assertFalse(retryVm.uiState.value.isQueueLoading)

        failingDao.failOnGetAllEvents = false
        retryVm.retryQueueLoad()
        advanceUntilIdle()

        assertNull(retryVm.uiState.value.errorMessage)
        assertFalse(retryVm.uiState.value.isQueueLoading)
        assertEquals(1, retryVm.uiState.value.pendingCount)
        assertEquals(listOf(10L), retryVm.uiState.value.queue.map { it.eventId })
    }

    @Test
    fun stage2b_revertToOriginalClass_andNoOpUpdates_avoidDuplicateAuditEntries() = runTest {
        advanceUntilIdle()
        vm.selectEvent(10L)
        advanceUntilIdle()

        // Whitespace-only note on null notes is a no-op
        vm.updateNotes("   ")
        advanceUntilIdle()
        assertEquals(0, vm.uiState.value.auditHistory.size)

        // Relabel to POTHOLE, then revert back to original LONGITUDINAL_CRACK
        vm.relabelDetection(RoadDefectClass.POTHOLE)
        advanceUntilIdle()
        vm.relabelDetection(RoadDefectClass.POTHOLE) // duplicate class -> no-op
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.auditHistory.size)

        vm.relabelDetection(RoadDefectClass.LONGITUDINAL_CRACK)
        advanceUntilIdle()
        val reverted = vm.uiState.value.selectedEvent!!
        assertEquals(0, reverted.finalClassId)
        assertEquals("Longitudinal Crack (D00)", reverted.reviewerClass)
        assertEquals(0, reverted.classId)
        assertEquals(0.87f, reverted.confidence, 0.0001f)
        assertEquals(2, vm.uiState.value.auditHistory.count { it.action == "RELABELLED" })
    }
}
