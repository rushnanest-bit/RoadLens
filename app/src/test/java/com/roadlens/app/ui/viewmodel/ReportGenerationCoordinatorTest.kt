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
import com.roadlens.app.data.mode.ModeContext
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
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
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ReportGenerationCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class NoOpSessionDao : ScanSessionDao {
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

    private class NoOpEventDao : DetectionEventDao {
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = emptyList()
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flowOf(null)
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = null
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(0)
        override fun getPotholesCount(): Flow<Int> = flowOf(0)
        override fun getPendingReviewCount(): Flow<Int> = flowOf(0)
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = emptyList()
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class NoOpActionDao : ReviewActionDao {
        override suspend fun insertAction(action: ReviewActionEntity): Long = 1L
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = flowOf(emptyList())
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> = emptyList()
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = flowOf(emptyList())
    }

    private class NoOpStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private fun TestScope.createSessionManager(): DemoSessionManager {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val liveRepo = RoadInspectionRepository(
            injectedSessionDao = NoOpSessionDao(),
            injectedEventDao = NoOpEventDao(),
            injectedReviewActionDao = NoOpActionDao(),
            evidenceStorage = NoOpStorage()
        )
        return DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = tempFolder.newFolder("demo_evidence"),
            ioDispatcher = dispatcher,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 50L
        )
    }

    private fun session(id: String) = ScanSessionEntity(id, "TRUCK-$id", "Route-$id", 1_000L)
    private fun event(id: Long, sessionId: String) = DetectionEventEntity(
        eventId = id, sessionId = sessionId, capturedAt = 1_000L + id,
        classId = 3, className = "Pothole (D40)", confidence = 0.9f,
        left = 0f, top = 0f, right = 10f, bottom = 10f
    )
    private fun action(id: Long, eventId: Long) = ReviewActionEntity(
        actionId = id, eventId = eventId, action = "CONFIRMED", actionAt = 1_500L + id
    )

    @Test
    fun initialGenerationState_supportsNullAndManagerBackedDefaults() = runTest {
        val standalone = ReportGenerationCoordinator(sessionManager = null)
        assertEquals(ReportGenerationMeta(0L, false), standalone.currentMeta())
        val standaloneSnap = standalone.currentSnapshot()
        assertEquals(0L, standaloneSnap.generationId)
        assertFalse(standaloneSnap.isDemo)
        assertFalse(standaloneSnap.sessionsLoaded)
        assertTrue(standaloneSnap.sessions.isEmpty())
        assertTrue(standaloneSnap.events.isEmpty())
        assertTrue(standaloneSnap.reviewActions.isEmpty())
        assertNull(standalone.state.value.selectedSession)
        assertFalse(standalone.state.value.exportState.isExporting)

        val manager = createSessionManager()
        val managed = ReportGenerationCoordinator(manager)
        assertEquals(ReportGenerationMeta(1L, false), managed.currentMeta())
        assertEquals(1L, managed.currentSnapshot().generationId)
        assertFalse(managed.currentSnapshot().isDemo)
    }

    @Test
    fun generationSwitch_resetsGenerationDependentStateAndTracksLiveDemoMetadata() = runTest {
        val manager = createSessionManager()
        val coordinator = ReportGenerationCoordinator(manager)
        val liveSession = session("live-1")

        assertTrue(coordinator.applySessions(1L, listOf(liveSession)))
        assertTrue(coordinator.applyEvents(1L, listOf(event(10L, "live-1"))))
        assertTrue(coordinator.applyReviewActions(1L, listOf(action(100L, 10L))))
        assertTrue(coordinator.selectSession(liveSession))
        assertTrue(coordinator.reportFlowError(1L, "transient flow warning"))

        val g1Lease = manager.tryAcquireLease()!!
        val g1Export = coordinator.tryBeginExport(expectedGenerationId = 1L, capturedContext = g1Lease.context)
        assertNotNull(g1Export)
        assertTrue(coordinator.state.value.exportState.isExporting)
        g1Lease.close()

        val enterResult = manager.enterDemoMode()
        assertTrue(enterResult is ModeTransitionResult.Switched)
        val demoCtx = (enterResult as ModeTransitionResult.Switched).context
        assertEquals(2L, demoCtx.generationId)
        assertTrue(demoCtx.isDemo)

        val metaAfterEnter = coordinator.ensureGeneration(demoCtx)
        assertEquals(ReportGenerationMeta(2L, true), metaAfterEnter)

        val stateG2 = coordinator.state.value
        assertEquals(2L, stateG2.snapshot.generationId)
        assertTrue(stateG2.snapshot.isDemo)
        assertFalse(stateG2.snapshot.sessionsLoaded)
        assertTrue(stateG2.snapshot.sessions.isEmpty())
        assertTrue(stateG2.snapshot.events.isEmpty())
        assertTrue(stateG2.snapshot.reviewActions.isEmpty())
        assertNull(stateG2.selectedSession)
        assertNull(stateG2.loadError)
        assertFalse(stateG2.exportState.isExporting)
        assertNull(stateG2.exportState.activeExport)
        assertNull(stateG2.exportState.exportError)
        assertNull(stateG2.exportState.exportSuccessMessage)

        // Late G1 ensureGeneration cannot downgrade or flip isDemo back to LIVE
        assertEquals(ReportGenerationMeta(2L, true), coordinator.ensureGeneration(ModeContext(AppDataMode.LIVE, 1L)))
        assertTrue(coordinator.currentMeta().isDemo)

        // Exiting DEMO -> LIVE (G3) resets again and sets isDemo = false, including non-null exportError
        val demoSession = session("demo-1")
        assertTrue(coordinator.applySessions(2L, listOf(demoSession)))
        assertTrue(coordinator.selectSession(demoSession))
        val g2Lease = manager.tryAcquireLease()!!
        val g2Token = coordinator.tryBeginExport(2L, g2Lease.context)!!
        assertTrue(coordinator.completeExportFailure(g2Token, "Demo export failed"))
        assertEquals("Demo export failed", coordinator.state.value.exportState.exportError)
        g2Lease.close()

        val exitResult = manager.exitDemoMode()
        assertTrue(exitResult is ModeTransitionResult.Switched)
        val liveCtx2 = (exitResult as ModeTransitionResult.Switched).context
        assertEquals(3L, liveCtx2.generationId)
        assertFalse(liveCtx2.isDemo)

        assertEquals(ReportGenerationMeta(3L, false), coordinator.ensureCurrentGeneration())
        assertNull(coordinator.state.value.selectedSession)
        assertTrue(coordinator.state.value.snapshot.sessions.isEmpty())
        assertFalse(coordinator.state.value.snapshot.isDemo)
        assertNull(coordinator.state.value.exportState.exportError)
        assertNull(coordinator.state.value.exportState.exportSuccessMessage)
    }

    @Test
    fun generationSwitch_resetsNonNullExportSuccessMessage() = runTest {
        val manager = createSessionManager()
        val coordinator = ReportGenerationCoordinator(manager)
        val g1Lease = manager.tryAcquireLease()!!
        val g1Token = coordinator.tryBeginExport(1L, g1Lease.context)!!
        assertTrue(coordinator.completeExportSuccess(g1Token, "G1 ZIP saved"))
        assertEquals("G1 ZIP saved", coordinator.state.value.exportState.exportSuccessMessage)
        g1Lease.close()

        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        coordinator.ensureGeneration(demoCtx)
        assertNull(coordinator.state.value.exportState.exportSuccessMessage)
        assertNull(coordinator.state.value.exportState.exportError)
        assertFalse(coordinator.state.value.exportState.isExporting)
    }

    @Test
    fun atomicSnapshotReplacement_andStaleGenerationRejection() {
        val coordinator = ReportGenerationCoordinator(sessionManager = null)
        val s1 = session("g0-s1")
        assertTrue(coordinator.applySessions(0L, listOf(s1)))
        assertTrue(coordinator.applyEvents(0L, listOf(event(1L, "g0-s1"))))
        assertTrue(coordinator.applyReviewActions(0L, listOf(action(1L, 1L))))
        assertTrue(coordinator.selectSession(s1))

        val snapG0 = coordinator.currentSnapshot()
        assertEquals(0L, snapG0.generationId)
        assertFalse(snapG0.isDemo)
        assertTrue(snapG0.sessionsLoaded)
        assertEquals(listOf(s1), snapG0.sessions)
        assertEquals(1, snapG0.events.size)
        assertEquals(1, snapG0.reviewActions.size)

        // Advance to G1 (DEMO)
        assertEquals(ReportGenerationMeta(1L, true), coordinator.ensureGeneration(1L, isDemo = true))

        // Previously captured snapshot remains immutable and unaffected
        assertEquals(0L, snapG0.generationId)
        assertEquals(1, snapG0.sessions.size)

        // Stale G0 mutations are rejected cleanly without mutating G1
        assertFalse(coordinator.applySessions(0L, listOf(session("stale"))))
        assertFalse(coordinator.applyEvents(0L, listOf(event(99L, "stale"))))
        assertFalse(coordinator.applyReviewActions(0L, listOf(action(99L, 99L))))
        assertFalse(coordinator.reportFlowError(0L, "stale error"))
        assertFalse(coordinator.clearSelectionIfMatches(0L, "g0-s1"))
        assertFalse(coordinator.selectSession(s1, expectedGenerationId = 0L))
        assertNull(coordinator.tryBeginExport(expectedGenerationId = 0L))

        val s2 = session("g1-s1")
        assertTrue(coordinator.applySessions(1L, listOf(s2)))
        assertTrue(coordinator.applyEvents(1L, listOf(event(2L, "g1-s1"))))
        assertTrue(coordinator.applyReviewActions(1L, listOf(action(2L, 2L))))
        val snapG1 = coordinator.currentSnapshot()
        assertEquals(1L, snapG1.generationId)
        assertTrue(snapG1.isDemo)
        assertEquals(listOf(s2), snapG1.sessions)
        assertEquals(2L, snapG1.events.single().eventId)
        assertEquals(2L, snapG1.reviewActions.single().actionId)
    }

    @Test
    fun defensiveCopy_protectsPublishedSnapshotsFromCallerMutableListMutations() {
        val coordinator = ReportGenerationCoordinator(sessionManager = null)
        val mutableSessions = mutableListOf(session("s-1"))
        val mutableEvents = mutableListOf(event(1L, "s-1"))
        val mutableActions = mutableListOf(action(10L, 1L))

        assertTrue(coordinator.applySessions(0L, mutableSessions))
        assertTrue(coordinator.applyEvents(0L, mutableEvents))
        assertTrue(coordinator.applyReviewActions(0L, mutableActions))

        val published = coordinator.currentSnapshot()
        mutableSessions.add(session("s-mutated"))
        mutableSessions.removeAt(0)
        mutableEvents.clear()
        mutableActions.add(action(99L, 1L))

        assertEquals(listOf(session("s-1")), published.sessions)
        assertEquals(listOf(event(1L, "s-1")), published.events)
        assertEquals(listOf(action(10L, 1L)), published.reviewActions)
        assertEquals(published, coordinator.currentSnapshot())
    }

    @Test
    fun isGenerationActive_reflectsActiveAndRetiredGenerations() = runTest {
        val manager = createSessionManager()
        val coordinator = ReportGenerationCoordinator(manager)
        val g1Ctx = manager.currentContext
        assertTrue(coordinator.isGenerationActive(1L))
        assertTrue(coordinator.isGenerationActive(1L, g1Ctx))
        assertFalse(coordinator.isGenerationActive(2L))

        val g2Ctx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        assertFalse(coordinator.isGenerationActive(1L))
        assertFalse(coordinator.isGenerationActive(1L, g1Ctx))
        assertTrue(coordinator.isGenerationActive(2L))
        assertTrue(coordinator.isGenerationActive(2L, g2Ctx))

        val g3Ctx = (manager.exitDemoMode() as ModeTransitionResult.Switched).context
        assertFalse(coordinator.isGenerationActive(2L))
        assertFalse(coordinator.isGenerationActive(2L, g2Ctx))
        assertTrue(coordinator.isGenerationActive(3L))
        assertTrue(coordinator.isGenerationActive(3L, g3Ctx))
    }

    @Test
    fun exportOwnership_isolatesTokensAndPreventsOldExportFromClearingNewGenerationState() = runTest {
        val manager = createSessionManager()
        val coordinator = ReportGenerationCoordinator(manager)

        val g1Lease = manager.tryAcquireLease()!!
        val g1Token = coordinator.tryBeginExport(1L, g1Lease.context)!!
        assertTrue(coordinator.isExportOwner(g1Token))
        // Duplicate concurrent export in same generation rejected
        assertNull(coordinator.tryBeginExport(1L, g1Lease.context))
        g1Lease.close()

        // Switch to DEMO (G2) while G2 has NO active export -> stale G1 finishExport cannot affect G2
        val g2Ctx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        assertFalse(coordinator.isExportOwner(g1Token))
        assertFalse(coordinator.finishExport(g1Token))
        assertFalse(coordinator.state.value.exportState.isExporting)
        assertNull(coordinator.state.value.exportState.activeExport)

        val g2Lease = manager.tryAcquireLease()!!
        val g2Token = coordinator.tryBeginExport(g2Ctx.generationId, g2Lease.context)!!
        assertNotEquals(g1Token.tokenId, g2Token.tokenId)
        assertFalse(coordinator.isExportOwner(g1Token))
        assertTrue(coordinator.isExportOwner(g2Token))

        // Stale G1 success, failure, and finally callbacks cannot clear or mutate G2's active export
        assertFalse(coordinator.completeExportSuccess(g1Token, "Stale G1 ZIP saved"))
        assertFalse(coordinator.completeExportFailure(g1Token, "Stale G1 error"))
        assertFalse(coordinator.finishExport(g1Token))

        val g2State = coordinator.state.value.exportState
        assertTrue(g2State.isExporting)
        assertEquals(g2Token, g2State.activeExport)
        assertNull(g2State.exportError)
        assertNull(g2State.exportSuccessMessage)

        // Legitimate G2 completion succeeds; subsequent G2 finishExport is a safe no-op; clearExportSuccess clears message
        assertTrue(coordinator.completeExportSuccess(g2Token, "Demo ZIP saved"))
        assertFalse(coordinator.finishExport(g2Token))
        assertFalse(coordinator.state.value.exportState.isExporting)
        assertEquals("Demo ZIP saved", coordinator.state.value.exportState.exportSuccessMessage)
        assertTrue(coordinator.clearExportSuccess())
        assertNull(coordinator.state.value.exportState.exportSuccessMessage)
        assertFalse(coordinator.clearExportSuccess())

        // Legitimate G2 failure updates error and clears ownership; clearExportError clears error
        val g2FailToken = coordinator.tryBeginExport(g2Ctx.generationId, g2Lease.context)!!
        assertTrue(coordinator.completeExportFailure(g2FailToken, "Disk write error"))
        assertFalse(coordinator.finishExport(g2FailToken))
        assertFalse(coordinator.state.value.exportState.isExporting)
        assertNull(coordinator.state.value.exportState.activeExport)
        assertEquals("Disk write error", coordinator.state.value.exportState.exportError)
        assertTrue(coordinator.clearExportError())
        assertNull(coordinator.state.value.exportState.exportError)
        assertFalse(coordinator.clearExportError())

        // Cancellation cleanup via finishExport resets exporting state when still owner
        val g2CancelToken = coordinator.tryBeginExport(g2Ctx.generationId, g2Lease.context)!!
        assertTrue(coordinator.finishExport(g2CancelToken))
        assertFalse(coordinator.state.value.exportState.isExporting)
        assertNull(coordinator.state.value.exportState.activeExport)
        g2Lease.close()
    }

    @Test
    fun concurrentGenerationAdvancesAndSnapshotUpdates_neverMixCrossGenerationData() {
        val coordinator = ReportGenerationCoordinator(sessionManager = null)
        val pool = Executors.newFixedThreadPool(4)
        val barrier = CyclicBarrier(4)
        val iterations = 200
        try {
            val tasks = listOf(
                Callable {
                    barrier.await(5, TimeUnit.SECONDS)
                    for (gen in 1..iterations) {
                        coordinator.ensureGeneration(gen.toLong(), isDemo = gen % 2 == 1)
                    }
                },
                Callable {
                    barrier.await(5, TimeUnit.SECONDS)
                    for (gen in 1..iterations) {
                        val sid = "s-$gen"
                        coordinator.applySessions(gen.toLong(), mutableListOf(session(sid)))
                        coordinator.applyEvents(gen.toLong(), mutableListOf(event(gen.toLong(), sid)))
                        coordinator.applyReviewActions(gen.toLong(), mutableListOf(action(gen.toLong(), gen.toLong())))
                        coordinator.selectSession(session(sid), expectedGenerationId = gen.toLong())
                    }
                },
                Callable {
                    barrier.await(5, TimeUnit.SECONDS)
                    for (gen in 1..iterations) {
                        val token = coordinator.tryBeginExport(expectedGenerationId = gen.toLong())
                        if (token != null) {
                            assertEquals(gen.toLong(), token.generationId)
                            assertEquals(gen % 2 == 1, token.isDemo)
                            when (gen % 3) {
                                0 -> coordinator.completeExportSuccess(token, "ok-$gen")
                                1 -> coordinator.completeExportFailure(token, "err-$gen")
                                else -> coordinator.finishExport(token)
                            }
                        }
                    }
                },
                Callable {
                    barrier.await(5, TimeUnit.SECONDS)
                    repeat(iterations * 2) {
                        val state = coordinator.state.value
                        val snap = state.snapshot
                        val expectedSessionId = "s-${snap.generationId}"
                        snap.sessions.forEach { assertEquals(expectedSessionId, it.sessionId) }
                        snap.events.forEach { assertEquals(expectedSessionId, it.sessionId) }
                        snap.reviewActions.forEach { assertEquals(snap.generationId, it.actionId) }
                        assertEquals(snap.generationId % 2L == 1L, snap.isDemo)
                        state.selectedSession?.let { assertEquals(expectedSessionId, it.sessionId) }
                        val exportState = state.exportState
                        if (exportState.isExporting) {
                            val active = exportState.activeExport!!
                            assertEquals(snap.generationId, active.generationId)
                            assertEquals(snap.isDemo, active.isDemo)
                            assertNull(exportState.exportError)
                            assertNull(exportState.exportSuccessMessage)
                        } else {
                            assertNull(exportState.activeExport)
                        }
                    }
                }
            )
            pool.invokeAll(tasks).forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(iterations.toLong(), coordinator.currentMeta().generationId)
        } finally {
            pool.shutdownNow()
        }
    }
}
