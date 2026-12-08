package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.repository.RoadInspectionRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Repository-backed regression tests verifying deterministic FIFO ordering of
 * Start, periodic Telemetry, Pause, Resume, and Stop writes in [ScanViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanViewModelPersistenceOrderingTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var dao: ControllableSessionDao
    private lateinit var vm: ScanViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        dao = ControllableSessionDao()
        val repo = RoadInspectionRepository(injectedSessionDao = dao, injectedEventDao = EmptyEventDao())
        vm = ScanViewModel(PersistenceOrderingDetector(), repo)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun startAndReady(): String {
        vm.startCameraScan("KA-01-AB-1234", "Depot")
        testDispatcher.scheduler.advanceUntilIdle()
        return vm.uiState.value.cameraState.activeSessionId!!
    }

    private fun stepFrame(seq: Int, lat: Double = 12.9716 + seq * 0.0002) {
        val ts = 10_000L + seq * 2_000L
        val nanos = ts * 1_000_000L
        vm.processCameraFrame(emptyList(), ts, gpsSnapshot = testGpsSnapshot(lat, 77.5946, ts, nanos))
    }

    @Test
    fun delayedPauseStatus_followedByResume_finalDbStatusIsActive() = runTest {
        val sid = startAndReady()
        val pauseGate = CompletableDeferred<Unit>().also { dao.statusDelayQueue.addLast(it) }
        vm.pauseCameraScan()
        testDispatcher.scheduler.runCurrent()
        vm.resumeCameraScan()
        testDispatcher.scheduler.runCurrent()
        pauseGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("ACTIVE", dao.currentSession(sid)?.status)
        assertEquals(listOf("START:ACTIVE", "TELEMETRY:0:0", "STATUS:PAUSED", "STATUS:ACTIVE"), dao.ops)
    }

    @Test
    fun delayedPauseTelemetry_followedByNewerPeriodicTelemetry_doesNotOverwriteNewer() = runTest {
        val sid = startAndReady()
        stepFrame(1); stepFrame(2)
        val pauseTelemetryGate = CompletableDeferred<Unit>().also { dao.telemetryDelayQueue.addLast(it) }
        vm.pauseCameraScan()
        testDispatcher.scheduler.runCurrent()
        vm.resumeCameraScan()
        stepFrame(3, lat = 12.9760); stepFrame(4, lat = 12.9762); stepFrame(5, lat = 12.9764)
        testDispatcher.scheduler.runCurrent()
        pauseTelemetryGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        val persisted = dao.currentSession(sid)!!
        assertEquals(5, persisted.totalAnalyzedFrames)
        assertEquals(5, persisted.validGpsFixCount)
        assertTrue(persisted.distanceM > 50f)
    }

    @Test
    fun rapidPauseResumeStop_finalDbStatusRemainsCompleted() = runTest {
        val sid = startAndReady()
        val pauseGate = CompletableDeferred<Unit>().also { dao.statusDelayQueue.addLast(it) }
        vm.pauseCameraScan(); vm.resumeCameraScan(); vm.stopCameraScan("Terminal")
        testDispatcher.scheduler.runCurrent()
        pauseGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        val persisted = dao.currentSession(sid)!!
        assertEquals("COMPLETED", persisted.status)
        assertEquals("Terminal", persisted.stopLocation)
        assertEquals("FINISH:COMPLETED:Terminal", dao.ops.last())
    }

    @Test
    fun pendingPeriodicTelemetryAtStop_finalDbMatchesStopSnapshot() = runTest {
        val sid = startAndReady()
        val periodicGate = CompletableDeferred<Unit>().also { dao.telemetryDelayQueue.addLast(it) }
        (1..5).forEach { stepFrame(it) }
        testDispatcher.scheduler.runCurrent()
        stepFrame(6)
        vm.stopCameraScan("Hub")
        testDispatcher.scheduler.runCurrent()
        periodicGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        val persisted = dao.currentSession(sid)!!
        val summary = vm.uiState.value.cameraState.completedSummary!!
        assertEquals("COMPLETED", persisted.status)
        assertEquals(6, persisted.totalAnalyzedFrames)
        assertEquals(6, persisted.validGpsFixCount)
        assertEquals(summary.distanceM, persisted.distanceM, 0.01f)
    }

    @Test
    fun framesAndLocationsAfterStopBegins_cannotMutateTrackerOrEnqueueTelemetry() = runTest {
        val sid = startAndReady()
        stepFrame(1); stepFrame(2)
        val stopFinishGate = CompletableDeferred<Unit>().also { dao.finishDelayQueue.addLast(it) }
        vm.stopCameraScan("Yard")
        assertFalse(vm.uiState.value.cameraState.isScanning)
        val summary = vm.uiState.value.cameraState.completedSummary!!
        vm.recordLiveLocation(12.9900, 77.5946, 5f, 30_000L, 30_000L, 30_000_000_000L, 30_000_000_000L)
        (3..7).forEach { stepFrame(it) }
        stopFinishGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        val persisted = dao.currentSession(sid)!!
        assertEquals(2, persisted.totalAnalyzedFrames)
        assertEquals(2, persisted.validGpsFixCount)
        assertEquals(summary.distanceM, persisted.distanceM, 0.01f)
        assertFalse(dao.ops.any { it.startsWith("TELEMETRY:5") })
    }

    @Test
    fun repositoryWriteFailure_doesNotStopSubsequentPersistence() = runTest {
        val sid = startAndReady()
        stepFrame(1); stepFrame(2)
        dao.throwOnNextTelemetry = true; dao.throwOnNextStatus = true
        vm.pauseCameraScan()
        testDispatcher.scheduler.advanceUntilIdle()
        vm.resumeCameraScan()
        stepFrame(3, lat = 12.9800); stepFrame(4, lat = 12.9802); stepFrame(5, lat = 12.9804)
        vm.stopCameraScan("Recovery Hub")
        testDispatcher.scheduler.advanceUntilIdle()
        val persisted = dao.currentSession(sid)!!
        assertEquals("COMPLETED", persisted.status)
        assertEquals(5, persisted.totalAnalyzedFrames)
        assertTrue(persisted.distanceM > 35f)
        assertTrue(dao.ops.contains("TELEMETRY_FAIL:2"))
        assertTrue(dao.ops.contains("STATUS_FAIL:PAUSED"))
    }

    @Test
    fun multiplePauseResumeCycles_preserveStrictOperationOrderAndTelemetry() = runTest {
        val sid = startAndReady()
        stepFrame(1); stepFrame(2)
        vm.pauseCameraScan(); vm.resumeCameraScan()
        stepFrame(3, lat = 12.9760); stepFrame(4, lat = 12.9762); stepFrame(5, lat = 12.9764)
        vm.pauseCameraScan(); vm.resumeCameraScan()
        stepFrame(6, lat = 12.9820); stepFrame(7, lat = 12.9822)
        vm.stopCameraScan("Depot End")
        testDispatcher.scheduler.advanceUntilIdle()
        val persisted = dao.currentSession(sid)!!
        val summary = vm.uiState.value.cameraState.completedSummary!!
        assertEquals("COMPLETED", persisted.status)
        assertEquals(7, persisted.totalAnalyzedFrames)
        assertEquals(summary.distanceM, persisted.distanceM, 0.01f)
        assertTrue(persisted.distanceM in 80f..95f)
        assertEquals(
            listOf("START:ACTIVE", "TELEMETRY:2:2", "STATUS:PAUSED", "STATUS:ACTIVE", "TELEMETRY:5:5", "TELEMETRY:5:5", "STATUS:PAUSED", "STATUS:ACTIVE", "TELEMETRY:7:7", "FINISH:COMPLETED:Depot End"),
            dao.ops
        )
    }
}
