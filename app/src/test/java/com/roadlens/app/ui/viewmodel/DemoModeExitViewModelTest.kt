package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class DemoModeExitViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = kotlinx.coroutines.Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = kotlinx.coroutines.Dispatchers.resetMain()

    private fun TestScope.newManager(): DemoSessionManager {
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir = tempFolder.newFolder("dm_exit_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val liveRepo = RoadInspectionRepository(injectedSessionDao = ControllableSessionDao(), injectedEventDao = EmptyEventDao())
        return DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = object : EvidenceStorage {
                override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
                override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
                override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
            },
            demoEvidenceRootDir = demoRoot,
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 500L
        )
    }

    @Test
    fun idleExit_transitionsToLiveWithoutExitNotice() = runTest {
        val manager = newManager()
        val vm = DemoModeViewModel(manager)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val demoGen = manager.currentContext.generationId

        val job = vm.requestExitDemoMode(expectedGenerationId = demoGen, stopAndAwaitDrain = null)
        job.join()

        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertFalse(vm.uiState.value.isDemo)
        assertFalse(vm.uiState.value.isTransitioning)
        assertFalse(vm.uiState.value.isStoppingScan)
        assertNull(vm.uiState.value.exitNotice)
        assertNull(vm.uiState.value.transitionMessage)
    }

    @Test
    fun activeScanCleanDrain_transitionsToLiveWithoutExitNotice() = runTest {
        val manager = newManager()
        val vm = DemoModeViewModel(manager)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val demoGen = manager.currentContext.generationId
        val token = manager.tryAcquireScanAdmission()!!

        val job = vm.requestExitDemoMode(expectedGenerationId = demoGen) {
            token.close()
            ScanDrainResult.Drained(DrainAggregateSnapshot(demoGen, hasPersistenceFailure = false, contributedAttemptCount = 1))
        }
        job.join()

        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertFalse(vm.uiState.value.isStoppingScan)
        assertNull(vm.uiState.value.exitNotice)
    }

    @Test
    fun activeScanPersistenceFailure_drainsAndExitsWithLiveExitNotice() = runTest {
        val manager = newManager()
        val vm = DemoModeViewModel(manager)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val demoGen = manager.currentContext.generationId
        val token = manager.tryAcquireScanAdmission()!!

        val job = vm.requestExitDemoMode(expectedGenerationId = demoGen) {
            token.close()
            ScanDrainResult.Drained(DrainAggregateSnapshot(demoGen, hasPersistenceFailure = true, contributedAttemptCount = 1))
        }
        job.join()

        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertNotNull(vm.uiState.value.exitNotice)
        assertTrue(vm.uiState.value.exitNotice!!.contains("could not be saved"))

        vm.clearExitNotice()
        assertNull(vm.uiState.value.exitNotice)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        assertNull(vm.uiState.value.exitNotice)
    }

    @Test
    fun stopFailure_andDrainTimeout_preserveDemoAndActiveScanToken() = runTest {
        val manager = newManager()
        val vm = DemoModeViewModel(manager)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val demoGen = manager.currentContext.generationId
        val token = manager.tryAcquireScanAdmission()!!

        // 1. StopRequestFailed
        vm.requestExitDemoMode(expectedGenerationId = demoGen) {
            ScanDrainResult.StopRequestFailed("Simulated stop failure")
        }.join()
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
        assertEquals("Simulated stop failure", vm.uiState.value.transitionMessage)
        assertTrue(manager.hasActiveScan())

        // 2. DrainTimedOut
        vm.requestExitDemoMode(expectedGenerationId = demoGen) {
            ScanDrainResult.DrainTimedOut("Simulated drain timeout")
        }.join()
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
        assertEquals("Simulated drain timeout", vm.uiState.value.transitionMessage)
        assertTrue(manager.hasActiveScan())
        assertFalse(vm.uiState.value.isTransitioning)
        assertFalse(vm.uiState.value.isStoppingScan)

        token.close()
        vm.requestExitDemoMode(expectedGenerationId = demoGen, stopAndAwaitDrain = null).join()
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
    }

    @Test
    fun cancellationDuringDrain_clearsFlagsWithoutExitingOrReleasingToken() = runTest {
        val manager = newManager()
        val vm = DemoModeViewModel(manager)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val demoGen = manager.currentContext.generationId
        val token = manager.tryAcquireScanAdmission()!!
        val gate = CompletableDeferred<Unit>()

        val job = vm.requestExitDemoMode(expectedGenerationId = demoGen) {
            gate.await()
            ScanDrainResult.Drained(DrainAggregateSnapshot(demoGen, false, 1))
        }
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.isTransitioning)
        assertTrue(vm.uiState.value.isStoppingScan)

        job.cancel()
        job.join()

        assertFalse(vm.uiState.value.isTransitioning)
        assertFalse(vm.uiState.value.isStoppingScan)
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
        assertTrue(manager.hasActiveScan())

        token.close()
        vm.requestExitDemoMode(expectedGenerationId = demoGen, stopAndAwaitDrain = null).join()
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
    }

    @Test
    fun concurrentExitRequestsRejectedWithoutDuplicateStop_andStaleGenerationLeavesNewerDemoIntact() = runTest {
        val manager = newManager()
        val vm = DemoModeViewModel(manager)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val firstGen = manager.currentContext.generationId

        val drainEntered = CompletableDeferred<Unit>()
        val releaseDrain = CompletableDeferred<Unit>()
        var stopCount = 0

        val firstExit = vm.requestExitDemoMode(expectedGenerationId = firstGen) {
            stopCount += 1
            drainEntered.complete(Unit)
            releaseDrain.await()
            ScanDrainResult.Drained(DrainAggregateSnapshot(firstGen, false, 1))
        }
        drainEntered.await()

        // Concurrent requestExitDemoMode and exitDemoMode must not run a duplicate stop
        vm.requestExitDemoMode(expectedGenerationId = firstGen) {
            stopCount += 1
            ScanDrainResult.Drained(DrainAggregateSnapshot(firstGen, false, 1))
        }
        assertNull(vm.exitDemoMode())
        assertEquals("A mode change is already in progress.", vm.uiState.value.transitionMessage)
        assertEquals(1, stopCount)

        releaseDrain.complete(Unit)
        firstExit.join()
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertNull(vm.uiState.value.transitionMessage)

        // Enter a newer Demo generation and attempt stale exit for firstGen
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val newerGen = manager.currentContext.generationId
        vm.requestExitDemoMode(expectedGenerationId = firstGen, stopAndAwaitDrain = null).join()
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
        assertEquals(newerGen, manager.currentContext.generationId)
        assertNull(vm.uiState.value.transitionMessage)
    }

    @Test
    fun globalBlockedByActiveScan_leavesDemoIntactAndRecoverable() = runTest {
        val manager = newManager()
        val vm = DemoModeViewModel(manager)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val token = manager.tryAcquireScanAdmission()!!

        val blocked = vm.exitDemoMode()
        assertTrue(blocked is ModeTransitionResult.BlockedByActiveScan)
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
        assertNotNull(vm.uiState.value.transitionMessage)

        token.close()
        val recovered = vm.exitDemoMode()
        assertTrue(recovered is ModeTransitionResult.Switched)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertNull(vm.uiState.value.transitionMessage)
    }

    @Test
    fun clearTransitionMessage_andSubsequentRetryClearStopOrDrainError_andReturnToLive() = runTest {
        val manager = newManager()
        val vm = DemoModeViewModel(manager)
        assertTrue(vm.enterDemoMode() is ModeTransitionResult.Switched)
        val demoGen = manager.currentContext.generationId
        val token = manager.tryAcquireScanAdmission()!!

        // 1. Stop failure surfaces transitionMessage, clearTransitionMessage clears it
        vm.requestExitDemoMode(expectedGenerationId = demoGen) {
            ScanDrainResult.StopRequestFailed("Simulated stop failure")
        }.join()
        assertEquals("Simulated stop failure", vm.uiState.value.transitionMessage)
        assertTrue(vm.uiState.value.isDemo)
        vm.clearTransitionMessage()
        assertNull(vm.uiState.value.transitionMessage)

        // 2. Drain timeout surfaces transitionMessage; starting a subsequent retry clears it immediately
        vm.requestExitDemoMode(expectedGenerationId = demoGen) {
            ScanDrainResult.DrainTimedOut("Timed out waiting for the active Demo scan to finish saving.")
        }.join()
        assertEquals("Timed out waiting for the active Demo scan to finish saving.", vm.uiState.value.transitionMessage)

        val retryGate = CompletableDeferred<Unit>()
        val retryJob = vm.requestExitDemoMode(expectedGenerationId = demoGen) {
            retryGate.await()
            token.close()
            ScanDrainResult.Drained(DrainAggregateSnapshot(demoGen, false, 1))
        }
        testScheduler.runCurrent()
        assertNull(vm.uiState.value.transitionMessage)

        retryGate.complete(Unit)
        retryJob.join()
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertNull(vm.uiState.value.transitionMessage)
        assertNull(vm.uiState.value.exitNotice)
    }
}
