package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ExportSnapshotDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.util.PdfReportDocumentData
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Unit tests for snapshot-backed async CSV/PDF export orchestration, error state,
 * deleted-session handling, and repeated-tap guards in [ReportViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelAsyncExportTest {

    private val testDispatcher = StandardTestDispatcher()

    private class SnapshotSessionDao(private val sessions: List<ScanSessionEntity>) : ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flowOf(sessions)
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
            sessions.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = flowOf(sessions.size)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class SnapshotEventDao(private val events: List<DetectionEventEntity>) : DetectionEventDao {
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flowOf(events.filter { it.sessionId == sessionId })
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = events.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flowOf(events)
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = flowOf(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = flowOf(null)
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = events.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flowOf(events.size)
        override fun getPotholesCount(): Flow<Int> = flowOf(events.count { it.effectiveClassId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = flowOf(events.count { it.reviewStatus == "PENDING" })
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class SnapshotActionDao(private val actions: List<ReviewActionEntity>) : ReviewActionDao {
        override suspend fun insertAction(action: ReviewActionEntity): Long = action.actionId
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = flowOf(actions.filter { it.eventId == eventId })
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> = actions.filter { it.eventId == eventId }
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = flowOf(actions)
    }

    private class FakeExportSnapshotDao(
        private val sessions: List<ScanSessionEntity>,
        private val actions: List<ReviewActionEntity>,
        private val failure: Throwable? = null,
        private val onLoad: (suspend () -> Unit)? = null
    ) : ExportSnapshotDao {
        override suspend fun getAllSessionsOnce(): List<ScanSessionEntity> {
            onLoad?.invoke()
            failure?.let { throw it }
            return sessions
        }

        override suspend fun getAllActionsOnce(): List<ReviewActionEntity> = actions
    }

    private val s1 = ScanSessionEntity(
        sessionId = "snap-1",
        vehicleLabel = "PATROL-1",
        routeLabel = "North Way",
        startedAt = 1000L,
        endedAt = 5000L,
        status = "COMPLETED",
        distanceM = 1200f,
        validGpsFixCount = 15,
        totalAnalyzedFrames = 200
    )
    private val e1 = DetectionEventEntity(1L, "snap-1", 2000L, 3, "Pothole", 0.9f, 0f, 0f, 10f, 10f)
    private val a1 = ReviewActionEntity(1L, 1L, "CONFIRMED", reviewerLabel = "Sup", actionAt = 2500L)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun exportFleetCsvAndPdf_loadSnapshotAndPreventDuplicateConcurrentStarts() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = SnapshotSessionDao(listOf(s1)),
            injectedEventDao = SnapshotEventDao(listOf(e1)),
            injectedReviewActionDao = SnapshotActionDao(listOf(a1)),
            injectedExportSnapshotDao = FakeExportSnapshotDao(listOf(s1), listOf(a1))
        )
        val vm = ReportViewModel(repo, testDispatcher)
        val gate = CompletableDeferred<Unit>()
        var csvInvokeCount = 0
        var capturedCsv: String? = null

        vm.exportFleetCsv { csv, _, _ ->
            csvInvokeCount += 1
            capturedCsv = csv
            gate.await()
        }
        // Repeated tap while exporting is ignored
        vm.exportFleetCsv { _, _, _ -> csvInvokeCount += 1 }
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.isExporting.value)
        assertEquals(1, csvInvokeCount)

        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.isExporting.value)
        assertNull(vm.exportError.value)
        assertNotNull(capturedCsv)
        assertTrue(capturedCsv!!.contains("snap-1,COMPLETED,PATROL-1,"))

        var capturedPdf: PdfReportDocumentData? = null
        vm.exportSessionPdf("snap-1", generatedAtMs = 9000L) { pdf, _, _ ->
            capturedPdf = pdf
        }
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(capturedPdf)
        assertTrue(capturedPdf!!.isSingleSession)
        assertEquals("1.20 km", capturedPdf!!.sessions.first().formattedDistance)
    }

    @Test
    fun exportSession_whenSessionDeletedOrSnapshotFails_exposesClearErrorAndClearsLoading() = runTest {
        val repoEmpty = RoadInspectionRepository(
            injectedSessionDao = SnapshotSessionDao(emptyList()),
            injectedEventDao = SnapshotEventDao(emptyList()),
            injectedExportSnapshotDao = FakeExportSnapshotDao(emptyList(), emptyList())
        )
        val vmEmpty = ReportViewModel(repoEmpty, testDispatcher)
        var invoked = false
        vmEmpty.exportSessionCsv("missing-id") { _, _, _ -> invoked = true }
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(invoked)
        assertFalse(vmEmpty.isExporting.value)
        assertEquals("Session is no longer available to export.", vmEmpty.exportError.value)
        vmEmpty.clearExportError()
        assertNull(vmEmpty.exportError.value)

        val repoFailing = RoadInspectionRepository(
            injectedSessionDao = SnapshotSessionDao(listOf(s1)),
            injectedEventDao = SnapshotEventDao(listOf(e1)),
            injectedExportSnapshotDao = FakeExportSnapshotDao(listOf(s1), emptyList(), IOException("Disk full"))
        )
        val vmFailing = ReportViewModel(repoFailing, testDispatcher)
        vmFailing.exportFleetPdf { _, _, _ -> }
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(vmFailing.isExporting.value)
        assertEquals("Disk full", vmFailing.exportError.value)
    }

    @Test
    fun exportCancellation_rethrowsCancellationWithoutSettingErrorAndResetsLoading() = runTest {
        val snapshotStarted = CompletableDeferred<Unit>()
        val snapshotGate = CompletableDeferred<Unit>()
        var observedIoJob: Job? = null

        val repo = RoadInspectionRepository(
            injectedSessionDao = SnapshotSessionDao(listOf(s1)),
            injectedEventDao = SnapshotEventDao(listOf(e1)),
            injectedReviewActionDao = SnapshotActionDao(listOf(a1)),
            injectedExportSnapshotDao = FakeExportSnapshotDao(
                sessions = listOf(s1),
                actions = listOf(a1),
                onLoad = {
                    observedIoJob = kotlin.coroutines.coroutineContext[Job]
                    snapshotStarted.complete(Unit)
                    snapshotGate.await()
                }
            )
        )
        val vm = ReportViewModel(repo, testDispatcher)
        var readyCount = 0

        vm.exportFleetCsv { _, _, _ -> readyCount += 1 }
        snapshotStarted.await()
        assertTrue(vm.isExporting.value)
        assertNull(vm.exportError.value)
        assertEquals(0, readyCount)

        snapshotGate.cancel(CancellationException("cancelled during snapshot"))
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(observedIoJob?.isCancelled == true)
        assertFalse(vm.isExporting.value)
        assertNull(vm.exportError.value)
        assertEquals(0, readyCount)

        // Subsequent export still works (loading state was cleanly reset) and cancelling inside onReady also resets state
        snapshotGate.cancel()
        val repoReadyCancel = RoadInspectionRepository(
            injectedSessionDao = SnapshotSessionDao(listOf(s1)),
            injectedEventDao = SnapshotEventDao(listOf(e1)),
            injectedReviewActionDao = SnapshotActionDao(listOf(a1)),
            injectedExportSnapshotDao = FakeExportSnapshotDao(listOf(s1), listOf(a1))
        )
        val vmReadyCancel = ReportViewModel(repoReadyCancel, testDispatcher)
        val readyGate = CompletableDeferred<Unit>()
        var postReadyCompleted = false

        vmReadyCancel.exportSessionPdf("snap-1") { _, _, _ ->
            readyGate.await()
            postReadyCompleted = true
        }
        testDispatcher.scheduler.runCurrent()
        assertTrue(vmReadyCancel.isExporting.value)

        readyGate.cancel(CancellationException("cancelled during share"))
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(postReadyCompleted)
        assertFalse(vmReadyCancel.isExporting.value)
        assertNull(vmReadyCancel.exportError.value)
    }
}
