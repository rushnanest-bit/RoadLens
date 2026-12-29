package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeTransitionInProgressException
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Concurrency and generation-lease tests integrating [SessionPersistenceQueue] with [DemoSessionManager].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionPersistenceQueueModeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var dao: ControllableSessionDao
    private lateinit var prodRepo: RoadInspectionRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        dao = ControllableSessionDao()
        prodRepo = RoadInspectionRepository(injectedSessionDao = dao, injectedEventDao = EmptyEventDao())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.newSessionManager(
        productionDataSource: RoadInspectionDataSource = prodRepo,
        drainTimeoutMs: Long = 5_000L,
        onStorageCreated: (DemoEvidenceStorage) -> Unit = {},
        demoRepoFactory: ((DemoEvidenceStorage, String, String) -> RoadInspectionDataSource)? = null,
    ): DemoSessionManager {
        val root = File(tempFolder.newFolder("files_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val disp = coroutineContext[CoroutineDispatcher]!!
        return DemoSessionManager(
            productionDataSource = productionDataSource,
            productionEvidenceStorage = NoOpEvidenceStorage(),
            demoEvidenceRootDir = root,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = drainTimeoutMs,
            demoStorageFactory = { r, runId -> DemoEvidenceStorage(r, demoRunId = runId, ioDispatcher = disp).also(onStorageCreated) },
            demoRepositoryFactory = demoRepoFactory ?: { storage, appV, modelV -> DemoInMemoryRepository(storage, appV, modelV) }
        )
    }

    @Test
    fun enqueueStart_acquiresParentLeaseHeldUntilStop_andFollowUpsUseChildLeasesWhileRootAdmissionClosed() = runTest {
        val manager = newSessionManager()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val outcomes = mutableListOf<PersistenceCommandOutcome>()
        val queue = SessionPersistenceQueue(scope, null, sessionManager = manager, onCommandOutcome = outcomes::add)

        var sid: String? = null
        queue.enqueueStart("KA-01", "Route", "Depot", "Op", 1L) { sid = it.getOrNull() }
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(sid)

        // Transition attempts to close LIVE root admission and waits on session parent lease.
        val switchJob = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(switchJob.isCompleted)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)

        // Root admission is closed: a new session Start must be rejected cleanly without leaking leases.
        var blockedStart: Result<String>? = null
        queue.enqueueStart("KA-02", "R2", "D2", null, 2L) { blockedStart = it }
        assertTrue(blockedStart!!.exceptionOrNull() is ModeTransitionInProgressException)
        assertTrue(outcomes.contains(PersistenceCommandOutcome.REJECTED_ADMISSION))
        assertEquals(1, queue.activeAttemptCount())

        // Accepted session's follow-up Telemetry/Pause/Resume/Stop use child leases and complete on LIVE.
        assertTrue(queue.enqueueTelemetry(1L, SessionTelemetrySnapshot(12f, 2, 3)))
        queue.enqueuePause(1L, SessionTelemetrySnapshot(15f, 3, 4))
        queue.enqueueResume(1L)
        queue.enqueueStop(1L, SessionTelemetrySnapshot(25f, 4, 5), "Terminal")
        queue.awaitIdle()

        val switchRes = switchJob.await() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, switchRes.context.mode)
        assertEquals("COMPLETED", dao.currentSession(sid!!)!!.status)
        assertEquals("Terminal", dao.currentSession(sid!!)!!.stopLocation)
        assertEquals(25f, dao.currentSession(sid!!)!!.distanceM, 0.01f)

        // Token 2L can now be retried on DEMO after transition completes.
        var demoSid: String? = null
        queue.enqueueStart("KA-02", "R2", "D2", null, 2L) { demoSid = it.getOrNull() }
        queue.enqueueStop(2L, SessionTelemetrySnapshot(5f, 1, 1), "DemoYard")
        queue.awaitIdle()
        assertNotNull(demoSid)
        assertFalse(dao.ops.any { it.contains("DemoYard") })
        scope.cancel()
    }

    @Test
    fun liveToDemoTransition_waitsForQueuedLiveSessionDrain_andWritesZeroToDemo() = runTest {
        var demoRepo: DemoInMemoryRepository? = null
        val manager = newSessionManager(demoRepoFactory = { storage, appV, modelV ->
            DemoInMemoryRepository(storage, appV, modelV).also { demoRepo = it }
        })
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, null, sessionManager = manager)

        var sid: String? = null
        queue.enqueueStart("KA-01", "Route", "Depot", null, 1L) { sid = it.getOrNull() }
        testDispatcher.scheduler.advanceUntilIdle()

        val pauseGate = CompletableDeferred<Unit>().also { dao.statusDelayQueue.addLast(it) }
        assertTrue(queue.enqueueTelemetry(1L, SessionTelemetrySnapshot(10f, 2, 2)))
        queue.enqueuePause(1L, SessionTelemetrySnapshot(14f, 2, 3))
        queue.enqueueResume(1L)
        queue.enqueueStop(1L, SessionTelemetrySnapshot(30f, 3, 4), "Hub")
        testDispatcher.scheduler.runCurrent()

        val switchJob = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(switchJob.isCompleted)

        pauseGate.complete(Unit)
        queue.awaitIdle()
        val switched = switchJob.await() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, switched.context.mode)
        assertEquals("COMPLETED", dao.currentSession(sid!!)!!.status)
        assertEquals(30f, dao.currentSession(sid!!)!!.distanceM, 0.01f)
        assertEquals(0, demoRepo!!.totalSessions.first())
        scope.cancel()
    }

    @Test
    fun failedStart_andFailedTrySend_releaseParentLeaseImmediately_unblockingTransition() = runTest {
        val throwingRepo = object : RoadInspectionDataSource by prodRepo {
            override suspend fun startSession(
                vehicleNumber: String,
                routeName: String,
                sourceType: String,
                startLocation: String?,
                operatorName: String?
            ): String = throw IllegalStateException("Insert failed")
        }
        val manager = newSessionManager(productionDataSource = throwingRepo)
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val outcomes = mutableListOf<PersistenceCommandOutcome>()
        val queue = SessionPersistenceQueue(scope, null, sessionManager = manager, onCommandOutcome = outcomes::add)

        var startRes: Result<String>? = null
        queue.enqueueStart("KA-01", "R", "D", null, 1L) { startRes = it }
        queue.awaitIdle()
        assertTrue(startRes!!.isFailure)
        assertEquals(listOf(PersistenceCommandOutcome.FAILED_PERSISTENCE), outcomes)

        // Parent lease was released on Start failure so enterDemoMode completes immediately without Stop.
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)

        // Failed trySend in Channel(0) also rolls back and releases provisional LeasedModeContext immediately.
        val zeroQueue = SessionPersistenceQueue(scope, null, sessionManager = manager, channel = Channel(0))
        var zeroRes: Result<String>? = null
        assertTrue(zeroQueue.enqueueStart("KA-02", "R2", "D2", null, 2L) { zeroRes = it }.isCompleted)
        assertTrue(zeroRes!!.isFailure)
        assertEquals(0, zeroQueue.activeAttemptCount())
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        scope.cancel()
    }

    @Test
    fun closeWithoutStop_drainsAcceptedCommands_andReleasesUnstoppedParentLeases() = runTest {
        val manager = newSessionManager()
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(scope, null, sessionManager = manager)

        var sid: String? = null
        queue.enqueueStart("KA-01", "R", "D", null, 1L) { sid = it.getOrNull() }
        assertTrue(queue.enqueueTelemetry(1L, SessionTelemetrySnapshot(8f, 1, 2)))
        queue.close().join()

        assertNotNull(sid)
        assertEquals(0, queue.activeAttemptCount())
        assertEquals(0, queue.pendingCommandCount())
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        scope.cancel()
    }

    @Test
    fun externalScopeCancellation_releasesChildAndParentLeases_andWakesAwaitIdle() = runTest {
        val manager = newSessionManager()
        val queueScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val queue = SessionPersistenceQueue(queueScope, null, sessionManager = manager)

        queue.enqueueStart("KA-01", "R", "D", null, 1L) {}
        testDispatcher.scheduler.advanceUntilIdle()

        dao.statusDelayQueue.addLast(CompletableDeferred())
        val pauseJob = queue.enqueuePause(1L, SessionTelemetrySnapshot(10f, 1, 2))
        val stopJob = queue.enqueueStop(1L, SessionTelemetrySnapshot(20f, 2, 3), "End")
        testDispatcher.scheduler.runCurrent()

        val idleWaiter = async { queue.awaitIdle() }
        testDispatcher.scheduler.runCurrent()
        assertFalse(idleWaiter.isCompleted)

        queueScope.cancel()
        testDispatcher.scheduler.advanceUntilIdle()
        idleWaiter.await()

        assertTrue(pauseJob.isCancelled)
        assertTrue(stopJob.isCancelled)
        assertEquals(0, queue.activeAttemptCount())
        assertEquals(0, queue.pendingCommandCount())
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun demoToLiveTimeoutRetirement_abortsRetiredCommandsWithoutTouchingLive_andReleasesDemoLeaseForDeferredCleanup() = runTest {
        var capturedDemoStorage: DemoEvidenceStorage? = null
        val demoRepos = mutableListOf<DemoInMemoryRepository>()
        val statusGate = CompletableDeferred<Unit>()
        val statusEntered = CompletableDeferred<Unit>()
        val startGate = CompletableDeferred<Unit>()
        val startEntered = CompletableDeferred<Unit>()
        var gateStart = false

        val manager = newSessionManager(
            drainTimeoutMs = 50L,
            onStorageCreated = { capturedDemoStorage = it },
            demoRepoFactory = { storage, appV, modelV ->
                val delegate = DemoInMemoryRepository(storage, appV, modelV).also { demoRepos += it }
                object : RoadInspectionDataSource by delegate {
                    override suspend fun startSession(
                        vehicleNumber: String,
                        routeName: String,
                        sourceType: String,
                        startLocation: String?,
                        operatorName: String?
                    ): String {
                        if (gateStart) {
                            startEntered.complete(Unit)
                            startGate.await()
                        }
                        return delegate.startSession(vehicleNumber, routeName, sourceType, startLocation, operatorName)
                    }

                    override suspend fun updateSessionStatus(sessionId: String, status: String): Int {
                        if (status == "PAUSED") {
                            statusEntered.complete(Unit)
                            statusGate.await()
                        }
                        return delegate.updateSessionStatus(sessionId, status)
                    }
                }
            }
        )
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoStorage = capturedDemoStorage!!
        val evidence = demoStorage.saveEvidenceFiles("demo-s1", 100L, { f -> f.writeBytes(byteArrayOf(1)); true }, { f -> f.writeBytes(byteArrayOf(2)); true })!!
        assertTrue(File(evidence.originalPath).exists())
        assertTrue(demoStorage.runDir.exists())

        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val outcomes = mutableListOf<PersistenceCommandOutcome>()
        val queue = SessionPersistenceQueue(scope, null, sessionManager = manager, onCommandOutcome = outcomes::add)

        var demoSid: String? = null
        queue.enqueueStart("DEMO-1", "Loop", "Lab", null, 1L) { demoSid = it.getOrNull() }
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(demoSid)

        // Pause holds a child lease on DEMO; queue Telemetry/Resume/Stop behind it.
        queue.enqueuePause(1L, SessionTelemetrySnapshot(12f, 2, 2))
        testDispatcher.scheduler.runCurrent()
        statusEntered.await()
        assertTrue(queue.enqueueTelemetry(1L, SessionTelemetrySnapshot(18f, 3, 3)))
        queue.enqueueResume(1L)
        queue.enqueueStop(1L, SessionTelemetrySnapshot(22f, 4, 4), "DemoEnd")

        // exitDemoMode times out (50ms), retires DEMO repo/storage, and switches to LIVE while cleanup waits on lease.
        val exitRes = manager.exitDemoMode() as ModeTransitionResult.Switched
        demoRepos.last().markRetired()
        assertEquals(AppDataMode.LIVE, exitRes.context.mode)
        assertTrue(demoStorage.runDir.exists())
        assertEquals(0, dao.ops.size)

        // Release Pause gate: all retired DEMO commands must record ABORTED_RETIRED, write 0 rows to LIVE, and release DEMO lease.
        statusGate.complete(Unit)
        queue.awaitIdle()
        advanceUntilIdle()

        assertFalse(demoStorage.runDir.exists())
        assertEquals(0, dao.ops.size)
        assertEquals(0, queue.activeAttemptCount())
        assertEquals(
            listOf(
                PersistenceCommandOutcome.PERSISTED, // initial Start
                PersistenceCommandOutcome.ABORTED_RETIRED, // Pause
                PersistenceCommandOutcome.ABORTED_RETIRED, // Telemetry
                PersistenceCommandOutcome.ABORTED_RETIRED, // Resume
                PersistenceCommandOutcome.ABORTED_RETIRED // Stop
            ),
            outcomes
        )

        // Verify retired Start also records ABORTED_RETIRED without touching LIVE and releases DEMO lease for cleanup.
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val secondDemoStorage = capturedDemoStorage!!
        secondDemoStorage.saveEvidenceFiles("demo-s2", 200L, { f -> f.writeBytes(byteArrayOf(3)); true }, { f -> f.writeBytes(byteArrayOf(4)); true })!!
        gateStart = true
        outcomes.clear()
        var retiredStartRes: Result<String>? = null
        queue.enqueueStart("DEMO-2", "Loop2", "Lab2", null, 2L) { retiredStartRes = it }
        testDispatcher.scheduler.runCurrent()
        startEntered.await()

        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        demoRepos.last().markRetired()
        assertTrue(secondDemoStorage.runDir.exists())
        startGate.complete(Unit)
        queue.awaitIdle()
        advanceUntilIdle()

        assertTrue(retiredStartRes!!.isFailure)
        assertEquals(listOf(PersistenceCommandOutcome.ABORTED_RETIRED), outcomes)
        assertEquals(0, dao.ops.size)
        assertFalse(secondDemoStorage.runDir.exists())
        scope.cancel()
    }

    private class NoOpEvidenceStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(
            sessionId: String,
            frameBitmap: Bitmap,
            detections: List<RoadDetection>,
            timestampMs: Long
        ): EvidencePaths? = null

        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }
}
