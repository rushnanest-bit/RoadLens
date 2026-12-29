package com.roadlens.app.data.mode

import android.graphics.Bitmap
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.DemoRepositoryRetiredException
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation

@OptIn(ExperimentalCoroutinesApi::class)
class ModeAwareRoadInspectionRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun TestScope.newSetup(
        prodRepo: RecordingDataSource = RecordingDataSource("LIVE"),
        drainTimeoutMs: Long = 200L,
        onDemoCreated: (DemoInMemoryRepository, DemoEvidenceStorage) -> Unit = { _, _ -> }
    ): Pair<DemoSessionManager, ModeAwareRoadInspectionRepository> {
        val demoRoot = File(tempFolder.newFolder("files_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val disp = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!
        val manager = DemoSessionManager(
            productionDataSource = prodRepo,
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = drainTimeoutMs,
            demoRepositoryFactory = { storage, appVer, modelVer ->
                DemoInMemoryRepository(storage, appVer, modelVer).also { onDemoCreated(it, storage) }
            }
        )
        return manager to ModeAwareRoadInspectionRepository(manager)
    }

    @Test
    fun routing_allSuspendAndFlowMembersRouteToLiveThenFreshDemoRunsWithoutCrossLeakage() = runTest {
        val declaredMethods = RoadInspectionDataSource::class.java.declaredMethods.filter { !it.isSynthetic }
        assertEquals(21, declaredMethods.size)
        assertEquals(10, declaredMethods.count { it.returnType == Flow::class.java })
        assertEquals(11, declaredMethods.count { it.parameterTypes.lastOrNull() == Continuation::class.java })

        val prodRepo = RecordingDataSource("LIVE")
        val demoRecorders = mutableListOf<RecordingDataSource>()
        val demoRoot = File(tempFolder.newFolder("files_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val disp = coroutineContext[kotlinx.coroutines.CoroutineDispatcher]!!
        val manager = DemoSessionManager(
            productionDataSource = prodRepo,
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 200L,
            demoRepositoryFactory = { storage, appVer, modelVer ->
                RecordingDataSource("DEMO-${demoRecorders.size + 1}", DemoInMemoryRepository(storage, appVer, modelVer))
                    .also { demoRecorders += it }
            }
        )
        val repo = ModeAwareRoadInspectionRepository(manager)

        // LIVE routing across 20 members first, then deleteSession after DEMO verification
        val liveSid = repo.startSession("V-LIVE", "R-LIVE", "CAMERA", "Depot", "Op")
        assertEquals(1, repo.updateSessionTelemetry(liveSid, 10f, 1, 2))
        assertEquals(1, repo.updateSessionStatus(liveSid, "PAUSED"))
        repo.recordDetections(liveSid, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 5f, 5f)), 1000L, 12.9, 77.5, 5f)
        assertEquals(1, repo.totalSessions.first())
        assertEquals(1, repo.totalHazards.first())
        assertEquals(1, repo.totalPotholes.first())
        assertEquals(1, repo.pendingReviews.first())
        assertEquals(1, repo.getAllSessions().first().size)
        assertEquals(liveSid, repo.getSessionById(liveSid)?.sessionId)
        val liveEventId = repo.getAllEvents().first().single().eventId
        assertEquals(1, repo.getEventsByReviewStatus(ReviewStatus.PENDING).first().size)
        assertEquals(liveEventId, repo.getEventByIdFlow(liveEventId).first()?.eventId)
        repo.updateReview(liveEventId, "CONFIRMED", notes = "Valid")
        repo.updateSeverity(liveEventId, "HIGH")
        assertTrue(repo.getReviewActionsForEvent(liveEventId).first().isNotEmpty())
        assertTrue(repo.getAllReviewActions().first().isNotEmpty())
        assertEquals(1, repo.getFleetExportSnapshot().sessions.size)
        assertEquals(1, repo.getSessionExportSnapshot(liveSid)?.sessions?.size)
        repo.finishSessionWithTelemetry(liveSid, 20f, 2, 4, "End")
        assertEquals(EXPECTED_DATA_SOURCE_MEMBERS - "deleteSession", prodRepo.callsByMember)

        val liveCallsSnapshot = prodRepo.totalCalls
        // Switch to DEMO run 1: all 21 members hit DEMO; LIVE receives zero new calls
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        assertEquals(0, repo.totalSessions.first())
        val demoSid = repo.startSession("V-DEMO", "R-DEMO", "VIDEO")
        assertEquals(1, repo.updateSessionTelemetry(demoSid, 15f, 2, 5))
        assertEquals(1, repo.updateSessionStatus(demoSid, "PAUSED"))
        repo.recordDetections(demoSid, listOf(RoadDetection(3, "Pothole (D40)", 0.95f, 0f, 0f, 6f, 6f)), 2000L, 12.9, 77.5, 4f)
        assertEquals(1, repo.totalSessions.first())
        assertEquals(1, repo.totalHazards.first())
        assertEquals(1, repo.totalPotholes.first())
        assertEquals(1, repo.pendingReviews.first())
        assertEquals(demoSid, repo.getAllSessions().first().single().sessionId)
        assertEquals(demoSid, repo.getSessionById(demoSid)?.sessionId)
        val demoEventId = repo.getAllEvents().first().single().eventId
        assertEquals(1, repo.getEventsByReviewStatus(ReviewStatus.PENDING).first().size)
        assertEquals(demoEventId, repo.getEventByIdFlow(demoEventId).first()?.eventId)
        repo.updateReview(demoEventId, "CONFIRMED", notes = "Demo note")
        repo.updateSeverity(demoEventId, "CRITICAL")
        assertTrue(repo.getReviewActionsForEvent(demoEventId).first().isNotEmpty())
        assertTrue(repo.getAllReviewActions().first().isNotEmpty())
        assertEquals(1, repo.getFleetExportSnapshot().sessions.size)
        assertEquals(1, repo.getSessionExportSnapshot(demoSid)?.sessions?.size)
        repo.finishSessionWithTelemetry(demoSid, 30f, 3, 8, "Hub")
        repo.deleteSession(demoSid)
        assertEquals(0, repo.totalSessions.first())
        assertEquals(EXPECTED_DATA_SOURCE_MEMBERS, demoRecorders[0].callsByMember)
        assertEquals(liveCallsSnapshot, prodRepo.totalCalls)

        // Exit to LIVE and invoke the 21st member (deleteSession) on LIVE
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        assertEquals(1, repo.totalSessions.first())
        repo.deleteSession(liveSid)
        assertEquals(0, repo.totalSessions.first())
        assertEquals(EXPECTED_DATA_SOURCE_MEMBERS, prodRepo.callsByMember)

        // Switching LIVE -> DEMO again creates a brand-new empty repository
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        assertEquals(2, demoRecorders.size)
        assertNotEquals(demoRecorders[0], demoRecorders[1])
        assertEquals(0, repo.totalSessions.first())
        assertEquals(setOf("totalSessions"), demoRecorders[1].callsByMember)
    }

    @Test
    fun leaseEnforcement_rejectsRootDuringDrain_preservesNested_andRejectsRetiredDemo() = runTest {
        val prodRepo = RecordingDataSource("LIVE")
        val demoRepos = mutableListOf<DemoInMemoryRepository>()
        val (manager, repo) = newSetup(prodRepo, drainTimeoutMs = 100L) { d, _ -> demoRepos += d }

        // Hold LIVE lease across LIVE -> DEMO drain
        val liveEntered = CompletableDeferred<Unit>()
        val releaseLive = CompletableDeferred<Unit>()
        var nestedSid: String? = null
        val liveWork = launch {
            manager.withActiveLease {
                liveEntered.complete(Unit)
                releaseLive.await()
                nestedSid = repo.startSession("NESTED-LIVE", "R1", "CAMERA")
            }
        }
        liveEntered.await()

        val enterJob = async { manager.enterDemoMode() }
        testScheduler.runCurrent()

        var rejectedRoot = false
        try {
            repo.startSession("REJECTED", "R", "CAMERA")
        } catch (_: ModeTransitionInProgressException) {
            rejectedRoot = true
        }
        assertTrue(rejectedRoot)

        releaseLive.complete(Unit)
        liveWork.join()
        assertNotNull(nestedSid)
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        assertEquals(1, prodRepo.getAllSessions().first().size)

        // Hold DEMO lease past DEMO -> LIVE timeout, then attempt repository call inside retired DEMO parent
        val demoEntered = CompletableDeferred<Unit>()
        val allowRetiredCall = CompletableDeferred<Unit>()
        var retiredError: Throwable? = null
        val demoWork = launch {
            manager.withActiveLease {
                demoEntered.complete(Unit)
                allowRetiredCall.await()
                try {
                    repo.startSession("RETIRED-DEMO", "R", "VIDEO")
                } catch (t: Throwable) {
                    retiredError = t
                }
            }
        }
        demoEntered.await()

        val exitRes = manager.exitDemoMode()
        assertTrue(exitRes is ModeTransitionResult.Switched)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)

        allowRetiredCall.complete(Unit)
        demoWork.join()
        advanceUntilIdle()

        assertTrue(retiredError is ModeLeaseInvalidException)
        assertTrue(demoRepos.single().isRetired())
        assertEquals(1, prodRepo.getAllSessions().first().size) // retired DEMO never touched LIVE

        // ModeContext exposes identity/metadata only; no raw repository or storage getters
        val propNames = ModeContext::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("dataSource" in propNames)
        assertFalse("evidenceStorage" in propNames)
    }

    @Test
    fun flowSemantics_uiCollectorsSwitchWithoutBlockingDrain_andPinnedFlowsStayIsolated() = runTest {
        val prodRepo = RecordingDataSource("LIVE")
        val demoRepos = mutableListOf<DemoInMemoryRepository>()
        val (manager, repo) = newSetup(prodRepo, drainTimeoutMs = 5_000L) { d, _ -> demoRepos += d }

        // Ordinary UI collector tracks LIVE -> DEMO -> LIVE without preventing drains
        val collectedCounts = mutableListOf<Int>()
        val uiCollector = launch { repo.totalSessions.collect { collectedCounts += it } }
        testScheduler.runCurrent()
        assertEquals(listOf(0), collectedCounts)

        prodRepo.startSession("LIVE-1", "R1", "CAMERA")
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1), collectedCounts)

        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1, 0), collectedCounts)

        repo.startSession("DEMO-1", "R2", "VIDEO")
        repo.startSession("DEMO-2", "R3", "VIDEO")
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1, 0, 2), collectedCounts)

        val retiredDemoRepo = demoRepos.single()
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1, 0, 2, 1), collectedCounts)
        uiCollector.cancel()

        // Retired demo repo cannot leak or accept new writes/collections after switch
        var retiredDirectThrow = false
        try {
            retiredDemoRepo.getAllSessions().first()
        } catch (_: DemoRepositoryRetiredException) {
            retiredDirectThrow = true
        }
        assertTrue(retiredDirectThrow)

        // Flow collection inside active lease stays pinned to captured LIVE generation while draining
        val pinnedStarted = CompletableDeferred<Unit>()
        val pinnedEmissions = mutableListOf<Int>()
        val pinnedCollector = launch {
            manager.withActiveLease {
                repo.totalSessions.take(2).toList(pinnedEmissions).also {
                    pinnedStarted.complete(Unit)
                }
            }
        }
        //Wait until collector subscribed (emitted 1), then trigger enterDemoMode before 2nd LIVE emission
        testScheduler.runCurrent()
        val enterWhilePinned = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(enterWhilePinned.isCompleted)
        prodRepo.startSession("LIVE-2", "R2", "CAMERA")
        pinnedStarted.await()
        pinnedCollector.join()
        assertEquals(listOf(1, 2), pinnedEmissions)
        assertTrue(enterWhilePinned.await() is ModeTransitionResult.Switched)

        // Released parent ActiveModeLease rejects Flow collection
        var capturedElement: ActiveModeLease? = null
        manager.withActiveLease { capturedElement = kotlinx.coroutines.currentCoroutineContext()[ActiveModeLease] }
        var releasedFlowRejected = false
        try {
            withContext(capturedElement!!) { repo.getAllEvents().first() }
        } catch (_: ModeLeaseInvalidException) {
            releasedFlowRejected = true
        }
        assertTrue(releasedFlowRejected)
    }

    @Test
    fun concurrency_transitionsAndRepositoryCallsNeverSplitOperationsAcrossModes() = runTest {
        val prodRepo = RecordingDataSource("LIVE")
        val demoRepos = mutableListOf<DemoInMemoryRepository>()
        val (manager, repo) = newSetup(prodRepo, drainTimeoutMs = 5_000L) { d, _ -> demoRepos += d }

        val results = (1..10).map { idx ->
            async(Dispatchers.Default) {
                if (idx % 3 == 0) manager.enterDemoMode()
                else if (idx % 5 == 0) manager.exitDemoMode()
                else runCatching {
                    val sid = repo.startSession("V-$idx", "R-$idx", "CAMERA")
                    repo.getSessionById(sid)?.vehicleLabel
                }
            }
        }.awaitAll()

        assertTrue(results.isNotEmpty())
        val allLive = prodRepo.getAllSessions().first().map { it.vehicleLabel }
        val allDemo = demoRepos.flatMap {
            runCatching { it.getAllSessions().first() }.getOrDefault(emptyList())
        }.map { it.vehicleLabel }
        // No vehicle session spans both LIVE and DEMO
        assertTrue(allLive.intersect(allDemo.toSet()).isEmpty())
    }

    @Test
    fun pinnedFlow_externalJobCancellationReleasesChildLeaseAndUnblocksTransition() = runTest {
        val prodRepo = RecordingDataSource("LIVE")
        val (manager, repo) = newSetup(prodRepo, drainTimeoutMs = 5_000L)

        val firstEmission = CompletableDeferred<Int>()
        val parentReady = CompletableDeferred<Unit>()
        val releaseParent = CompletableDeferred<Unit>()
        val collectedAfterSwitch = mutableListOf<Int>()
        lateinit var collectorJob: kotlinx.coroutines.Job

        val parentJob = launch {
            manager.withActiveLease {
                val inheritedLease = kotlinx.coroutines.currentCoroutineContext()[ActiveModeLease]!!
                collectorJob = this@runTest.launch(inheritedLease) {
                    repo.totalSessions.collect { count ->
                        if (!firstEmission.isCompleted) {
                            firstEmission.complete(count)
                        } else {
                            collectedAfterSwitch += count
                        }
                    }
                }
                parentReady.complete(Unit)
                releaseParent.await()
            }
        }
        parentReady.await()
        assertEquals(0, firstEmission.await())

        // Release parent lease so ONLY the pinned Flow's child lease remains active
        releaseParent.complete(Unit)
        parentJob.join()

        val switchJob = async { manager.enterDemoMode() }
        testScheduler.runCurrent()
        assertFalse(switchJob.isCompleted)
        assertNull(manager.tryAcquireLease())
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)

        // Cancel the infinite collector externally -> child lease releases -> transition completes immediately
        collectorJob.cancel()
        val result = switchJob.await()
        assertTrue(result is ModeTransitionResult.Switched)
        assertEquals(0L, testScheduler.currentTime) // completed without waiting for 5,000 ms timeout
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)

        prodRepo.startSession("LATE-LIVE", "R-LATE", "CAMERA")
        testScheduler.runCurrent()
        assertTrue(collectedAfterSwitch.isEmpty())
        assertEquals(0, repo.totalSessions.first())
    }

    @Test
    fun multiCallGenerationPinning_keepsAllNestedCallsOnCapturedRepositoryWhileTransitionWaits() = runBlocking {
        val prodRepo = RecordingDataSource("LIVE")
        val demoRepos = mutableListOf<DemoInMemoryRepository>()
        val demoRoot = File(tempFolder.newFolder("files_pin_${System.nanoTime()}"), DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val manager = DemoSessionManager(
            productionDataSource = prodRepo,
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = Dispatchers.Default,
            cleanupScope = this,
            drainTimeoutMs = 5_000L,
            demoRepositoryFactory = { storage, appVer, modelVer ->
                DemoInMemoryRepository(storage, appVer, modelVer).also { demoRepos += it }
            }
        )
        val repo = ModeAwareRoadInspectionRepository(manager)

        val parentEntered = CompletableDeferred<Unit>()
        val allowRemainingCalls = CompletableDeferred<Unit>()
        val childCallsCompleted = CompletableDeferred<Unit>()
        val allowParentRelease = CompletableDeferred<Unit>()
        var capturedContext: ModeContext? = null

        val parentJob = launch(Dispatchers.Default) {
            manager.withActiveLease { ctx ->
                capturedContext = ctx
                val sid = repo.startSession("PIN-V1", "PIN-R1", "CAMERA")
                parentEntered.complete(Unit)
                allowRemainingCalls.await()

                assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
                assertEquals(ctx, manager.currentContext)
                assertEquals(1, repo.updateSessionTelemetry(sid, 120f, 3, 10))
                assertEquals(1, repo.updateSessionStatus(sid, "PAUSED"))
                repo.recordDetections(sid, listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 5f, 5f)), 1000L)
                val events = repo.getAllEvents().first()
                assertEquals(1, events.size)
                repo.updateReview(events.single().eventId, "CONFIRMED")
                assertEquals(sid, repo.getSessionById(sid)?.sessionId)
                assertEquals(1, repo.getFleetExportSnapshot().sessions.size)
                repo.finishSessionWithTelemetry(sid, 150f, 4, 15, "End")
                assertEquals(ctx, manager.currentContext)
                childCallsCompleted.complete(Unit)
                allowParentRelease.await()
            }
        }
        parentEntered.await()

        val transitionJob = async(Dispatchers.Default) { manager.enterDemoMode() }
        // Wait deterministically until enterDemoMode() closes admission on LIVE
        while (true) {
            val probe = manager.tryAcquireLease()
            if (probe == null) break
            probe.close()
            kotlinx.coroutines.yield()
        }
        assertFalse(transitionJob.isCompleted)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)

        allowRemainingCalls.complete(Unit)
        childCallsCompleted.await()
        assertFalse(transitionJob.isCompleted) // parent lease is deterministically still held
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
        assertNull(manager.tryAcquireLease())

        allowParentRelease.complete(Unit)
        parentJob.join()

        val switchResult = transitionJob.await() as ModeTransitionResult.Switched
        assertEquals(AppDataMode.DEMO, switchResult.context.mode)
        assertNotEquals(capturedContext!!.generationId, switchResult.context.generationId)
        assertEquals(1, prodRepo.getAllSessions().first().size)
        assertEquals("CONFIRMED", prodRepo.getFleetExportSnapshot().events.single().reviewStatus)
        assertEquals(0, demoRepos.single().totalSessions.first())
        assertEquals(0, demoRepos.single().getFleetExportSnapshot().sessions.size)
    }

    private class RecordingDataSource(
        private val tag: String,
        private val inner: RoadInspectionDataSource = DemoInMemoryRepository()
    ) : RoadInspectionDataSource {
        val callsByMember: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val callCount = AtomicInteger(0)
        val totalCalls: Int get() = callCount.get()

        private fun hit(name: String) {
            callsByMember += name
            callCount.incrementAndGet()
        }

        override val totalSessions: Flow<Int> get() { hit("totalSessions"); return inner.totalSessions }
        override val totalHazards: Flow<Int> get() { hit("totalHazards"); return inner.totalHazards }
        override val totalPotholes: Flow<Int> get() { hit("totalPotholes"); return inner.totalPotholes }
        override val pendingReviews: Flow<Int> get() { hit("pendingReviews"); return inner.pendingReviews }
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String {
            hit("startSession"); return inner.startSession(vehicleLabel, routeLabel, sourceMode, startLocation, operatorLabel)
        }
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int {
            hit("updateSessionTelemetry"); return inner.updateSessionTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames)
        }
        override suspend fun updateSessionStatus(sessionId: String, status: String): Int {
            hit("updateSessionStatus"); return inner.updateSessionStatus(sessionId, status)
        }
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) {
            hit("finishSessionWithTelemetry"); inner.finishSessionWithTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames, stopLocation)
        }
        override suspend fun deleteSession(sessionId: String) {
            hit("deleteSession"); inner.deleteSession(sessionId)
        }
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> { hit("getAllSessions"); return inner.getAllSessions() }
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? { hit("getSessionById"); return inner.getSessionById(sessionId) }
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) {
            hit("recordDetections"); inner.recordDetections(sessionId, detections, timestampMs, lat, lon, accuracy, evidencePath, originalEvidencePath, gpsTimestampMs, gpsSnapshot)
        }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> { hit("getAllEvents"); return inner.getAllEvents() }
        override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> { hit("getEventsByReviewStatus"); return inner.getEventsByReviewStatus(status) }
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> { hit("getEventByIdFlow"); return inner.getEventByIdFlow(eventId) }
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) {
            hit("updateReview"); inner.updateReview(eventId, status, reviewerClass, notes, finalClassId, reviewerLabel, reviewedAt, severity, clearSeverity)
        }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) {
            hit("updateSeverity"); inner.updateSeverity(eventId, severity, reviewerLabel, note, reviewedAt)
        }
        override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> { hit("getReviewActionsForEvent"); return inner.getReviewActionsForEvent(eventId) }
        override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> { hit("getAllReviewActions"); return inner.getAllReviewActions() }
        override suspend fun getFleetExportSnapshot(): ExportDataSnapshot { hit("getFleetExportSnapshot"); return inner.getFleetExportSnapshot() }
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? { hit("getSessionExportSnapshot"); return inner.getSessionExportSnapshot(sessionId) }
    }

    private class NoOpStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    companion object {
        private val EXPECTED_DATA_SOURCE_MEMBERS = setOf(
            "totalSessions", "totalHazards", "totalPotholes", "pendingReviews",
            "startSession", "updateSessionTelemetry", "updateSessionStatus",
            "finishSessionWithTelemetry", "deleteSession", "getAllSessions",
            "getSessionById", "recordDetections", "getAllEvents",
            "getEventsByReviewStatus", "getEventByIdFlow", "updateReview",
            "updateSeverity", "getReviewActionsForEvent", "getAllReviewActions",
            "getFleetExportSnapshot", "getSessionExportSnapshot"
        )
    }
}
