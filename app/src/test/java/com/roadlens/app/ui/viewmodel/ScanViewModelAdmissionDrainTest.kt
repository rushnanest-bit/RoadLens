package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import androidx.lifecycle.ViewModelStore
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.mode.ActiveScanGuard
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository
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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic lifecycle, draining, cancellation, and concurrency tests for
 * [ScanViewModel], [ScanAdmissionTracker], [SessionPersistenceQueue], and [DemoSessionManager].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanViewModelAdmissionDrainTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class GatedStorage : EvidenceStorage {
        val saveStarted = mutableListOf<CompletableDeferred<Unit>>()
        val saveGates = ArrayDeque<CompletableDeferred<Unit>>()
        val savedPaths = mutableListOf<EvidencePaths>()
        val deletedPaths = mutableListOf<EvidencePaths>()
        var failSave = false
        private var seq = 0

        override suspend fun saveDetectionEvidence(
            sessionId: String,
            frameBitmap: Bitmap,
            detections: List<RoadDetection>,
            timestampMs: Long
        ): EvidencePaths? {
            saveStarted.removeFirstOrNull()?.complete(Unit)
            saveGates.removeFirstOrNull()?.await()
            if (failSave) return null
            val id = ++seq
            return EvidencePaths("orig_$id.jpg", "ann_$id.jpg").also { savedPaths += it }
        }

        override suspend fun deleteEvidence(paths: EvidencePaths?) {
            if (paths != null) deletedPaths += paths
        }

        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private class GatedEventDao : DetectionEventDao {
        val inserted = mutableListOf<DetectionEventEntity>()
        val insertStarted = ArrayDeque<CompletableDeferred<Unit>>()
        val insertGates = ArrayDeque<CompletableDeferred<Unit>>()
        private val flow = MutableStateFlow<List<DetectionEventEntity>>(emptyList())

        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) {
            insertStarted.removeFirstOrNull()?.complete(Unit)
            insertGates.removeFirstOrNull()?.await()
            inserted.addAll(events)
            flow.value = inserted.toList()
        }
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flow
        override suspend fun getEventsForSessionOnce(sessionId: String) = inserted.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flow
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = flow
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = MutableStateFlow(null)
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = null
        override fun getTotalHazardsCount(): Flow<Int> = MutableStateFlow(inserted.size)
        override fun getPotholesCount(): Flow<Int> = MutableStateFlow(inserted.count { it.classId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = MutableStateFlow(inserted.size)
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce() = inserted.toList()
        override suspend fun getEventsForClusterOnce(clusterId: Long) = emptyList<DetectionEventEntity>()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private fun pothole(left: Float = 80f) =
        RoadDetection(3, "Pothole", 0.92f, left, 100f, left + 100f, 200f, 640, 480)

    private fun dummyBitmap(): Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private fun TestScope.newHarness(
        awaitStartupCleanup: suspend () -> Unit = {},
        evidenceScope: CoroutineScope? = null,
        sessionDao: ControllableSessionDao = ControllableSessionDao(),
        eventDao: GatedEventDao = GatedEventDao(),
        storage: GatedStorage = GatedStorage(),
    ): Harness {
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir = tempFolder.newFolder("svm_adm_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val liveRepo = RoadInspectionRepository(injectedSessionDao = sessionDao, injectedEventDao = eventDao, evidenceStorage = storage)
        val manager = DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = storage,
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 5_000L,
            demoStorageFactory = { r, runId -> DemoEvidenceStorage(r, demoRunId = runId, ioDispatcher = disp) },
            demoRepositoryFactory = { s, appV, modelV -> DemoInMemoryRepository(s, appV, modelV) },
            awaitStartupCleanup = awaitStartupCleanup
        )
        val modeRepo = ModeAwareRoadInspectionRepository(manager)
        val vm = ScanViewModel(
            detector = PersistenceOrderingDetector(),
            repository = modeRepo,
            evidenceStorage = storage,
            sessionManager = manager,
            evidenceScope = evidenceScope
        )
        return Harness(manager, modeRepo, vm, sessionDao, eventDao, storage)
    }

    private data class Harness(
        val manager: DemoSessionManager,
        val modeRepo: ModeAwareRoadInspectionRepository,
        val vm: ScanViewModel,
        val sessionDao: ControllableSessionDao,
        val eventDao: GatedEventDao,
        val storage: GatedStorage
    )

    @Test
    fun startCameraScan_rejectedWhenTransitionAdmissionBlocked_createsNoPartialScanState() = runTest {
        val barrierEntered = CompletableDeferred<Unit>()
        val barrierRelease = CompletableDeferred<Unit>()
        val h = newHarness(awaitStartupCleanup = {
            barrierEntered.complete(Unit)
            barrierRelease.await()
        })

        val enterJob = async { h.manager.enterDemoMode() }
        barrierEntered.await()

        h.vm.startCameraScan("KA-REJECT", "Gate")
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(h.vm.uiState.value.cameraState.isScanning)
        assertNull(h.vm.uiState.value.cameraState.activeSessionId)
        assertNull(h.vm.activeTrackerForTesting)
        assertFalse(h.vm.hasActiveOrDrainingWorkForTesting())
        assertTrue(h.sessionDao.ops.isEmpty())
        assertTrue(h.vm.uiState.value.cameraState.statusMessage.contains("switching data mode"))

        barrierRelease.complete(Unit)
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
    }

    @Test
    fun tokenRemainsActiveWhileEvidenceOrQueueOutstanding_andUnblocksAfterBothDrain() = runTest {
        val h = newHarness()
        h.vm.startCameraScan("KA-100", "Depot")
        testDispatcher.scheduler.advanceUntilIdle()
        val sid = h.vm.uiState.value.cameraState.activeSessionId!!
        assertTrue(h.manager.hasActiveScan())

        // Suspend evidence persistence mid-flight
        val saveStarted = CompletableDeferred<Unit>().also { h.storage.saveStarted += it }
        val saveGate = CompletableDeferred<Unit>().also { h.storage.saveGates += it }
        h.vm.processCameraFrame(listOf(pothole()), 1_000L, frameBitmap = dummyBitmap())
        testDispatcher.scheduler.runCurrent()
        saveStarted.await()

        // While evidence is active, transition must be blocked
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        // Stop scan while both evidence AND Stop DB finish are gated
        val finishGate = CompletableDeferred<Unit>().also { h.sessionDao.finishDelayQueue += it }
        h.vm.stopCameraScan("Yard")
        testDispatcher.scheduler.runCurrent()

        // Both evidence and queue pending: still blocked
        assertTrue(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        // Unblock queue finish FIRST while evidence is still suspended: token MUST stay held!
        finishGate.complete(Unit)
        testDispatcher.scheduler.runCurrent()
        assertEquals("COMPLETED", h.sessionDao.currentSession(sid)!!.status)
        assertTrue(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        // Now complete evidence persistence: token releases and transition succeeds!
        saveGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(h.manager.hasActiveScan())
        assertFalse(h.vm.hasActiveOrDrainingWorkForTesting())
        assertEquals(1, h.eventDao.inserted.size)
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun tokenRemainsActiveWhileQueueFinishExecutingUntilCommandFinishes() = runTest {
        val enteredFinish = CompletableDeferred<Unit>()
        val releaseFinish = CompletableDeferred<Unit>()
        var tokenHeldInsideFinish = false
        lateinit var managerRef: DemoSessionManager

        val delegateDao = ControllableSessionDao()
        val spyDao = object : com.roadlens.app.data.local.dao.ScanSessionDao by delegateDao {
            override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?): Int {
                tokenHeldInsideFinish = managerRef.hasActiveScan()
                enteredFinish.complete(Unit)
                releaseFinish.await()
                return delegateDao.finishSessionWithLocation(sessionId, status, endedAt, stopLocation)
            }
        }
        val filesDir = tempFolder.newFolder("qfin_${System.nanoTime()}")
        val liveRepo = RoadInspectionRepository(injectedSessionDao = spyDao, injectedEventDao = GatedEventDao(), evidenceStorage = GatedStorage())
        managerRef = DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = GatedStorage(),
            demoEvidenceRootDir = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            ioDispatcher = testDispatcher,
            cleanupScope = backgroundScope
        )
        val vm = ScanViewModel(PersistenceOrderingDetector(), ModeAwareRoadInspectionRepository(managerRef), GatedStorage(), sessionManager = managerRef)
        vm.startCameraScan("KA-Q", "Hub")
        testDispatcher.scheduler.advanceUntilIdle()

        vm.stopCameraScan("End")
        testDispatcher.scheduler.runCurrent()
        enteredFinish.await()
        assertTrue(tokenHeldInsideFinish)
        assertTrue(managerRef.hasActiveScan())
        assertTrue(managerRef.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        releaseFinish.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(managerRef.hasActiveScan())
        assertTrue(managerRef.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun evidenceCancellationMidFlight_rollsBackEvidenceAndReleasesTracking() = runTest {
        val evidenceScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val h = newHarness(evidenceScope = evidenceScope)

        h.vm.startCameraScan("KA-CAN", "Depot")
        testDispatcher.scheduler.advanceUntilIdle()

        val insertStarted = CompletableDeferred<Unit>().also { h.eventDao.insertStarted += it }
        val insertGate = CompletableDeferred<Unit>().also { h.eventDao.insertGates += it }

        h.vm.processCameraFrame(listOf(pothole()), 2_000L, frameBitmap = dummyBitmap())
        testDispatcher.scheduler.runCurrent()
        insertStarted.await()
        assertEquals(1, h.storage.savedPaths.size)
        assertEquals(1, h.vm.activeTrackerForTesting!!.inFlightEvidenceCount())

        // Cancel evidence scope while DB insert is suspended
        evidenceScope.cancel()
        testDispatcher.scheduler.advanceUntilIdle()

        // Rollback deleted saved file and decremented in-flight tracking to 0
        assertEquals(1, h.storage.deletedPaths.size)
        assertEquals(0, h.vm.activeTrackerForTesting!!.inFlightEvidenceCount())
        assertTrue(h.eventDao.inserted.isEmpty())

        h.vm.stopCameraScan("Done")
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun launchEvidenceOnAlreadyCancelledOrPreDispatchCancelledScope_recyclesAndDoesNotLeakToken() = runTest {
        val recycles = AtomicInteger(0)
        val drained = AtomicBoolean(false)
        val cancelledScope = CoroutineScope(SupervisorJob().apply { cancel() } + testDispatcher)
        val h = newHarness(evidenceScope = cancelledScope)

        val token = h.manager.tryAcquireScanAdmission()!!
        val tracker = ScanAdmissionTracker(1L, token) { drained.set(true) }
        assertFalse(tracker.launchEvidence(cancelledScope, { recycles.incrementAndGet() }) {
            error("Body must not execute on already-cancelled scope")
        })
        assertEquals(1, recycles.get())
        assertEquals(0, tracker.inFlightEvidenceCount())

        tracker.markDraining()
        tracker.markQueueDrained()
        assertTrue(token.isReleased())
        assertTrue(drained.get())
        assertFalse(h.manager.hasActiveScan())

        // Also test canceling scope AFTER launchEvidence admits work but BEFORE body starts executing
        val lazyScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val recycles2 = AtomicInteger(0)
        var bodyRan = false
        val token2 = h.manager.tryAcquireScanAdmission()!!
        val tracker2 = ScanAdmissionTracker(2L, token2)
        assertTrue(tracker2.launchEvidence(lazyScope, { recycles2.incrementAndGet() }) {
            bodyRan = true
        })
        assertEquals(1, tracker2.inFlightEvidenceCount())
        lazyScope.cancel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(bodyRan)
        assertEquals(1, recycles2.get())
        assertEquals(0, tracker2.inFlightEvidenceCount())
        tracker2.markDraining()
        tracker2.markQueueDrained()
        assertTrue(token2.isReleased())

        // Also verify through ScanViewModel with already-cancelled evidenceScope
        h.vm.startCameraScan("KA-PRECAN", "Gate")
        testDispatcher.scheduler.advanceUntilIdle()
        h.vm.processCameraFrame(listOf(pothole()), 3_000L, frameBitmap = dummyBitmap())
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(0, h.vm.activeTrackerForTesting!!.inFlightEvidenceCount())

        h.vm.stopCameraScan("Yard")
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun onCleared_drainsAcceptedEvidenceAndQueueBeforeReleasingTokenAndCancellingOwnScope() = runTest {
        val h = newHarness()
        val store = ViewModelStore()
        store.put("scan", h.vm)

        h.vm.startCameraScan("KA-CLR", "Depot")
        testDispatcher.scheduler.advanceUntilIdle()
        val sid = h.vm.uiState.value.cameraState.activeSessionId!!
        assertTrue(h.manager.hasActiveScan())

        // Suspend evidence persistence on ScanViewModel's internal ownEvidenceScope
        val insertStarted = CompletableDeferred<Unit>().also { h.eventDao.insertStarted += it }
        val insertGate = CompletableDeferred<Unit>().also { h.eventDao.insertGates += it }
        h.vm.processCameraFrame(listOf(pothole()), 4_000L, frameBitmap = dummyBitmap())
        testDispatcher.scheduler.runCurrent()
        insertStarted.await()

        // Clear ViewModel while evidence is in flight
        store.clear()
        testDispatcher.scheduler.runCurrent()

        // Subsequent frames must not launch new work after onCleared
        h.vm.processCameraFrame(listOf(pothole(left = 320f)), 5_000L, frameBitmap = dummyBitmap())
        assertTrue(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        // Complete accepted evidence persistence -> queue + evidence both drained -> token releases!
        insertGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(h.manager.hasActiveScan())
        assertFalse(h.vm.hasActiveOrDrainingWorkForTesting())
        assertEquals(1, h.eventDao.inserted.size)
        assertEquals(sid, h.eventDao.inserted.first().sessionId)
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)

        // Idle onCleared does not block or crash subsequent scans or mode switches
        val hIdle = newHarness()
        val idleStore = ViewModelStore().apply { put("idle", hIdle.vm) }
        idleStore.clear()
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(hIdle.manager.hasActiveScan())
        assertTrue(hIdle.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun backToBackAttempts_oldAttemptDrainDoesNotReleaseNewerAttemptToken() = runTest {
        val h = newHarness()

        // Attempt 1 starts and suspends evidence
        h.vm.startCameraScan("KA-1", "A")
        testDispatcher.scheduler.advanceUntilIdle()
        val t1 = h.vm.activeTrackerForTesting!!
        val saveStarted1 = CompletableDeferred<Unit>().also { h.storage.saveStarted += it }
        val saveGate1 = CompletableDeferred<Unit>().also { h.storage.saveGates += it }
        h.vm.processCameraFrame(listOf(pothole()), 1_000L, frameBitmap = dummyBitmap())
        testDispatcher.scheduler.runCurrent()
        saveStarted1.await()

        // Stop Attempt 1 (still draining) and immediately start Attempt 2
        h.vm.stopCameraScan("B")
        h.vm.startCameraScan("KA-2", "B")
        testDispatcher.scheduler.advanceUntilIdle()
        val t2 = h.vm.activeTrackerForTesting!!
        assertFalse(t1.isTokenReleased())
        assertFalse(t2.isTokenReleased())
        assertTrue(h.manager.hasActiveScan())

        // Finish Attempt 1 drain: T1 releases, but T2 remains active and blocks transition!
        saveGate1.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(t1.isTokenReleased())
        assertFalse(t2.isTokenReleased())
        assertTrue(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        // Stop Attempt 2 -> now both drained and transition succeeds
        h.vm.stopCameraScan("C")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(t2.isTokenReleased())
        assertFalse(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun oldViewModelOnCleared_cannotOverwriteOrReleaseNewerViewModelTokenOrGuard() = runTest {
        val h = newHarness()
        val oldStore = ViewModelStore().apply { put("old", h.vm) }
        val newerGuard = object : ActiveScanGuard {
            override fun hasBlockingScanActivity(): Boolean = false
        }
        h.manager.attachScanGuard(newerGuard)

        val newVm = ScanViewModel(
            detector = PersistenceOrderingDetector(),
            repository = h.modeRepo,
            evidenceStorage = h.storage,
            sessionManager = h.manager
        )
        val newStore = ViewModelStore().apply { put("new", newVm) }

        h.vm.startCameraScan("KA-OLD", "A")
        newVm.startCameraScan("KA-NEW", "B")
        testDispatcher.scheduler.advanceUntilIdle()
        val newTracker = newVm.activeTrackerForTesting!!

        oldStore.clear()
        testDispatcher.scheduler.advanceUntilIdle()

        // Newer ViewModel's token and scanGuard remain intact
        assertFalse(newTracker.isTokenReleased())
        assertTrue(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        newStore.clear()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(newTracker.isTokenReleased())
        assertFalse(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun multipleConcurrentEvidenceOperations_holdTokenUntilLastCompletes() = runTest {
        val h = newHarness()
        h.vm.startCameraScan("KA-CONC", "Hub")
        testDispatcher.scheduler.advanceUntilIdle()

        val started1 = CompletableDeferred<Unit>().also { h.storage.saveStarted += it }
        val started2 = CompletableDeferred<Unit>().also { h.storage.saveStarted += it }
        val gate1 = CompletableDeferred<Unit>().also { h.storage.saveGates += it }
        val gate2 = CompletableDeferred<Unit>().also { h.storage.saveGates += it }

        h.vm.processCameraFrame(listOf(pothole(left = 50f)), 1_000L, frameBitmap = dummyBitmap())
        h.vm.processCameraFrame(listOf(pothole(left = 350f)), 1_200L, frameBitmap = dummyBitmap())
        testDispatcher.scheduler.runCurrent()
        started1.await()
        started2.await()
        assertEquals(2, h.vm.activeTrackerForTesting!!.inFlightEvidenceCount())

        h.vm.stopCameraScan("End")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(h.manager.hasActiveScan())

        gate1.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        gate2.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(h.manager.hasActiveScan())
        assertEquals(2, h.eventDao.inserted.size)
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun multithreadedRace_startCameraScanVsEnterDemoMode_neverRunsScanAndModeSwitchConcurrently() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(60) { iter ->
                val filesDir = tempFolder.newFolder("vm_race_${iter}_${System.nanoTime()}")
                val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
                val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val evidenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                try {
                    val sessionDao = ControllableSessionDao()
                    val eventDao = GatedEventDao()
                    val storage = GatedStorage()
                    val liveRepo = RoadInspectionRepository(injectedSessionDao = sessionDao, injectedEventDao = eventDao, evidenceStorage = storage)
                    val manager = DemoSessionManager(
                        productionDataSource = liveRepo,
                        productionEvidenceStorage = storage,
                        demoEvidenceRootDir = demoRoot,
                        ioDispatcher = Dispatchers.IO,
                        cleanupScope = cleanupScope,
                        drainTimeoutMs = 1_000L
                    )
                    val vm = ScanViewModel(
                        detector = PersistenceOrderingDetector(),
                        repository = ModeAwareRoadInspectionRepository(manager),
                        evidenceStorage = storage,
                        persistenceScope = persistenceScope,
                        sessionManager = manager,
                        evidenceScope = evidenceScope
                    )

                    val barrier = CyclicBarrier(2)
                    val switchResult = AtomicReference<ModeTransitionResult?>(null)
                    val startFuture = pool.submit {
                        barrier.await(5, TimeUnit.SECONDS)
                        vm.startCameraScan("KA-RACE-$iter", "Depot")
                    }
                    val switchFuture = pool.submit {
                        barrier.await(5, TimeUnit.SECONDS)
                        switchResult.set(runBlocking { manager.enterDemoMode() })
                    }
                    startFuture.get(5, TimeUnit.SECONDS)
                    switchFuture.get(5, TimeUnit.SECONDS)

                    val res = switchResult.get()!!
                    val tracker = vm.activeTrackerForTesting
                    if (res is ModeTransitionResult.BlockedByActiveScan) {
                        assertNotNull(tracker)
                        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
                        vm.stopCameraScan("End")
                        while (manager.hasActiveScan()) Thread.yield()
                        assertTrue(runBlocking { manager.enterDemoMode() } is ModeTransitionResult.Switched)
                    } else {
                        assertTrue(res is ModeTransitionResult.Switched)
                        // If startCameraScan happened after DEMO published, wait/drain cleanly
                        if (tracker != null) {
                            vm.stopCameraScan("End")
                            while (manager.hasActiveScan()) Thread.yield()
                        }
                    }
                    assertTrue(evidenceScope.isActive)
                } finally {
                    evidenceScope.cancel()
                    persistenceScope.cancel()
                    cleanupScope.cancel()
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun duplicateStartCameraScan_withoutStop_rejectsSecondAttemptWithoutLeakingTokenOrMutatingState() = runTest {
        val h = newHarness()

        // Duplicate call while Start #1 is still in-flight (before isScanning turns true) and while active
        h.vm.startCameraScan("KA-FIRST", "Depot 1")
        val originalTracker = h.vm.activeTrackerForTesting!!
        h.vm.startCameraScan("KA-DUP-1", "Depot Dup 1")
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(h.vm.uiState.value.cameraState.isScanning)
        assertEquals("KA-FIRST", h.vm.uiState.value.vehicleRegistration)
        assertEquals("Depot 1", h.vm.uiState.value.cameraState.startLocation)
        assertSame(originalTracker, h.vm.activeTrackerForTesting)
        assertEquals(1, h.sessionDao.ops.count { it == "START:ACTIVE" })

        // Duplicate call while session #1 is actively scanning must not corrupt UI or leak a token
        h.vm.startCameraScan("KA-DUP-2", "Depot Dup 2")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(h.vm.uiState.value.cameraState.isScanning)
        assertEquals("KA-FIRST", h.vm.uiState.value.vehicleRegistration)
        assertEquals(1, h.sessionDao.ops.count { it == "START:ACTIVE" })
        assertSame(originalTracker, h.vm.activeTrackerForTesting)

        // Stopping drains original attempt completely and allows mode transition + subsequent scan
        h.vm.stopCameraScan("Yard 1")
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(h.manager.hasActiveScan())
        assertFalse(h.vm.hasActiveOrDrainingWorkForTesting())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)

        h.vm.startCameraScan("KA-SECOND", "Demo Depot")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(h.vm.uiState.value.cameraState.isScanning)
        assertTrue(h.manager.hasActiveScan())
        h.vm.stopCameraScan("Demo End")
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(h.manager.hasActiveScan())
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun duplicateStartCameraScan_followedByOnCleared_drainsOriginalTokenWithoutLeaking() = runTest {
        val h = newHarness()
        val store = ViewModelStore().apply { put("dup_clear", h.vm) }

        h.vm.startCameraScan("KA-ORIG", "Depot")
        h.vm.startCameraScan("KA-DUP", "DupDepot")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, h.sessionDao.ops.count { it == "START:ACTIVE" })

        store.clear()
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(h.manager.hasActiveScan())
        assertFalse(h.vm.hasActiveOrDrainingWorkForTesting())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun concurrentDuplicateStartCameraScan_onlyOneCallerAdmittedAndNoTokenLeaks() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(40) { iter ->
                val filesDir = tempFolder.newFolder("dup_race_${iter}_${System.nanoTime()}")
                val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
                val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val evidenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                try {
                    val sessionDao = ControllableSessionDao()
                    val storage = GatedStorage()
                    val liveRepo = RoadInspectionRepository(injectedSessionDao = sessionDao, injectedEventDao = GatedEventDao(), evidenceStorage = storage)
                    val manager = DemoSessionManager(
                        productionDataSource = liveRepo,
                        productionEvidenceStorage = storage,
                        demoEvidenceRootDir = demoRoot,
                        ioDispatcher = Dispatchers.IO,
                        cleanupScope = cleanupScope,
                        drainTimeoutMs = 1_000L
                    )
                    val vm = ScanViewModel(
                        detector = PersistenceOrderingDetector(),
                        repository = ModeAwareRoadInspectionRepository(manager),
                        evidenceStorage = storage,
                        persistenceScope = persistenceScope,
                        sessionManager = manager,
                        evidenceScope = evidenceScope
                    )
                    val barrier = CyclicBarrier(4)
                    val futures = (0 until 4).map { idx ->
                        pool.submit {
                            barrier.await(5, TimeUnit.SECONDS)
                            vm.startCameraScan("KA-C-$idx", "Depot-$idx")
                        }
                    }
                    futures.forEach { it.get(5, TimeUnit.SECONDS) }

                    while (sessionDao.ops.none { it == "START:ACTIVE" }) Thread.yield()
                    vm.stopCameraScan("Done")
                    while (manager.hasActiveScan() || vm.hasActiveOrDrainingWorkForTesting()) Thread.yield()

                    assertEquals(1, sessionDao.ops.count { it == "START:ACTIVE" })
                    assertTrue(runBlocking { manager.enterDemoMode() } is ModeTransitionResult.Switched)
                } finally {
                    evidenceScope.cancel()
                    persistenceScope.cancel()
                    cleanupScope.cancel()
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun trackerOnDrainedFailure_stillReleasesTokenOnceAndDoesNotMaskPrimaryEvidenceFailure() = runTest {
        val h = newHarness()
        val token = h.manager.tryAcquireScanAdmission()!!
        val tracker = ScanAdmissionTracker(1L, token) {
            throw IllegalStateException("onDrained failure")
        }

        tracker.markDraining()
        tracker.markQueueDrained()

        assertTrue(token.isReleased())
        assertTrue(tracker.isTokenReleased())
        assertEquals(0, tracker.inFlightEvidenceCount())
        assertFalse(h.manager.hasActiveScan())
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)

        // Also ensure onDrained throwing during completeOnce() in launchEvidence does not mask primary exception
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
        val token2 = h.manager.tryAcquireScanAdmission()!!
        val uncaught = CompletableDeferred<Throwable>()
        val handler = CoroutineExceptionHandler { _, throwable -> uncaught.complete(throwable) }
        val tracker2 = ScanAdmissionTracker(2L, token2) { throw IllegalStateException("onDrained boom 2") }
        val scope = CoroutineScope(SupervisorJob() + testDispatcher + handler)
        assertTrue(
            tracker2.launchEvidence(scope, {}) {
                throw IllegalArgumentException("Primary evidence error")
            }
        )
        tracker2.markDraining()
        tracker2.markQueueDrained()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(uncaught.await() is IllegalArgumentException)
        assertTrue(token2.isReleased())
        assertEquals(0, tracker2.inFlightEvidenceCount())
        assertFalse(h.manager.hasActiveScan())
        scope.cancel()
    }

    @Test
    fun onCleared_whileStartIsPendingOrFailsAsynchronously_drainsTokenLeaseAndEvidenceScope() = runTest {
        // Case 1: Start succeeds asynchronously after onCleared() without stopCameraScan()
        val startEntered1 = CompletableDeferred<Unit>()
        val startGate1 = CompletableDeferred<Unit>()
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir1 = tempFolder.newFolder("clr_pending_${System.nanoTime()}")
        val liveRepo1 = RoadInspectionRepository(injectedSessionDao = ControllableSessionDao(), injectedEventDao = GatedEventDao(), evidenceStorage = GatedStorage())
        val gatedRepo1 = object : RoadInspectionDataSource by liveRepo1 {
            override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String {
                startEntered1.complete(Unit)
                startGate1.await()
                return liveRepo1.startSession(vehicleLabel, routeLabel, sourceMode, startLocation, operatorLabel)
            }
        }
        val manager1 = DemoSessionManager(
            productionDataSource = gatedRepo1,
            productionEvidenceStorage = GatedStorage(),
            demoEvidenceRootDir = File(filesDir1, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            ioDispatcher = disp,
            cleanupScope = backgroundScope
        )
        val vm1 = ScanViewModel(PersistenceOrderingDetector(), ModeAwareRoadInspectionRepository(manager1), GatedStorage(), sessionManager = manager1)
        val store1 = ViewModelStore().apply { put("pending", vm1) }

        vm1.startCameraScan("KA-PEND", "Depot")
        testDispatcher.scheduler.runCurrent()
        startEntered1.await()
        assertTrue(manager1.hasActiveScan())

        // Clear while Start is still suspended inside repository.startSession
        store1.clear()
        testDispatcher.scheduler.runCurrent()
        assertTrue(manager1.hasActiveScan())
        assertTrue(manager1.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        startGate1.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(manager1.hasActiveScan())
        assertFalse(vm1.hasActiveOrDrainingWorkForTesting())
        assertTrue(manager1.enterDemoMode() is ModeTransitionResult.Switched)

        // Case 2: Start fails asynchronously after onCleared() without stopCameraScan()
        val startEntered2 = CompletableDeferred<Unit>()
        val startGate2 = CompletableDeferred<Unit>()
        val filesDir2 = tempFolder.newFolder("clr_fail_${System.nanoTime()}")
        val liveRepo2 = RoadInspectionRepository(injectedSessionDao = ControllableSessionDao(), injectedEventDao = GatedEventDao(), evidenceStorage = GatedStorage())
        val gatedRepo2 = object : RoadInspectionDataSource by liveRepo2 {
            override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String {
                startEntered2.complete(Unit)
                startGate2.await()
                throw IllegalStateException("Async start failure")
            }
        }
        val manager2 = DemoSessionManager(
            productionDataSource = gatedRepo2,
            productionEvidenceStorage = GatedStorage(),
            demoEvidenceRootDir = File(filesDir2, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            ioDispatcher = disp,
            cleanupScope = backgroundScope
        )
        val vm2 = ScanViewModel(PersistenceOrderingDetector(), ModeAwareRoadInspectionRepository(manager2), GatedStorage(), sessionManager = manager2)
        val store2 = ViewModelStore().apply { put("fail", vm2) }

        vm2.startCameraScan("KA-FAIL", "Depot")
        testDispatcher.scheduler.runCurrent()
        startEntered2.await()
        store2.clear()
        testDispatcher.scheduler.runCurrent()
        assertTrue(manager2.hasActiveScan())

        startGate2.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(manager2.hasActiveScan())
        assertFalse(vm2.hasActiveOrDrainingWorkForTesting())
        assertTrue(manager2.enterDemoMode() is ModeTransitionResult.Switched)
    }
}
