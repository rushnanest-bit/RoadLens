package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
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
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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

@OptIn(ExperimentalCoroutinesApi::class)
class MapViewModelGenerationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private class GatedSessionDao : ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flowOf(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override fun getTotalSessionsCount(): Flow<Int> = flowOf(0)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class GatedEventDao(initial: List<DetectionEventEntity>) : DetectionEventDao {
        val eventsFlow = MutableStateFlow(initial)
        var updateStarted: CompletableDeferred<Unit>? = null
        var updateGate: CompletableDeferred<Unit>? = null
        var failOnUpdate: Boolean = false
        var updateCalls: Int = 0
        var getAllEventsGate: CompletableDeferred<Unit>? = null

        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = emptyList()
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flow {
            getAllEventsGate?.await()
            eventsFlow.collect { emit(it) }
        }
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            eventsFlow.map { l -> l.filter { it.reviewStatus == status } }
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            eventsFlow.map { l -> l.firstOrNull { it.eventId == eventId } }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            eventsFlow.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(eventsFlow.value.size)
        override fun getPotholesCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.effectiveClassId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(eventsFlow.value.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long
        ) {
            updateCalls += 1
            updateStarted?.complete(Unit)
            updateGate?.await()
            if (failOnUpdate) throw IllegalStateException("Simulated update failure")
            eventsFlow.value = eventsFlow.value.map {
                if (it.eventId == eventId) it.copy(reviewStatus = status, finalClassId = finalClassId, reviewerClass = reviewerClass, notes = notes, reviewedAt = reviewedAt) else it
            }
        }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = eventsFlow.value
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class MemoryActionDao : ReviewActionDao {
        private val actions = MutableStateFlow<List<ReviewActionEntity>>(emptyList())
        private var nextId = 1L
        var getAllActionsGate: CompletableDeferred<Unit>? = null
        override suspend fun insertAction(action: ReviewActionEntity): Long {
            val id = nextId++
            actions.value = actions.value + action.copy(actionId = id)
            return id
        }
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> =
            actions.map { l -> l.filter { it.eventId == eventId } }
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> = emptyList()
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = flow {
            getAllActionsGate?.await()
            actions.collect { emit(it) }
        }
    }

    private class NoOpStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private fun liveEvent(id: Long, sessionId: String = "live-s1", status: String = "PENDING") = DetectionEventEntity(
        eventId = id, sessionId = sessionId, capturedAt = 1_000L + id, classId = 3, className = "Pothole (D40)",
        confidence = 0.91f, left = 10f, top = 10f, right = 80f, bottom = 80f,
        latitude = 12.97, longitude = 77.59, locationSource = "GPS",
        evidencePath = "/live/ann.jpg", originalEvidencePath = "/live/orig.jpg", reviewStatus = status
    )

    private data class Harness(
        val liveEventDao: GatedEventDao,
        val liveActionDao: MemoryActionDao,
        val manager: DemoSessionManager,
        val modeRepo: ModeAwareRoadInspectionRepository,
        val vm: MapViewModel,
        val demoRepos: MutableList<DemoInMemoryRepository>
    )

    private fun TestScope.newHarness(
        initialLiveEvents: List<DetectionEventEntity> = listOf(liveEvent(1L), liveEvent(2L).copy(classId = 0, className = "Longitudinal Crack")),
        drainTimeoutMs: Long = 5_000L,
        awaitStartupCleanup: suspend () -> Unit = {},
        demoRepoWrapper: ((DemoInMemoryRepository) -> RoadInspectionDataSource)? = null
    ): Harness {
        val filesDir = tempFolder.newFolder("map_gen_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val liveDao = GatedEventDao(initialLiveEvents)
        val liveActionDao = MemoryActionDao()
        val liveRepo = RoadInspectionRepository(
            injectedSessionDao = GatedSessionDao(),
            injectedEventDao = liveDao,
            injectedReviewActionDao = liveActionDao,
            evidenceStorage = NoOpStorage()
        )
        val createdDemos = mutableListOf<DemoInMemoryRepository>()
        val disp = coroutineContext[CoroutineDispatcher]!!
        val manager = DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = demoRoot,
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = drainTimeoutMs,
            demoStorageFactory = { r, runId -> DemoEvidenceStorage(r, demoRunId = runId, ioDispatcher = disp) },
            demoRepositoryFactory = { storage, appV, modelV ->
                DemoInMemoryRepository(storage, appV, modelV).also { createdDemos += it }.let { demoRepoWrapper?.invoke(it) ?: it }
            },
            awaitStartupCleanup = awaitStartupCleanup
        )
        val modeRepo = ModeAwareRoadInspectionRepository(manager)
        val vm = MapViewModel(modeRepo, manager)
        return Harness(liveDao, liveActionDao, manager, modeRepo, vm, createdDemos)
    }

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun generationSwitch_clearsSelectionRelatedEventsActionsAndPreventsNumericIdCollision() = runTest {
        val h = newHarness()
        advanceUntilIdle()

        // LIVE eventId=1L selected with sibling eventId=2L and review action
        val livePrimary = h.vm.hazards.value.first { it.eventId == 1L }
        h.modeRepo.updateReview(1L, "CONFIRMED", reviewerLabel = "LiveReviewer")
        advanceUntilIdle()
        h.vm.selectHazard(livePrimary)
        assertEquals(1L, h.vm.selectedHazard.value?.eventId)
        assertEquals("live-s1", h.vm.selectedHazard.value?.sessionId)
        assertEquals(listOf(2L), h.vm.selectedRelatedEvents.value.map { it.eventId })
        assertEquals(1, h.vm.selectedReviewActions.value.size)

        // Enter DEMO and seed an event that ALSO receives eventId = 1L!
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertNull(h.vm.selectedHazard.value)
        assertTrue(h.vm.selectedRelatedEvents.value.isEmpty())
        assertTrue(h.vm.selectedReviewActions.value.isEmpty())
        assertTrue(h.vm.hazards.value.isEmpty())

        val demoSid = h.modeRepo.startSession("DEMO-1", "Demo Route", "DEMO")
        h.modeRepo.recordDetections(
            demoSid,
            listOf(
                RoadDetection(0, "Longitudinal Crack (D00)", 0.85f, 0f, 0f, 50f, 50f),
                RoadDetection(3, "Pothole (D40)", 0.92f, 20f, 20f, 90f, 90f)
            ),
            2_000L, 13.01, 77.61, 4f, "/demo/ann.jpg", "/demo/orig.jpg", gpsTimestampMs = 2_000L
        )
        advanceUntilIdle()

        // DEMO eventId=1L exists, yet LIVE selection did NOT transfer!
        assertEquals(2, h.vm.hazards.value.size)
        assertNull(h.vm.selectedHazard.value)

        // Select DEMO eventId=1L with sibling 2L, then switch DEMO -> LIVE (which also has eventId=1L)
        val demoPrimary = h.vm.hazards.value.first { it.eventId == 1L }
        h.modeRepo.updateReview(1L, "CONFIRMED", reviewerLabel = "DemoReviewer")
        advanceUntilIdle()
        h.vm.selectHazard(demoPrimary)
        assertEquals(demoSid, h.vm.selectedHazard.value?.sessionId)
        assertEquals(listOf(2L), h.vm.selectedRelatedEvents.value.map { it.eventId })
        assertEquals("DemoReviewer", h.vm.selectedReviewActions.value.single().reviewerLabel)

        // Gate LIVE getAllEvents so we also verify stale DEMO hazard is not retained before LIVE emits
        val liveGate = CompletableDeferred<Unit>()
        h.liveEventDao.getAllEventsGate = liveGate
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
        runCurrent()
        assertNull(h.vm.selectedHazard.value)
        assertTrue(h.vm.selectedRelatedEvents.value.isEmpty())
        assertTrue(h.vm.selectedReviewActions.value.isEmpty())
        assertTrue(h.vm.hazards.value.isEmpty())

        liveGate.complete(Unit)
        advanceUntilIdle()
        assertNull(h.vm.selectedHazard.value)
        assertEquals(2, h.vm.hazards.value.size)
        assertTrue(h.vm.hazards.value.all { it.sessionId == "live-s1" })
    }

    @Test
    fun inFlightUpdateReview_pinsOriginalGeneration_andTransitionWaitsUntilLeaseReleases() = runTest {
        val h = newHarness()
        advanceUntilIdle()

        val liveHazard = h.vm.hazards.value.first { it.eventId == 1L }
        h.vm.selectHazard(liveHazard)

        val updateStarted = CompletableDeferred<Unit>().also { h.liveEventDao.updateStarted = it }
        val updateGate = CompletableDeferred<Unit>().also { h.liveEventDao.updateGate = it }

        h.vm.updateReview(1L, "CONFIRMED")
        runCurrent()
        updateStarted.await()
        assertEquals("CONFIRMED", h.vm.selectedHazard.value?.reviewStatus)

        // enterDemoMode must wait for the pinned LIVE updateReview lease to finish
        val enterJob = async { h.manager.enterDemoMode() }
        runCurrent()
        assertFalse(enterJob.isCompleted)
        assertEquals(AppDataMode.LIVE, h.manager.currentContext.mode)

        updateGate.complete(Unit)
        val res = enterJob.await()
        assertTrue(res is ModeTransitionResult.Switched)
        advanceUntilIdle()

        // LIVE repo was updated; DEMO has no eventId=1L update and selection cleared cleanly
        assertEquals("CONFIRMED", h.liveEventDao.getEventById(1L)?.reviewStatus)
        assertNull(h.vm.selectedHazard.value)
    }

    @Test
    fun stalePostSuspensionFailureOrCompletion_neverMutatesNewGenerationOptimisticOrSelectedState() = runTest {
        val demoUpdateStarted = CompletableDeferred<Unit>()
        val demoUpdateGate = CompletableDeferred<Unit>()
        val h = newHarness(
            drainTimeoutMs = 20L,
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override suspend fun updateReview(
                        eventId: Long, status: String, reviewerClass: String?, notes: String?,
                        finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long,
                        severity: String?, clearSeverity: Boolean
                    ) {
                        demoUpdateStarted.complete(Unit)
                        demoUpdateGate.await()
                        inner.updateReview(eventId, status, reviewerClass, notes, finalClassId, reviewerLabel, reviewedAt, severity, clearSeverity)
                    }
                }
            }
        )
        advanceUntilIdle()

        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoSid = h.modeRepo.startSession("DEMO-2", "Loop", "DEMO")
        h.modeRepo.recordDetections(
            demoSid,
            listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 20f, 20f)),
            2_000L, 13.0, 77.6, 5f, gpsTimestampMs = 2_000L
        )
        advanceUntilIdle()

        val demoEvent = h.vm.hazards.value.single()
        assertEquals(1L, demoEvent.eventId)
        h.vm.selectHazard(demoEvent)
        h.vm.updateReview(1L, "DISMISSED")
        runCurrent()
        demoUpdateStarted.await()

        // exitDemoMode times out on drain and retires DEMO while DEMO updateReview is suspended
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertNull(h.vm.selectedHazard.value)

        // Select LIVE eventId=1L and start an optimistic update in LIVE while DEMO update is still suspended
        val liveEvent1 = h.vm.hazards.value.first { it.eventId == 1L }
        h.vm.selectHazard(liveEvent1)
        val liveUpdateGate = CompletableDeferred<Unit>().also { h.liveEventDao.updateGate = it }
        h.vm.updateReview(1L, "CONFIRMED")
        runCurrent()
        assertEquals("CONFIRMED", h.vm.selectedHazard.value?.reviewStatus)

        // Unblock stale DEMO update (throws DemoRepositoryRetiredException internally):
        // must NOT overwrite LIVE selection, roll back LIVE, or clear LIVE's pending optimistic status!
        demoUpdateGate.complete(Unit)
        runCurrent()
        assertEquals("CONFIRMED", h.vm.selectedHazard.value?.reviewStatus)

        // Fail LIVE update afterward -> verifies LIVE's own optimistic entry was still intact and rolls back cleanly
        h.liveEventDao.failOnUpdate = true
        liveUpdateGate.complete(Unit)
        advanceUntilIdle()
        assertEquals("PENDING", h.vm.selectedHazard.value?.reviewStatus)
        assertEquals("PENDING", h.liveEventDao.getEventById(1L)?.reviewStatus)
    }

    @Test
    fun updateReview_whileTransitionBlocksAdmission_doesNotMutateEitherGeneration() = runTest {
        val h = newHarness()
        advanceUntilIdle()

        val liveHazard = h.vm.hazards.value.first { it.eventId == 1L }
        h.vm.selectHazard(liveHazard)

        // Pin an unrelated root lease so enterDemoMode() closes GenerationGate admission and suspends on drain
        val blockingLease = h.manager.tryAcquireLease()!!
        val enterJob = async { h.manager.enterDemoMode() }
        runCurrent()
        assertFalse(enterJob.isCompleted)

        // Admission is closed -> updateReview must reject cleanly without optimistic mutation or repo write
        h.vm.updateReview(1L, "CONFIRMED")
        assertEquals("PENDING", h.vm.selectedHazard.value?.reviewStatus)
        assertEquals(0, h.liveEventDao.updateCalls)

        blockingLease.close()
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertEquals("PENDING", h.liveEventDao.getEventById(1L)?.reviewStatus)
        assertNull(h.vm.selectedHazard.value)

        // Also verify DEMO -> LIVE transition gate rejection leaves DEMO & LIVE untouched
        val demoSid = h.modeRepo.startSession("DEMO-3", "Gate Loop", "DEMO")
        h.modeRepo.recordDetections(
            demoSid,
            listOf(RoadDetection(3, "Pothole", 0.95f, 0f, 0f, 25f, 25f)),
            3_000L, 13.02, 77.62, 4f, gpsTimestampMs = 3_000L
        )
        advanceUntilIdle()
        val demoHazard = h.vm.hazards.value.single()
        h.vm.selectHazard(demoHazard)

        val demoBlockingLease = h.manager.tryAcquireLease()!!
        val exitJob = async { h.manager.exitDemoMode() }
        runCurrent()
        assertFalse(exitJob.isCompleted)

        h.vm.updateReview(demoHazard.eventId, "DISMISSED")
        assertEquals("PENDING", h.vm.selectedHazard.value?.reviewStatus)
        assertEquals("PENDING", h.demoRepos.single().getEventByIdFlowSnapshotStatus(demoHazard.eventId))

        demoBlockingLease.close()
        assertTrue(exitJob.await() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertEquals("PENDING", h.liveEventDao.getEventById(1L)?.reviewStatus)
    }

    private suspend fun DemoInMemoryRepository.getEventByIdFlowSnapshotStatus(eventId: Long): String? =
        getFleetExportSnapshot().events.firstOrNull { it.eventId == eventId }?.reviewStatus

    @Test
    fun legacyConstructionWithoutSessionManager_remainsFullyFunctional() = runTest {
        val dao = GatedEventDao(listOf(liveEvent(1L)))
        val repo = RoadInspectionRepository(injectedSessionDao = GatedSessionDao(), injectedEventDao = dao, injectedReviewActionDao = MemoryActionDao(), evidenceStorage = NoOpStorage())
        val legacyVm = MapViewModel(repo)
        advanceUntilIdle()

        val hazard = legacyVm.hazards.value.single()
        legacyVm.selectHazard(hazard)
        legacyVm.updateReview(1L, "CONFIRMED")
        advanceUntilIdle()

        assertEquals("CONFIRMED", legacyVm.selectedHazard.value?.reviewStatus)
        assertEquals("CONFIRMED", dao.getEventById(1L)?.reviewStatus)
    }

    @Test
    fun updateReview_immediateTransitionBeforeDispatch_waitsForSynchronouslyAcquiredRootLease() = runTest {
        val h = newHarness()
        advanceUntilIdle()
        h.vm.selectHazard(h.vm.hazards.value.first { it.eventId == 1L })
        val updateGate = CompletableDeferred<Unit>().also { h.liveEventDao.updateGate = it }

        // Call updateReview and immediately start enterDemoMode BEFORE runCurrent() dispatches launch
        h.vm.updateReview(1L, "CONFIRMED")
        val enterJob = async(UnconfinedTestDispatcher(testScheduler)) { h.manager.enterDemoMode() }
        assertFalse(enterJob.isCompleted)
        assertEquals(AppDataMode.LIVE, h.manager.currentContext.mode)
        assertEquals(0, h.liveEventDao.updateCalls)

        // Dispatch launch -> enters repository mutation and still waits at updateGate
        runCurrent()
        assertFalse(enterJob.isCompleted)
        assertEquals(1, h.liveEventDao.updateCalls)

        updateGate.complete(Unit)
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertEquals("CONFIRMED", h.liveEventDao.getEventById(1L)?.reviewStatus)
        assertNull(h.vm.selectedHazard.value)
    }

    @Test
    fun updateReview_cancelledBeforeDispatch_releasesRootLeaseAndRollsBackOptimisticState() = runTest {
        val h = newHarness()
        advanceUntilIdle()
        h.vm.selectHazard(h.vm.hazards.value.first { it.eventId == 1L })

        h.vm.updateReview(1L, "CONFIRMED")
        assertEquals("CONFIRMED", h.vm.selectedHazard.value?.reviewStatus)

        // Cancel ViewModel scope BEFORE coroutine dispatch
        h.vm.viewModelScope.cancel()
        runCurrent()
        assertEquals("PENDING", h.vm.selectedHazard.value?.reviewStatus)
        assertEquals(0, h.liveEventDao.updateCalls)

        // Root lease was released by attachLeaseCleanup so transition drains immediately (no drain timeout)
        val t0 = currentTime
        val res = h.manager.enterDemoMode()
        assertTrue(res is ModeTransitionResult.Switched)
        assertEquals(0L, currentTime - t0)
        assertEquals("PENDING", h.liveEventDao.getEventById(1L)?.reviewStatus)
    }

    @Test
    fun updateReview_cancelledDuringSuspendedMutation_releasesChildAndRootLeasesOnceAndRollsBack() = runTest {
        val h = newHarness()
        advanceUntilIdle()
        h.vm.selectHazard(h.vm.hazards.value.first { it.eventId == 1L })
        val updateStarted = CompletableDeferred<Unit>().also { h.liveEventDao.updateStarted = it }
        h.liveEventDao.updateGate = CompletableDeferred()

        h.vm.updateReview(1L, "CONFIRMED")
        runCurrent()
        updateStarted.await()
        assertEquals("CONFIRMED", h.vm.selectedHazard.value?.reviewStatus)

        // Start enterDemoMode (waits on drain), then cancel ViewModel scope mid-mutation
        val enterJob = async { h.manager.enterDemoMode() }
        runCurrent()
        assertFalse(enterJob.isCompleted)

        val t0 = currentTime
        h.vm.viewModelScope.cancel()
        runCurrent()

        // Optimistic selection rolled back before root lease released and child + root leases released once (0ms drain)
        assertEquals("PENDING", h.vm.selectedHazard.value?.reviewStatus)
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        assertEquals(0L, currentTime - t0)
        assertEquals("PENDING", h.liveEventDao.getEventById(1L)?.reviewStatus)
    }

    @Test
    fun updateReview_shortDrainTimeout_staleSuccessfulMutationNeverUpdatesNewGenerationUiState() = runTest {
        // Part A: Short drain timeout on LIVE -> DEMO rolls back cleanly until LIVE finishes, then DEMO stays isolated
        val liveHooked = newHarness(drainTimeoutMs = 20L)
        advanceUntilIdle()
        liveHooked.vm.selectHazard(liveHooked.vm.hazards.value.first { it.eventId == 1L })
        val liveStarted = CompletableDeferred<Unit>().also { liveHooked.liveEventDao.updateStarted = it }
        val liveGate = CompletableDeferred<Unit>().also { liveHooked.liveEventDao.updateGate = it }

        liveHooked.vm.updateReview(1L, "DISMISSED")
        runCurrent()
        liveStarted.await()

        val timedOut = liveHooked.manager.enterDemoMode()
        assertTrue(timedOut is ModeTransitionResult.TransitionFailed)
        assertTrue((timedOut as ModeTransitionResult.TransitionFailed).rolledBackToLive)
        assertEquals(AppDataMode.LIVE, liveHooked.manager.currentContext.mode)

        liveGate.complete(Unit)
        advanceUntilIdle()
        assertEquals("DISMISSED", liveHooked.vm.selectedHazard.value?.reviewStatus)

        assertTrue(liveHooked.manager.enterDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertNull(liveHooked.vm.selectedHazard.value)
        assertTrue(liveHooked.vm.hazards.value.isEmpty())

        // Part B: Short drain timeout on DEMO -> LIVE where stale mutation returns normally (succeeds) AFTER LIVE publishes
        val demoUpdateStarted = CompletableDeferred<Unit>()
        val demoUpdateGate = CompletableDeferred<Unit>()
        val h = newHarness(
            drainTimeoutMs = 20L,
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override suspend fun updateReview(
                        eventId: Long, status: String, reviewerClass: String?, notes: String?,
                        finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long,
                        severity: String?, clearSeverity: Boolean
                    ) {
                        demoUpdateStarted.complete(Unit)
                        demoUpdateGate.await()
                        // Simulate a repository call returning successfully after transition drain timed out
                    }
                }
            }
        )
        advanceUntilIdle()
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoSid = h.modeRepo.startSession("DEMO-4", "Timeout Loop", "DEMO")
        h.modeRepo.recordDetections(
            demoSid,
            listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 20f, 20f)),
            2_000L, 13.0, 77.6, 5f, gpsTimestampMs = 2_000L
        )
        advanceUntilIdle()

        h.vm.selectHazard(h.vm.hazards.value.single())
        h.vm.updateReview(1L, "DISMISSED")
        runCurrent()
        demoUpdateStarted.await()

        // exitDemoMode times out on drain (20ms) and publishes LIVE while DEMO updateReview is suspended
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertNull(h.vm.selectedHazard.value)

        // Select LIVE eventId=1L and start an optimistic update in LIVE
        h.vm.selectHazard(h.vm.hazards.value.first { it.eventId == 1L })
        val liveUpdateGate = CompletableDeferred<Unit>().also { h.liveEventDao.updateGate = it }
        h.vm.updateReview(1L, "CONFIRMED")
        runCurrent()
        assertEquals("CONFIRMED", h.vm.selectedHazard.value?.reviewStatus)

        // Unblock stale DEMO update to complete successfully: must NOT overwrite LIVE selection or remove LIVE optimistic key
        demoUpdateGate.complete(Unit)
        runCurrent()
        assertEquals("CONFIRMED", h.vm.selectedHazard.value?.reviewStatus)

        // Verify LIVE optimistic key is still tracked by rolling back LIVE failure to PENDING
        h.liveEventDao.failOnUpdate = true
        liveUpdateGate.complete(Unit)
        advanceUntilIdle()
        assertEquals("PENDING", h.vm.selectedHazard.value?.reviewStatus)
    }

    @Test
    fun staleOldGenerationEventAndActionEmissions_areDiscardedWithoutCrossGenerationMixing() = runTest {
        val demoEventsFlow = MutableSharedFlow<List<DetectionEventEntity>>(replay = 1, extraBufferCapacity = 4)
        val demoActionsFlow = MutableSharedFlow<List<ReviewActionEntity>>(replay = 1, extraBufferCapacity = 4)
        val h = newHarness(
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = demoEventsFlow
                    override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = demoActionsFlow
                }
            }
        )
        advanceUntilIdle()

        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        runCurrent()

        val initialDemoEvent = DetectionEventEntity(
            eventId = 1L, sessionId = "demo-race-s1", capturedAt = 2_000L, classId = 3, className = "Pothole",
            confidence = 0.9f, left = 0f, top = 0f, right = 20f, bottom = 20f,
            latitude = 13.0, longitude = 77.6, locationSource = "GPS", reviewStatus = "PENDING"
        )
        val initialDemoAction = ReviewActionEntity(
            actionId = 10L, eventId = 1L, action = "CONFIRMED",
            reviewerLabel = "InitialDemoReviewer", actionAt = 2_100L
        )
        demoEventsFlow.tryEmit(listOf(initialDemoEvent))
        demoActionsFlow.tryEmit(listOf(initialDemoAction))
        runCurrent()
        assertEquals("demo-race-s1", h.vm.hazards.value.single().sessionId)

        // Gate LIVE review actions so LIVE events arrive first while LIVE actions are still loading
        h.liveActionDao.getAllActionsGate = CompletableDeferred()

        // Queue stale DEMO emissions onto testDispatcher BEFORE switching _modeContext on UnconfinedTestDispatcher
        val staleRaceEvent = initialDemoEvent.copy(sessionId = "stale-demo-should-be-discarded")
        val staleRaceAction = initialDemoAction.copy(actionId = 11L, reviewerLabel = "StaleRaceDemoReviewer")
        assertTrue(demoEventsFlow.tryEmit(listOf(staleRaceEvent)))
        assertTrue(demoActionsFlow.tryEmit(listOf(staleRaceAction)))

        val exitJob = async(UnconfinedTestDispatcher(testScheduler)) { h.manager.exitDemoMode() }
        assertTrue(exitJob.await() is ModeTransitionResult.Switched)

        // Process queued stale DEMO emissions (now superseded by LIVE generation) and LIVE getAllEvents()
        runCurrent()

        // Select LIVE eventId=1L while LIVE getAllActions is still gated:
        // stale DEMO event and stale DEMO action must BOTH have been discarded (no cross-gen mixing!)
        val liveHazard1 = h.vm.hazards.value.first { it.eventId == 1L }
        assertEquals("live-s1", liveHazard1.sessionId)
        h.vm.selectHazard(liveHazard1)
        assertEquals("live-s1", h.vm.selectedHazard.value?.sessionId)
        assertTrue(h.vm.selectedReviewActions.value.isEmpty())

        // Unblock LIVE actions -> only LIVE actions appear
        h.modeRepo.updateReview(1L, "CONFIRMED", reviewerLabel = "LiveReviewerAfterRace")
        h.liveActionDao.getAllActionsGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("LiveReviewerAfterRace"), h.vm.selectedReviewActions.value.map { it.reviewerLabel })
    }

    @Test
    fun modeAwareHazardFiltering_acceptsDemoFixtureOnlyInDemoModeAndValidatesCoordinates() = runTest {
        val liveMixedEvents = listOf(
            liveEvent(1L),
            liveEvent(2L).copy(locationSource = "DEMO_FIXTURE", latitude = 13.0827, longitude = 80.2707),
            liveEvent(3L).copy(locationSource = "UNLOCATED", latitude = 12.98, longitude = 77.60),
            liveEvent(4L).copy(locationSource = "GPS", latitude = Double.NaN, longitude = 77.60),
            liveEvent(5L).copy(locationSource = "GPS", latitude = 95.0, longitude = 77.60)
        )
        val demoEventsFlow = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
        val h = newHarness(
            initialLiveEvents = liveMixedEvents,
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = demoEventsFlow
                }
            }
        )
        advanceUntilIdle()

        // LIVE mode (and legacy MapViewModel without SessionManager) accepts only valid GPS
        assertEquals(listOf(1L), h.vm.hazards.value.map { it.eventId })
        val legacyVm = MapViewModel(
            RoadInspectionRepository(
                injectedSessionDao = GatedSessionDao(),
                injectedEventDao = GatedEventDao(liveMixedEvents),
                injectedReviewActionDao = MemoryActionDao(),
                evidenceStorage = NoOpStorage()
            )
        )
        advanceUntilIdle()
        assertEquals(listOf(1L), legacyVm.hazards.value.map { it.eventId })

        // Switch to DEMO mode -> accepts valid GPS and valid DEMO_FIXTURE, rejects UNLOCATED and invalid coordinates
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        demoEventsFlow.value = listOf(
            liveEvent(10L, sessionId = "demo-s").copy(locationSource = "DEMO_FIXTURE", latitude = 13.0827, longitude = 80.2707, classId = 3, reviewStatus = "PENDING"),
            liveEvent(11L, sessionId = "demo-s").copy(locationSource = " DEMO_FIXTURE ", latitude = 13.0900, longitude = 80.2800, classId = 0, className = "Longitudinal Crack", reviewStatus = "CONFIRMED"),
            liveEvent(12L, sessionId = "demo-s").copy(locationSource = "GPS", latitude = 12.9716, longitude = 77.5946, classId = 3, reviewStatus = "CONFIRMED"),
            liveEvent(13L, sessionId = "demo-s").copy(locationSource = "UNLOCATED", latitude = 13.0827, longitude = 80.2707),
            liveEvent(14L, sessionId = "demo-s").copy(locationSource = "MANUAL", latitude = 13.0827, longitude = 80.2707),
            liveEvent(15L, sessionId = "demo-s").copy(locationSource = "DEMO_FIXTURE", latitude = null, longitude = 80.2707),
            liveEvent(16L, sessionId = "demo-s").copy(locationSource = "DEMO_FIXTURE", latitude = Double.NaN, longitude = 80.2707),
            liveEvent(17L, sessionId = "demo-s").copy(locationSource = "DEMO_FIXTURE", latitude = 13.0827, longitude = Double.POSITIVE_INFINITY),
            liveEvent(18L, sessionId = "demo-s").copy(locationSource = "DEMO_FIXTURE", latitude = -91.0, longitude = 80.2707),
            liveEvent(19L, sessionId = "demo-s").copy(locationSource = "DEMO_FIXTURE", latitude = 13.0827, longitude = 181.0)
        )
        advanceUntilIdle()
        assertEquals(listOf(10L, 11L, 12L), h.vm.hazards.value.map { it.eventId })

        // Defect & status filters continue filtering valid DEMO_FIXTURE + GPS hazards
        h.vm.setDefectFilter(MapDefectFilter.POTHOLES)
        advanceUntilIdle()
        assertEquals(listOf(10L, 12L), h.vm.hazards.value.map { it.eventId })

        h.vm.setStatusFilter(MapStatusFilter.CONFIRMED)
        advanceUntilIdle()
        assertEquals(listOf(12L), h.vm.hazards.value.map { it.eventId })
    }

    @Test
    fun modeAwareHazardFiltering_staleDemoFixtureEmissionAfterSwitchToLive_neverLeaksIntoLive() = runTest {
        val demoEventsFlow = MutableSharedFlow<List<DetectionEventEntity>>(replay = 1, extraBufferCapacity = 4)
        val h = newHarness(
            initialLiveEvents = listOf(
                liveEvent(1L),
                liveEvent(2L).copy(locationSource = "DEMO_FIXTURE", latitude = 13.08, longitude = 80.27)
            ),
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = demoEventsFlow
                }
            }
        )
        advanceUntilIdle()
        assertEquals(listOf(1L), h.vm.hazards.value.map { it.eventId })

        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        runCurrent()
        val demoFixture = liveEvent(99L, sessionId = "demo-s").copy(locationSource = "DEMO_FIXTURE", latitude = 13.08, longitude = 80.27)
        assertTrue(demoEventsFlow.tryEmit(listOf(demoFixture)))
        runCurrent()
        assertEquals(listOf(99L), h.vm.hazards.value.map { it.eventId })

        // Emit another DEMO_FIXTURE list before exitDemoMode switches modeContext on UnconfinedTestDispatcher
        assertTrue(demoEventsFlow.tryEmit(listOf(demoFixture.copy(eventId = 100L))))
        val exitJob = async(UnconfinedTestDispatcher(testScheduler)) { h.manager.exitDemoMode() }
        assertTrue(exitJob.await() is ModeTransitionResult.Switched)
        runCurrent()

        // LIVE generation captures isDemo=false and discards stale DEMO emission + filters LIVE DEMO_FIXTURE out
        assertEquals(listOf(1L), h.vm.hazards.value.map { it.eventId })
    }
}
