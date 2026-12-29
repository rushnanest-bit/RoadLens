package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.data.local.dao.DetectionEventDao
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
class ScanAdmissionDrainAggregationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = kotlinx.coroutines.Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = kotlinx.coroutines.Dispatchers.resetMain()

    @Test
    fun generationAccumulator_recordsOncePerAttemptAndResetsAcrossGenerations() {
        val registry = DrainAggregationRegistry(initialGenerationId = 2L)
        val t1Waiter = registry.registerWaiter(2L)
        val t2Waiter = registry.registerWaiter(2L)

        // Trackers 1 (failed) and 2 (succeeded) drain within generation 2
        val readyAfterT1 = registry.recordTrackerDrained(2L, attemptToken = 101L, persistenceFailed = true) { true }
        assertTrue(readyAfterT1.isEmpty())

        // Duplicate failure or contribution for 101L is ignored once recorded by GenerationDrainAccumulator
        val accTrueFirst = GenerationDrainAccumulator(2L)
        accTrueFirst.record(101L, persistenceFailed = true)
        accTrueFirst.record(101L, persistenceFailed = false)
        assertEquals(DrainAggregateSnapshot(2L, hasPersistenceFailure = true, contributedAttemptCount = 1), accTrueFirst.snapshot())

        val accFalseFirst = GenerationDrainAccumulator(2L)
        accFalseFirst.record(101L, persistenceFailed = false)
        accFalseFirst.record(101L, persistenceFailed = true)
        assertEquals(DrainAggregateSnapshot(2L, hasPersistenceFailure = false, contributedAttemptCount = 1), accFalseFirst.snapshot())

        val readyAfterT2 = registry.recordTrackerDrained(2L, attemptToken = 102L, persistenceFailed = false) { false }
        assertEquals(2, readyAfterT2.size)
        assertEquals(readyAfterT2[0].second, readyAfterT2[1].second)
        assertEquals(DrainAggregateSnapshot(2L, hasPersistenceFailure = true, contributedAttemptCount = 2), readyAfterT2[0].second)
        assertFalse(t1Waiter.signal.isCompleted) // caller completes signal with returned pair
        assertFalse(t2Waiter.signal.isCompleted)

        // Waiter registering after drain sees aggregate without losing failure, and gen transition isolates G3
        val immediate = registry.takeImmediateSnapshotIfIdle(2L) { false }
        assertEquals(DrainAggregateSnapshot(2L, hasPersistenceFailure = true, contributedAttemptCount = 2), immediate)

        registry.onGenerationChanged(3L) { false }
        val gen3Immediate = registry.takeImmediateSnapshotIfIdle(3L) { false }
        assertEquals(DrainAggregateSnapshot(3L, hasPersistenceFailure = false, contributedAttemptCount = 0), gen3Immediate)
    }

    @Test
    fun coordinator_concurrentWaitersReceiveIdenticalSnapshot_andLateTrackerWaiterRetainsEarlierFailure() = runTest {
        val coordinator = ScanAdmissionCoordinator(this, initialGenerationId = 2L)
        val queue1 = SessionPersistenceQueue(this, null, sessionManager = null)
        val queue2 = SessionPersistenceQueue(this, null, sessionManager = null)

        val t1 = (coordinator.tryBeginAttempt(null) as AttemptAdmissionResult.Admitted).tracker
        val ev1Gate = CompletableDeferred<Unit>()
        assertTrue(coordinator.launchEvidence(t1, {}) { ev1Gate.await() })
        t1.recordPersistenceFailure()
        coordinator.drainAttempt(t1, queue1)

        // First waiter attaches while T1 is draining
        val waiter1 = async { coordinator.awaitAllDrained(expectedGenerationId = 2L, timeoutMs = 5_000L) }
        testScheduler.runCurrent()

        // T1 finishes first; T2 hasn't started until right before T1 completes (overlapping same gen)
        ev1Gate.complete(Unit)
        testScheduler.runCurrent()
        val snap1 = waiter1.await()
        assertNotNull(snap1)
        assertTrue(snap1!!.hasPersistenceFailure)
        assertEquals(1, snap1.contributedAttemptCount)

        // Subsequent scan T2 in SAME generation succeeds; waiter registering between T1 & T2 retains T1 failure
        val t2 = (coordinator.tryBeginAttempt(null) as AttemptAdmissionResult.Admitted).tracker
        val ev2Gate = CompletableDeferred<Unit>()
        assertTrue(coordinator.launchEvidence(t2, {}) { ev2Gate.await() })
        coordinator.drainAttempt(t2, queue2)

        val waiter2 = async { coordinator.awaitAllDrained(expectedGenerationId = 2L, timeoutMs = 5_000L) }
        val waiter3 = async { coordinator.awaitAllDrained(expectedGenerationId = 2L, timeoutMs = 5_000L) }
        testScheduler.runCurrent()
        assertFalse(waiter2.isCompleted)
        assertFalse(waiter3.isCompleted)

        ev2Gate.complete(Unit)
        advanceUntilIdle()
        val snap2 = waiter2.await()
        val snap3 = waiter3.await()
        assertEquals(snap2, snap3)
        assertTrue("Earlier failure from T1 must remain visible in generation 2", snap2!!.hasPersistenceFailure)
        assertEquals(2, snap2.contributedAttemptCount)

        // Late failure callback on finalized T2 must be ignored
        assertFalse(t2.recordPersistenceFailure())
    }

    @Test
    fun coordinator_timeoutAndCancellationDoNotForceReleaseOrLeakIntoNextGeneration() = runTest {
        val manager = newManager()
        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        val coordinator = ScanAdmissionCoordinator(this, initialGenerationId = demoCtx.generationId)
        val queue = SessionPersistenceQueue(this, null, sessionManager = manager)

        val tracker = (coordinator.tryBeginAttempt(manager) as AttemptAdmissionResult.Admitted).tracker
        val evGate = CompletableDeferred<Unit>()
        assertTrue(coordinator.launchEvidence(tracker, {}) { evGate.await() })
        coordinator.drainAttempt(tracker, queue)
        assertEquals(CameraScanLifecycleState.STOPPING_DRAINING, coordinator.lifecycleState())

        // Timeout returns null and leaves token held (NOT force-released)
        val timedOut = async { coordinator.awaitAllDrained(demoCtx.generationId, timeoutMs = 50L) }
        testScheduler.advanceTimeBy(60L)
        assertNull(timedOut.await())
        assertTrue(manager.hasActiveScan())
        assertFalse(tracker.isTokenReleased())
        assertEquals(CameraScanLifecycleState.STOPPING_DRAINING, coordinator.lifecycleState())

        // Cancelled waiter cleans up cleanly without releasing token
        val cancelledWaiter = async { coordinator.awaitAllDrained(demoCtx.generationId, timeoutMs = 5_000L) }
        testScheduler.runCurrent()
        cancelledWaiter.cancelAndJoin()
        assertFalse(tracker.isTokenReleased())

        // Once work completes, failure is recorded and generation resets on transition
        tracker.recordPersistenceFailure()
        evGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(CameraScanLifecycleState.IDLE, coordinator.lifecycleState())
        val after = coordinator.awaitAllDrained(demoCtx.generationId, timeoutMs = 100L)
        assertTrue(after!!.hasPersistenceFailure)

        val liveCtx = (manager.exitDemoMode(demoCtx.generationId) as ModeTransitionResult.Switched).context
        coordinator.onGenerationChanged(liveCtx.generationId)
        val nextGenSnap = coordinator.awaitAllDrained(liveCtx.generationId, timeoutMs = 100L)
        assertEquals(DrainAggregateSnapshot(liveCtx.generationId, hasPersistenceFailure = false, contributedAttemptCount = 0), nextGenSnap)
    }

    @Test
    fun persistenceOrdering_executorAndEvidenceFailuresRecordedBeforeDrainCompletes() = runTest {
        val dao = ControllableSessionDao().apply { throwOnNextFinish = true }
        val failStorage = object : EvidenceStorage {
            override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
            override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
            override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
        }
        val failingEventDao = object : DetectionEventDao by EmptyEventDao() {
            override suspend fun insertEvents(events: List<com.roadlens.app.data.local.entity.DetectionEventEntity>) {
                throw RuntimeException("Simulated DB insert failure")
            }
        }
        val repo = RoadInspectionRepository(injectedSessionDao = dao, injectedEventDao = failingEventDao, evidenceStorage = failStorage)
        val vm = ScanViewModel.createForDatasetLabTesting(PersistenceOrderingDetector(), repo, failStorage, persistenceScope = backgroundScope, evidenceScope = backgroundScope)

        vm.startCameraScan("KA-01-AA-1111", "Gate")
        testDispatcher.scheduler.advanceUntilIdle()

        // 1. Evidence persistence failure triggers on frame
        val det = RoadDetection(3, "Pothole", 0.9f, 10f, 10f, 90f, 90f, 640, 480)
        vm.processCameraFrame(listOf(det), timestampMs = 1_000L)

        // 2. Stop fails finish write after delaying briefly
        val finishGate = CompletableDeferred<Unit>().also { dao.finishDelayQueue.addLast(it) }
        val drainJob = async { vm.stopActiveScanAndAwaitDrain(timeoutMs = 5_000L) }
        testDispatcher.scheduler.runCurrent()
        assertEquals(CameraScanLifecycleState.STOPPING_DRAINING, vm.cameraScanLifecycleState())

        finishGate.complete(Unit)
        advanceUntilIdle()

        val result = drainJob.await() as ScanDrainResult.Drained
        assertTrue("Failure from executor/evidence must be recorded BEFORE drain completes", result.snapshot.hasPersistenceFailure)
        assertEquals(1, result.snapshot.contributedAttemptCount)
    }

    private fun TestScope.newManager(): DemoSessionManager {
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir = tempFolder.newFolder("agg_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val repo = RoadInspectionRepository(injectedSessionDao = ControllableSessionDao(), injectedEventDao = EmptyEventDao())
        return DemoSessionManager(
            productionDataSource = repo,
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
}
