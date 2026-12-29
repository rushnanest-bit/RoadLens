package com.roadlens.app.data.mode

import android.graphics.Bitmap
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic unit and multithreaded race tests for atomic scan admission and
 * transition gating in [DemoSessionManager].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DemoSessionManagerScanAdmissionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun TestScope.newManager(
        drainTimeoutMs: Long = 500L,
        awaitStartupCleanup: suspend () -> Unit = {},
        demoStorageFactoryOverride: ((File, String) -> DemoEvidenceStorage)? = null
    ): DemoSessionManager {
        val filesDir = tempFolder.newFolder("adm_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val disp = coroutineContext[CoroutineDispatcher]!!
        return DemoSessionManager(
            productionDataSource = NoOpDataSource(),
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = drainTimeoutMs,
            demoStorageFactory = demoStorageFactoryOverride ?: { root, runId ->
                DemoEvidenceStorage(root, demoRunId = runId, ioDispatcher = disp)
            },
            demoRepositoryFactory = { storage, appV, modelV -> DemoInMemoryRepository(storage, appV, modelV) },
            awaitStartupCleanup = awaitStartupCleanup
        )
    }

    @Test
    fun tryAcquireScanAdmission_succeedsInLiveAndDemoModes() = runTest {
        val manager = newManager()
        val liveToken = manager.tryAcquireScanAdmission()
        assertNotNull(liveToken)
        assertEquals(AppDataMode.LIVE, liveToken!!.context.mode)
        assertEquals(1L, liveToken.generationId)
        assertTrue(manager.hasActiveScan())
        liveToken.close()
        assertFalse(manager.hasActiveScan())

        val switched = manager.enterDemoMode() as ModeTransitionResult.Switched
        val demoToken = manager.tryAcquireScanAdmission()
        assertNotNull(demoToken)
        assertEquals(AppDataMode.DEMO, demoToken!!.context.mode)
        assertEquals(switched.context.generationId, demoToken.generationId)
        assertEquals(switched.context.demoRunId, demoToken.context.demoRunId)
        assertTrue(manager.hasActiveScan())
        demoToken.close()
        assertFalse(manager.hasActiveScan())
    }

    @Test
    fun tryAcquireScanAdmission_failsOnceTransitionBlocksAdmissionDuringBarrierAndGateDrain() = runTest {
        val barrierEntered = CompletableDeferred<Unit>()
        val releaseBarrier = CompletableDeferred<Unit>()
        val manager = newManager(
            awaitStartupCleanup = {
                barrierEntered.complete(Unit)
                releaseBarrier.await()
            }
        )

        // During startup barrier inside enterDemoMode
        val enterJob = async { manager.enterDemoMode() }
        barrierEntered.await()
        assertTrue(manager.isTransitionAdmissionBlocked())
        assertNull(manager.tryAcquireScanAdmission())

        // Unblock barrier while a LIVE lease blocks gate drain
        val liveLease = manager.tryAcquireLease()!!
        releaseBarrier.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(enterJob.isCompleted)
        assertNull(manager.tryAcquireScanAdmission())

        liveLease.close()
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        assertFalse(manager.isTransitionAdmissionBlocked())

        // During DEMO->LIVE gate drain inside exitDemoMode
        val demoLease = manager.tryAcquireLease()!!
        val exitJob = async { manager.exitDemoMode() }
        testScheduler.runCurrent()
        assertFalse(exitJob.isCompleted)
        assertTrue(manager.isTransitionAdmissionBlocked())
        assertNull(manager.tryAcquireScanAdmission())

        demoLease.close()
        assertTrue(exitJob.await() is ModeTransitionResult.Switched)
        assertFalse(manager.isTransitionAdmissionBlocked())
        manager.tryAcquireScanAdmission()!!.close()
    }

    @Test
    fun activeScanToken_blocksTransitionsWithoutClosingGate_andReleasingTokenUnblocks() = runTest {
        val manager = newManager()

        // LIVE active scan token blocks enterDemoMode without closing LIVE gate
        val liveToken = manager.tryAcquireScanAdmission()!!
        val blockedEnter = manager.enterDemoMode()
        assertTrue(blockedEnter is ModeTransitionResult.BlockedByActiveScan)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertFalse(manager.isTransitionAdmissionBlocked())
        assertNotNull(manager.tryAcquireLease()?.also { it.close() })

        // Releasing token unblocks enterDemoMode
        liveToken.close()
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)

        // DEMO active scan token blocks exitDemoMode without closing DEMO gate or publishing LIVE
        val demoToken = manager.tryAcquireScanAdmission()!!
        val blockedExit = manager.exitDemoMode()
        assertTrue(blockedExit is ModeTransitionResult.BlockedByActiveScan)
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
        assertFalse(manager.isTransitionAdmissionBlocked())
        assertNotNull(manager.tryAcquireLease()?.also { it.close() })

        demoToken.close()
        val exited = manager.exitDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.LIVE, exited.context.mode)
    }

    @Test
    fun scanAdmissionToken_closeIsIdempotentThreadSafeAndIsolatedAcrossTokens() = runTest {
        val manager = newManager()
        val token1 = manager.tryAcquireScanAdmission()!!
        val token2 = manager.tryAcquireScanAdmission()!!

        val pool = Executors.newFixedThreadPool(4)
        try {
            val barrier = CyclicBarrier(4)
            val tasks = (0 until 4).map {
                pool.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    token1.close()
                }
            }
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertTrue(token1.isReleased())
        assertFalse(token2.isReleased())
        assertTrue(manager.hasActiveScan())
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        token2.close()
        assertTrue(token2.isReleased())
        assertFalse(manager.hasActiveScan())
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun cancelledOrFailedEnterDemoMode_restoresScanAdmissionInLiveMode() = runTest {
        // 1. Cancellation at startup barrier restores scan admission
        val barrierEntered = CompletableDeferred<Unit>()
        val barrierRelease = CompletableDeferred<Unit>()
        val cancelManager = newManager(
            awaitStartupCleanup = {
                barrierEntered.complete(Unit)
                barrierRelease.await()
            }
        )
        val cancelJob = launch { cancelManager.enterDemoMode() }
        barrierEntered.await()
        assertNull(cancelManager.tryAcquireScanAdmission())
        cancelJob.cancel()
        cancelJob.join()
        assertFalse(cancelManager.isTransitionAdmissionBlocked())
        cancelManager.tryAcquireScanAdmission()!!.close()

        // 1b. Cancellation during gate drain restores scan admission and reopens gate
        val gateCancelManager = newManager(drainTimeoutMs = 5_000L)
        val blockingLease = gateCancelManager.tryAcquireLease()!!
        val gateCancelJob = launch { gateCancelManager.enterDemoMode() }
        testScheduler.runCurrent()
        assertTrue(gateCancelManager.isTransitionAdmissionBlocked())
        assertNull(gateCancelManager.tryAcquireScanAdmission())
        gateCancelJob.cancel()
        gateCancelJob.join()
        blockingLease.close()
        assertFalse(gateCancelManager.isTransitionAdmissionBlocked())
        assertNotNull(gateCancelManager.tryAcquireLease()?.also { it.close() })
        gateCancelManager.tryAcquireScanAdmission()!!.close()

        // 2. Startup barrier failure restores scan admission
        val failingBarrierManager = newManager(awaitStartupCleanup = { throw IllegalStateException("cleanup boom") })
        val barrierFail = failingBarrierManager.enterDemoMode() as ModeTransitionResult.TransitionFailed
        assertTrue(barrierFail.rolledBackToLive)
        assertFalse(failingBarrierManager.isTransitionAdmissionBlocked())
        failingBarrierManager.tryAcquireScanAdmission()!!.close()

        // 3. Drain timeout failure restores scan admission
        val timeoutManager = newManager(drainTimeoutMs = 20L)
        val lease = timeoutManager.tryAcquireLease()!!
        val timeoutFail = timeoutManager.enterDemoMode() as ModeTransitionResult.TransitionFailed
        assertTrue(timeoutFail.rolledBackToLive)
        lease.close()
        assertFalse(timeoutManager.isTransitionAdmissionBlocked())
        timeoutManager.tryAcquireScanAdmission()!!.close()

        // 4. Demo storage factory failure restores scan admission
        val factoryFailManager = newManager(
            demoStorageFactoryOverride = { _, _ -> throw IllegalStateException("disk full") }
        )
        val factoryFail = factoryFailManager.enterDemoMode() as ModeTransitionResult.TransitionFailed
        assertTrue(factoryFail.rolledBackToLive)
        assertFalse(factoryFailManager.isTransitionAdmissionBlocked())
        factoryFailManager.tryAcquireScanAdmission()!!.close()
    }

    @Test
    fun detachScanGuard_doesNotClearNewerGuard() = runTest {
        val manager = newManager()
        val oldGuard = object : ActiveScanGuard {
            override fun hasBlockingScanActivity(): Boolean = false
        }
        val newGuard = object : ActiveScanGuard {
            override fun hasBlockingScanActivity(): Boolean = true
        }
        manager.attachScanGuard(oldGuard)
        manager.attachScanGuard(newGuard)

        manager.detachScanGuard(oldGuard)
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)

        manager.detachScanGuard(newGuard)
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun concurrentRace_scanAdmissionVsEnterAndExitDemoMode_neverAdmitsAndSwitchesInSameGeneration() {
        val iterations = 150
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(iterations) { iter ->
                val filesDir = tempFolder.newFolder("race_${iter}_${System.nanoTime()}")
                val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
                val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                try {
                    val manager = DemoSessionManager(
                        productionDataSource = NoOpDataSource(),
                        productionEvidenceStorage = NoOpStorage(),
                        demoEvidenceRootDir = demoRoot,
                        ioDispatcher = Dispatchers.IO,
                        cleanupScope = cleanupScope,
                        drainTimeoutMs = 500L
                    )

                    // Race enterDemoMode vs tryAcquireScanAdmission from LIVE
                    val enterBarrier = CyclicBarrier(2)
                    val acquiredToken = AtomicReference<ScanAdmissionToken?>(null)
                    val transitionResult = AtomicReference<ModeTransitionResult?>(null)
                    val tokenObservedAfter = CountDownLatch(1)

                    val scanFuture = pool.submit {
                        enterBarrier.await(5, TimeUnit.SECONDS)
                        val tok = manager.tryAcquireScanAdmission()
                        acquiredToken.set(tok)
                        tokenObservedAfter.countDown()
                    }
                    val enterFuture = pool.submit {
                        enterBarrier.await(5, TimeUnit.SECONDS)
                        val res = runBlocking { manager.enterDemoMode() }
                        transitionResult.set(res)
                    }
                    scanFuture.get(5, TimeUnit.SECONDS)
                    enterFuture.get(5, TimeUnit.SECONDS)

                    val tok = acquiredToken.get()
                    val res = transitionResult.get()!!
                    when (res) {
                        is ModeTransitionResult.BlockedByActiveScan -> {
                            assertNotNull("BlockedByActiveScan requires an active token in iteration $iter", tok)
                            assertEquals(AppDataMode.LIVE, tok!!.context.mode)
                            assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
                            tok.close()
                            assertTrue(runBlocking { manager.enterDemoMode() } is ModeTransitionResult.Switched)
                        }
                        is ModeTransitionResult.Switched -> {
                            // If a token was acquired, it could only be for the NEW DEMO generation after publication
                            if (tok != null) {
                                assertEquals(AppDataMode.DEMO, tok.context.mode)
                                assertEquals(res.context.generationId, tok.generationId)
                                tok.close()
                            }
                        }
                        else -> error("Unexpected enterDemoMode result in race: $res")
                    }

                    // Now in DEMO, race exitDemoMode vs tryAcquireScanAdmission
                    assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
                    val demoGen = manager.currentContext.generationId
                    val exitBarrier = CyclicBarrier(2)
                    val exitToken = AtomicReference<ScanAdmissionToken?>(null)
                    val exitResult = AtomicReference<ModeTransitionResult?>(null)

                    val demoScanFuture = pool.submit {
                        exitBarrier.await(5, TimeUnit.SECONDS)
                        exitToken.set(manager.tryAcquireScanAdmission())
                    }
                    val exitFuture = pool.submit {
                        exitBarrier.await(5, TimeUnit.SECONDS)
                        exitResult.set(runBlocking { manager.exitDemoMode() })
                    }
                    demoScanFuture.get(5, TimeUnit.SECONDS)
                    exitFuture.get(5, TimeUnit.SECONDS)

                    val eTok = exitToken.get()
                    val eRes = exitResult.get()!!
                    when (eRes) {
                        is ModeTransitionResult.BlockedByActiveScan -> {
                            assertNotNull(eTok)
                            assertEquals(demoGen, eTok!!.generationId)
                            assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
                            eTok.close()
                            assertTrue(runBlocking { manager.exitDemoMode() } is ModeTransitionResult.Switched)
                        }
                        is ModeTransitionResult.Switched -> {
                            if (eTok != null) {
                                assertNotEquals(demoGen, eTok.generationId)
                                assertEquals(AppDataMode.LIVE, eTok.context.mode)
                                eTok.close()
                            }
                        }
                        else -> error("Unexpected exitDemoMode result in race: $eRes")
                    }
                } finally {
                    cleanupScope.cancel()
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private class NoOpDataSource : RoadInspectionDataSource {
        override val totalSessions: Flow<Int> = MutableStateFlow(0)
        override val totalHazards: Flow<Int> = MutableStateFlow(0)
        override val totalPotholes: Flow<Int> = MutableStateFlow(0)
        override val pendingReviews: Flow<Int> = MutableStateFlow(0)
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String = "s"
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String): Int = 1
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) = Unit
        override suspend fun deleteSession(sessionId: String) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = MutableStateFlow(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) = Unit
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = MutableStateFlow(emptyList())
        override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = MutableStateFlow(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = MutableStateFlow(null)
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) = Unit
        override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = MutableStateFlow(emptyList())
        override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = MutableStateFlow(emptyList())
        override suspend fun getFleetExportSnapshot(): ExportDataSnapshot = ExportDataSnapshot(emptyList(), emptyList(), emptyList())
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = null
    }

    private class NoOpStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }
}
