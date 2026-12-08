package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.roadlens.app.data.repository.RoadInspectionRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [SessionPersistenceQueue] close/draining policy, ViewModel teardown Stop survival,
 * atomic Stop telemetry failure handling, and external cancellation propagation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionPersistenceQueueLifecycleTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var dao: ControllableSessionDao
    private lateinit var repo: RoadInspectionRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        dao = ControllableSessionDao()
        repo = RoadInspectionRepository(injectedSessionDao = dao, injectedEventDao = EmptyEventDao())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun close_stopsAcceptingNewCommands_whileDrainingPendingAcceptedCommands() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo)
        var startedSid: String? = null
        queue.enqueueStart("KA-01", "Route", "Depot", null, 1L) { res -> startedSid = res.getOrNull() }
        testDispatcher.scheduler.advanceUntilIdle()
        val sid = startedSid!!

        val pauseGate = CompletableDeferred<Unit>().also { dao.statusDelayQueue.addLast(it) }
        val pauseJob = queue.enqueuePause(1L, SessionTelemetrySnapshot(12f, 2, 3))
        val resumeJob = queue.enqueueResume(1L)
        val stopJob = queue.enqueueStop(1L, SessionTelemetrySnapshot(25f, 3, 4), "Hub")
        testDispatcher.scheduler.runCurrent()

        val drainJob = queue.close()
        assertFalse(pauseJob.isCompleted)
        assertFalse(stopJob.isCompleted)

        var rejectedStart: Result<String>? = null
        queue.enqueueStart("KA-02", "R2", "D2", null, 2L) { rejectedStart = it }
        assertTrue(rejectedStart!!.isFailure)
        assertFalse(queue.enqueueTelemetry(1L, SessionTelemetrySnapshot(99f, 9, 9)))
        assertTrue(queue.enqueuePause(1L, SessionTelemetrySnapshot(99f, 9, 9)).isCompleted)
        assertTrue(queue.enqueueResume(1L).isCompleted)
        assertTrue(queue.enqueueStop(2L, SessionTelemetrySnapshot(99f, 9, 9), "X").isCompleted)

        pauseGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(pauseJob.isCompleted)
        assertTrue(resumeJob.isCompleted)
        assertTrue(stopJob.isCompleted)
        assertTrue(drainJob.isCompleted)

        val saved = dao.currentSession(sid)!!
        assertEquals("COMPLETED", saved.status)
        assertEquals("Hub", saved.stopLocation)
        assertEquals(25f, saved.distanceM, 0.01f)
        assertEquals(3, saved.validGpsFixCount)
        assertEquals(4, saved.totalAnalyzedFrames)
        assertEquals(
            listOf("START:ACTIVE", "TELEMETRY:3:2", "STATUS:PAUSED", "STATUS:ACTIVE", "TELEMETRY:4:3", "FINISH:COMPLETED:Hub"),
            dao.ops
        )
        scope.cancel()
    }

    @Test
    fun stopPersistence_completesDuringViewModelTeardown_evenWhenViewModelScopeCancels() = runTest {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ScanViewModel(PersistenceOrderingDetector(), repo) as T
        }
        val vm = ViewModelProvider(store, factory)[ScanViewModel::class.java]
        vm.startCameraScan("KA-01-AB-1234", "Depot")
        testDispatcher.scheduler.advanceUntilIdle()
        val sid = vm.uiState.value.cameraState.activeSessionId!!

        val ts1 = 10_000L
        vm.processCameraFrame(emptyList(), ts1, gpsSnapshot = testGpsSnapshot(12.9716, 77.5946, ts1, ts1 * 1_000_000L))
        val ts2 = 12_000L
        vm.processCameraFrame(emptyList(), ts2, gpsSnapshot = testGpsSnapshot(12.9718, 77.5946, ts2, ts2 * 1_000_000L))

        val pauseGate = CompletableDeferred<Unit>().also { dao.statusDelayQueue.addLast(it) }
        vm.pauseCameraScan()
        testDispatcher.scheduler.runCurrent()
        vm.resumeCameraScan()
        val ts3 = 20_000L
        vm.processCameraFrame(emptyList(), ts3, gpsSnapshot = testGpsSnapshot(12.9750, 77.5946, ts3, ts3 * 1_000_000L))
        vm.stopCameraScan("Terminal")

        // ViewModel teardown cancels viewModelScope AND calls onCleared() before Stop runs.
        store.clear()
        pauseGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        val saved = dao.currentSession(sid)!!
        assertEquals("COMPLETED", saved.status)
        assertEquals("Terminal", saved.stopLocation)
        assertEquals(3, saved.totalAnalyzedFrames)
        assertEquals(3, saved.validGpsFixCount)
        assertTrue(saved.distanceM > 20f)
    }

    @Test
    fun stopTransaction_whenTelemetryFailsOrReturnsZero_doesNotMarkSessionCompleted() = runTest {
        val vm = ScanViewModel(PersistenceOrderingDetector(), repo)
        vm.startCameraScan("KA-01-AB-1234", "Depot")
        testDispatcher.scheduler.advanceUntilIdle()
        val sid = vm.uiState.value.cameraState.activeSessionId!!
        vm.processCameraFrame(emptyList(), 10_000L, gpsSnapshot = testGpsSnapshot(12.9716, 77.5946, 10_000L, 10_000_000_000L))

        dao.throwOnNextTelemetry = true
        vm.stopCameraScan("Yard")
        testDispatcher.scheduler.advanceUntilIdle()
        var saved = dao.currentSession(sid)!!
        assertEquals("ACTIVE", saved.status)
        assertNull(saved.stopLocation)
        assertNull(saved.endedAt)

        // Second session where telemetry update returns 0 rows
        val vm2 = ScanViewModel(PersistenceOrderingDetector(), repo)
        vm2.startCameraScan("KA-02-CD-5678", "Depot 2")
        testDispatcher.scheduler.advanceUntilIdle()
        val sid2 = vm2.uiState.value.cameraState.activeSessionId!!
        dao.rejectNextTelemetry = true
        vm2.stopCameraScan("Yard 2")
        testDispatcher.scheduler.advanceUntilIdle()
        saved = dao.currentSession(sid2)!!
        assertEquals("ACTIVE", saved.status)
        assertNull(saved.stopLocation)
        assertNull(saved.endedAt)
    }

    @Test
    fun externalScopeCancellation_propagatesAndCancelsPendingAcks() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo)
        var sid: String? = null
        queue.enqueueStart("KA-01", "R", "Depot", null, 1L) { sid = it.getOrNull() }
        testDispatcher.scheduler.advanceUntilIdle()

        dao.statusDelayQueue.addLast(CompletableDeferred())
        val pauseJob = queue.enqueuePause(1L, SessionTelemetrySnapshot(10f, 1, 2))
        val resumeJob = queue.enqueueResume(1L)
        val stopJob = queue.enqueueStop(1L, SessionTelemetrySnapshot(20f, 2, 3), "End")
        testDispatcher.scheduler.runCurrent()

        scope.cancel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(pauseJob.isCancelled)
        assertTrue(resumeJob.isCancelled)
        assertTrue(stopJob.isCancelled)
        assertEquals("ACTIVE", dao.currentSession(sid!!)!!.status)
    }
}
