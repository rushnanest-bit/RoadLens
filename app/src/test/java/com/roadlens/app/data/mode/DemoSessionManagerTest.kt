package com.roadlens.app.data.mode

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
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
import android.graphics.Bitmap

@OptIn(ExperimentalCoroutinesApi::class)
class DemoSessionManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun TestScope.newManager(
        prodRepo: RoadInspectionDataSource = CountingFakeDataSource(),
        prodStorage: EvidenceStorage = CountingFakeStorage(),
        drainTimeoutMs: Long = 200L,
        demoRootOverride: File? = null,
        onStorageCreated: (DemoEvidenceStorage) -> Unit = {},
        demoRepoFactory: ((DemoEvidenceStorage, String, String) -> RoadInspectionDataSource)? = null,
        awaitStartupCleanup: suspend () -> Unit = {}
    ): DemoSessionManager {
        val filesDir = tempFolder.newFolder("files_${System.nanoTime()}")
        val demoRoot = demoRootOverride ?: File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val disp = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!
        return DemoSessionManager(
            productionDataSource = prodRepo,
            productionEvidenceStorage = prodStorage,
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = drainTimeoutMs,
            demoStorageFactory = { root, runId ->
                DemoEvidenceStorage(root, demoRunId = runId, ioDispatcher = disp).also(onStorageCreated)
            },
            demoRepositoryFactory = demoRepoFactory ?: { storage, appV, modelV ->
                com.roadlens.app.data.repository.DemoInMemoryRepository(storage, appV, modelV)
            },
            awaitStartupCleanup = awaitStartupCleanup
        )
    }

    @Test
    fun initialState_isLive_andTransitionsIsolateDemoRunsAndProductionRepo() = runTest {
        val prodRepo = CountingFakeDataSource()
        val prodStorage = CountingFakeStorage()
        val manager = newManager(prodRepo, prodStorage)

        val initCtx = manager.currentContext
        assertEquals(AppDataMode.LIVE, initCtx.mode)
        assertEquals(1L, initCtx.generationId)
        assertNull(initCtx.demoRunId)
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.AlreadyInMode)

        val demoRes = manager.enterDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, demoRes.context.mode)
        assertEquals(2L, demoRes.context.generationId)
        assertNotNull(demoRes.context.demoRunId)
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.AlreadyInMode)

        // Demo repository writes never touch production DataSource or Storage
        manager.withRepository { repo ->
            val sid = repo.startSession("DEMO-1", "Loop", "VIDEO")
            repo.recordDetections(sid, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)), 1000L)
        }
        assertEquals(0, prodRepo.mutationCount)
        assertEquals(0, prodStorage.writeCount)

        val backToLive = manager.exitDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.LIVE, backToLive.context.mode)
        assertEquals(3L, backToLive.context.generationId)
        assertFalse(manager.isContextActive(demoRes.context))
    }

    @Test
    fun transition_closesGateAndWaitsForActiveLease_beforePublishingNewMode() = runTest {
        val manager = newManager(drainTimeoutMs = 5_000L)
        val barrier = CompletableDeferred<Unit>()
        val leaseEntered = CompletableDeferred<Unit>()

        val workJob = launch {
            manager.withActiveLease { ctx ->
                assertEquals(AppDataMode.LIVE, ctx.mode)
                leaseEntered.complete(Unit)
                barrier.await()
            }
        }
        leaseEntered.await()

        val switchJob = async { manager.enterDemoMode() }
        testScheduler.runCurrent()

        // Gate is closed, new root leases rejected, mode has NOT switched yet
        assertNull(manager.tryAcquireLease())
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertFalse(switchJob.isCompleted)

        barrier.complete(Unit)
        val result = switchJob.await()
        workJob.join()
        assertTrue(result is ModeTransitionResult.Switched)
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
    }

    @Test
    fun liveToDemo_timeoutOrFailureOrCancel_restoresLiveAdmission() = runTest {
        val manager = newManager(drainTimeoutMs = 100L)
        val barrier = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()

        val blocker = launch {
            manager.withActiveLease {
                entered.complete(Unit)
                barrier.await()
            }
        }
        entered.await()

        val failed = manager.enterDemoMode() as ModeTransitionResult.TransitionFailed
        assertTrue(failed.rolledBackToLive)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)

        // LIVE gate reopened: new leases succeed
        val newLease = manager.tryAcquireLease()
        assertNotNull(newLease)
        newLease!!.close()
        barrier.complete(Unit)
        blocker.join()

        // Factory exception also rolls back LIVE gate cleanly
        val failingManager = newManager(demoRepoFactory = { _, _, _ -> throw IllegalStateException("Repo init error") })
        val errRes = failingManager.enterDemoMode() as ModeTransitionResult.TransitionFailed
        assertTrue(errRes.rolledBackToLive)
        assertNotNull(failingManager.tryAcquireLease()?.also { it.close() })

        // External cancellation while awaiting drain also reopens LIVE gate cleanly
        val cancelBarrier = CompletableDeferred<Unit>()
        val cancelEntered = CompletableDeferred<Unit>()
        val holdJob = launch { manager.withActiveLease { cancelEntered.complete(Unit); cancelBarrier.await() } }
        cancelEntered.await()
        val enterJob = launch { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertNull(manager.tryAcquireLease())
        enterJob.cancel()
        advanceUntilIdle()
        assertNotNull(manager.tryAcquireLease()?.also { it.close() })
        cancelBarrier.complete(Unit)
        holdJob.join()
    }

    @Test
    fun demoToLive_timeout_publishesLiveRetiresDemoAndDefersCleanupUntilDrain() = runTest {
        var capturedStorage: DemoEvidenceStorage? = null
        val manager = newManager(drainTimeoutMs = 100L, onStorageCreated = { capturedStorage = it })
        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        val demoStorage = capturedStorage!!
        val saved = demoStorage.saveEvidenceFiles("s1", 100L, { f -> f.writeBytes(byteArrayOf(1)); true }, { f -> f.writeBytes(byteArrayOf(2)); true })!!
        assertTrue(File(saved.originalPath).exists())

        val barrier = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val leased = manager.tryAcquireLease()!!
        val slowDemoOp = launch {
            try {
                entered.complete(Unit)
                barrier.await()
            } finally {
                leased.close()
            }
        }
        entered.await()

        val exitRes = manager.exitDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.LIVE, exitRes.context.mode)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertFalse(manager.isContextActive(demoCtx))
        assertNull(leased.lease.tryAcquireChild())
        assertTrue(demoStorage.runDir.exists()) // cleanup strictly deferred until lease drains

        barrier.complete(Unit)
        slowDemoOp.join()
        advanceUntilIdle()
        assertFalse(demoStorage.runDir.exists())
    }

    @Test
    fun nestedWithActiveLease_survivesClosedAdmission_rejectsReleasedParent_andFailsOnNestedSwitch() = runTest {
        val manager = newManager(drainTimeoutMs = 5_000L)
        val outerEntered = CompletableDeferred<Unit>()
        val allowNested = CompletableDeferred<Unit>()

        val outerJob = launch {
            manager.withActiveLease { outerCtx ->
                outerEntered.complete(Unit)
                allowNested.await()
                val nestedResult = manager.withActiveLease { innerCtx ->
                    assertEquals(outerCtx.generationId, innerCtx.generationId)
                    "nested-ok"
                }
                assertEquals("nested-ok", nestedResult)
            }
        }
        outerEntered.await()

        val transitionJob = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertNull(manager.tryAcquireLease()) // root closed, yet nested child inside outer lease succeeds

        allowNested.complete(Unit)
        outerJob.join()
        assertTrue(transitionJob.await() is ModeTransitionResult.Switched)

        // Calling enter/exitDemoMode inside an active lease fails fast and releases outer lease
        var threwNested = false
        try {
            manager.withActiveLease { manager.exitDemoMode() }
        } catch (_: NestedModeTransitionException) {
            threwNested = true
        }
        assertTrue(threwNested)
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched) // outer lease was not leaked

        // Released parent lease is rejected if captured and reused
        var releasedElement: ActiveModeLease? = null
        manager.withActiveLease {
            releasedElement = kotlinx.coroutines.currentCoroutineContext()[ActiveModeLease]
        }
        var threwInvalid = false
        try {
            kotlinx.coroutines.withContext(releasedElement!!) {
                manager.withActiveLease { }
            }
        } catch (_: ModeLeaseInvalidException) {
            threwInvalid = true
        }
        assertTrue(threwInvalid)
    }

    @Test
    fun concurrentTransitions_activeScanGuard_andExceptions_preserveConsistency() = runTest {
        val manager = newManager(drainTimeoutMs = 5_000L)

        // Exception inside withActiveLease releases lease cleanly
        try {
            manager.withActiveLease<Unit> { throw IllegalStateException("Boom") }
        } catch (_: IllegalStateException) { }

        // ActiveScanGuard blocks transition without closing gate
        var busy = true
        manager.attachScanGuard(object : ActiveScanGuard {
            override fun hasBlockingScanActivity(): Boolean = busy
        })
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.BlockedByActiveScan)
        assertNotNull(manager.tryAcquireLease()?.also { it.close() })
        busy = false

        // Concurrent switches serialize strictly
        val results = coroutineScope {
            listOf(
                async { manager.enterDemoMode() },
                async { manager.enterDemoMode() },
                async { manager.exitDemoMode() },
                async { manager.enterDemoMode() }
            ).awaitAll()
        }
        assertTrue(results.none { it is ModeTransitionResult.TransitionFailed })
        val genIds = results.mapNotNull {
            when (it) {
                is ModeTransitionResult.Switched -> it.context.generationId
                is ModeTransitionResult.AlreadyInMode -> it.context.generationId
                else -> null
            }
        }
        assertEquals(4, genIds.size)
        assertNotEquals(1L, manager.currentContext.generationId)
    }

    @Test
    fun concurrentTransitions_contendOnMutexWhileDraining_executeSeriallyWithMonotonicGenerations() = runTest {
        var demoFactoryCalls = 0
        val manager = DemoSessionManager(
            productionDataSource = CountingFakeDataSource(),
            productionEvidenceStorage = CountingFakeStorage(),
            demoEvidenceRootDir = File(tempFolder.newFolder("files_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 5_000L,
            demoRepositoryFactory = { storage, appV, modelV ->
                demoFactoryCalls += 1
                com.roadlens.app.data.repository.DemoInMemoryRepository(storage, appV, modelV)
            }
        )

        val liveLeaseEntered = CompletableDeferred<Unit>()
        val releaseLiveLease = CompletableDeferred<Unit>()
        val liveWork = launch {
            manager.withActiveLease {
                liveLeaseEntered.complete(Unit)
                releaseLiveLease.await()
            }
        }
        liveLeaseEntered.await()

        val req1 = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(req1.isCompleted)
        assertNull(manager.tryAcquireLease())
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)

        val req2 = async { manager.enterDemoMode() }
        val req3 = async { manager.exitDemoMode() }
        val req4 = async { manager.enterDemoMode() }
        testScheduler.runCurrent()

        assertFalse(req2.isCompleted)
        assertFalse(req3.isCompleted)
        assertFalse(req4.isCompleted)
        assertEquals(0, demoFactoryCalls)

        releaseLiveLease.complete(Unit)
        liveWork.join()
        val r1 = req1.await() as ModeTransitionResult.Switched
        val r2 = req2.await() as ModeTransitionResult.AlreadyInMode
        val r3 = req3.await() as ModeTransitionResult.Switched
        val r4 = req4.await() as ModeTransitionResult.Switched

        assertEquals(AppDataMode.DEMO, r1.context.mode)
        assertEquals(2L, r1.context.generationId)
        assertEquals(2L, r2.context.generationId)
        assertEquals(r1.context.demoRunId, r2.context.demoRunId)
        assertEquals(AppDataMode.LIVE, r3.context.mode)
        assertEquals(3L, r3.context.generationId)
        assertEquals(AppDataMode.DEMO, r4.context.mode)
        assertEquals(4L, r4.context.generationId)
        assertNotEquals(r1.context.demoRunId, r4.context.demoRunId)
        assertEquals(2, demoFactoryCalls)
    }

    @Test
    fun demoToLive_externalCancellation_publishesLiveRetiresDemoAndDefersCleanupUntilDrain() = runTest {
        val retiredContexts = mutableListOf<ModeContext>()
        val prodRepo = CountingFakeDataSource()
        val prodStorage = CountingFakeStorage()
        var capturedStorage: DemoEvidenceStorage? = null
        val manager = DemoSessionManager(
            productionDataSource = prodRepo,
            productionEvidenceStorage = prodStorage,
            demoEvidenceRootDir = File(tempFolder.newFolder("files_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER),
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 5_000L,
            demoStorageFactory = { root, runId ->
                DemoEvidenceStorage(root, demoRunId = runId, ioDispatcher = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!).also { capturedStorage = it }
            },
            onContextRetired = { retiredContexts += it }
        )

        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        val demoStorage = capturedStorage!!
        val saved = demoStorage.saveEvidenceFiles("s-cancel", 200L, { f -> f.writeBytes(byteArrayOf(1)); true }, { f -> f.writeBytes(byteArrayOf(2)); true })!!
        assertTrue(File(saved.originalPath).exists())

        val leaseEntered = CompletableDeferred<Unit>()
        val releaseLease = CompletableDeferred<Unit>()
        val leased = manager.tryAcquireLease()!!
        val slowDemoOp = launch {
            try {
                leaseEntered.complete(Unit)
                releaseLease.await()
            } finally {
                leased.close()
            }
        }
        leaseEntered.await()

        val exitJob = launch { manager.exitDemoMode() }
        testScheduler.runCurrent()
        assertFalse(exitJob.isCompleted)
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
        assertNull(manager.tryAcquireLease())

        exitJob.cancel()
        testScheduler.runCurrent()
        assertTrue(exitJob.isCancelled)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertFalse(manager.isContextActive(demoCtx))
        assertNull(leased.lease.tryAcquireChild())
        assertEquals(1, retiredContexts.count { it.generationId == demoCtx.generationId })
        assertTrue(demoStorage.runDir.exists())

        releaseLease.complete(Unit)
        slowDemoOp.join()
        advanceUntilIdle()
        assertFalse(demoStorage.runDir.exists())
        assertEquals(1, retiredContexts.count { it.generationId == demoCtx.generationId })
        assertEquals(0, prodRepo.mutationCount)
        assertEquals(0, prodStorage.writeCount)
    }

    @Test
    fun nestedWithActiveLease_afterDemoRetirement_throwsModeLeaseInvalidAndCannotMutateLive() = runTest {
        val prodRepo = CountingFakeDataSource()
        val prodStorage = CountingFakeStorage()
        var capturedStorage: DemoEvidenceStorage? = null
        val manager = newManager(prodRepo = prodRepo, prodStorage = prodStorage, drainTimeoutMs = 100L, onStorageCreated = { capturedStorage = it })
        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        val demoStorage = capturedStorage!!
        demoStorage.saveEvidenceFiles("s-nested", 300L, { f -> f.writeBytes(byteArrayOf(3)); true }, { f -> f.writeBytes(byteArrayOf(4)); true })!!

        val demoEntered = CompletableDeferred<Unit>()
        val allowNestedAttempt = CompletableDeferred<Unit>()
        var nestedFailure: Throwable? = null
        val parentJob = launch {
            manager.withActiveLease {
                demoEntered.complete(Unit)
                allowNestedAttempt.await()
                try {
                    manager.withRepository { repo ->
                        repo.startSession("SHOULD-NOT-RUN", "Route", "VIDEO")
                    }
                } catch (t: Throwable) {
                    nestedFailure = t
                }
            }
        }
        demoEntered.await()

        val exitRes = manager.exitDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.LIVE, exitRes.context.mode)
        assertFalse(manager.isContextActive(demoCtx))
        assertTrue(demoStorage.runDir.exists())

        allowNestedAttempt.complete(Unit)
        parentJob.join()
        advanceUntilIdle()

        assertTrue(nestedFailure is ModeLeaseInvalidException)
        assertEquals(demoCtx.generationId, (nestedFailure as ModeLeaseInvalidException).generationId)
        assertEquals(0, prodRepo.mutationCount)
        assertEquals(0, prodStorage.writeCount)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertFalse(demoStorage.runDir.exists())
    }

    @Test
    fun withStorageAndRepository_liveAndDemoRootLeases_returnMatchingGenerationDependencies() = runTest {
        val prodRepo = CountingFakeDataSource()
        val prodStorage = CountingFakeStorage()
        var capturedDemoStorage: DemoEvidenceStorage? = null
        val manager = newManager(prodRepo = prodRepo, prodStorage = prodStorage, onStorageCreated = { capturedDemoStorage = it })

        manager.withStorageAndRepository { storage, repo ->
            assertTrue(storage === prodStorage)
            assertTrue(repo === prodRepo)
        }

        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        val expectedDemoStorage = capturedDemoStorage!!

        manager.withStorageAndRepository { storage, repo ->
            assertTrue(storage === expectedDemoStorage)
            val demoStorage = storage as DemoEvidenceStorage
            assertEquals(demoCtx.demoRunId, demoStorage.demoRunId)
            val paths = demoStorage.saveEvidenceFiles("s-demo", 10L, { f -> f.writeBytes(byteArrayOf(1)); true }, { f -> f.writeBytes(byteArrayOf(2)); true })!!
            val sid = repo.startSession("V1", "Route", "VIDEO")
            repo.recordDetections(sid, listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 10f, 10f)), 10L, evidencePath = paths.annotatedPath, originalEvidencePath = paths.originalPath)
            assertNotNull(demoStorage.resolveEvidenceFile(paths.originalPath))
            assertNotNull(repo.getSessionById(sid))
        }
        assertEquals(0, prodRepo.mutationCount)
        assertEquals(0, prodStorage.writeCount)
    }

    @Test
    fun withStorageAndRepository_nestedInheritsGeneration_andRejectsClosedRootOrInvalidParent() = runTest {
        val prodRepo = CountingFakeDataSource()
        val prodStorage = CountingFakeStorage()
        val manager = newManager(prodRepo = prodRepo, prodStorage = prodStorage, drainTimeoutMs = 5_000L)

        val outerEntered = CompletableDeferred<Unit>()
        val allowNested = CompletableDeferred<Unit>()
        var capturedElement: ActiveModeLease? = null

        val outerJob = launch {
            manager.withStorageAndRepository { outerStorage, outerRepo ->
                capturedElement = kotlinx.coroutines.currentCoroutineContext()[ActiveModeLease]
                outerEntered.complete(Unit)
                allowNested.await()
                manager.withStorageAndRepository { innerStorage, innerRepo ->
                    assertTrue(innerStorage === outerStorage)
                    assertTrue(innerRepo === outerRepo)
                }
            }
        }
        outerEntered.await()

        val transitionJob = async { manager.enterDemoMode() }
        testScheduler.runCurrent()

        // Root acquisition rejected while admission closed
        var rootRejected = false
        try {
            manager.withStorageAndRepository { _, _ -> }
        } catch (_: ModeTransitionInProgressException) {
            rootRejected = true
        }
        assertTrue(rootRejected)

        allowNested.complete(Unit)
        outerJob.join()
        assertTrue(transitionJob.await() is ModeTransitionResult.Switched)

        // Released parent lease rejected
        var releasedRejected = false
        try {
            kotlinx.coroutines.withContext(capturedElement!!) {
                manager.withStorageAndRepository { _, _ -> }
            }
        } catch (_: ModeLeaseInvalidException) {
            releasedRejected = true
        }
        assertTrue(releasedRejected)
    }

    @Test
    fun withStorageAndRepository_releasesLeaseOnExceptionAndCancellation() = runTest {
        val manager = newManager(drainTimeoutMs = 500L)

        var threwBoom = false
        try {
            manager.withStorageAndRepository { _, _ -> throw IllegalStateException("Scoped failure") }
        } catch (_: IllegalStateException) {
            threwBoom = true
        }
        assertTrue(threwBoom)

        // If lease leaked, enterDemoMode would time out; instead it succeeds immediately
        val entered = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<Unit>()
        val job = launch {
            manager.withStorageAndRepository { _, _ ->
                entered.complete(Unit)
                neverCompletes.await()
            }
        }
        entered.await()
        job.cancel()
        job.join()

        val switchRes = manager.enterDemoMode()
        assertTrue(switchRes is ModeTransitionResult.Switched)
    }

    @Test
    fun withStorageAndRepository_defersCleanupOnTimeoutRetirement_andSupportsRollbackDeleteBeforeRelease() = runTest {
        val prodRepo = CountingFakeDataSource()
        val prodStorage = CountingFakeStorage()
        var capturedStorage: DemoEvidenceStorage? = null
        val manager = newManager(prodRepo = prodRepo, prodStorage = prodStorage, drainTimeoutMs = 100L, onStorageCreated = { capturedStorage = it })
        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        val demoStorage = capturedStorage!!

        val savedReady = CompletableDeferred<Unit>()
        val proceedAfterRetirement = CompletableDeferred<Unit>()
        var recordThrewRetired = false
        var newWriteThrewRetired = false
        var nestedThrewInvalid = false
        var rollbackFilesDeleted = false

        val scopedJob = launch {
            manager.withStorageAndRepository { storage, repo ->
                val demoRepo = repo as com.roadlens.app.data.repository.DemoInMemoryRepository
                val dStorage = storage as DemoEvidenceStorage
                val sid = demoRepo.startSession("V1", "Route", "VIDEO")
                val saved = dStorage.saveEvidenceFiles(
                    sessionId = sid,
                    timestampMs = 100L,
                    writeOriginal = { f -> f.writeBytes(byteArrayOf(1, 2)); true },
                    writeAnnotated = { f -> f.writeBytes(byteArrayOf(3, 4)); true }
                )!!
                assertTrue(File(saved.originalPath).exists())
                assertTrue(File(saved.annotatedPath).exists())

                savedReady.complete(Unit)
                proceedAfterRetirement.await()

                // Generation is now retired while lease is still held
                try {
                    demoRepo.recordDetections(sid, listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 10f, 10f)), 200L)
                } catch (_: com.roadlens.app.data.repository.DemoRepositoryRetiredException) {
                    recordThrewRetired = true
                }
                try {
                    dStorage.saveEvidenceFiles(sid, 300L, { f -> f.writeBytes(byteArrayOf(9)); true }, { f -> f.writeBytes(byteArrayOf(9)); true })
                } catch (_: com.roadlens.app.data.storage.DemoStorageRetiredException) {
                    newWriteThrewRetired = true
                }
                try {
                    manager.withStorageAndRepository { _, _ -> }
                } catch (_: ModeLeaseInvalidException) {
                    nestedThrewInvalid = true
                }

                // Rollback delete using captured storage succeeds before outstanding lease releases
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    storage.deleteEvidence(saved)
                }
                rollbackFilesDeleted = !File(saved.originalPath).exists() && !File(saved.annotatedPath).exists()
            }
        }
        savedReady.await()

        val exitRes = manager.exitDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.LIVE, exitRes.context.mode)
        assertFalse(manager.isContextActive(demoCtx))
        assertTrue(demoStorage.isRetired())
        assertTrue(demoStorage.runDir.exists()) // cleanup strictly deferred while scoped operation holds lease

        proceedAfterRetirement.complete(Unit)
        scopedJob.join()
        advanceUntilIdle()

        assertTrue(recordThrewRetired)
        assertTrue(newWriteThrewRetired)
        assertTrue(nestedThrewInvalid)
        assertTrue(rollbackFilesDeleted)
        assertFalse(demoStorage.runDir.exists())
        assertEquals(0, prodRepo.mutationCount)
        assertEquals(0, prodStorage.writeCount)
    }

    @Test
    fun enterDemoMode_waitsForStartupCleanupBarrier_whileLiveRemainsUnblocked() = runTest {
        val cleanupBarrier = CompletableDeferred<Unit>()
        var storageCreatedCount = 0
        val manager = newManager(
            onStorageCreated = { storageCreatedCount += 1 },
            awaitStartupCleanup = { cleanupBarrier.await() }
        )

        val enterDeferred = async { manager.enterDemoMode() }
        testScheduler.runCurrent()

        assertFalse(enterDeferred.isCompleted)
        assertEquals(0, storageCreatedCount)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        // LIVE operations remain unblocked while startup cleanup barrier is pending
        assertNotNull(manager.tryAcquireLease()?.also { it.close() })

        cleanupBarrier.complete(Unit)
        val result = enterDeferred.await() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, result.context.mode)
        assertEquals(1, storageCreatedCount)
    }

    @Test
    fun enterDemoMode_whenStartupBarrierFails_returnsTransitionFailedAndKeepsLiveGateOpen() = runTest {
        var storageCreatedCount = 0
        val manager = newManager(
            onStorageCreated = { storageCreatedCount += 1 },
            awaitStartupCleanup = { throw IllegalStateException("Barrier failed") }
        )

        val result = manager.enterDemoMode()
        assertTrue(result is ModeTransitionResult.TransitionFailed)
        val failed = result as ModeTransitionResult.TransitionFailed
        assertTrue(failed.rolledBackToLive)
        assertEquals(0, storageCreatedCount)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertNotNull(manager.tryAcquireLease()?.also { it.close() })
    }

    @Test
    fun enterDemoMode_cancelledAtStartupBarrier_leavesLiveOpenAndAllowsRetry() = runTest {
        val enteredBarrier = CompletableDeferred<Unit>()
        val releaseBarrier = CompletableDeferred<Unit>()
        var storageCreatedCount = 0
        val manager = newManager(
            onStorageCreated = { storageCreatedCount += 1 },
            awaitStartupCleanup = {
                enteredBarrier.complete(Unit)
                releaseBarrier.await()
            }
        )

        val enterJob = launch { manager.enterDemoMode() }
        enteredBarrier.await()
        enterJob.cancel()
        enterJob.join()

        assertEquals(0, storageCreatedCount)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertNotNull(manager.tryAcquireLease()?.also { it.close() })

        releaseBarrier.complete(Unit)
        val retry = manager.enterDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, retry.context.mode)
        assertEquals(1, storageCreatedCount)
    }

    @Test
    fun startupOrphanCleanup_removesAbandonedRunsBeforeNewDemoRun_andNeverDeletesActiveRun() = runTest {
        val filesDir = tempFolder.newFolder("files_startup_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val liveRoot = File(filesDir, "evidence").apply { mkdirs() }
        val liveFile = File(liveRoot, "live.jpg").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val abandonedDir = File(demoRoot, "abandoned-previous-run").apply { mkdirs() }
        File(abandonedDir, "stale.jpg").writeBytes(byteArrayOf(1, 2, 3))

        val cleanupEntered = java.util.concurrent.CountDownLatch(1)
        val allowCleanupFinish = java.util.concurrent.CountDownLatch(1)
        lateinit var managerRef: DemoSessionManager

        val coordinator = com.roadlens.app.data.storage.StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = { demoRoot },
            cleanupScope = backgroundScope,
            ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
            isProtectedRun = { dir -> dir.name == managerRef.currentContext.demoRunId },
            deleteDirectory = { dir ->
                cleanupEntered.countDown()
                assertTrue(allowCleanupFinish.await(5, java.util.concurrent.TimeUnit.SECONDS))
                dir.deleteRecursively()
            }
        )

        var createdStorage: DemoEvidenceStorage? = null
        managerRef = newManager(
            demoRootOverride = demoRoot,
            onStorageCreated = { createdStorage = it },
            awaitStartupCleanup = { coordinator.awaitReady() }
        )

        coordinator.startIfNeeded()
        assertTrue(cleanupEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val enterDeferred = async { managerRef.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(enterDeferred.isCompleted)
        assertNull(createdStorage)

        allowCleanupFinish.countDown()
        val switched = enterDeferred.await() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, switched.context.mode)
        assertFalse(abandonedDir.exists())
        assertTrue(liveFile.exists())

        val activeStorage = createdStorage!!
        val saved = activeStorage.saveEvidenceFiles(
            sessionId = "s-new",
            timestampMs = 100L,
            writeOriginal = { f -> f.writeBytes(byteArrayOf(4, 5)); true },
            writeAnnotated = { f -> f.writeBytes(byteArrayOf(6, 7)); true }
        )!!
        assertTrue(File(saved.originalPath).exists())
        assertTrue(File(saved.annotatedPath).exists())
    }

    @Test
    fun enterDemoMode_whenSharedCleanupJobIsCancelled_failsWithoutCreatingDemoAndAllowsRetryWhileLiveStaysUsable() = runTest {
        val filesDir = tempFolder.newFolder("files_cancel_coord_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val abandonedDir = File(demoRoot, "abandoned-run").apply { mkdirs() }
        File(abandonedDir, "stale.jpg").writeBytes(byteArrayOf(1))

        val attemptCount = java.util.concurrent.atomic.AtomicInteger(0)
        val enteredFirst = java.util.concurrent.CountDownLatch(1)
        val allowFirstExit = java.util.concurrent.CountDownLatch(1)

        val coordinator = com.roadlens.app.data.storage.StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = { demoRoot },
            cleanupScope = backgroundScope,
            ioDispatcher = kotlinx.coroutines.Dispatchers.IO,
            deleteDirectory = { dir ->
                if (attemptCount.incrementAndGet() == 1) {
                    enteredFirst.countDown()
                    assertTrue(allowFirstExit.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    false
                } else {
                    dir.deleteRecursively()
                }
            }
        )

        var storageCreatedCount = 0
        val prodRepo = CountingFakeDataSource()
        val manager = newManager(
            prodRepo = prodRepo,
            demoRootOverride = demoRoot,
            onStorageCreated = { storageCreatedCount += 1 },
            awaitStartupCleanup = { coordinator.awaitReady() }
        )

        val cleanupJob = coordinator.startIfNeeded()
        assertTrue(enteredFirst.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val enterDeferred = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(enterDeferred.isCompleted)
        // LIVE remains usable while waiting
        manager.withRepository { it.startSession("L1", "LiveRoute", "CAMERA") }
        assertEquals(1, prodRepo.mutationCount)

        cleanupJob.cancel()
        allowFirstExit.countDown()

        val firstOutcome = enterDeferred.await()
        assertTrue(firstOutcome is ModeTransitionResult.TransitionFailed)
        assertTrue((firstOutcome as ModeTransitionResult.TransitionFailed).rolledBackToLive)
        assertEquals(0, storageCreatedCount)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertNotNull(manager.tryAcquireLease()?.also { it.close() })

        // Retry completes cleanup and permits DEMO entry while keeping LIVE usable in between
        manager.withRepository { it.startSession("L2", "LiveRoute", "CAMERA") }
        assertEquals(2, prodRepo.mutationCount)

        val secondOutcome = manager.enterDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, secondOutcome.context.mode)
        assertEquals(1, storageCreatedCount)
        assertEquals(2, attemptCount.get())
        assertFalse(abandonedDir.exists())
    }

    @Test
    fun enterDemoMode_whenSharedCleanupJobFailsUnexpectedly_failsWithoutCreatingDemoAndAllowsRetryWhileLiveStaysUsable() = runTest {
        val filesDir = tempFolder.newFolder("files_fail_coord_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER).apply { mkdirs() }
        val abandonedDir = File(demoRoot, "abandoned-fail-run").apply { mkdirs() }
        File(abandonedDir, "stale.jpg").writeBytes(byteArrayOf(2))

        val shouldFail = java.util.concurrent.atomic.AtomicBoolean(true)
        val enteredFail = java.util.concurrent.CountDownLatch(1)
        val allowThrow = java.util.concurrent.CountDownLatch(1)

        val coordinator = com.roadlens.app.data.storage.StartupOrphanCleanupCoordinator(
            demoEvidenceRootDirProvider = {
                if (shouldFail.get()) {
                    enteredFail.countDown()
                    assertTrue(allowThrow.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw IllegalStateException("Unexpected root failure")
                }
                demoRoot
            },
            cleanupScope = backgroundScope,
            ioDispatcher = kotlinx.coroutines.Dispatchers.IO
        )

        var storageCreatedCount = 0
        val prodRepo = CountingFakeDataSource()
        val manager = newManager(
            prodRepo = prodRepo,
            demoRootOverride = demoRoot,
            onStorageCreated = { storageCreatedCount += 1 },
            awaitStartupCleanup = { coordinator.awaitReady() }
        )

        val enterDeferred = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertTrue(enteredFail.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // LIVE remains usable while cleanup is in progress
        manager.withRepository { it.startSession("L1", "LiveRoute", "CAMERA") }
        assertEquals(1, prodRepo.mutationCount)

        allowThrow.countDown()
        val failed = enterDeferred.await() as ModeTransitionResult.TransitionFailed
        assertTrue(failed.rolledBackToLive)
        assertEquals(0, storageCreatedCount)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertTrue(abandonedDir.exists())

        // LIVE remains usable after failure and before retry
        manager.withRepository { it.startSession("L2", "LiveRoute", "CAMERA") }
        assertEquals(2, prodRepo.mutationCount)

        shouldFail.set(false)
        val retried = manager.enterDemoMode() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, retried.context.mode)
        assertEquals(1, storageCreatedCount)
        assertFalse(abandonedDir.exists())
    }

    private class CountingFakeDataSource : RoadInspectionDataSource {
        var mutationCount = 0
        override val totalSessions: Flow<Int> = MutableStateFlow(0)
        override val totalHazards: Flow<Int> = MutableStateFlow(0)
        override val totalPotholes: Flow<Int> = MutableStateFlow(0)
        override val pendingReviews: Flow<Int> = MutableStateFlow(0)
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String { mutationCount++; return "s" }
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int { mutationCount++; return 1 }
        override suspend fun updateSessionStatus(sessionId: String, status: String): Int { mutationCount++; return 1 }
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) { mutationCount++ }
        override suspend fun deleteSession(sessionId: String) { mutationCount++ }
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = MutableStateFlow(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) { mutationCount++ }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = MutableStateFlow(emptyList())
        override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = MutableStateFlow(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = MutableStateFlow(null)
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) { mutationCount++ }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) { mutationCount++ }
        override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = MutableStateFlow(emptyList())
        override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = MutableStateFlow(emptyList())
        override suspend fun getFleetExportSnapshot(): ExportDataSnapshot = ExportDataSnapshot(emptyList(), emptyList(), emptyList())
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = null
    }

    private class CountingFakeStorage : EvidenceStorage {
        var writeCount = 0
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? { writeCount++; return null }
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }
}
