package com.roadlens.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Unit tests for [SessionPersistenceQueue] close/draining policy, non-closing idle tracking,
 * admission rollback, ViewModel teardown Stop survival, and external cancellation propagation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionPersistenceQueueLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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

    @Test
    fun awaitIdle_returnsImmediatelyWhenIdle_andTracksPendingWorkThroughInFlightCompletion() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo)

        assertFalse(queue.hasPendingWork())
        assertEquals(0, queue.pendingCommandCount())
        queue.awaitIdle()

        queue.enqueueStart("KA-01", "Route", "Depot", null, 1L) {}
        assertTrue(queue.hasPendingWork())
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(queue.hasPendingWork())
        assertEquals(0, queue.pendingCommandCount())

        val pauseGate = CompletableDeferred<Unit>().also { dao.statusDelayQueue.addLast(it) }
        queue.enqueuePause(1L, SessionTelemetrySnapshot(15f, 2, 3))
        testDispatcher.scheduler.runCurrent()
        // Channel item has been dequeued and is mid-execution: hasPendingWork must remain true.
        assertTrue(queue.hasPendingWork())
        assertEquals(1, queue.pendingCommandCount())

        val idleWaiter = async { queue.awaitIdle() }
        testDispatcher.scheduler.runCurrent()
        assertFalse(idleWaiter.isCompleted)

        pauseGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        idleWaiter.await()
        assertFalse(queue.hasPendingWork())
        assertEquals(0, queue.pendingCommandCount())
        scope.cancel()
    }

    @Test
    fun awaitIdle_doesNotCloseQueue_andAllowsSubsequentSession() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo)

        var sid1: String? = null
        queue.enqueueStart("KA-01", "R1", "D1", null, 1L) { sid1 = it.getOrNull() }
        queue.enqueueStop(1L, SessionTelemetrySnapshot(10f, 1, 1), "H1")
        queue.awaitIdle()

        assertEquals("COMPLETED", dao.currentSession(sid1!!)!!.status)
        assertEquals(0, queue.activeAttemptCount())
        assertFalse(queue.hasPendingWork())

        var sid2: String? = null
        queue.enqueueStart("KA-02", "R2", "D2", null, 2L) { sid2 = it.getOrNull() }
        assertTrue(queue.enqueueTelemetry(2L, SessionTelemetrySnapshot(30f, 3, 4)))
        queue.enqueueStop(2L, SessionTelemetrySnapshot(40f, 4, 5), "H2")
        assertTrue(queue.hasPendingWork())
        queue.awaitIdle()

        val saved2 = dao.currentSession(sid2!!)!!
        assertEquals("COMPLETED", saved2.status)
        assertEquals("H2", saved2.stopLocation)
        assertEquals(40f, saved2.distanceM, 0.01f)
        assertEquals(0, queue.activeAttemptCount())
        assertFalse(queue.hasPendingWork())
        scope.cancel()
    }

    @Test
    fun awaitIdle_multipleWaiters_cancellingOneDoesNotCancelOthersOrQueue() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo)
        var sid: String? = null
        queue.enqueueStart("KA-01", "R", "D", null, 1L) { sid = it.getOrNull() }
        testDispatcher.scheduler.advanceUntilIdle()

        val pauseGate = CompletableDeferred<Unit>().also { dao.statusDelayQueue.addLast(it) }
        queue.enqueuePause(1L, SessionTelemetrySnapshot(10f, 1, 2))
        testDispatcher.scheduler.runCurrent()

        val waiter1 = async { queue.awaitIdle() }
        val waiter2 = async { queue.awaitIdle() }
        testDispatcher.scheduler.runCurrent()
        assertFalse(waiter1.isCompleted)
        assertFalse(waiter2.isCompleted)

        waiter1.cancel()
        testDispatcher.scheduler.runCurrent()
        assertTrue(waiter1.isCancelled)
        assertFalse(waiter2.isCompleted)
        assertTrue(queue.hasPendingWork())

        pauseGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        waiter2.await()
        assertFalse(waiter2.isCancelled)

        queue.enqueueStop(1L, SessionTelemetrySnapshot(20f, 2, 3), "End")
        queue.awaitIdle()
        assertEquals("COMPLETED", dao.currentSession(sid!!)!!.status)
        scope.cancel()
    }

    @Test
    fun awaitIdle_zeroToNonZeroTransitionBeforeWaiterResumes_rechecksPendingCommands() = runTest {
        val queueDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val waiterDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val queueScope = CoroutineScope(SupervisorJob() + queueDispatcher)
        val waiterScope = CoroutineScope(SupervisorJob() + waiterDispatcher)
        val queue = SessionPersistenceQueue(queueScope, repo)

        var sid: String? = null
        queue.enqueueStart("KA-01", "R", "D", null, 1L) { sid = it.getOrNull() }
        queueDispatcher.scheduler.advanceUntilIdle()

        val pauseGate = CompletableDeferred<Unit>().also { dao.statusDelayQueue.addLast(it) }
        queue.enqueuePause(1L, SessionTelemetrySnapshot(5f, 1, 1))
        queueDispatcher.scheduler.runCurrent()

        val waiterFinished = CompletableDeferred<Unit>()
        waiterScope.launch {
            queue.awaitIdle()
            waiterFinished.complete(Unit)
        }
        waiterDispatcher.scheduler.runCurrent()
        assertFalse(waiterFinished.isCompleted)

        // Pause completes: pendingCommands reaches 0 and idleSignal completes, scheduling waiter onto waiterDispatcher.
        pauseGate.complete(Unit)
        queueDispatcher.scheduler.advanceUntilIdle()
        assertFalse(queue.hasPendingWork())

        // Before waiter resumes on waiterDispatcher, new work arrives (0 -> 1).
        val finishGate = CompletableDeferred<Unit>().also { dao.finishDelayQueue.addLast(it) }
        queue.enqueueStop(1L, SessionTelemetrySnapshot(15f, 2, 2), "Yard")
        queueDispatcher.scheduler.runCurrent()
        assertTrue(queue.hasPendingWork())

        // Waiter resumes, rechecks pendingCommands (> 0), and must keep waiting instead of returning early.
        waiterDispatcher.scheduler.runCurrent()
        assertFalse(waiterFinished.isCompleted)

        finishGate.complete(Unit)
        queueDispatcher.scheduler.advanceUntilIdle()
        waiterDispatcher.scheduler.advanceUntilIdle()
        assertTrue(waiterFinished.isCompleted)
        assertFalse(queue.hasPendingWork())
        assertEquals("COMPLETED", dao.currentSession(sid!!)!!.status)

        queueScope.cancel()
        waiterScope.cancel()
    }

    @Test
    fun awaitIdle_concurrentProducers_waitsUntilAllAcceptedCommandsDrain() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo)
        var sid: String? = null
        queue.enqueueStart("KA-01", "R", "D", null, 1L) { sid = it.getOrNull() }
        testDispatcher.scheduler.advanceUntilIdle()

        val telGate = CompletableDeferred<Unit>().also { dao.telemetryDelayQueue.addLast(it) }
        assertTrue(queue.enqueueTelemetry(1L, SessionTelemetrySnapshot(5f, 1, 1)))
        testDispatcher.scheduler.runCurrent()

        val idleJob = async { queue.awaitIdle() }
        testDispatcher.scheduler.runCurrent()
        assertFalse(idleJob.isCompleted)

        val producer1 = launch {
            assertTrue(queue.enqueueTelemetry(1L, SessionTelemetrySnapshot(10f, 2, 2)))
            queue.enqueuePause(1L, SessionTelemetrySnapshot(12f, 2, 3))
        }
        val producer2 = launch {
            queue.enqueueResume(1L)
            queue.enqueueStop(1L, SessionTelemetrySnapshot(20f, 3, 4), "Terminal")
        }
        testDispatcher.scheduler.runCurrent()
        assertTrue(queue.hasPendingWork())
        assertFalse(idleJob.isCompleted)

        telGate.complete(Unit)
        producer1.join()
        producer2.join()
        idleJob.await()

        assertEquals(0, queue.pendingCommandCount())
        assertEquals("COMPLETED", dao.currentSession(sid!!)!!.status)
        scope.cancel()
    }

    @Test
    fun admission_rejectsDuplicateActiveToken_andRejectsFollowUpsWithoutActiveStart() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val outcomes = mutableListOf<PersistenceCommandOutcome>()
        val queue = SessionPersistenceQueue(scope, repo, onCommandOutcome = outcomes::add)

        // Follow-ups without active Start are rejected.
        assertFalse(queue.enqueueTelemetry(99L, SessionTelemetrySnapshot(1f, 1, 1)))
        assertTrue(queue.enqueuePause(99L, SessionTelemetrySnapshot(1f, 1, 1)).isCompleted)
        assertTrue(queue.enqueueResume(99L).isCompleted)
        assertTrue(queue.enqueueStop(99L, SessionTelemetrySnapshot(1f, 1, 1), "X").isCompleted)
        assertEquals(List(4) { PersistenceCommandOutcome.REJECTED_ADMISSION }, outcomes)
        assertEquals(0, queue.pendingCommandCount())

        // Active session rejects concurrent duplicate Start for the same token.
        var sid1: String? = null
        queue.enqueueStart("KA-01", "R1", "D1", null, 1L) { sid1 = it.getOrNull() }
        var dupRes: Result<String>? = null
        val dupJob = queue.enqueueStart("KA-02", "R2", "D2", null, 1L) { dupRes = it }
        assertTrue(dupJob.isCompleted)
        assertTrue(dupRes!!.isFailure)
        assertEquals(1, queue.activeAttemptCount())

        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("ACTIVE", dao.currentSession(sid1!!)!!.status)
        queue.enqueueStop(1L, SessionTelemetrySnapshot(5f, 1, 1), "D2")
        queue.awaitIdle()
        assertEquals("COMPLETED", dao.currentSession(sid1!!)!!.status)
        assertEquals(0, queue.activeAttemptCount())
        scope.cancel()
    }

    @Test
    fun failedStart_andFailedTrySend_cleanUpAttemptsAndAllowTokenRetry_withoutStaleStopInterference() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val outcomes = mutableListOf<PersistenceCommandOutcome>()
        var failFirstStart = true
        val gatedRepo = object : RoadInspectionDataSource by repo {
            override suspend fun startSession(
                vehicleNumber: String,
                routeName: String,
                sourceType: String,
                startLocation: String?,
                operatorName: String?
            ): String {
                if (failFirstStart) {
                    failFirstStart = false
                    throw IllegalStateException("DB insert failed")
                }
                return repo.startSession(vehicleNumber, routeName, sourceType, startLocation, operatorName)
            }
        }

        // Part A: failed Start followed by queued Stop for attempt 1, then retry with same token 1L.
        val queue = SessionPersistenceQueue(scope, gatedRepo, onCommandOutcome = outcomes::add)
        var res1: Result<String>? = null
        val startGate = CompletableDeferred<Unit>()
        val gatedRepo2 = object : RoadInspectionDataSource by gatedRepo {
            override suspend fun startSession(
                vehicleNumber: String,
                routeName: String,
                sourceType: String,
                startLocation: String?,
                operatorName: String?
            ): String {
                if (failFirstStart) startGate.await()
                return gatedRepo.startSession(vehicleNumber, routeName, sourceType, startLocation, operatorName)
            }
        }
        val queueA = SessionPersistenceQueue(scope, gatedRepo2, onCommandOutcome = outcomes::add)
        queueA.enqueueStart("KA-01", "R", "D", null, 1L) { res1 = it }
        testDispatcher.scheduler.runCurrent()
        // Stop queued for attempt 1 before attempt 1's Start has failed.
        val staleStop = queueA.enqueueStop(1L, SessionTelemetrySnapshot(2f, 1, 1), "Old")
        startGate.complete(Unit)
        testDispatcher.scheduler.runCurrent()

        assertTrue(res1!!.isFailure)
        assertTrue(outcomes.contains(PersistenceCommandOutcome.FAILED_PERSISTENCE))
        assertEquals(0, queueA.activeAttemptCount())

        // Retry with same token 1L while staleStop is still draining or already drained.
        var res2: Result<String>? = null
        queueA.enqueueStart("KA-01", "R", "D", null, 1L) { res2 = it }
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(staleStop.isCompleted)
        val sid2 = res2!!.getOrThrow()
        assertEquals(1, queueA.activeAttemptCount())

        queueA.enqueueStop(1L, SessionTelemetrySnapshot(10f, 2, 2), "NewHub")
        queueA.awaitIdle()
        assertEquals("COMPLETED", dao.currentSession(sid2)!!.status)
        assertEquals("NewHub", dao.currentSession(sid2)!!.stopLocation)
        assertEquals(0, queueA.activeAttemptCount())

        // Part B: failed trySend on Channel(0) rolls back Start completely.
        val rendezvousOutcomes = mutableListOf<PersistenceCommandOutcome>()
        val zeroQueue = SessionPersistenceQueue(scope, repo, channel = Channel(0), onCommandOutcome = rendezvousOutcomes::add)
        var zeroStart: Result<String>? = null
        assertTrue(zeroQueue.enqueueStart("KA-03", "R", "D", null, 5L) { zeroStart = it }.isCompleted)
        assertTrue(zeroStart!!.isFailure)
        assertEquals(listOf(PersistenceCommandOutcome.REJECTED_ADMISSION), rendezvousOutcomes)
        assertEquals(0, zeroQueue.pendingCommandCount())
        assertEquals(0, zeroQueue.activeAttemptCount())
        assertFalse(zeroQueue.hasPendingWork())

        // Part C: failed trySend on bounded Channel(1) rolls back follow-up snapshot & stopped state.
        val boundedOutcomes = mutableListOf<PersistenceCommandOutcome>()
        val boundedQueue = SessionPersistenceQueue(scope, repo, channel = Channel(1), onCommandOutcome = boundedOutcomes::add)
        var boundedSid: String? = null
        boundedQueue.enqueueStart("KA-04", "R", "D", null, 7L) { boundedSid = it.getOrNull() }
        // Slot 1 is occupied by Start; follow-up trySend fails and must roll back cleanly.
        assertFalse(boundedQueue.enqueueTelemetry(7L, SessionTelemetrySnapshot(50f, 5, 5)))
        assertTrue(boundedQueue.enqueueStop(7L, SessionTelemetrySnapshot(60f, 6, 6), "X").isCompleted)
        assertEquals(1, boundedQueue.pendingCommandCount())

        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(boundedQueue.enqueueTelemetry(7L, SessionTelemetrySnapshot(12f, 2, 2)))
        boundedQueue.enqueueStop(7L, SessionTelemetrySnapshot(15f, 3, 3), "Final")
        boundedQueue.awaitIdle()
        assertEquals("COMPLETED", dao.currentSession(boundedSid!!)!!.status)
        assertEquals("Final", dao.currentSession(boundedSid!!)!!.stopLocation)
        assertEquals(0, boundedQueue.activeAttemptCount())
        assertEquals(0, boundedQueue.pendingCommandCount())
        scope.cancel()
        assertEquals(0, queue.pendingCommandCount())
    }

    @Test
    fun consumerCancelledBeforeStart_andRepeatedDrainRemainingOnShutdown_cleanUpOnceWithoutUnderflow() = runTest {
        // Case 1: Pre-cancelled scope triggers immediate LAZY job cancellation cleanup.
        val preCancelledScope = CoroutineScope(SupervisorJob() + testDispatcher)
        preCancelledScope.cancel()
        val preCancelledQueue = SessionPersistenceQueue(preCancelledScope, repo)
        var preResult: Result<String>? = null
        val preStartAck = preCancelledQueue.enqueueStart("KA-01", "R", "D", null, 1L) { preResult = it }
        assertTrue(preStartAck.isCompleted)
        assertTrue(preResult!!.exceptionOrNull() is CancellationException)
        assertFalse(preCancelledQueue.enqueueTelemetry(1L, SessionTelemetrySnapshot(4f, 1, 1)))
        assertEquals(0, preCancelledQueue.pendingCommandCount())
        assertEquals(0, preCancelledQueue.activeAttemptCount())
        assertFalse(preCancelledQueue.hasPendingWork())

        // Case 2: Scope cancelled after Start+Telemetry+Stop are queued before consumer executes.
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo)
        var startResult: Result<String>? = null
        val startAck = queue.enqueueStart("KA-01", "R", "D", null, 1L) { startResult = it }
        assertTrue(queue.enqueueTelemetry(1L, SessionTelemetrySnapshot(4f, 1, 1)))
        val stopAck = queue.enqueueStop(1L, SessionTelemetrySnapshot(8f, 2, 2), "Yard")
        scope.cancel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(startAck.isCompleted)
        assertTrue(startResult!!.exceptionOrNull() is CancellationException)
        assertTrue(stopAck.isCancelled)
        assertEquals(0, queue.pendingCommandCount())
        assertEquals(0, queue.activeAttemptCount())
        assertFalse(queue.hasPendingWork())

        // Repeated shutdown drains must be idempotent and never underflow pendingCommands.
        queue.drainRemainingOnShutdown()
        queue.drainRemainingOnShutdown(CancellationException("repeat"))
        assertEquals(0, queue.pendingCommandCount())
        assertEquals(0, queue.activeAttemptCount())
        queue.awaitIdle()
    }

    @Test
    fun whenAttemptDrained_normalCompletionCallbackException_runsRemainingCallbacksAndPreservesConsumer() = runTest {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo)

        var sid1: String? = null
        queue.enqueueStart("KA-01", "R1", "D1", null, 1L) { sid1 = it.getOrNull() }
        testDispatcher.scheduler.advanceUntilIdle()

        var secondCallbackRan = false
        var thirdCallbackRan = false
        queue.whenAttemptDrained(1L) { throw IllegalStateException("First drain callback failed") }
        queue.whenAttemptDrained(1L) { secondCallbackRan = true }
        queue.whenAttemptDrained(1L) { thirdCallbackRan = true }

        queue.enqueueStop(1L, SessionTelemetrySnapshot(10f, 1, 2), "Hub 1")
        queue.awaitIdle()

        assertTrue(secondCallbackRan)
        assertTrue(thirdCallbackRan)
        assertEquals(0, queue.pendingCommandCount())
        assertEquals(0, queue.activeAttemptCount())
        assertFalse(queue.hasPendingWork())
        assertEquals("COMPLETED", dao.currentSession(sid1!!)!!.status)

        // Consumer loop must remain alive and process subsequent sessions normally
        var sid2: String? = null
        queue.enqueueStart("KA-02", "R2", "D2", null, 2L) { sid2 = it.getOrNull() }
        queue.enqueueStop(2L, SessionTelemetrySnapshot(25f, 3, 4), "Hub 2")
        queue.awaitIdle()

        assertEquals("COMPLETED", dao.currentSession(sid2!!)!!.status)
        assertEquals("Hub 2", dao.currentSession(sid2!!)!!.stopLocation)
        scope.cancel()
    }

    @Test
    fun whenAttemptDrained_shutdownDrainCallbackException_runsAllCallbacksReleasesLeasesAndCompletesBookkeeping() = runTest {
        val filesDir = tempFolder.newFolder("q_shutdown_${System.nanoTime()}")
        val noOpStorage = object : EvidenceStorage {
            override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
            override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
            override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
        }
        val manager = DemoSessionManager(
            productionDataSource = repo,
            productionEvidenceStorage = noOpStorage,
            demoEvidenceRootDir = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            ioDispatcher = testDispatcher,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 500L,
            demoStorageFactory = { r, runId -> DemoEvidenceStorage(r, demoRunId = runId, ioDispatcher = testDispatcher) },
            demoRepositoryFactory = { s, appV, modelV -> DemoInMemoryRepository(s, appV, modelV) }
        )

        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, repo, sessionManager = manager)

        queue.enqueueStart("KA-10", "R10", "D10", null, 10L) {}
        testDispatcher.scheduler.advanceUntilIdle()

        var secondCallbackRan = false
        var thirdCallbackRan = false
        queue.whenAttemptDrained(10L) { throw IllegalStateException("Shutdown callback 1 failed") }
        queue.whenAttemptDrained(10L) { secondCallbackRan = true }
        queue.whenAttemptDrained(10L) { thirdCallbackRan = true }

        // Gate Pause/Stop and cancel consumer scope to force shutdown drain
        dao.statusDelayQueue.addLast(CompletableDeferred())
        queue.enqueuePause(10L, SessionTelemetrySnapshot(5f, 1, 1))
        queue.enqueueStop(10L, SessionTelemetrySnapshot(8f, 1, 2), "Yard")
        testDispatcher.scheduler.runCurrent()

        scope.cancel()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(secondCallbackRan)
        assertTrue(thirdCallbackRan)
        assertEquals(0, queue.pendingCommandCount())
        assertEquals(0, queue.activeAttemptCount())
        assertFalse(queue.hasPendingWork())
        // Parent generation lease acquired on Start must have been released during shutdown drain
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun notifyDrainCallbacksSafely_preservesCancellationAndDoesNotSwallowErrors() {
        var secondRan = false
        try {
            notifyDrainCallbacksSafely(
                listOf(
                    { throw CancellationException("cancelled") },
                    { secondRan = true }
                )
            )
            org.junit.Assert.fail("Expected CancellationException")
        } catch (_: CancellationException) {
            assertTrue(secondRan)
        }

        try {
            notifyDrainCallbacksSafely(listOf { throw AssertionError("fatal error") })
            org.junit.Assert.fail("Expected AssertionError")
        } catch (_: AssertionError) {
        }
    }
}
