package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ExportSnapshotDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.util.TestJsonParser
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
 * Unit tests for [ReportViewModel] GeoJSON generation, snapshot-backed async export,
 * concurrency protection, error reporting, and cancellation reset.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelGeoJsonExportTest {

    private val testDispatcher = StandardTestDispatcher()

    private class FakeSessionDao(private val sessions: List<ScanSessionEntity>) : ScanSessionDao {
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

    private class FakeEventDao(private val events: List<DetectionEventEntity>) : DetectionEventDao {
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> =
            flowOf(events.filter { it.sessionId == sessionId })
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
            events.filter { it.sessionId == sessionId }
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

    private class FakeActionDao(private val actions: List<ReviewActionEntity>) : ReviewActionDao {
        override suspend fun insertAction(action: ReviewActionEntity): Long = action.actionId
        override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = flowOf(actions.filter { it.eventId == eventId })
        override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> = actions.filter { it.eventId == eventId }
        override fun getAllActions(): Flow<List<ReviewActionEntity>> = flowOf(actions)
    }

    private class FakeSnapshotDao(
        private val sessions: List<ScanSessionEntity>,
        private val actions: List<ReviewActionEntity>,
        private val failure: Throwable? = null
    ) : ExportSnapshotDao {
        override suspend fun getAllSessionsOnce(): List<ScanSessionEntity> {
            failure?.let { throw it }
            return sessions
        }
        override suspend fun getAllActionsOnce(): List<ReviewActionEntity> = actions
    }

    private val s1 = ScanSessionEntity("geo-s1", "TRUCK-01", "Route A", 1000L, 5000L, "COMPLETED")
    private val s2 = ScanSessionEntity("geo-s2", "VAN-02", "Route B", 2000L)
    private val e1 = DetectionEventEntity(
        1L, "geo-s1", 1500L, 3, "Pothole", 0.91f, 0f, 0f, 10f, 10f,
        latitude = 12.97, longitude = 77.59, locationSource = "GPS",
        reviewStatus = "CONFIRMED", severity = "HIGH", reviewedAt = 1800L
    )
    private val e2 = DetectionEventEntity(2L, "geo-s2", 2500L, 0, "Crack", 0.80f, 0f, 0f, 10f, 10f)
    private val a1 = ReviewActionEntity(1L, 1L, "CONFIRMED", reviewerLabel = "Lead-Geo", actionAt = 1800L)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun generateAllSessionsAndSessionGeoJson_scopeAndReturnNullWhenEmpty() = runTest {
        val emptyRepo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(emptyList()),
            injectedEventDao = FakeEventDao(emptyList())
        )
        val emptyVm = ReportViewModel(emptyRepo, testDispatcher)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(emptyVm.generateAllSessionsGeoJson())

        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(s1, s2)),
            injectedEventDao = FakeEventDao(listOf(e1, e2)),
            injectedReviewActionDao = FakeActionDao(listOf(a1))
        )
        val vm = ReportViewModel(repo, testDispatcher)
        testDispatcher.scheduler.advanceUntilIdle()

        val fleet = TestJsonParser.parseObject(vm.generateAllSessionsGeoJson()!!)
        assertEquals(2, (fleet["features"] as List<*>).size)

        val scopedJson = vm.generateSessionGeoJson(s1)
        val scoped = TestJsonParser.parseObject(scopedJson)
        val scopedFeatures = scoped["features"] as List<Map<String, Any?>>
        assertEquals(1, scopedFeatures.size)
        assertEquals(1L, scopedFeatures.single()["id"])
        assertFalse(scopedJson.contains("geo-s2"))
    }

    @Test
    fun exportFleetAndSessionGeoJson_loadSnapshotGuardConcurrencyAndHandleCancellation() = runTest {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(s1, s2)),
            injectedEventDao = FakeEventDao(listOf(e1, e2)),
            injectedReviewActionDao = FakeActionDao(listOf(a1)),
            injectedExportSnapshotDao = FakeSnapshotDao(listOf(s1, s2), listOf(a1))
        )
        val vm = ReportViewModel(repo, testDispatcher)
        val gate = CompletableDeferred<Unit>()
        var readyCount = 0
        var fleetPayload: Triple<String, String, String>? = null

        vm.exportFleetGeoJson { json, prefix, subject ->
            readyCount++
            fleetPayload = Triple(json, prefix, subject)
            gate.await()
        }
        vm.exportFleetGeoJson { _, _, _ -> readyCount++ }
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.isExporting.value)
        assertEquals(1, readyCount)

        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.isExporting.value)
        assertNotNull(fleetPayload)
        assertEquals("roadlens_inspection_report", fleetPayload!!.second)
        assertEquals("RoadLens Road Inspection Report (GeoJSON)", fleetPayload!!.third)

        var sessionPayload: Triple<String, String, String>? = null
        vm.exportSessionGeoJson("geo-s1") { json, prefix, subject ->
            sessionPayload = Triple(json, prefix, subject)
        }
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("roadlens_session_geo-s1", sessionPayload!!.second)
        assertEquals("RoadLens Session Report - TRUCK-01 (GeoJSON)", sessionPayload!!.third)
        assertFalse(sessionPayload!!.first.contains("geo-s2"))

        val cancelGate = CompletableDeferred<Unit>()
        vm.exportSessionGeoJson("geo-s1") { _, _, _ -> cancelGate.await() }
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.isExporting.value)
        cancelGate.cancel(CancellationException("cancelled"))
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.isExporting.value)
        assertNull(vm.exportError.value)
    }

    @Test
    fun exportGeoJson_missingSessionAndSnapshotFailureExposeErrors() = runTest {
        val emptyRepo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(emptyList()),
            injectedEventDao = FakeEventDao(emptyList()),
            injectedExportSnapshotDao = FakeSnapshotDao(emptyList(), emptyList())
        )
        val emptyVm = ReportViewModel(emptyRepo, testDispatcher)
        emptyVm.exportSessionGeoJson("missing") { _, _, _ -> }
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("Session is no longer available to export.", emptyVm.exportError.value)

        val failRepo = RoadInspectionRepository(
            injectedSessionDao = FakeSessionDao(listOf(s1)),
            injectedEventDao = FakeEventDao(listOf(e1)),
            injectedExportSnapshotDao = FakeSnapshotDao(listOf(s1), emptyList(), IOException("IO boom"))
        )
        val failVm = ReportViewModel(failRepo, testDispatcher)
        failVm.exportFleetGeoJson { _, _, _ -> }
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("IO boom", failVm.exportError.value)
    }
}
