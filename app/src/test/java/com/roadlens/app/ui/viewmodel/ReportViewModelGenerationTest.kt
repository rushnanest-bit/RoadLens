package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import androidx.lifecycle.viewModelScope
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeAwareRoadInspectionRepository
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.SessionDetailReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelGenerationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private class FakeStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private class ScriptedDataSource(
        private val sessionsSource: () -> Flow<List<ScanSessionEntity>> = { flowOf(emptyList()) },
        private val eventsSource: () -> Flow<List<DetectionEventEntity>> = { flowOf(emptyList()) },
        private val actionsSource: () -> Flow<List<ReviewActionEntity>> = { flowOf(emptyList()) },
        private val onDelete: suspend (String) -> Unit = {}
    ) : RoadInspectionDataSource {
        val deletedIds = mutableListOf<String>()
        override val totalSessions: Flow<Int> = flowOf(0)
        override val totalHazards: Flow<Int> = flowOf(0)
        override val totalPotholes: Flow<Int> = flowOf(0)
        override val pendingReviews: Flow<Int> = flowOf(0)
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String = "s"
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String): Int = 1
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) = Unit
        override suspend fun deleteSession(sessionId: String) {
            deletedIds.add(sessionId)
            onDelete(sessionId)
        }
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = sessionsSource()
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) = Unit
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = eventsSource()
        override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flowOf(null)
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) = Unit
        override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = flowOf(emptyList())
        override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = actionsSource()
        override suspend fun getFleetExportSnapshot(): ExportDataSnapshot = ExportDataSnapshot(emptyList(), emptyList(), emptyList())
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = null
    }

    private fun TestScope.buildManager(
        liveDataSource: RoadInspectionDataSource,
        demoDataSource: RoadInspectionDataSource = DemoInMemoryRepository(),
        drainTimeoutMs: Long = 50L
    ): DemoSessionManager = DemoSessionManager(
        productionDataSource = liveDataSource,
        productionEvidenceStorage = FakeStorage(),
        demoEvidenceRootDir = tempFolder.newFolder("demo_ev_${System.nanoTime()}"),
        ioDispatcher = testDispatcher,
        cleanupScope = backgroundScope,
        drainTimeoutMs = drainTimeoutMs,
        demoRepositoryFactory = { _, _, _ -> demoDataSource }
    )

    private fun session(id: String, vehicle: String = "V-$id", distanceM: Float = 1_000f) = ScanSessionEntity(
        sessionId = id, vehicleLabel = vehicle, routeLabel = "Route-$id",
        startedAt = 1_000L, endedAt = 5_000L, status = "COMPLETED", distanceM = distanceM
    )

    private fun event(id: Long, sessionId: String, classId: Int = 3, status: String = "PENDING") = DetectionEventEntity(
        eventId = id, sessionId = sessionId, capturedAt = 1_500L + id,
        classId = classId, className = "Defect-$id", confidence = 0.9f,
        left = 0f, top = 0f, right = 10f, bottom = 10f, reviewStatus = status
    )

    private fun action(id: Long, eventId: Long, label: String = "Rev-$id") = ReviewActionEntity(
        actionId = id, eventId = eventId, action = "CONFIRMED", reviewerLabel = label, actionAt = 2_000L + id
    )

    @Before
    fun setUp() { Dispatchers.setMain(testDispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun delayedOldGenerationEmissions_forSessionsEventsAndActions_areDiscarded() = runTest {
        val g1Sessions = MutableSharedFlow<List<ScanSessionEntity>>(replay = 1)
        val g1Events = MutableSharedFlow<List<DetectionEventEntity>>(replay = 1)
        val g1Actions = MutableSharedFlow<List<ReviewActionEntity>>(replay = 1)
        val g2Sessions = MutableStateFlow(listOf(session("demo-1")))
        val g2Events = MutableStateFlow(listOf(event(20L, "demo-1", classId = 3)))
        val g2Actions = MutableStateFlow(listOf(action(200L, 20L)))

        val live = ScriptedDataSource({ g1Sessions }, { g1Events }, { g1Actions })
        val demo = ScriptedDataSource({ g2Sessions }, { g2Events }, { g2Actions })
        val manager = buildManager(live, demo)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            g1Sessions.emit(listOf(session("live-1")))
            g1Events.emit(listOf(event(1L, "live-1")))
            g1Actions.emit(listOf(action(10L, 1L)))
            advanceUntilIdle()
            assertEquals(listOf("live-1"), vm.rawSessions.value.map { it.sessionId })

            // Switch LIVE -> DEMO and inject delayed G1 emissions while G2 is active
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            g1Sessions.emit(listOf(session("stale-live")))
            g1Events.emit(listOf(event(99L, "stale-live"), event(100L, "demo-1")))
            g1Actions.emit(listOf(action(999L, 20L)))
            advanceUntilIdle()

            assertEquals(listOf("demo-1"), vm.rawSessions.value.map { it.sessionId })
            assertEquals(listOf(20L), vm.rawEvents.value.map { it.eventId })
            assertEquals(listOf(200L), vm.rawReviewActions.value.map { it.actionId })
            assertEquals(1, vm.totalActiveHazards.value)
            assertEquals(1, vm.totalActivePotholes.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun delayedOldGenerationErrors_acrossAllThreeStreams_doNotPolluteNewGeneration() = runTest {
        suspend fun verifyDelayedErrorDiscarded(failStream: ReportStreamKind) {
            val g1ErrGate = CompletableDeferred<Unit>()
            val g2SessionsGate = CompletableDeferred<Unit>()
            val g2EventsGate = CompletableDeferred<Unit>()
            val g2ActionsGate = CompletableDeferred<Unit>()
            var errThrown = 0
            fun guardedG1Flow(kind: ReportStreamKind, value: Any): Flow<Any> = flow {
                emit(value)
                if (kind == failStream) {
                    g1ErrGate.await()
                    errThrown += 1
                    throw IllegalStateException("Delayed $kind G1 error")
                }
            }
            @Suppress("UNCHECKED_CAST")
            val live = ScriptedDataSource(
                sessionsSource = { guardedG1Flow(ReportStreamKind.SESSIONS, listOf(session("live-s"))) as Flow<List<ScanSessionEntity>> },
                eventsSource = { guardedG1Flow(ReportStreamKind.EVENTS, listOf(event(1L, "live-s"))) as Flow<List<DetectionEventEntity>> },
                actionsSource = { guardedG1Flow(ReportStreamKind.REVIEW_ACTIONS, listOf(action(1L, 1L))) as Flow<List<ReviewActionEntity>> }
            )
            val demo = ScriptedDataSource(
                sessionsSource = { flow { g2SessionsGate.await(); emit(listOf(session("demo-s"))) } },
                eventsSource = { flow { g2EventsGate.await(); emit(listOf(event(2L, "demo-s"))) } },
                actionsSource = { flow { g2ActionsGate.await(); emit(listOf(action(2L, 2L))) } }
            )
            val manager = buildManager(live, demo)
            val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
            try {
                runCurrent()
                assertNull(vm.loadError.value)
                assertEquals(listOf("live-s"), vm.rawSessions.value.map { it.sessionId })

                // Complete G1 error gate BEFORE switching via Unconfined enterDemoMode so the G1 error
                // reaches observeStream's .collect guard while G2 is already active and G2 streams are gated.
                g1ErrGate.complete(Unit)
                val enterJob = async(UnconfinedTestDispatcher(testScheduler)) { manager.enterDemoMode() }
                assertTrue(enterJob.await() is ModeTransitionResult.Switched)
                runCurrent()

                assertEquals(1, errThrown)
                assertNull("G1 $failStream error leaked into G2", vm.loadError.value)
                assertTrue(vm.rawSessions.value.isEmpty())

                g2SessionsGate.complete(Unit)
                g2EventsGate.complete(Unit)
                g2ActionsGate.complete(Unit)
                advanceUntilIdle()
                assertNull(vm.loadError.value)
                assertEquals(listOf("demo-s"), vm.rawSessions.value.map { it.sessionId })
                assertEquals(listOf(2L), vm.rawEvents.value.map { it.eventId })
                assertEquals(listOf(2L), vm.rawReviewActions.value.map { it.actionId })
            } finally {
                vm.viewModelScope.cancel()
            }
        }

        verifyDelayedErrorDiscarded(ReportStreamKind.SESSIONS)
        verifyDelayedErrorDiscarded(ReportStreamKind.EVENTS)
        verifyDelayedErrorDiscarded(ReportStreamKind.REVIEW_ACTIONS)
    }

    @Test
    fun liveDemoTransitions_preventCrossStreamMixingAndResetGenerationState() = runTest {
        val liveSession = session("live-1")
        val live = ScriptedDataSource(
            sessionsSource = { flowOf(listOf(liveSession)) },
            eventsSource = { flowOf(listOf(event(1L, "live-1", classId = 3), event(2L, "live-1", classId = 0))) },
            actionsSource = { flowOf(listOf(action(1L, 1L, "LiveRev"))) }
        )
        val demoSessionsGate = MutableSharedFlow<List<ScanSessionEntity>>(replay = 0)
        val demoEvents = MutableStateFlow(listOf(event(10L, "demo-1", classId = 3)))
        val demoActions = MutableStateFlow(listOf(action(10L, 10L, "DemoRev")))
        val demo = ScriptedDataSource({ demoSessionsGate }, { demoEvents }, { demoActions })
        val manager = buildManager(live, demo)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            vm.selectSession(liveSession)
            assertNotNull(vm.selectedSessionDetail.value)
            assertEquals(2, vm.totalActiveHazards.value)

            // Transition LIVE -> DEMO while DEMO sessions haven't emitted yet
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            runCurrent()
            // Selected session & session reports reset immediately; DEMO events never combine with LIVE sessions
            assertNull(vm.selectedSessionDetail.value)
            assertTrue(vm.rawSessions.value.isEmpty())
            assertTrue(vm.sessionReports.value.isEmpty())

            demoSessionsGate.emit(listOf(session("demo-1")))
            advanceUntilIdle()
            assertEquals(listOf("demo-1"), vm.sessionReports.value.map { it.session.sessionId })
            assertEquals(listOf(10L), vm.rawEvents.value.map { it.eventId })
            assertEquals(listOf("DemoRev"), vm.rawReviewActions.value.mapNotNull { it.reviewerLabel })

            // Transition DEMO -> LIVE resets DEMO state back to LIVE cleanly
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            assertNull(vm.selectedSessionDetail.value)
            assertEquals(listOf("live-1"), vm.rawSessions.value.map { it.sessionId })
            assertEquals(listOf("LiveRev"), vm.rawReviewActions.value.mapNotNull { it.reviewerLabel })
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun sessionsLoadedReset_preservesInitialLoadGraceBehaviorAcrossTransitions() = runTest {
        val live = ScriptedDataSource(sessionsSource = { flowOf(listOf(session("live-1"))) })
        val demoSessions = MutableSharedFlow<List<ScanSessionEntity>>(replay = 0)
        val demo = ScriptedDataSource(sessionsSource = { demoSessions }, eventsSource = { flowOf(emptyList()) })
        val manager = buildManager(live, demo)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            vm.selectSession(session("live-1"))
            assertNotNull(vm.selectedSessionDetail.value)

            // Switch to DEMO -> sessionsLoaded resets to false -> old LIVE selection clears
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            assertNull(vm.selectedSessionDetail.value)

            val emitted = mutableListOf<SessionDetailReport?>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.selectedSessionDetail.collect { emitted.add(it) }
            }

            // Selecting DEMO session before first DEMO sessions emission holds detail without transient null
            val demoInitial = session("demo-init", distanceM = 500f)
            vm.selectSession(demoInitial)
            advanceUntilIdle()
            assertEquals("demo-init", vm.selectedSessionDetail.value?.session?.sessionId)

            demoSessions.emit(listOf(demoInitial.copy(distanceM = 1_250f)))
            advanceUntilIdle()
            assertEquals("1.25 km", vm.selectedSessionDetail.value?.formattedDistance)
            val afterSelect = emitted.dropWhile { it == null }
            assertTrue(afterSelect.isNotEmpty() && afterSelect.none { it == null })

            // Subsequent emission without demo-init clears selection cleanly
            demoSessions.emit(emptyList())
            advanceUntilIdle()
            assertNull(vm.selectedSessionDetail.value)
            collector.cancel()
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun generationCheckedSelection_rejectsStaleGenerationSelection() = runTest {
        val liveSession = session("live-1")
        val demoSession = session("demo-1")
        val live = ScriptedDataSource(sessionsSource = { flowOf(listOf(liveSession)) })
        val demo = ScriptedDataSource(sessionsSource = { flowOf(listOf(demoSession)) })
        val manager = buildManager(live, demo)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            val g1Gen = manager.currentContext.generationId
            assertTrue(vm.selectSession(liveSession, expectedGenerationId = g1Gen))
            assertEquals("live-1", vm.selectedSessionDetail.value?.session?.sessionId)

            val g2Ctx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
            advanceUntilIdle()
            assertNull(vm.selectedSessionDetail.value)

            // Stale G1 callback cannot select into G2
            assertFalse(vm.selectSession(liveSession, expectedGenerationId = g1Gen))
            assertNull(vm.selectedSessionDetail.value)

            // Valid G2 selection succeeds, and stale G1 callback still cannot overwrite it
            assertTrue(vm.selectSession(demoSession, expectedGenerationId = g2Ctx.generationId))
            assertEquals("demo-1", vm.selectedSessionDetail.value?.session?.sessionId)
            assertFalse(vm.selectSession(liveSession, expectedGenerationId = g1Gen))
            assertEquals("demo-1", vm.selectedSessionDetail.value?.session?.sessionId)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun deleteSession_pinsLeaseAgainstTransition_andStaleCompletionCannotClearNewSelection() = runTest {
        val liveSessions = MutableStateFlow(listOf(session("shared-id", vehicle = "LIVE-V")))
        val demoDeleteStarted = CompletableDeferred<Unit>()
        val demoDeleteGate = CompletableDeferred<Unit>()
        val live = ScriptedDataSource(sessionsSource = { liveSessions })
        val demo = ScriptedDataSource(
            sessionsSource = { flowOf(listOf(session("shared-id", vehicle = "DEMO-V"))) },
            onDelete = {
                demoDeleteStarted.complete(Unit)
                demoDeleteGate.await()
            }
        )
        val manager = buildManager(live, demo, drainTimeoutMs = 20L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            vm.selectSession(session("shared-id", vehicle = "DEMO-V"))
            assertEquals("DEMO-V", vm.selectedSessionDetail.value?.session?.vehicleLabel)

            // Start deletion in G2 (DEMO), paused inside repository.deleteSession
            vm.deleteSession("shared-id")
            demoDeleteStarted.await()

            // Force transition DEMO -> LIVE (G3) after short drain timeout, then select LIVE session with same ID
            val exitDeferred = async { manager.exitDemoMode() }
            advanceUntilIdle()
            assertTrue(exitDeferred.await() is ModeTransitionResult.Switched)
            assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
            vm.selectSession(session("shared-id", vehicle = "LIVE-V"))
            assertEquals("LIVE-V", vm.selectedSessionDetail.value?.session?.vehicleLabel)

            // Completing G2 deletion must NOT clear G3's matching sessionId selection or crash
            demoDeleteGate.complete(Unit)
            advanceUntilIdle()
            assertEquals("LIVE-V", vm.selectedSessionDetail.value?.session?.vehicleLabel)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun deleteSession_rejectedDuringTransitionInProgress_withoutLeakingLease() = runTest {
        val live = ScriptedDataSource(sessionsSource = { flowOf(listOf(session("live-1"))) })
        val manager = buildManager(live, drainTimeoutMs = 500L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            // Hold a lease to put enterDemoMode() into draining / closed-admission state
            val blockerLease = manager.tryAcquireLease()!!
            val transitionDeferred = async { manager.enterDemoMode() }
            runCurrent()

            vm.deleteSession("live-1")
            runCurrent()
            assertTrue(live.deletedIds.isEmpty())

            // Releasing blockerLease allows transition to finish cleanly with no leaked lease from deleteSession
            blockerLease.close()
            advanceUntilIdle()
            val result = transitionDeferred.await()
            assertTrue(result is ModeTransitionResult.Switched)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun deleteSession_holdsDrainUntilComplete_andHandlesRepositoryFailureWithoutCrashing() = runTest {
        val deleteStarted = CompletableDeferred<Unit>()
        val deleteGate = CompletableDeferred<Unit>()
        var shouldThrow = false
        val demo = ScriptedDataSource(
            sessionsSource = { flowOf(listOf(session("demo-1"))) },
            onDelete = {
                if (shouldThrow) throw IOException("Delete failed")
                deleteStarted.complete(Unit)
                deleteGate.await()
            }
        )
        val manager = buildManager(ScriptedDataSource(), demo, drainTimeoutMs = 5_000L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            vm.selectSession(session("demo-1"))
            assertNotNull(vm.selectedSessionDetail.value)

            // Active delete holds lease so exitDemoMode waits for drain instead of retiring prematurely
            vm.deleteSession("demo-1")
            deleteStarted.await()
            val exitDeferred = async { manager.exitDemoMode() }
            runCurrent()
            assertFalse(exitDeferred.isCompleted)

            deleteGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(exitDeferred.isCompleted)
            assertTrue(exitDeferred.await() is ModeTransitionResult.Switched)
            assertNull(vm.selectedSessionDetail.value)

            // Ordinary failure during deleteSession does not crash viewModelScope and releases its lease
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            shouldThrow = true
            vm.selectSession(session("demo-1"))
            vm.deleteSession("demo-1")
            advanceUntilIdle()
            assertNotNull(vm.selectedSessionDetail.value)

            val tAfterFail = currentTime
            val exitAfterFail = manager.exitDemoMode()
            assertTrue(exitAfterFail is ModeTransitionResult.Switched)
            assertEquals(0L, currentTime - tAfterFail)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun deleteSession_preDispatchAndMidFlightCancellation_releaseLeasesImmediately() = runTest {
        // 1. Pre-dispatch cancellation releases synchronously acquired lease before delete runs
        val live = ScriptedDataSource(sessionsSource = { flowOf(listOf(session("live-1"))) })
        val manager1 = buildManager(live, drainTimeoutMs = 5_000L)
        val vm1 = ReportViewModel(ModeAwareRoadInspectionRepository(manager1), testDispatcher, manager1)
        try {
            advanceUntilIdle()
            vm1.deleteSession("live-1")
            vm1.viewModelScope.cancel()
            runCurrent()
            assertTrue(live.deletedIds.isEmpty())

            val t0 = currentTime
            val res = manager1.enterDemoMode()
            assertTrue(res is ModeTransitionResult.Switched)
            assertEquals(0L, currentTime - t0)
        } finally {
            vm1.viewModelScope.cancel()
        }

        // 2. Mid-flight cancellation while suspended in repository.deleteSession unblocks transition drain immediately
        val deleteStarted = CompletableDeferred<Unit>()
        val deleteGate = CompletableDeferred<Unit>()
        val gatedLive = ScriptedDataSource(
            sessionsSource = { flowOf(listOf(session("live-2"))) },
            onDelete = {
                deleteStarted.complete(Unit)
                deleteGate.await()
            }
        )
        val manager2 = buildManager(gatedLive, drainTimeoutMs = 5_000L)
        val vm2 = ReportViewModel(ModeAwareRoadInspectionRepository(manager2), testDispatcher, manager2)
        try {
            advanceUntilIdle()
            vm2.deleteSession("live-2")
            runCurrent()
            deleteStarted.await()

            val enterJob = async { manager2.enterDemoMode() }
            runCurrent()
            assertFalse(enterJob.isCompleted)

            val t1 = currentTime
            vm2.viewModelScope.cancel()
            runCurrent()
            assertTrue(enterJob.await() is ModeTransitionResult.Switched)
            assertEquals(0L, currentTime - t1)
        } finally {
            vm2.viewModelScope.cancel()
        }
    }

    @Test
    fun deleteSession_preDispatchTransition_waitsForSynchronouslyAcquiredLeaseToDrain() = runTest {
        val deleteStarted = CompletableDeferred<Unit>()
        val deleteGate = CompletableDeferred<Unit>()
        val demo = ScriptedDataSource(
            sessionsSource = { flowOf(listOf(session("demo-1"))) },
            onDelete = {
                deleteStarted.complete(Unit)
                deleteGate.await()
            }
        )
        val manager = buildManager(ScriptedDataSource(), demo, drainTimeoutMs = 5_000L)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()

            // Acquire deleteSession lease synchronously and start exitDemoMode() BEFORE runCurrent()
            vm.deleteSession("demo-1")
            val exitJob = async(UnconfinedTestDispatcher(testScheduler)) { manager.exitDemoMode() }
            assertFalse(exitJob.isCompleted)
            assertEquals(AppDataMode.DEMO, manager.currentContext.mode)

            runCurrent()
            deleteStarted.await()
            assertFalse(exitJob.isCompleted)

            deleteGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(exitJob.await() is ModeTransitionResult.Switched)
            assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
            assertEquals(listOf("demo-1"), demo.deletedIds)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun perStreamErrors_stayIsolatedAcrossIndependentRecoveries_andResetOnTransition() = runTest {
        var sessionsFailure: Throwable? = IOException("Sessions DB down")
        var eventsFailure: Throwable? = null
        var actionsFailure: Throwable? = null
        val liveSessions = MutableStateFlow(listOf(session("s1")))
        val liveEvents = MutableStateFlow(listOf(event(1L, "s1")))
        val liveActions = MutableStateFlow(listOf(action(1L, 1L)))

        val live = ScriptedDataSource(
            sessionsSource = { flow { sessionsFailure?.let { throw it }; emit(liveSessions.value) } },
            eventsSource = { flow { eventsFailure?.let { throw it }; emit(liveEvents.value) } },
            actionsSource = { flow { actionsFailure?.let { throw it }; emit(liveActions.value) } }
        )
        val manager = buildManager(live)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            // 1. Sessions fails; valid events & actions emissions MUST NOT clear sessions error
            advanceUntilIdle()
            assertEquals("Sessions DB down", vm.loadError.value)
            assertEquals(1, vm.rawEvents.value.size)
            assertEquals(1, vm.rawReviewActions.value.size)

            // 2. Events also fails; sessions recovers on retry -> events error remains visible
            sessionsFailure = null
            eventsFailure = IOException("Events DB down")
            vm.retryLoad()
            advanceUntilIdle()
            assertEquals(1, vm.rawSessions.value.size)
            assertEquals("Events DB down", vm.loadError.value)

            // 3. Actions fails; events recovers on retry -> actions error remains visible -> actions recovers -> cleared
            eventsFailure = null
            actionsFailure = IOException("Actions DB down")
            vm.retryLoad()
            advanceUntilIdle()
            assertEquals("Actions DB down", vm.loadError.value)

            actionsFailure = null
            vm.retryLoad()
            advanceUntilIdle()
            assertNull(vm.loadError.value)

            // 4. Transition clears active error immediately
            sessionsFailure = IOException("Live error before switch")
            vm.retryLoad()
            advanceUntilIdle()
            assertEquals("Live error before switch", vm.loadError.value)
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            assertNull(vm.loadError.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun synchronousBuilders_consumeSingleConsistentGenerationSnapshot() = runTest {
        val liveS = session("live-s", vehicle = "LIVE-TRUCK")
        val liveE = event(1L, "live-s", classId = 3, status = "CONFIRMED")
        val liveA = action(10L, 1L, label = "LiveReviewer")
        val demoS = session("demo-s", vehicle = "DEMO-TRUCK")
        val demoE = event(2L, "demo-s", classId = 0, status = "CONFIRMED")
        val demoA = action(20L, 2L, label = "DemoReviewer")

        val live = ScriptedDataSource({ flowOf(listOf(liveS)) }, { flowOf(listOf(liveE)) }, { flowOf(listOf(liveA)) })
        val demo = ScriptedDataSource({ flowOf(listOf(demoS)) }, { flowOf(listOf(demoE)) }, { flowOf(listOf(demoA)) })
        val manager = buildManager(live, demo)
        val vm = ReportViewModel(ModeAwareRoadInspectionRepository(manager), testDispatcher, manager)
        try {
            advanceUntilIdle()
            assertTrue(vm.generateAllSessionsCsv()!!.contains("LIVE-TRUCK"))
            assertFalse(vm.generateAllSessionsCsv()!!.contains("DEMO-TRUCK"))
            assertTrue(vm.generateSessionCsv(liveS).contains("LiveReviewer"))
            assertEquals(listOf("live-s"), vm.buildAllSessionsPdfReport(5000L)!!.sessions.map { it.sessionId })
            assertEquals(1, vm.buildSessionPdfReport(liveS, 5000L).defects.size)
            assertTrue(vm.generateAllSessionsGeoJson()!!.contains("LiveReviewer"))
            assertTrue(vm.generateSessionGeoJson(liveS).contains("live-s"))

            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            advanceUntilIdle()
            val demoCsv = vm.generateAllSessionsCsv()!!
            assertTrue(demoCsv.contains("DEMO-TRUCK"))
            assertFalse(demoCsv.contains("LIVE-TRUCK"))
            assertFalse(vm.generateSessionCsv(demoS).contains("LiveReviewer"))
            assertTrue(vm.generateSessionCsv(demoS).contains("DemoReviewer"))
            assertEquals(listOf("demo-s"), vm.buildAllSessionsPdfReport(5000L)!!.sessions.map { it.sessionId })
            assertEquals(1, vm.buildSessionPdfReport(demoS, 5000L).defects.size)
            val demoGeo = vm.generateAllSessionsGeoJson()!!
            assertTrue(demoGeo.contains("DemoReviewer"))
            assertFalse(demoGeo.contains("LiveReviewer"))
            assertFalse(vm.generateSessionGeoJson(demoS).contains("live-s"))
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun legacyConstructors_withoutSessionManager_remainCompatible() = runTest {
        val s1 = session("legacy-1")
        val dataSource = ScriptedDataSource(
            sessionsSource = { flowOf(listOf(s1)) },
            eventsSource = { flowOf(listOf(event(1L, "legacy-1"))) },
            actionsSource = { flowOf(listOf(action(1L, 1L, "LegacyRev"))) }
        )
        val vm1Arg = ReportViewModel(dataSource)
        val vm2Arg = ReportViewModel(dataSource, testDispatcher)
        try {
            advanceUntilIdle()
            assertEquals(1, vm1Arg.sessionReports.value.size)
            assertEquals(1, vm2Arg.sessionReports.value.size)
            vm2Arg.selectSession(s1)
            assertEquals("legacy-1", vm2Arg.selectedSessionDetail.value?.session?.sessionId)
            assertTrue(vm2Arg.generateAllSessionsCsv()!!.contains("LegacyRev"))
            vm2Arg.deleteSession("legacy-1")
            advanceUntilIdle()
            assertEquals(listOf("legacy-1"), dataSource.deletedIds)
            assertNull(vm2Arg.selectedSessionDetail.value)
        } finally {
            vm1Arg.viewModelScope.cancel()
            vm2Arg.viewModelScope.cancel()
        }
    }
}
