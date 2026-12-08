package com.roadlens.app.ui.viewmodel

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.SessionDetailReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [ReportViewModel.selectedSessionDetail] telemetry completeness,
 * findings/km calculation, reactive Room updates, and initial loading stability.
 * Strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReportViewModelSessionDetailTelemetryTest {

    private val testDispatcher = StandardTestDispatcher()

    private fun event(id: Long, sid: String, status: String = "PENDING") = DetectionEventEntity(
        eventId = id, sessionId = sid, capturedAt = 1_700_000_010_000L + id * 1000L,
        classId = 3, className = "Pothole (D40)", confidence = 0.9f,
        left = 0f, top = 0f, right = 10f, bottom = 10f, reviewStatus = status
    )

    @Before fun setUp() { Dispatchers.setMain(testDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun selectedSessionDetail_exposesCompleteTelemetryAndDensityForCompletedSession() = runTest {
        val session = ScanSessionEntity(
            sessionId = "s-comp", vehicleLabel = "TRUCK-09", routeLabel = "NH-44",
            startedAt = 1_700_000_000_000L, endedAt = 1_700_003_665_000L, status = "COMPLETED",
            distanceM = 2_000f, startLocation = "Depot A", stopLocation = null,
            operatorLabel = "Inspector Kai", validGpsFixCount = 42, totalAnalyzedFrames = 120
        )
        val events = listOf(event(1L, "s-comp", "CONFIRMED"), event(2L, "s-comp", "PENDING"), event(3L, "s-comp", "DISMISSED"))
        val repo = RoadInspectionRepository(injectedSessionDao = MutableFakeSessionDao(listOf(session)), injectedEventDao = MutableFakeEventDao(events))
        val vm = ReportViewModel(repo)
        vm.selectSession(session)
        testDispatcher.scheduler.advanceUntilIdle()

        val detail = vm.selectedSessionDetail.value!!
        assertEquals("2.00 km", detail.formattedDistance)
        assertEquals(120, detail.totalAnalyzedFrames)
        assertEquals(42, detail.validGpsFixCount)
        assertEquals(2, detail.activeFindingsCount)
        assertEquals(1, detail.dismissedFindingsCount)
        assertEquals(3, detail.events.size)
        assertEquals(1.0f, detail.findingsPerKm!!, 0.01f)
        assertEquals("1.0 / km", detail.formattedFindingsPerKm)
        assertEquals(3_665_000L, detail.durationMs)
        assertEquals("1h 01m 05s", detail.formattedDuration)
        assertEquals("COMPLETED", detail.status)
        assertEquals("Inspector Kai", detail.operatorLabel)
        assertEquals("NH-44", detail.routeLabel)
        assertEquals("Depot A → Not provided", detail.routeSummary)
    }

    @Test
    fun selectedSessionDetail_handlesZeroInsufficientDistanceAndIncompleteSession() = runTest {
        val zeroDistActive = ScanSessionEntity(
            sessionId = "s-zero", vehicleLabel = "VAN-01", routeLabel = "  ",
            startedAt = 1_700_000_000_000L, endedAt = null, status = "PAUSED",
            distanceM = 0f, operatorLabel = " ", validGpsFixCount = 0, totalAnalyzedFrames = 0
        )
        val shortDistZeroFindings = ScanSessionEntity(
            sessionId = "s-short", vehicleLabel = "VAN-02", routeLabel = "Loop",
            startedAt = 1_700_000_000_000L, endedAt = 1_700_000_030_000L, status = "COMPLETED", distanceM = 5f
        )
        val sufficientZeroFindings = shortDistZeroFindings.copy(sessionId = "s-ok", distanceM = 500f)

        val repo = RoadInspectionRepository(
            injectedSessionDao = MutableFakeSessionDao(listOf(zeroDistActive, shortDistZeroFindings, sufficientZeroFindings)),
            injectedEventDao = MutableFakeEventDao(listOf(event(10L, "s-zero", "PENDING")))
        )
        val vm = ReportViewModel(repo)

        vm.selectSession(zeroDistActive)
        testDispatcher.scheduler.advanceUntilIdle()
        val d1 = vm.selectedSessionDetail.value!!
        assertEquals("0 m", d1.formattedDistance)
        assertNull(d1.findingsPerKm)
        assertEquals("N/A", d1.formattedFindingsPerKm)
        assertNull(d1.durationMs)
        assertEquals("In progress", d1.formattedDuration)
        assertEquals("In progress", d1.formattedEndedAt)
        assertNull(d1.operatorLabel)
        assertNull(d1.routeLabel)
        assertEquals("Origin → In progress", d1.routeSummary)

        vm.selectSession(shortDistZeroFindings)
        testDispatcher.scheduler.advanceUntilIdle()
        val d2 = vm.selectedSessionDetail.value!!
        assertNull(d2.findingsPerKm)
        assertEquals("N/A", d2.formattedFindingsPerKm)
        assertEquals("30s", d2.formattedDuration)

        vm.selectSession(sufficientZeroFindings)
        testDispatcher.scheduler.advanceUntilIdle()
        val d3 = vm.selectedSessionDetail.value!!
        assertEquals(0.0f, d3.findingsPerKm!!, 0.001f)
        assertEquals("0.0 / km", d3.formattedFindingsPerKm)
    }

    @Test
    fun selectedSessionDetail_reactsToRoomFlowUpdatesAndClearsWhenDeletedExternally() = runTest {
        val session = ScanSessionEntity("s-live", "PATROL-1", "Ring Rd", 1_700_000_000_000L, status = "ACTIVE")
        val sDao = MutableFakeSessionDao(listOf(session))
        val eDao = MutableFakeEventDao(listOf(event(1L, "s-live", "PENDING"), event(2L, "s-live", "PENDING")))
        val repo = RoadInspectionRepository(injectedSessionDao = sDao, injectedEventDao = eDao)
        val vm = ReportViewModel(repo)

        vm.selectSession(session)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, vm.selectedSessionDetail.value?.activeFindingsCount)
        assertEquals("N/A", vm.selectedSessionDetail.value?.formattedFindingsPerKm)

        sDao.updateSessionTelemetry("s-live", distanceM = 500f, validGpsFixCount = 8, totalAnalyzedFrames = 20)
        repo.updateReview(2L, "DISMISSED", notes = "Shadow")
        testDispatcher.scheduler.advanceUntilIdle()

        val updated = vm.selectedSessionDetail.value!!
        assertEquals("500 m", updated.formattedDistance)
        assertEquals(20, updated.totalAnalyzedFrames)
        assertEquals(8, updated.validGpsFixCount)
        assertEquals(1, updated.activeFindingsCount)
        assertEquals(1, updated.dismissedFindingsCount)
        assertEquals("2.0 / km", updated.formattedFindingsPerKm)

        repo.deleteSession("s-live")
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.sessionReports)
        assertNull(vm.selectedSessionDetail.value)
    }

    @Test
    fun selectedSessionDetail_initialLoadingDoesNotTransientlyClearBeforeFirstEmission() = runTest {
        val session = ScanSessionEntity("s-init", "PATROL-2", "Loop", 1_700_000_000_000L, status = "ACTIVE")
        val sDao = MutableFakeSessionDao(initial = null)
        val repo = RoadInspectionRepository(injectedSessionDao = sDao, injectedEventDao = MutableFakeEventDao(emptyList()))
        val vm = ReportViewModel(repo)
        val emitted = mutableListOf<SessionDetailReport?>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.selectedSessionDetail.collect { emitted.add(it) }
        }

        vm.selectSession(session)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("s-init", vm.selectedSessionDetail.value?.session?.sessionId)

        // First Room emission arrives with updated telemetry -> must not transiently emit null
        sDao.emitSessions(listOf(session.copy(distanceM = 1_250f, totalAnalyzedFrames = 55)))
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("1.25 km", vm.selectedSessionDetail.value?.formattedDistance)
        val afterSelection = emitted.dropWhile { it == null }
        assertTrue(afterSelection.isNotEmpty())
        assertTrue(afterSelection.none { it == null })

        // Subsequent emission without the session clears detail with no stale fallback
        sDao.emitSessions(emptyList())
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.selectedSessionDetail.value)
        collector.cancel()
    }
}
