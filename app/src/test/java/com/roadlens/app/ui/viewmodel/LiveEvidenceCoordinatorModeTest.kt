package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeLeaseInvalidException
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.DemoStorageRetiredException
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Deterministic concurrency, generation-pinning, rollback, and outcome tests for [LiveEvidenceCoordinator].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveEvidenceCoordinatorModeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class RecordingEventDao : DetectionEventDao {
        val inserted = mutableListOf<DetectionEventEntity>()
        var insertGate: CompletableDeferred<Unit>? = null
        var insertEntered: CompletableDeferred<Unit>? = null
        var throwOnInsert: Throwable? = null
        private val flow = MutableStateFlow<List<DetectionEventEntity>>(emptyList())

        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) {
            insertEntered?.complete(Unit)
            insertGate?.await()
            throwOnInsert?.let { throw it }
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

    private fun TestScope.newFixture(
        drainTimeoutMs: Long = 5_000L,
        prodWriteGate: CompletableDeferred<Unit>? = null,
        prodWriteEntered: CompletableDeferred<Unit>? = null,
        demoWriteGate: CompletableDeferred<Unit>? = null,
        demoWriteEntered: CompletableDeferred<Unit>? = null,
        onDemoStorage: (DemoEvidenceStorage) -> Unit = {},
        demoRepoFactory: ((DemoEvidenceStorage, String, String) -> RoadInspectionDataSource)? = null,
    ): Fixture {
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir = tempFolder.newFolder("files_${System.nanoTime()}")
        val prodRoot = File(filesDir, "evidence")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val prodSessionDao = ControllableSessionDao()
        val prodEventDao = RecordingEventDao()
        val prodRepo = RoadInspectionRepository(injectedSessionDao = prodSessionDao, injectedEventDao = prodEventDao)
        val prodStorage = LocalEvidenceStorage(
            rootDir = prodRoot,
            ioDispatcher = disp,
            annotateBitmap = { bmp, _ -> bmp },
            bitmapWriter = { _, file ->
                prodWriteEntered?.complete(Unit)
                if (prodWriteGate != null) {
                    @Suppress("UNCHECKED_CAST")
                    while (!prodWriteGate.isCompleted) Thread.yield()
                }
                file.writeBytes(byteArrayOf(1, 2, 3))
                true
            }
        )
        val manager = DemoSessionManager(
            productionDataSource = prodRepo,
            productionEvidenceStorage = prodStorage,
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = drainTimeoutMs,
            demoStorageFactory = { root, runId ->
                DemoEvidenceStorage(
                    demoEvidenceRootDir = root,
                    demoRunId = runId,
                    ioDispatcher = disp,
                    annotateBitmap = { bmp, _ -> bmp },
                    bitmapWriter = { _, file ->
                        demoWriteEntered?.complete(Unit)
                        if (demoWriteGate != null) {
                            while (!demoWriteGate.isCompleted) Thread.yield()
                        }
                        file.writeBytes(byteArrayOf(4, 5, 6))
                        true
                    }
                ).also(onDemoStorage)
            },
            demoRepositoryFactory = demoRepoFactory ?: { storage, appV, modelV -> DemoInMemoryRepository(storage, appV, modelV) }
        )
        return Fixture(manager, prodRepo, prodEventDao, prodStorage, prodRoot)
    }

    private data class Fixture(
        val manager: DemoSessionManager,
        val prodRepo: RoadInspectionRepository,
        val prodEventDao: RecordingEventDao,
        val prodStorage: LocalEvidenceStorage,
        val prodRoot: File,
    )

    @Test
    fun liveAndDemoGenerations_pinMatchingStorageAndRepository_andIsolateDemoFixture() = runTest {
        var demoStorage: DemoEvidenceStorage? = null
        val fx = newFixture(onDemoStorage = { demoStorage = it })
        val outcomes = mutableListOf<EvidencePersistOutcome>()
        val coordinator = LiveEvidenceCoordinator(null, null, sessionManager = fx.manager, onOutcome = outcomes::add)

        val liveSid = fx.manager.withRepository { it.startSession("KA-01", "LiveRoute", "CAMERA") }
        var liveRecycles = 0
        coordinator.persistAcceptedEvidence(liveSid, listOf(pothole()), 1_000L, 12.9, 77.5, 5f, dummyBitmap()) {
            liveRecycles++
        }
        assertEquals(1, liveRecycles)
        assertEquals(1, fx.prodEventDao.inserted.size)
        val liveEv = fx.prodEventDao.inserted.single()
        assertTrue(File(liveEv.originalEvidencePath!!).canonicalPath.startsWith(fx.prodRoot.canonicalPath))
        assertTrue(File(liveEv.evidencePath!!).exists())

        assertTrue(fx.manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoSid = fx.manager.withRepository { it.startSession("DEMO-1", "DemoRoute", "CAMERA") }
        val demoGps = FrameGpsSnapshot(12.91, 77.61, 4f, 2_000L, 2_000L, DemoInMemoryRepository.DEMO_FIXTURE_SOURCE, isStale = false)
        var demoRecycles = 0
        coordinator.persistAcceptedEvidence(
            demoSid, listOf(pothole()), 2_000L, null, null, null, dummyBitmap(), gpsSnapshot = demoGps
        ) { demoRecycles++ }

        assertEquals(1, demoRecycles)
        assertEquals(listOf(EvidencePersistOutcome.PERSISTED, EvidencePersistOutcome.PERSISTED), outcomes)
        assertEquals(1, fx.prodEventDao.inserted.size) // LIVE untouched by DEMO write
        val demoEvents = fx.manager.withRepository { it.getAllEvents().first() }
        assertEquals(1, demoEvents.size)
        assertEquals(DemoInMemoryRepository.DEMO_FIXTURE_SOURCE, demoEvents.single().locationSource)
        assertTrue(File(demoEvents.single().originalEvidencePath!!).canonicalPath.startsWith(demoStorage!!.runDir.canonicalPath))
    }

    @Test
    fun liveToDemoTransition_waitsWhenStorageOrRepositorySuspended_andCompletesOnLive() = runTest {
        val storageEntered = CompletableDeferred<Unit>()
        val storageGate = CompletableDeferred<Unit>()
        var blockStorage = true
        val fx = newFixture()
        val gatingStorage = object : EvidenceStorage by fx.prodStorage {
            override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? {
                if (blockStorage) {
                    storageEntered.complete(Unit)
                    storageGate.await()
                }
                return fx.prodStorage.saveDetectionEvidence(sessionId, frameBitmap, detections, timestampMs)
            }
        }
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir = tempFolder.newFolder("files_trans_${System.nanoTime()}")
        val manager = DemoSessionManager(
            productionDataSource = fx.prodRepo,
            productionEvidenceStorage = gatingStorage,
            demoEvidenceRootDir = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 5_000L
        )
        val outcomes = mutableListOf<EvidencePersistOutcome>()
        val coordinator = LiveEvidenceCoordinator(null, null, sessionManager = manager, onOutcome = outcomes::add)
        val sid = manager.withRepository { it.startSession("KA-01", "R", "CAMERA") }

        // Phase 1: Transition waits while storage write is suspended, then repo executes on LIVE.
        val job1 = launch {
            coordinator.persistAcceptedEvidence(sid, listOf(pothole()), 1_000L, null, null, null, dummyBitmap()) {}
        }
        storageEntered.await()
        val switchJob1 = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(switchJob1.isCompleted)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)

        storageGate.complete(Unit)
        job1.join()
        assertTrue(switchJob1.await() is ModeTransitionResult.Switched)
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)

        // Phase 2: Storage finishes, transition starts while repository persistence is suspended.
        blockStorage = false
        val insertEntered = CompletableDeferred<Unit>().also { fx.prodEventDao.insertEntered = it }
        val insertGate = CompletableDeferred<Unit>().also { fx.prodEventDao.insertGate = it }
        val job2 = launch {
            coordinator.persistAcceptedEvidence(sid, listOf(pothole(left = 300f)), 2_000L, null, null, null, dummyBitmap()) {}
        }
        insertEntered.await()
        val switchJob2 = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(switchJob2.isCompleted)

        insertGate.complete(Unit)
        job2.join()
        assertTrue(switchJob2.await() is ModeTransitionResult.Switched)
        assertEquals(2, fx.prodEventDao.inserted.size)
        assertEquals(0, manager.withRepository { it.getAllEvents().first() }.size)
        assertEquals(listOf(EvidencePersistOutcome.PERSISTED, EvidencePersistOutcome.PERSISTED), outcomes)
    }

    @Test
    fun demoToLiveRetirement_whileStorageOrRepositorySuspended_abortsRollsBackAndSkipsLive() = runTest {
        val fx = newFixture(drainTimeoutMs = 50L)

        // Case 1: Retirement timeout fires while DemoEvidenceStorage is paused mid-write on Dispatchers.IO.
        val writeEntered = CompletableDeferred<Unit>()
        val writeGate = CountDownLatch(1)
        var blockOnSecondWrite = true
        var writeCallCount = 0
        var storageDemo: DemoEvidenceStorage? = null
        val storageDemoRoot = File(tempFolder.newFolder("files_ret_s_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val storageManager = DemoSessionManager(
            productionDataSource = fx.prodRepo,
            productionEvidenceStorage = fx.prodStorage,
            demoEvidenceRootDir = storageDemoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = Dispatchers.IO,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 50L,
            demoStorageFactory = { root, runId ->
                DemoEvidenceStorage(
                    root, runId, Dispatchers.IO,
                    annotateBitmap = { bmp, _ -> bmp },
                    bitmapWriter = { _, file ->
                        file.writeBytes(byteArrayOf(7, 8, 9))
                        val callNum = ++writeCallCount
                        if (blockOnSecondWrite && callNum == 2) {
                            writeEntered.complete(Unit)
                            writeGate.await(5, TimeUnit.SECONDS)
                        }
                        true
                    }
                ).also { storageDemo = it }
            }
        )
        val storageOutcomes = mutableListOf<EvidencePersistOutcome>()
        val storageCoord = LiveEvidenceCoordinator(null, null, sessionManager = storageManager, onOutcome = storageOutcomes::add)
        assertTrue(storageManager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoStorageA = storageDemo!!
        val demoSidA = storageManager.withRepository { it.startSession("DEMO-S", "R", "CAMERA") }
        var rStorageRetire = 0
        val storageOp = launch {
            storageCoord.persistAcceptedEvidence(demoSidA, listOf(pothole()), 500L, null, null, null, dummyBitmap()) { rStorageRetire++ }
        }
        writeEntered.await()
        assertTrue(storageManager.exitDemoMode() is ModeTransitionResult.Switched)
        assertEquals(AppDataMode.LIVE, storageManager.currentContext.mode)
        assertTrue(demoStorageA.isRetired())
        assertTrue(demoStorageA.runDir.exists()) // deferred cleanup waiting on storageOp lease

        blockOnSecondWrite = false
        writeGate.countDown()
        storageOp.join()
        advanceUntilIdle()
        // Wait briefly for IO cleanupScope coroutine to finish deleting runDir.
        val cleanupDeadline = System.currentTimeMillis() + 3_000L
        while (demoStorageA.runDir.exists() && System.currentTimeMillis() < cleanupDeadline) {
            Thread.sleep(10L)
        }
        assertEquals(1, rStorageRetire)
        assertEquals(listOf(EvidencePersistOutcome.ABORTED_RETIRED), storageOutcomes)
        assertEquals(0, fx.prodEventDao.inserted.size)
        assertFalse(demoStorageA.runDir.exists())
        assertTrue(fx.prodRoot.listFiles().orEmpty().isEmpty())

        // Case 2: Retirement timeout fires after DemoEvidenceStorage wrote files, while repository is suspended.
        var demoStorage: DemoEvidenceStorage? = null
        val demoRepos = mutableListOf<DemoInMemoryRepository>()
        val repoEntered = CompletableDeferred<Unit>()
        val repoGate = CompletableDeferred<Unit>()
        var gateRepo = true
        val disp = coroutineContext[CoroutineDispatcher]!!
        val demoRoot = File(tempFolder.newFolder("files_ret_r_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val manager = DemoSessionManager(
            productionDataSource = fx.prodRepo,
            productionEvidenceStorage = fx.prodStorage,
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 50L,
            demoStorageFactory = { root, runId ->
                DemoEvidenceStorage(
                    root, runId, disp,
                    annotateBitmap = { bmp, _ -> bmp },
                    bitmapWriter = { _, file -> file.writeBytes(byteArrayOf(7, 8, 9)); true }
                ).also { demoStorage = it }
            },
            demoRepositoryFactory = { storage, appV, modelV ->
                val delegate = DemoInMemoryRepository(storage, appV, modelV).also { demoRepos += it }
                object : RoadInspectionDataSource by delegate {
                    override suspend fun recordDetections(
                        sessionId: String, detections: List<RoadDetection>, timestampMs: Long,
                        lat: Double?, lon: Double?, accuracy: Float?,
                        evidencePath: String?, originalEvidencePath: String?,
                        gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?
                    ) {
                        if (gateRepo) {
                            repoEntered.complete(Unit)
                            repoGate.await()
                        }
                        delegate.recordDetections(sessionId, detections, timestampMs, lat, lon, accuracy, evidencePath, originalEvidencePath, gpsTimestampMs, gpsSnapshot)
                    }
                }
            }
        )
        val outcomes = mutableListOf<EvidencePersistOutcome>()
        val coordinator = LiveEvidenceCoordinator(null, null, sessionManager = manager, onOutcome = outcomes::add)

        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoStorage1 = demoStorage!!
        val demoSid1 = manager.withRepository { it.startSession("DEMO-1", "R", "CAMERA") }
        var recycles1 = 0
        val op1 = launch {
            coordinator.persistAcceptedEvidence(demoSid1, listOf(pothole()), 1_000L, null, null, null, dummyBitmap()) { recycles1++ }
        }
        repoEntered.await()
        val demoFilesBeforeExit = File(demoStorage1.runDir, demoSid1).listFiles().orEmpty().toList()
        assertEquals(2, demoFilesBeforeExit.size)

        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        demoRepos.last().markRetired()
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertTrue(demoStorage1.runDir.exists()) // deferred cleanup waiting on op1 lease

        repoGate.complete(Unit)
        op1.join()
        advanceUntilIdle()

        assertEquals(1, recycles1)
        assertEquals(listOf(EvidencePersistOutcome.ABORTED_RETIRED), outcomes)
        assertEquals(0, fx.prodEventDao.inserted.size)
        assertFalse(demoStorage1.runDir.exists())
        assertTrue(demoFilesBeforeExit.none { it.exists() })
        assertTrue(fx.prodRoot.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun storageRetirement_andRepositoryRetirement_abortWithoutFallbackOrLiveMutation() = runTest {
        val fx = newFixture()
        var repoCalls = 0
        val retiredStorage = object : EvidenceStorage {
            override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? =
                throw DemoStorageRetiredException()
            override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
            override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
        }
        val countingRepo = object : RoadInspectionDataSource by fx.prodRepo {
            override suspend fun recordDetections(
                sessionId: String, detections: List<RoadDetection>, timestampMs: Long,
                lat: Double?, lon: Double?, accuracy: Float?,
                evidencePath: String?, originalEvidencePath: String?,
                gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?
            ) {
                repoCalls++
            }
        }
        val outcomes1 = mutableListOf<EvidencePersistOutcome>()
        val coord1 = LiveEvidenceCoordinator(countingRepo, retiredStorage, onOutcome = outcomes1::add)
        var r1 = 0
        coord1.persistAcceptedEvidence("s1", listOf(pothole()), 100L, null, null, null, dummyBitmap()) { r1++ }
        assertEquals(0, repoCalls) // Must NOT proceed to recordDetections after DemoStorageRetiredException
        assertEquals(1, r1)
        assertEquals(listOf(EvidencePersistOutcome.ABORTED_RETIRED), outcomes1)

        // Direct DemoStorageRetiredException & ModeLeaseInvalidException inside DemoSessionManager
        var demoStorage: DemoEvidenceStorage? = null
        val gatingDemoStorageEntered = CompletableDeferred<Unit>()
        val gatingDemoStorageProceed = CompletableDeferred<Unit>()
        val disp = coroutineContext[CoroutineDispatcher]!!
        val demoRoot = File(tempFolder.newFolder("files_sret_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        var capturedDelegate: DemoEvidenceStorage? = null
        val manager = DemoSessionManager(
            productionDataSource = fx.prodRepo,
            productionEvidenceStorage = fx.prodStorage,
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 50L,
            demoStorageFactory = { root, runId ->
                DemoEvidenceStorage(root, runId, disp, { bmp, _ -> bmp }, { _, f -> f.writeBytes(byteArrayOf(1)); true })
                    .also { demoStorage = it; capturedDelegate = it }
            }
        )
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val storage = demoStorage!!
        val demoSid = manager.withRepository { it.startSession("D1", "R", "CAMERA") }
        val outcomes2 = mutableListOf<EvidencePersistOutcome>()
        val coord2 = LiveEvidenceCoordinator(null, null, sessionManager = manager, onOutcome = outcomes2::add)
        val retiredOp = launch {
            manager.withStorageAndRepository { s, _ ->
                gatingDemoStorageEntered.complete(Unit)
                gatingDemoStorageProceed.await()
                // After exitDemoMode retires storage, calling saveDetectionEvidence throws DemoStorageRetiredException
                try {
                    s.saveDetectionEvidence(demoSid, dummyBitmap(), listOf(pothole()), 200L)
                    error("Expected DemoStorageRetiredException")
                } catch (_: DemoStorageRetiredException) {
                }
            }
        }
        gatingDemoStorageEntered.await()
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        assertTrue(storage.isRetired())
        gatingDemoStorageProceed.complete(Unit)
        retiredOp.join()
        advanceUntilIdle()
        assertFalse(storage.runDir.exists())
        assertEquals(0, fx.prodEventDao.inserted.size)

        // Verify coordinator aborts with ABORTED_RETIRED when inherited lease is retired before storage/repo.
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val lease2 = manager.tryAcquireLease()!!
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        var r2 = 0
        kotlinx.coroutines.withContext(com.roadlens.app.data.mode.ActiveModeLease(lease2.context, lease2.lease)) {
            coord2.persistAcceptedEvidence(demoSid, listOf(pothole()), 300L, null, null, null, dummyBitmap()) { r2++ }
        }
        lease2.close()
        advanceUntilIdle()
        assertEquals(1, r2)
        assertEquals(listOf(EvidencePersistOutcome.ABORTED_RETIRED), outcomes2)
        assertEquals(0, fx.prodEventDao.inserted.size)
        assertNotNull(capturedDelegate)
    }

    @Test
    fun repositoryFailure_andOrdinaryStorageFailure_handleRollbackAndOutcomesCorrectly() = runTest {
        val fx = newFixture()
        val outcomes = mutableListOf<EvidencePersistOutcome>()
        val coordinator = LiveEvidenceCoordinator(null, null, sessionManager = fx.manager, onOutcome = outcomes::add)
        val sid = fx.manager.withRepository { it.startSession("KA-01", "R", "CAMERA") }

        // Repo insert throws -> rollback deletes saved files before lease release, reports FAILED_PERSISTENCE.
        fx.prodEventDao.throwOnInsert = IllegalStateException("SQLite error")
        var r1 = 0
        coordinator.persistAcceptedEvidence(sid, listOf(pothole()), 1_000L, null, null, null, dummyBitmap()) { r1++ }
        assertEquals(1, r1)
        assertTrue(File(fx.prodRoot, sid).listFiles().orEmpty().isEmpty())
        assertEquals(listOf(EvidencePersistOutcome.FAILED_PERSISTENCE), outcomes)

        // Ordinary storage failure (IOException) -> persists detection with null paths, reports PERSISTED_WITHOUT_EVIDENCE.
        fx.prodEventDao.throwOnInsert = null
        val ioFailingStorage = object : EvidenceStorage {
            override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? =
                throw IOException("Disk full")
            override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
            override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
        }
        val outcomes2 = mutableListOf<EvidencePersistOutcome>()
        val coord2 = LiveEvidenceCoordinator(fx.prodRepo, ioFailingStorage, onOutcome = outcomes2::add)
        var r2 = 0
        coord2.persistAcceptedEvidence(sid, listOf(pothole()), 2_000L, null, null, null, dummyBitmap()) { r2++ }
        assertEquals(1, r2)
        assertEquals(1, fx.prodEventDao.inserted.size)
        assertEquals(listOf(EvidencePersistOutcome.PERSISTED_WITHOUT_EVIDENCE), outcomes2)

        // Empty accepted list -> skips persistence, recycles bitmap once.
        var r3 = 0
        coord2.persistAcceptedEvidence(sid, emptyList(), 3_000L, null, null, null, dummyBitmap()) { r3++ }
        assertEquals(1, r3)
        assertEquals(1, outcomes2.size)

        // Lease was never leaked: transition succeeds immediately.
        assertTrue(fx.manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun cancellation_beforeDuringStorage_andAfterStorageBeforeRepo_cleansUpRecyclesAndReleasesLease() = runTest {
        val fx = newFixture()
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir = tempFolder.newFolder("files_cancel_${System.nanoTime()}")

        val storageEntered = CompletableDeferred<Unit>()
        val storageGate = CompletableDeferred<Unit>()
        var blockStorage = true
        val gatingStorage = object : EvidenceStorage by fx.prodStorage {
            override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? {
                if (blockStorage) {
                    storageEntered.complete(Unit)
                    storageGate.await()
                }
                return fx.prodStorage.saveDetectionEvidence(sessionId, frameBitmap, detections, timestampMs)
            }
        }
        val manager = DemoSessionManager(
            productionDataSource = fx.prodRepo,
            productionEvidenceStorage = gatingStorage,
            demoEvidenceRootDir = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 500L
        )
        val outcomes = mutableListOf<EvidencePersistOutcome>()
        val coordinator = LiveEvidenceCoordinator(null, null, sessionManager = manager, onOutcome = outcomes::add)
        val sid = manager.withRepository { it.startSession("KA-01", "R", "CAMERA") }

        // 1) Cancellation before storage runs (coroutine starts UNDISPATCHED on an already-cancelled Job)
        var storageCallsBeforeCancel = 0
        var rBefore = 0
        var beforeCancelled = false
        val countingGatingStorage = object : EvidenceStorage by gatingStorage {
            override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? {
                storageCallsBeforeCancel++
                return gatingStorage.saveDetectionEvidence(sessionId, frameBitmap, detections, timestampMs)
            }
        }
        val cancelBeforeManager = DemoSessionManager(
            productionDataSource = fx.prodRepo,
            productionEvidenceStorage = countingGatingStorage,
            demoEvidenceRootDir = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 500L
        )
        val cancelBeforeCoord = LiveEvidenceCoordinator(null, null, sessionManager = cancelBeforeManager, onOutcome = outcomes::add)
        val cancelledParent = Job().apply { cancel() }
        val preCancelJob = launch(cancelledParent, start = CoroutineStart.UNDISPATCHED) {
            try {
                cancelBeforeCoord.persistAcceptedEvidence(sid, listOf(pothole()), 100L, null, null, null, dummyBitmap()) { rBefore++ }
            } catch (_: CancellationException) {
                beforeCancelled = true
            }
        }
        preCancelJob.join()
        assertTrue(beforeCancelled)
        assertEquals(0, storageCallsBeforeCancel)
        assertEquals(1, rBefore)
        assertTrue(cancelBeforeManager.enterDemoMode() is ModeTransitionResult.Switched)

        // 2) Cancellation during storage
        var rStorage = 0
        var storageCancelled = false
        val storageCancelJob = launch {
            try {
                coordinator.persistAcceptedEvidence(sid, listOf(pothole()), 200L, null, null, null, dummyBitmap()) { rStorage++ }
            } catch (_: CancellationException) {
                storageCancelled = true
            }
        }
        storageEntered.await()
        storageCancelJob.cancel()
        storageCancelJob.join()
        assertTrue(storageCancelled)
        assertEquals(1, rStorage)
        assertTrue(File(fx.prodRoot, sid).listFiles().orEmpty().isEmpty())

        // 3) Cancellation after storage succeeds, while suspended before/inside repository persistence
        blockStorage = false
        val insertEntered = CompletableDeferred<Unit>().also { fx.prodEventDao.insertEntered = it }
        fx.prodEventDao.insertGate = CompletableDeferred()
        var rRepo = 0
        var repoCancelled = false
        val repoCancelJob = launch {
            try {
                coordinator.persistAcceptedEvidence(sid, listOf(pothole()), 300L, null, null, null, dummyBitmap()) { rRepo++ }
            } catch (_: CancellationException) {
                repoCancelled = true
            }
        }
        insertEntered.await()
        assertEquals(2, File(fx.prodRoot, sid).listFiles().orEmpty().size)
        repoCancelJob.cancel()
        repoCancelJob.join()

        assertTrue(repoCancelled)
        assertEquals(1, rRepo)
        assertTrue(File(fx.prodRoot, sid).listFiles().orEmpty().isEmpty())
        assertTrue(outcomes.isEmpty())
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun rollbackFailure_preservesOriginalExceptionOrCancellation_andDoesNotMaskErrorsOrLeakLease() = runTest {
        val fx = newFixture()
        val disp = coroutineContext[CoroutineDispatcher]!!
        val filesDir = tempFolder.newFolder("files_rbfail_${System.nanoTime()}")
        val rollbackException = IllegalStateException("Rollback IO failed")
        val rollbackObserved = mutableListOf<Throwable>()
        val failingDeleteStorage = object : EvidenceStorage by fx.prodStorage {
            override suspend fun deleteEvidence(paths: EvidencePaths?) {
                throw rollbackException
            }
        }
        val manager = DemoSessionManager(
            productionDataSource = fx.prodRepo,
            productionEvidenceStorage = failingDeleteStorage,
            demoEvidenceRootDir = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 500L
        )
        val outcomes = mutableListOf<EvidencePersistOutcome>()
        val coordinator = LiveEvidenceCoordinator(
            null, null,
            sessionManager = manager,
            onOutcome = outcomes::add,
            onRollbackFailure = rollbackObserved::add
        )
        val sid = manager.withRepository { it.startSession("KA-01", "R", "CAMERA") }

        // A) Repo Exception + rollback Exception -> FAILED_PERSISTENCE, rollback failure observed, bitmap recycled.
        fx.prodEventDao.throwOnInsert = IllegalStateException("DB fail")
        var r1 = 0
        coordinator.persistAcceptedEvidence(sid, listOf(pothole()), 100L, null, null, null, dummyBitmap()) { r1++ }
        assertEquals(1, r1)
        assertEquals(listOf(EvidencePersistOutcome.FAILED_PERSISTENCE), outcomes)
        assertEquals(listOf<Throwable>(rollbackException), rollbackObserved)

        // B) CancellationException + rollback Exception -> CancellationException preserved with suppressed rollback failure.
        fx.prodEventDao.throwOnInsert = null
        val insertEntered = CompletableDeferred<Unit>().also { fx.prodEventDao.insertEntered = it }
        fx.prodEventDao.insertGate = CompletableDeferred()
        var caughtCancel: CancellationException? = null
        var r2 = 0
        val cancelJob = launch {
            try {
                coordinator.persistAcceptedEvidence(sid, listOf(pothole()), 200L, null, null, null, dummyBitmap()) { r2++ }
            } catch (ce: CancellationException) {
                caughtCancel = ce
            }
        }
        insertEntered.await()
        cancelJob.cancel()
        cancelJob.join()
        assertEquals(1, r2)
        assertNotNull(caughtCancel)
        assertEquals(listOf<Throwable>(rollbackException, rollbackException), rollbackObserved)

        // C) JVM Error + rollback Exception -> JVM Error NOT swallowed and preserves suppressed rollback failure (even across coroutine stacktrace recovery).
        fx.prodEventDao.insertEntered = null
        fx.prodEventDao.insertGate = null
        val fatalError = AssertionError("Fatal JVM error")
        fx.prodEventDao.throwOnInsert = fatalError
        var caughtError: Throwable? = null
        var r3 = 0
        try {
            coordinator.persistAcceptedEvidence(sid, listOf(pothole()), 300L, null, null, null, dummyBitmap()) { r3++ }
        } catch (err: AssertionError) {
            caughtError = err
        }
        assertEquals(1, r3)
        assertTrue(caughtError is AssertionError)
        assertTrue(
            caughtError!!.suppressed.any { it === rollbackException } ||
                caughtError.cause?.suppressed?.any { it === rollbackException } == true
        )
        assertEquals(listOf<Throwable>(rollbackException, rollbackException, rollbackException), rollbackObserved)

        // Lease was released in all 3 failure paths.
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
    }

    @Test
    fun concurrentOperations_haveIsolatedPathsAndRollback_andCallbackErrorsPreserveCleanup() = runTest {
        val fx = newFixture()
        val outcomes = mutableListOf<EvidencePersistOutcome>()
        val coordinator = LiveEvidenceCoordinator(null, null, sessionManager = fx.manager, onOutcome = { outcomes += it })
        val sid = fx.manager.withRepository { it.startSession("KA-01", "R", "CAMERA") }

        val firstEntered = CompletableDeferred<Unit>()
        val allowFirstInsert = CompletableDeferred<Unit>()
        var failNext = true
        val selectiveDao = object : DetectionEventDao by fx.prodEventDao {
            override suspend fun insertEvents(events: List<DetectionEventEntity>) {
                if (failNext) {
                    failNext = false
                    firstEntered.complete(Unit)
                    allowFirstInsert.await()
                    throw IllegalStateException("First insert failed")
                }
                fx.prodEventDao.insertEvents(events)
            }
        }
        val selectiveRepo = RoadInspectionRepository(injectedSessionDao = ControllableSessionDao(), injectedEventDao = selectiveDao)
        val disp = coroutineContext[CoroutineDispatcher]!!
        val manager = DemoSessionManager(
            productionDataSource = selectiveRepo,
            productionEvidenceStorage = fx.prodStorage,
            demoEvidenceRootDir = File(tempFolder.newFolder("files_conc_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 500L
        )
        val concOutcomes = mutableListOf<EvidencePersistOutcome>()
        val concCoord = LiveEvidenceCoordinator(null, null, sessionManager = manager, onOutcome = { concOutcomes += it })

        var r1 = 0
        var r2 = 0
        val op1 = launch {
            concCoord.persistAcceptedEvidence(sid, listOf(pothole()), 1_000L, null, null, null, dummyBitmap()) { r1++ }
        }
        firstEntered.await()
        val op2 = launch {
            concCoord.persistAcceptedEvidence(sid, listOf(pothole(left = 300f)), 2_000L, null, null, null, dummyBitmap()) { r2++ }
        }
        testScheduler.runCurrent()
        // Both operations have saved distinct evidence pairs concurrently (op2 waits at repository lock).
        assertEquals(4, File(fx.prodRoot, sid).listFiles().orEmpty().size)

        allowFirstInsert.complete(Unit)
        op1.join()
        op2.join()

        assertEquals(1, r1)
        assertEquals(1, r2)
        assertEquals(1, fx.prodEventDao.inserted.size)
        val surviving = fx.prodEventDao.inserted.single()
        assertTrue(File(surviving.originalEvidencePath!!).exists())
        assertTrue(File(surviving.evidencePath!!).exists())
        // First operation rolled back its 2 files; only second operation's 2 files remain.
        assertEquals(2, File(fx.prodRoot, sid).listFiles().orEmpty().size)
        assertEquals(setOf(EvidencePersistOutcome.PERSISTED, EvidencePersistOutcome.FAILED_PERSISTENCE), concOutcomes.toSet())

        // Transition rejection outcome & callback exception isolation:
        val heldLease = manager.tryAcquireLease()!!
        val enterJob = async { manager.enterDemoMode() }
        testScheduler.runCurrent()

        var callbackCalls = 0
        var rReject = 0
        val throwingCallbackCoord = LiveEvidenceCoordinator(
            null, null,
            sessionManager = manager,
            onOutcome = {
                callbackCalls++
                throw IllegalStateException("Callback failure")
            }
        )
        val thrown = runCatching {
            throwingCallbackCoord.persistAcceptedEvidence(sid, listOf(pothole()), 3_000L, null, null, null, dummyBitmap()) { rReject++ }
        }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals(1, callbackCalls)
        assertEquals(1, rReject)

        heldLease.close()
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)

        // Callback throwing on successful PERSISTED still leaves bitmap recycled and lease released.
        val demoSid = manager.withRepository { it.startSession("D1", "R", "CAMERA") }
        var rDemo = 0
        val thrown2 = runCatching {
            throwingCallbackCoord.persistAcceptedEvidence(demoSid, listOf(pothole()), 4_000L, null, null, null, dummyBitmap()) { rDemo++ }
        }.exceptionOrNull()
        assertTrue(thrown2 is IllegalStateException)
        assertEquals(2, callbackCalls)
        assertEquals(1, rDemo)
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
    }
}
