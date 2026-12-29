package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import androidx.lifecycle.viewModelScope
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
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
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
class ReviewViewModelGenerationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private class GatedSessionDao(initial: List<ScanSessionEntity>) : ScanSessionDao {
        private val sessions = MutableStateFlow(initial)
        var lookupStarted: CompletableDeferred<Unit>? = null
        var lookupGate: CompletableDeferred<Unit>? = null
        var lookupCalls: Int = 0
        override suspend fun insertSession(session: ScanSessionEntity) { sessions.value += session }
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = sessions
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? {
            lookupCalls += 1
            lookupStarted?.complete(Unit)
            lookupGate?.await()
            return sessions.value.firstOrNull { it.sessionId == sessionId }
        }
        override fun getTotalSessionsCount(): Flow<Int> = sessions.map { it.size }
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
        var severityStarted: CompletableDeferred<Unit>? = null
        var severityGate: CompletableDeferred<Unit>? = null
        var getAllGate: CompletableDeferred<Unit>? = null
        var getByStatusGate: CompletableDeferred<Unit>? = null
        var getByIdGate: CompletableDeferred<Unit>? = null
        var failOnUpdate: Boolean = false
        var updateCalls: Int = 0

        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = emptyList()
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flow {
            getAllGate?.await()
            eventsFlow.collect { emit(it) }
        }
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = flow {
            getByStatusGate?.await()
            eventsFlow.map { l -> l.filter { it.reviewStatus == status } }.collect { emit(it) }
        }
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flow {
            getByIdGate?.await()
            eventsFlow.map { l -> l.firstOrNull { it.eventId == eventId } }.collect { emit(it) }
        }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            eventsFlow.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = eventsFlow.map { it.size }
        override fun getPotholesCount(): Flow<Int> = eventsFlow.map { l -> l.count { it.effectiveClassId == 3 } }
        override fun getPendingReviewCount(): Flow<Int> = eventsFlow.map { l -> l.count { it.reviewStatus == "PENDING" } }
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
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) {
            updateCalls += 1
            severityStarted?.complete(Unit)
            severityGate?.await()
            if (failOnUpdate) throw IllegalStateException("Simulated severity failure")
            eventsFlow.value = eventsFlow.value.map {
                if (it.eventId == eventId) it.copy(severity = severity, reviewedAt = reviewedAt) else it
            }
        }
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = eventsFlow.value
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class GatedActionDao : ReviewActionDao {
        private val actions = MutableStateFlow<List<ReviewActionEntity>>(emptyList())
        private var nextId = 1L
        var getActionsForEventGate: CompletableDeferred<Unit>? = null
        val allActionsSnapshot: List<ReviewActionEntity> get() = actions.value
        override suspend fun insertAction(action: ReviewActionEntity): Long {
            val id = nextId++
            actions.value = listOf(action.copy(actionId = id)) + actions.value
            return id
        }
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = flow {
            getActionsForEventGate?.await()
            actions.map { l -> l.filter { it.eventId == eventId } }.collect { emit(it) }
        }
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> = emptyList()
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = actions
    }

    private class NoOpStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private fun liveEvent(
        id: Long,
        sessionId: String = "s1",
        status: String = "PENDING",
        classId: Int = 3,
        severity: String? = null,
        orig: String? = "/live/orig.jpg",
        ann: String? = "/live/ann.jpg"
    ) = DetectionEventEntity(
        eventId = id, sessionId = sessionId, capturedAt = 1_000L + id,
        classId = classId, className = if (classId == 3) "Pothole (D40)" else "Longitudinal Crack (D00)",
        confidence = 0.90f, left = 10f, top = 10f, right = 80f, bottom = 80f,
        evidencePath = ann, originalEvidencePath = orig, reviewStatus = status, severity = severity
    )

    private data class Harness(
        val liveSessionDao: GatedSessionDao,
        val liveEventDao: GatedEventDao,
        val liveActionDao: GatedActionDao,
        val manager: DemoSessionManager,
        val modeRepo: ModeAwareRoadInspectionRepository,
        val vm: ReviewViewModel,
        val demoRepos: MutableList<DemoInMemoryRepository>
    )

    private fun TestScope.newHarness(
        initialSessions: List<ScanSessionEntity> = listOf(ScanSessionEntity("s1", "LIVE-VAN", "Live Route", 1_000L)),
        initialLiveEvents: List<DetectionEventEntity> = listOf(
            liveEvent(1L),
            liveEvent(2L, classId = 0)
        ),
        drainTimeoutMs: Long = 5_000L,
        demoRepoWrapper: ((DemoInMemoryRepository) -> RoadInspectionDataSource)? = null
    ): Harness {
        val filesDir = tempFolder.newFolder("review_gen_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val sDao = GatedSessionDao(initialSessions)
        val eDao = GatedEventDao(initialLiveEvents)
        val aDao = GatedActionDao()
        val liveRepo = RoadInspectionRepository(
            injectedSessionDao = sDao,
            injectedEventDao = eDao,
            injectedReviewActionDao = aDao,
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
            }
        )
        val modeRepo = ModeAwareRoadInspectionRepository(manager)
        val vm = ReviewViewModel(modeRepo, manager)
        return Harness(sDao, eDao, aDao, manager, modeRepo, vm, createdDemos)
    }

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun identicalNumericIds_andUserFilters_areIsolatedAndPreservedAcrossTransitions() = runTest {
        val h = newHarness(initialLiveEvents = listOf(liveEvent(1L, severity = "HIGH"), liveEvent(2L, classId = 0)))
        advanceUntilIdle()

        h.vm.setStatusFilter(ReviewFilter.ALL)
        h.vm.setClassFilter(RoadDefectClass.POTHOLE)
        h.vm.setSeverityFilter(DefectSeverity.HIGH)
        advanceUntilIdle()
        h.vm.selectEvent(1L)
        advanceUntilIdle()

        assertEquals(1L, h.vm.uiState.value.selectedEvent?.eventId)
        assertEquals("LIVE-VAN", h.vm.uiState.value.selectedSession?.vehicleLabel)
        assertEquals(listOf(1L, 2L), h.vm.uiState.value.sameFrameDetections.map { it.eventId })
        assertEquals(listOf(1L), h.vm.uiState.value.queue.map { it.eventId })
        assertEquals(2, h.vm.uiState.value.pendingCount)

        // Enter DEMO and insert events whose auto-generated IDs also start at 1L
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        runCurrent()

        // Immediately reset on transition while preserving all user filters (including non-null severityFilter)
        val resetState = h.vm.uiState.value
        assertNull(resetState.selectedEvent)
        assertNull(resetState.selectedSession)
        assertTrue(resetState.sameFrameDetections.isEmpty())
        assertTrue(resetState.auditHistory.isEmpty())
        assertTrue(resetState.queue.isEmpty())
        assertEquals(0, resetState.pendingCount)
        assertEquals(ReviewFilter.ALL, resetState.statusFilter)
        assertEquals(RoadDefectClass.POTHOLE, resetState.classFilter)
        assertEquals(DefectSeverity.HIGH, resetState.severityFilter)

        val demoSid = h.modeRepo.startSession("DEMO-TRUCK", "Demo Loop", "DEMO")
        h.modeRepo.recordDetections(
            demoSid,
            listOf(RoadDetection(3, "Pothole (D40)", 0.94f, 0f, 0f, 40f, 40f)),
            2_000L, 13.0, 77.6, 5f, "/demo/ann.jpg", "/demo/orig.jpg", gpsTimestampMs = 2_000L
        )
        h.modeRepo.updateSeverity(1L, DefectSeverity.HIGH.name)
        advanceUntilIdle()

        // DEMO has eventId=1L matching non-null severityFilter=HIGH, yet LIVE's selection did NOT transfer!
        assertNull(h.vm.uiState.value.selectedEvent)
        assertEquals(DefectSeverity.HIGH, h.vm.uiState.value.severityFilter)
        assertEquals(listOf(1L), h.vm.uiState.value.queue.map { it.eventId })
        assertEquals(demoSid, h.vm.uiState.value.queue.single().sessionId)

        // Select DEMO 1L, add review action, then exit back to LIVE (which also has 1L)
        h.vm.selectEvent(1L)
        advanceUntilIdle()
        h.vm.confirmDetection(reviewerLabel = "DemoReviewer")
        advanceUntilIdle()
        assertEquals(demoSid, h.vm.uiState.value.selectedSession?.sessionId)
        assertEquals(2, h.vm.uiState.value.auditHistory.size)

        h.liveEventDao.getAllGate = CompletableDeferred()
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
        runCurrent()
        assertNull(h.vm.uiState.value.selectedEvent)
        assertNull(h.vm.uiState.value.selectedSession)
        assertNull(h.vm.uiState.value.feedbackMessage)
        assertTrue(h.vm.uiState.value.auditHistory.isEmpty())
        assertTrue(h.vm.uiState.value.queue.isEmpty())
        assertEquals(ReviewFilter.ALL, h.vm.uiState.value.statusFilter)
        assertEquals(RoadDefectClass.POTHOLE, h.vm.uiState.value.classFilter)
        assertEquals(DefectSeverity.HIGH, h.vm.uiState.value.severityFilter)

        h.liveEventDao.getAllGate!!.complete(Unit)
        advanceUntilIdle()
        assertNull(h.vm.uiState.value.selectedEvent)
        assertEquals(DefectSeverity.HIGH, h.vm.uiState.value.severityFilter)
        assertEquals(listOf(1L), h.vm.uiState.value.queue.map { it.eventId })
        assertEquals("s1", h.vm.uiState.value.queue.single().sessionId)
    }

    @Test
    fun pendingReviewNavigation_doesNotLeakIntoNewGenerationWithSameNumericId() = runTest {
        // Part A: In-flight openDefectForReview(1L) in G1 (DEMO, CONFIRMED) blocked past drain timeout;
        // G2 (LIVE, PENDING) publishes with same numeric ID before G1 lookup completes.
        val g1LookupStarted = CompletableDeferred<Unit>()
        val g1LookupGate = CompletableDeferred<Unit>()
        val h = newHarness(
            initialLiveEvents = listOf(liveEvent(1L, status = "PENDING")),
            drainTimeoutMs = 20L,
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? {
                        g1LookupStarted.complete(Unit)
                        g1LookupGate.await()
                        return ScanSessionEntity(sessionId, "DEMO-NAV", "Demo Nav Route", 2_000L)
                    }
                }
            }
        )
        advanceUntilIdle()

        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoSid = h.modeRepo.startSession("DEMO-NAV", "Route", "DEMO")
        h.modeRepo.recordDetections(demoSid, listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 30f, 30f)), 2_000L, null, null, null)
        h.modeRepo.updateReview(1L, "CONFIRMED")
        advanceUntilIdle()

        // Start openDefectForReview(1L) in G1 while unselected, suspending at g1LookupGate
        h.vm.openDefectForReview(1L)
        runCurrent()
        g1LookupStarted.await()
        assertTrue(h.vm.uiState.value.isDetailLoading)

        // Exit DEMO using configured 20ms drain timeout -> retires G1 and publishes G2 (LIVE, 1L = PENDING)
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertNull(h.vm.uiState.value.selectedEvent)
        assertEquals(0, h.liveSessionDao.lookupCalls)

        // Release stale G1 lookup -> must NOT select G2's event, emit stale "already Confirmed" notice, or modify UI/repo
        g1LookupGate.complete(Unit)
        advanceUntilIdle()

        assertNull(h.vm.uiState.value.selectedEvent)
        assertNull(h.vm.uiState.value.selectedSession)
        assertNull(h.vm.uiState.value.feedbackMessage)
        assertNull(h.vm.uiState.value.errorMessage)
        assertFalse(h.vm.uiState.value.isDetailLoading)
        assertFalse(h.vm.uiState.value.isAuditLoading)
        assertEquals(listOf(1L), h.vm.uiState.value.queue.map { it.eventId })
        assertEquals("PENDING", h.vm.uiState.value.queue.single().reviewStatus)
        assertEquals("PENDING", h.liveEventDao.getEventById(1L)?.reviewStatus)
        assertEquals(0, h.liveSessionDao.lookupCalls)
        assertEquals("CONFIRMED", h.demoRepos.single().getFleetExportSnapshot().events.single().reviewStatus)

        // G2 remains healthy for its own navigation afterward
        h.vm.openDefectForReview(1L)
        advanceUntilIdle()
        assertEquals(1L, h.vm.uiState.value.selectedEvent?.eventId)
        assertEquals("s1", h.vm.uiState.value.selectedSession?.sessionId)
        assertNull(h.vm.uiState.value.feedbackMessage)

        // Part B: Reverse statuses (G1 = PENDING, G2 = CONFIRMED) with in-flight openDefectForReview(1L)
        val g1LookupStartedB = CompletableDeferred<Unit>()
        val g1LookupGateB = CompletableDeferred<Unit>()
        val h2 = newHarness(
            initialLiveEvents = listOf(liveEvent(1L, status = "CONFIRMED")),
            drainTimeoutMs = 20L,
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? {
                        g1LookupStartedB.complete(Unit)
                        g1LookupGateB.await()
                        return inner.getSessionById(sessionId)
                    }
                }
            }
        )
        advanceUntilIdle()
        assertTrue(h2.manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoSidB = h2.modeRepo.startSession("DEMO-NAV-B", "Route", "DEMO")
        h2.modeRepo.recordDetections(demoSidB, listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 30f, 30f)), 2_000L, null, null, null)
        advanceUntilIdle()

        h2.vm.openDefectForReview(1L)
        runCurrent()
        g1LookupStartedB.await()

        assertTrue(h2.manager.exitDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        g1LookupGateB.complete(Unit)
        advanceUntilIdle()

        assertNull(h2.vm.uiState.value.selectedEvent)
        assertNull(h2.vm.uiState.value.selectedSession)
        assertNull(h2.vm.uiState.value.feedbackMessage)
        assertNull(h2.vm.uiState.value.errorMessage)
        assertEquals("CONFIRMED", h2.liveEventDao.getEventById(1L)?.reviewStatus)
        assertEquals(0, h2.liveSessionDao.lookupCalls)
    }

    @Test
    fun delayedOldGenerationEmissionsAndErrors_andCrossGenerationCombine_areDiscarded() = runTest {
        val demoAllEvents = MutableSharedFlow<List<DetectionEventEntity>>(replay = 1, extraBufferCapacity = 4)
        val demoStatusEvents = MutableSharedFlow<List<DetectionEventEntity>>(replay = 1, extraBufferCapacity = 4)
        val demoActions = MutableSharedFlow<List<ReviewActionEntity>>(replay = 1, extraBufferCapacity = 4)
        val demoEventById = MutableSharedFlow<DetectionEventEntity?>(replay = 1, extraBufferCapacity = 4)

        val h = newHarness(
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = demoAllEvents
                    override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = demoStatusEvents
                    override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = demoActions
                    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = demoEventById
                    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
                        ScanSessionEntity(sessionId, "DEMO-CAR", "Demo", 2_000L)
                }
            }
        )
        advanceUntilIdle()

        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        runCurrent()

        val demoEv1 = liveEvent(1L, sessionId = "demo-s1", orig = "/demo/orig.jpg", ann = "/demo/ann.jpg")
        val demoEv2 = liveEvent(2L, sessionId = "demo-s1", orig = "/demo/orig.jpg", ann = "/demo/ann.jpg")
        demoAllEvents.tryEmit(listOf(demoEv1, demoEv2))
        demoStatusEvents.tryEmit(listOf(demoEv1, demoEv2))
        demoEventById.tryEmit(demoEv1)
        demoActions.tryEmit(listOf(ReviewActionEntity(10L, 1L, "CONFIRMED", reviewerLabel = "Demo", actionAt = 2_100L)))
        advanceUntilIdle()

        h.vm.selectEvent(1L)
        advanceUntilIdle()
        assertEquals("DEMO-CAR", h.vm.uiState.value.selectedSession?.vehicleLabel)

        // Gate LIVE getAllEvents and getEventsByReviewStatus so LIVE's _allEvents & queue haven't emitted yet!
        h.liveEventDao.getAllGate = CompletableDeferred()
        h.liveEventDao.getByStatusGate = CompletableDeferred()

        // Enqueue stale DEMO emissions onto testDispatcher right before Unconfined exitDemoMode
        assertTrue(demoAllEvents.tryEmit(listOf(demoEv1.copy(sessionId = "stale-demo-all"))))
        assertTrue(demoStatusEvents.tryEmit(listOf(demoEv1.copy(sessionId = "stale-demo-queue"))))
        assertTrue(demoActions.tryEmit(listOf(ReviewActionEntity(99L, 1L, "DISMISSED", reviewerLabel = "StaleDemo", actionAt = 9_999L))))

        val exitJob = async(UnconfinedTestDispatcher(testScheduler)) { h.manager.exitDemoMode() }
        assertTrue(exitJob.await() is ModeTransitionResult.Switched)
        runCurrent()

        // Stale DEMO emissions must have been discarded while LIVE queue & allEvents are still gated
        assertTrue(h.vm.uiState.value.queue.isEmpty())
        assertTrue(h.vm.uiState.value.auditHistory.isEmpty())
        assertNull(h.vm.uiState.value.errorMessage)

        // Select LIVE 1L while LIVE getAllEvents is STILL gated -> combine must NOT include stale DEMO sibling event 2L!
        h.vm.selectEvent(1L)
        runCurrent()
        assertEquals("s1", h.vm.uiState.value.selectedEvent?.sessionId)
        assertEquals(listOf(1L), h.vm.uiState.value.sameFrameDetections.map { it.eventId })
        assertTrue(h.vm.uiState.value.sameFrameDetections.none { it.sessionId == "demo-s1" })

        // Unblock LIVE getAllEvents and getByStatusGate -> now LIVE sibling 2L & queue join cleanly
        h.liveEventDao.getAllGate!!.complete(Unit)
        h.liveEventDao.getByStatusGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L), h.vm.uiState.value.sameFrameDetections.map { it.eventId })
        assertTrue(h.vm.uiState.value.sameFrameDetections.all { it.sessionId == "s1" })
        assertTrue(h.vm.uiState.value.queue.all { it.sessionId == "s1" })

        // Part 2: Verify delayed old-gen errors genuinely hit upstream error + .catch Result.failure
        // on all 4 flows (getAllEvents, getEventsByReviewStatus, getEventByIdFlow, getReviewActionsForEvent),
        // are queued before G2 publishes, and are discarded after G2 publishes without affecting G2 state.
        val allEventsErrGate = CompletableDeferred<Unit>()
        val statusEventsErrGate = CompletableDeferred<Unit>()
        val actionsErrGate = CompletableDeferred<Unit>()
        var allEventsErrThrown = 0
        var statusEventsErrThrown = 0
        var actionsErrThrown = 0

        val hErr = newHarness(
            initialLiveEvents = listOf(
                liveEvent(1L, status = "PENDING"),
                liveEvent(2L, status = "CONFIRMED", classId = 0),
                liveEvent(3L, status = "DISMISSED")
            ),
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flow {
                        emit(listOf(demoEv1))
                        allEventsErrGate.await()
                        allEventsErrThrown += 1
                        throw IllegalStateException("Delayed G1 getAllEvents error")
                    }
                    override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = flow {
                        emit(listOf(demoEv1))
                        statusEventsErrGate.await()
                        statusEventsErrThrown += 1
                        throw IllegalStateException("Delayed G1 getEventsByReviewStatus error")
                    }
                    override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = flow {
                        emit(listOf(ReviewActionEntity(10L, eventId, "CONFIRMED", reviewerLabel = "Demo", actionAt = 2_100L)))
                        actionsErrGate.await()
                        actionsErrThrown += 1
                        throw IllegalStateException("Delayed G1 getReviewActionsForEvent error")
                    }
                    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flowOf(demoEv1)
                    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
                        ScanSessionEntity(sessionId, "DEMO-CAR", "Demo", 2_000L)
                }
            }
        )
        hErr.liveActionDao.insertAction(ReviewActionEntity(eventId = 1L, action = "NOTE_UPDATED", note = "Live audit", actionAt = 1_500L))
        advanceUntilIdle()

        assertTrue(hErr.manager.enterDemoMode() is ModeTransitionResult.Switched)
        runCurrent()
        hErr.vm.selectEvent(1L)
        advanceUntilIdle()
        assertEquals("DEMO-CAR", hErr.vm.uiState.value.selectedSession?.vehicleLabel)

        // Gate LIVE DAOs so G2 stays in loading state while queued G1 failures run
        hErr.liveEventDao.getAllGate = CompletableDeferred()
        hErr.liveEventDao.getByStatusGate = CompletableDeferred()
        hErr.liveEventDao.getByIdGate = CompletableDeferred()
        hErr.liveActionDao.getActionsForEventGate = CompletableDeferred()

        // Complete the 3 single-hop error gates BEFORE Unconfined exitDemoMode so their error tasks are queued first
        allEventsErrGate.complete(Unit)
        statusEventsErrGate.complete(Unit)
        actionsErrGate.complete(Unit)

        val exitErrJob = async(UnconfinedTestDispatcher(testScheduler)) { hErr.manager.exitDemoMode() }
        assertTrue(exitErrJob.await() is ModeTransitionResult.Switched)
        hErr.vm.selectEvent(1L)
        runCurrent()

        assertEquals(1, allEventsErrThrown)
        assertEquals(1, statusEventsErrThrown)
        assertEquals(1, actionsErrThrown)
        assertNull(hErr.vm.uiState.value.errorMessage)
        assertNull(hErr.vm.uiState.value.feedbackMessage)
        assertTrue(hErr.vm.uiState.value.isQueueLoading)
        assertTrue(hErr.vm.uiState.value.isDetailLoading)
        assertTrue(hErr.vm.uiState.value.isAuditLoading)

        hErr.liveEventDao.getAllGate!!.complete(Unit)
        hErr.liveEventDao.getByStatusGate!!.complete(Unit)
        hErr.liveEventDao.getByIdGate!!.complete(Unit)
        hErr.liveActionDao.getActionsForEventGate!!.complete(Unit)
        advanceUntilIdle()

        assertNull(hErr.vm.uiState.value.errorMessage)
        assertNull(hErr.vm.uiState.value.feedbackMessage)
        assertFalse(hErr.vm.uiState.value.isQueueLoading)
        assertFalse(hErr.vm.uiState.value.isDetailLoading)
        assertFalse(hErr.vm.uiState.value.isAuditLoading)
        assertEquals(listOf(1L), hErr.vm.uiState.value.queue.map { it.eventId })
        assertEquals(1, hErr.vm.uiState.value.pendingCount)
        assertEquals(1, hErr.vm.uiState.value.confirmedCount)
        assertEquals(1, hErr.vm.uiState.value.dismissedCount)
        assertEquals(1L, hErr.vm.uiState.value.selectedEvent?.eventId)
        assertEquals("s1", hErr.vm.uiState.value.selectedEvent?.sessionId)
        assertEquals(listOf("Live audit"), hErr.vm.uiState.value.auditHistory.map { it.note })

        // Part 3: Verify getEventByIdFlow inside combine() genuinely throws, runs .catch -> Result.failure,
        // and is discarded after G2 publishes (Standard async exitDemoMode schedules G2 publish before combine's sibling cancellation finishes).
        val eventByIdErrGate = CompletableDeferred<Unit>()
        var eventByIdErrThrown = 0
        val hById = newHarness(
            initialLiveEvents = listOf(liveEvent(1L, status = "PENDING")),
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flowOf(listOf(demoEv1))
                    override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = flowOf(listOf(demoEv1))
                    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flow {
                        emit(demoEv1)
                        eventByIdErrGate.await()
                        eventByIdErrThrown += 1
                        throw IllegalStateException("Delayed G1 getEventByIdFlow error")
                    }
                    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
                        ScanSessionEntity(sessionId, "DEMO-BYID", "Demo", 2_000L)
                }
            }
        )
        hById.liveActionDao.insertAction(ReviewActionEntity(eventId = 1L, action = "CONFIRMED", reviewerLabel = "Live", actionAt = 1_600L))
        advanceUntilIdle()
        assertTrue(hById.manager.enterDemoMode() is ModeTransitionResult.Switched)
        runCurrent()
        hById.vm.selectEvent(1L)
        advanceUntilIdle()
        assertEquals("DEMO-BYID", hById.vm.uiState.value.selectedSession?.vehicleLabel)

        hById.liveEventDao.getAllGate = CompletableDeferred()
        hById.liveEventDao.getByStatusGate = CompletableDeferred()
        hById.liveEventDao.getByIdGate = CompletableDeferred()
        hById.liveActionDao.getActionsForEventGate = CompletableDeferred()

        // Task 0: getEventByIdFlow resumes & throws (schedules combine child-2 cancellation as Task 2)
        // Task 1: Standard async exitDemoMode publishes G2 & schedules modeContext.flatMapLatest as Task 3
        // Task 2: combine finishes with IllegalStateException -> .catch emits Result.failure -> discarded by G2!
        eventByIdErrGate.complete(Unit)
        val exitByIdJob = async { hById.manager.exitDemoMode() }
        runCurrent()

        assertEquals(1, eventByIdErrThrown)
        assertTrue(exitByIdJob.await() is ModeTransitionResult.Switched)
        assertNull(hById.vm.uiState.value.errorMessage)
        assertNull(hById.vm.uiState.value.feedbackMessage)
        assertTrue(hById.vm.uiState.value.isQueueLoading)
        assertFalse(hById.vm.uiState.value.isDetailLoading)
        assertNull(hById.vm.uiState.value.selectedEvent)

        hById.liveEventDao.getAllGate!!.complete(Unit)
        hById.liveEventDao.getByStatusGate!!.complete(Unit)
        hById.liveEventDao.getByIdGate!!.complete(Unit)
        hById.liveActionDao.getActionsForEventGate!!.complete(Unit)
        hById.vm.selectEvent(1L)
        advanceUntilIdle()

        assertNull(hById.vm.uiState.value.errorMessage)
        assertNull(hById.vm.uiState.value.feedbackMessage)
        assertEquals(listOf(1L), hById.vm.uiState.value.queue.map { it.eventId })
        assertEquals(1L, hById.vm.uiState.value.selectedEvent?.eventId)
        assertEquals("s1", hById.vm.uiState.value.selectedEvent?.sessionId)
        assertEquals(listOf("Live"), hById.vm.uiState.value.auditHistory.map { it.reviewerLabel })
    }

    @Test
    fun safeGetSession_isPinnedToRequestingGeneration_andNeverQueriesNewGenerationRepository() = runTest {
        var demoSessionLookups = 0
        val h = newHarness(
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? {
                        demoSessionLookups += 1
                        return inner.getSessionById(sessionId)
                    }
                }
            }
        )
        advanceUntilIdle()

        val lookupStarted = CompletableDeferred<Unit>().also { h.liveSessionDao.lookupStarted = it }
        val lookupGate = CompletableDeferred<Unit>().also { h.liveSessionDao.lookupGate = it }
        h.vm.selectEvent(1L)
        runCurrent()
        lookupStarted.await()

        // Transition must wait for pinned LIVE safeGetSession lease to release
        val enterJob = async { h.manager.enterDemoMode() }
        runCurrent()
        assertFalse(enterJob.isCompleted)
        assertEquals(1, h.liveSessionDao.lookupCalls)

        lookupGate.complete(Unit)
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        advanceUntilIdle()

        assertEquals(0, demoSessionLookups)
        assertNull(h.vm.uiState.value.selectedSession)
    }

    private suspend fun TestScope.verifyPinnedLiveMutation(
        h: Harness,
        eventId: Long = 1L,
        useSeverityGate: Boolean = false,
        expectedActionCountAfter: Int,
        invoke: (ReviewViewModel) -> Unit,
        verifyLiveEvent: (DetectionEventEntity) -> Unit
    ) {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        if (useSeverityGate) {
            h.liveEventDao.severityStarted = started
            h.liveEventDao.severityGate = gate
        } else {
            h.liveEventDao.updateStarted = started
            h.liveEventDao.updateGate = gate
        }

        val callsBefore = h.liveEventDao.updateCalls
        invoke(h.vm)
        assertTrue(h.vm.uiState.value.isSaving)
        runCurrent()
        started.await()
        assertEquals(callsBefore + 1, h.liveEventDao.updateCalls)

        val enterJob = async { h.manager.enterDemoMode() }
        runCurrent()
        assertFalse(enterJob.isCompleted)
        assertEquals(AppDataMode.LIVE, h.manager.currentContext.mode)

        gate.complete(Unit)
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        advanceUntilIdle()

        verifyLiveEvent(h.liveEventDao.getEventById(eventId)!!)
        assertEquals(expectedActionCountAfter, h.liveActionDao.allActionsSnapshot.size)
        val demoSnap = h.demoRepos.last().getFleetExportSnapshot()
        assertTrue(demoSnap.sessions.isEmpty())
        assertTrue(demoSnap.events.isEmpty())
        assertTrue(demoSnap.reviewActions.isEmpty())
        assertFalse(h.vm.uiState.value.isSaving)

        val t0 = currentTime
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
        assertEquals(0L, currentTime - t0)
        advanceUntilIdle()
        h.liveEventDao.updateStarted = null
        h.liveEventDao.updateGate = null
        h.liveEventDao.severityStarted = null
        h.liveEventDao.severityGate = null
    }

    @Test
    fun allEightMutations_areGenerationPinned_andCaptureTargetStatusSynchronously() = runTest {
        val h = newHarness(
            initialLiveEvents = listOf(
                liveEvent(1L, status = "PENDING"),
                liveEvent(2L, status = "CONFIRMED", classId = 0)
            )
        )
        advanceUntilIdle()

        // Pin every one of all 8 mutations under active drain against DEMO transition
        h.vm.selectEvent(1L); advanceUntilIdle()
        verifyPinnedLiveMutation(h, expectedActionCountAfter = 1, invoke = { it.confirmDetection() }) {
            assertEquals("CONFIRMED", it.reviewStatus)
        }

        h.vm.selectEvent(1L); advanceUntilIdle()
        verifyPinnedLiveMutation(h, useSeverityGate = true, expectedActionCountAfter = 2, invoke = { it.assignSeverity(DefectSeverity.HIGH) }) {
            assertEquals("HIGH", it.severity)
            assertEquals("CONFIRMED", it.reviewStatus)
        }

        h.vm.selectEvent(1L); advanceUntilIdle()
        verifyPinnedLiveMutation(h, expectedActionCountAfter = 3, invoke = { it.updateNotes("Check joint") }) {
            assertEquals("Check joint", it.notes)
            assertEquals("CONFIRMED", it.reviewStatus)
        }

        h.vm.selectEvent(1L); advanceUntilIdle()
        verifyPinnedLiveMutation(h, expectedActionCountAfter = 4, invoke = { it.clearSeverity() }) {
            assertNull(it.severity)
            assertEquals("CONFIRMED", it.reviewStatus)
        }

        h.vm.selectEvent(1L); advanceUntilIdle()
        verifyPinnedLiveMutation(h, expectedActionCountAfter = 5, invoke = { it.clearNotes() }) {
            assertNull(it.notes)
            assertEquals("CONFIRMED", it.reviewStatus)
        }

        h.vm.selectEvent(1L); advanceUntilIdle()
        verifyPinnedLiveMutation(h, expectedActionCountAfter = 6, invoke = { it.relabelDetection(RoadDefectClass.ALLIGATOR_CRACK) }) {
            assertEquals(2, it.finalClassId)
            assertEquals("CONFIRMED", it.reviewStatus)
        }

        h.vm.selectEvent(1L); advanceUntilIdle()
        verifyPinnedLiveMutation(h, expectedActionCountAfter = 7, invoke = { it.dismissDetection() }) {
            assertEquals("DISMISSED", it.reviewStatus)
        }

        h.vm.selectEvent(1L); advanceUntilIdle()
        verifyPinnedLiveMutation(h, expectedActionCountAfter = 8, invoke = { it.reopenDetection() }) {
            assertEquals("PENDING", it.reviewStatus)
        }

        // Synchronous target-status capture on UNSELECTED event 2L via _allEvents fallback:
        // 1L ("PENDING") is selected; call updateNotes on unselected 2L ("CONFIRMED"), then immediately
        // reset selection, mutate backing flow to "DISMISSED", and start enterDemoMode BEFORE coroutine dispatch!
        h.vm.selectEvent(1L)
        advanceUntilIdle()
        val fallbackGate = CompletableDeferred<Unit>().also { h.liveEventDao.updateGate = it }
        h.vm.updateNotes("Unselected fallback note", eventId = 2L)
        assertTrue(h.vm.uiState.value.isSaving)

        h.vm.clearSelection()
        h.liveEventDao.eventsFlow.value = h.liveEventDao.eventsFlow.value.map {
            if (it.eventId == 2L) it.copy(reviewStatus = "DISMISSED") else it
        }
        val immediateEnter = async(UnconfinedTestDispatcher(testScheduler)) { h.manager.enterDemoMode() }
        assertFalse(immediateEnter.isCompleted)

        runCurrent()
        fallbackGate.complete(Unit)
        assertTrue(immediateEnter.await() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertEquals("CONFIRMED", h.liveEventDao.getEventById(2L)?.reviewStatus)
        assertEquals("Unselected fallback note", h.liveEventDao.getEventById(2L)?.notes)
        assertTrue(h.demoRepos.last().getFleetExportSnapshot().events.isEmpty())

        // Also verify synchronous fallback status capture when G2 publishes after drain timeout
        val capturedStatuses = mutableListOf<String>()
        var gateTimeoutUpdate = false
        val fallbackTimeoutStarted = CompletableDeferred<Unit>()
        val fallbackTimeoutGate = CompletableDeferred<Unit>()
        val hTimeout = newHarness(
            initialLiveEvents = listOf(liveEvent(1L, status = "PENDING"), liveEvent(2L, status = "PENDING", classId = 0)),
            drainTimeoutMs = 20L,
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override suspend fun updateReview(
                        eventId: Long, status: String, reviewerClass: String?, notes: String?,
                        finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long,
                        severity: String?, clearSeverity: Boolean
                    ) {
                        if (gateTimeoutUpdate && eventId == 2L) {
                            capturedStatuses += status
                            fallbackTimeoutStarted.complete(Unit)
                            fallbackTimeoutGate.await()
                        }
                        inner.updateReview(eventId, status, reviewerClass, notes, finalClassId, reviewerLabel, reviewedAt, severity, clearSeverity)
                    }
                }
            }
        )
        advanceUntilIdle()
        assertTrue(hTimeout.manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoSid = hTimeout.modeRepo.startSession("DEMO-FALLBACK", "Loop", "DEMO")
        hTimeout.modeRepo.recordDetections(
            demoSid,
            listOf(
                RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 20f, 20f),
                RoadDetection(0, "Crack", 0.8f, 30f, 30f, 60f, 60f)
            ),
            2_000L, null, null, null
        )
        hTimeout.modeRepo.updateReview(2L, "CONFIRMED")
        advanceUntilIdle()
        hTimeout.vm.selectEvent(1L)
        advanceUntilIdle()

        // Trigger relabelDetection on unselected event 2L, reset selection before dispatch, then exit to G2
        gateTimeoutUpdate = true
        hTimeout.vm.relabelDetection(RoadDefectClass.POTHOLE, eventId = 2L)
        hTimeout.vm.clearSelection()
        runCurrent()
        fallbackTimeoutStarted.await()
        assertEquals(listOf("CONFIRMED"), capturedStatuses)

        assertTrue(hTimeout.manager.exitDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        fallbackTimeoutGate.complete(Unit)
        advanceUntilIdle()
        assertNull(hTimeout.vm.uiState.value.selectedEvent)
        assertNull(hTimeout.vm.uiState.value.feedbackMessage)
        assertNull(hTimeout.vm.uiState.value.errorMessage)
        assertFalse(hTimeout.vm.uiState.value.isSaving)
        assertEquals("PENDING", hTimeout.liveEventDao.getEventById(2L)?.reviewStatus)

        // Unknown event ID for status-preserving mutation reports "Detection not found." without touching repo
        val callsBeforeMissing = hTimeout.liveEventDao.updateCalls
        hTimeout.vm.relabelDetection(RoadDefectClass.POTHOLE, eventId = 999L)
        assertEquals("Detection not found.", hTimeout.vm.uiState.value.errorMessage)
        assertEquals(callsBeforeMissing, hTimeout.liveEventDao.updateCalls)
    }

    @Test
    fun staleSaveSuccessFailureCancellation_andConcurrentSameIdSaves_preserveNewGenStateAndIsSaving() = runTest {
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
                    }
                }
            }
        )
        advanceUntilIdle()
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoSid = h.modeRepo.startSession("DEMO-SAVE", "Loop", "DEMO")
        h.modeRepo.recordDetections(demoSid, listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 20f, 20f)), 2_000L, null, null, null)
        advanceUntilIdle()

        h.vm.selectEvent(1L)
        advanceUntilIdle()
        h.vm.confirmDetection()
        runCurrent()
        demoUpdateStarted.await()
        assertTrue(h.vm.uiState.value.isSaving)

        // Drain times out -> LIVE publishes while DEMO save on eventId=1L is STILL suspended!
        assertTrue(h.manager.exitDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertFalse(h.vm.uiState.value.isSaving)

        // Select LIVE eventId=1L and start a LIVE save on the SAME numeric ID (must NOT be blocked!)
        h.vm.selectEvent(1L)
        advanceUntilIdle()
        val liveGate = CompletableDeferred<Unit>().also { h.liveEventDao.updateGate = it }
        h.vm.dismissDetection()
        runCurrent()
        assertTrue(h.vm.uiState.value.isSaving)

        // Complete stale DEMO save (success path) while LIVE save is still in flight
        demoUpdateGate.complete(Unit)
        runCurrent()

        // LIVE isSaving must STAY true and feedbackMessage must STAY null!
        assertTrue(h.vm.uiState.value.isSaving)
        assertNull(h.vm.uiState.value.feedbackMessage)
        assertNull(h.vm.uiState.value.errorMessage)

        // Complete LIVE save cleanly
        liveGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(h.vm.uiState.value.isSaving)
        assertEquals("Detection dismissed.", h.vm.uiState.value.feedbackMessage)
        assertEquals("DISMISSED", h.liveEventDao.getEventById(1L)?.reviewStatus)

        // Part B: Stale DEMO failure after drain timeout must never overwrite LIVE errorMessage or isSaving
        val failStarted = CompletableDeferred<Unit>()
        val failGate = CompletableDeferred<Unit>()
        val h2 = newHarness(
            drainTimeoutMs = 20L,
            demoRepoWrapper = { inner ->
                object : RoadInspectionDataSource by inner {
                    override suspend fun updateReview(
                        eventId: Long, status: String, reviewerClass: String?, notes: String?,
                        finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long,
                        severity: String?, clearSeverity: Boolean
                    ) {
                        failStarted.complete(Unit)
                        failGate.await()
                        error("Simulated stale failure")
                    }
                }
            }
        )
        advanceUntilIdle()
        assertTrue(h2.manager.enterDemoMode() is ModeTransitionResult.Switched)
        val d2 = h2.modeRepo.startSession("DEMO-FAIL", "Loop", "DEMO")
        h2.modeRepo.recordDetections(d2, listOf(RoadDetection(3, "Pothole", 0.9f, 0f, 0f, 20f, 20f)), 2_000L, null, null, null)
        advanceUntilIdle()
        h2.vm.selectEvent(1L)
        advanceUntilIdle()
        h2.vm.confirmDetection()
        runCurrent()
        failStarted.await()

        assertTrue(h2.manager.exitDemoMode() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        failGate.complete(Unit)
        advanceUntilIdle()
        assertNull(h2.vm.uiState.value.errorMessage)
        assertFalse(h2.vm.uiState.value.isSaving)
    }

    @Test
    fun preDispatchAndMidFlightCancellation_releasesLeasesAndAvoidsErrorBanners() = runTest {
        val h = newHarness()
        advanceUntilIdle()
        h.vm.selectEvent(1L)
        advanceUntilIdle()

        // Pre-dispatch cancellation
        h.vm.confirmDetection()
        assertTrue(h.vm.uiState.value.isSaving)
        h.vm.viewModelScope.cancel()
        runCurrent()

        assertEquals(0, h.liveEventDao.updateCalls)
        assertFalse(h.vm.uiState.value.isSaving)
        assertNull(h.vm.uiState.value.errorMessage)
        val t0 = currentTime
        assertTrue(h.manager.enterDemoMode() is ModeTransitionResult.Switched)
        assertEquals(0L, currentTime - t0)

        // Mid-flight cancellation
        val h2 = newHarness()
        advanceUntilIdle()
        h2.vm.selectEvent(1L)
        advanceUntilIdle()
        val started = CompletableDeferred<Unit>().also { h2.liveEventDao.updateStarted = it }
        h2.liveEventDao.updateGate = CompletableDeferred()
        h2.vm.confirmDetection()
        runCurrent()
        started.await()

        val enterJob = async { h2.manager.enterDemoMode() }
        runCurrent()
        assertFalse(enterJob.isCompleted)

        val t1 = currentTime
        h2.vm.viewModelScope.cancel()
        runCurrent()
        assertFalse(h2.vm.uiState.value.isSaving)
        assertNull(h2.vm.uiState.value.errorMessage)
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        assertEquals(0L, currentTime - t1)
    }

    @Test
    fun rejectedTransitionLease_isSilentNoOp_andLegacyOneArgConstructorStillWorks() = runTest {
        val h = newHarness()
        advanceUntilIdle()
        h.vm.selectEvent(1L)
        advanceUntilIdle()

        // Hold an external lease so enterDemoMode closes admission gate
        val gateBlocker = h.manager.tryAcquireLease()!!
        val enterJob = async { h.manager.enterDemoMode() }
        runCurrent()
        assertFalse(enterJob.isCompleted)

        // Mutation while admission is closed must be a pure silent no-op
        h.vm.confirmDetection()
        assertFalse(h.vm.uiState.value.isSaving)
        assertNull(h.vm.uiState.value.errorMessage)
        assertNull(h.vm.uiState.value.feedbackMessage)
        assertEquals(0, h.liveEventDao.updateCalls)

        gateBlocker.close()
        assertTrue(enterJob.await() is ModeTransitionResult.Switched)
        advanceUntilIdle()
        assertEquals("PENDING", h.liveEventDao.getEventById(1L)?.reviewStatus)

        // Legacy 1-arg constructor without DemoSessionManager
        val legacyEventDao = FakeReviewEventDao(listOf(liveEvent(10L)))
        val legacyRepo = RoadInspectionRepository(
            injectedSessionDao = FakeReviewSessionDao(listOf(ScanSessionEntity("s1", "TRUCK", "R1", 1000L))),
            injectedEventDao = legacyEventDao,
            injectedReviewActionDao = FakeReviewActionStoreDao()
        )
        val legacyVm = ReviewViewModel(legacyRepo)
        advanceUntilIdle()
        legacyVm.selectEvent(10L)
        advanceUntilIdle()
        legacyVm.confirmDetection()
        advanceUntilIdle()
        assertEquals("CONFIRMED", legacyVm.uiState.value.selectedEvent?.reviewStatus)
        assertEquals("CONFIRMED", legacyEventDao.getEventById(10L)?.reviewStatus)
    }
}
