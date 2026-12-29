package com.roadlens.app.data.repository

import android.graphics.Bitmap
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
import com.roadlens.app.ui.viewmodel.LiveEvidenceCoordinator
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportExportCoordinator
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import com.roadlens.app.ui.viewmodel.SessionPersistenceQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoadInspectionDataSourceContractTest {

    private val testDispatcher = StandardTestDispatcher()

    private class StubDetector : RoadDefectDetector {
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun close() = Unit
    }

    private class FakeDataSource : RoadInspectionDataSource {
        private val sessionsFlow = MutableStateFlow<List<ScanSessionEntity>>(emptyList())
        private val eventsFlow = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
        private val actionsFlow = MutableStateFlow<List<ReviewActionEntity>>(emptyList())
        private var nextEventId = 1L
        var reviewCalls = 0
            private set

        override val totalSessions: Flow<Int> = sessionsFlow.map { it.size }
        override val totalHazards: Flow<Int> = eventsFlow.map { list -> list.count { it.reviewStatus != "DISMISSED" } }
        override val totalPotholes: Flow<Int> = eventsFlow.map { list ->
            list.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" }
        }
        override val pendingReviews: Flow<Int> = eventsFlow.map { list ->
            list.count { it.reviewStatus == ReviewStatus.PENDING.name }
        }

        override suspend fun startSession(
            vehicleLabel: String,
            routeLabel: String,
            sourceMode: String,
            startLocation: String?,
            operatorLabel: String?
        ): String {
            val id = "fake-session-${sessionsFlow.value.size + 1}"
            sessionsFlow.value = listOf(
                ScanSessionEntity(
                    sessionId = id,
                    vehicleLabel = vehicleLabel,
                    routeLabel = routeLabel,
                    startedAt = 1000L,
                    sourceMode = sourceMode,
                    startLocation = startLocation,
                    operatorLabel = operatorLabel
                )
            ) + sessionsFlow.value
            return id
        }

        override suspend fun updateSessionTelemetry(
            sessionId: String,
            distanceM: Float,
            validGpsFixCount: Int,
            totalAnalyzedFrames: Int
        ): Int = 1

        override suspend fun updateSessionStatus(sessionId: String, status: String): Int = 1

        override suspend fun finishSessionWithTelemetry(
            sessionId: String,
            distanceM: Float,
            validGpsFixCount: Int,
            totalAnalyzedFrames: Int,
            stopLocation: String?
        ) = Unit

        override suspend fun deleteSession(sessionId: String) {
            sessionsFlow.value = sessionsFlow.value.filterNot { it.sessionId == sessionId }
            eventsFlow.value = eventsFlow.value.filterNot { it.sessionId == sessionId }
        }

        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = sessionsFlow

        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
            sessionsFlow.value.firstOrNull { it.sessionId == sessionId }

        override suspend fun recordDetections(
            sessionId: String,
            detections: List<RoadDetection>,
            timestampMs: Long,
            lat: Double?,
            lon: Double?,
            accuracy: Float?,
            evidencePath: String?,
            originalEvidencePath: String?,
            gpsTimestampMs: Long?,
            gpsSnapshot: FrameGpsSnapshot?
        ) {
            val added = detections.map { det ->
                DetectionEventEntity(
                    eventId = nextEventId++,
                    sessionId = sessionId,
                    capturedAt = timestampMs,
                    classId = det.classIndex,
                    className = det.className,
                    confidence = det.confidence,
                    left = det.left,
                    top = det.top,
                    right = det.right,
                    bottom = det.bottom,
                    latitude = lat,
                    longitude = lon,
                    gpsAccuracyM = accuracy,
                    locationSource = if (lat != null && lon != null) "GPS" else "NONE",
                    evidencePath = evidencePath,
                    originalEvidencePath = originalEvidencePath
                )
            }
            eventsFlow.value = eventsFlow.value + added
        }

        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = eventsFlow

        override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> =
            eventsFlow.map { list -> list.filter { it.reviewStatus == status.name } }

        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            eventsFlow.map { list -> list.firstOrNull { it.eventId == eventId } }

        override suspend fun updateReview(
            eventId: Long,
            status: String,
            reviewerClass: String?,
            notes: String?,
            finalClassId: Int?,
            reviewerLabel: String?,
            reviewedAt: Long,
            severity: String?,
            clearSeverity: Boolean
        ) {
            reviewCalls++
            eventsFlow.value = eventsFlow.value.map { ev ->
                if (ev.eventId == eventId) ev.copy(reviewStatus = status) else ev
            }
        }

        override suspend fun updateSeverity(
            eventId: Long,
            severity: String?,
            reviewerLabel: String?,
            note: String?,
            reviewedAt: Long
        ) {
            eventsFlow.value = eventsFlow.value.map { ev ->
                if (ev.eventId == eventId) ev.copy(severity = severity) else ev
            }
        }

        override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> =
            actionsFlow.map { list -> list.filter { it.eventId == eventId } }

        override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = actionsFlow

        override suspend fun getFleetExportSnapshot(): ExportDataSnapshot =
            ExportDataSnapshot(sessionsFlow.value, eventsFlow.value, actionsFlow.value)

        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? {
            val session = getSessionById(sessionId) ?: return null
            return ExportDataSnapshot(
                sessions = listOf(session),
                events = eventsFlow.value.filter { it.sessionId == sessionId },
                reviewActions = actionsFlow.value
            )
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun repositoryImplementsInterface_andAllViewModelsAndCoordinatorsAcceptDataSource() = runTest {
        assertTrue(RoadInspectionDataSource::class.java.isAssignableFrom(RoadInspectionRepository::class.java))

        val dataSource: RoadInspectionDataSource = FakeDataSource()
        val sessionId = dataSource.startSession("KA-01-AB-1234", "Ring Road", "CAMERA")
        dataSource.recordDetections(
            sessionId = sessionId,
            detections = listOf(RoadDetection(3, "Pothole (D40)", 0.9f, 0f, 0f, 10f, 10f)),
            timestampMs = 2000L,
            lat = 12.9716,
            lon = 77.5946,
            accuracy = 5f
        )

        val scanVm = ScanViewModel(StubDetector(), dataSource, persistenceScope = this)
        val mapVm = MapViewModel(dataSource)
        val reviewVm = ReviewViewModel(dataSource)
        val reportVm = ReportViewModel(dataSource, testDispatcher)
        val queue = SessionPersistenceQueue(this, dataSource)
        val evidenceCoordinator = LiveEvidenceCoordinator(dataSource, null)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, scanVm.uiState.value.metricsState.totalScans)
        assertEquals(1, scanVm.uiState.value.metricsState.potholes)
        assertEquals(1, mapVm.hazards.value.size)
        assertEquals(1, reviewVm.uiState.value.pendingCount)
        assertEquals(1, reportVm.sessionReports.value.size)

        val exportPrefix = ReportExportCoordinator.loadSessionPayload(
            dataSource, testDispatcher, sessionId, ""
        ) { _, snap -> snap.events.size }
        assertEquals(1, exportPrefix?.first)

        reviewVm.selectEvent(1L)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1L, reviewVm.uiState.value.selectedEvent?.eventId)
        assertEquals(sessionId, reviewVm.uiState.value.selectedSession?.sessionId)

        reviewVm.confirmDetection(1L)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, (dataSource as FakeDataSource).reviewCalls)
        assertEquals(0, reviewVm.uiState.value.pendingCount)

        dataSource.updateSeverity(1L, "HIGH")
        dataSource.finishSessionWithTelemetry(sessionId, 10f, 1, 1)

        val concreteRepo = RoadInspectionRepository(
            injectedSessionDao = NoOpSessionDao(),
            injectedEventDao = NoOpEventDao()
        )
        val concreteSid = concreteRepo.startSession("V1", "R1", "CAMERA")
        concreteRepo.recordDetections(concreteSid, emptyList(), 1000L)
        concreteRepo.updateReview(1L, "CONFIRMED")
        concreteRepo.updateSeverity(1L, "LOW")
        concreteRepo.finishSessionWithTelemetry(concreteSid, 1f, 0, 1)
        assertNotNull(concreteRepo.getEventsByReviewStatus("PENDING"))
        assertNotNull(concreteRepo.getEventsByReviewStatus(ReviewStatus.PENDING))

        assertNotNull(queue)
        assertNotNull(evidenceCoordinator)
    }

    private class NoOpSessionDao : com.roadlens.app.data.local.dao.ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override fun getTotalSessionsCount(): Flow<Int> = kotlinx.coroutines.flow.flowOf(0)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class NoOpEventDao : com.roadlens.app.data.local.dao.DetectionEventDao {
        override suspend fun insertEvent(event: DetectionEventEntity) = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = emptyList()
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = kotlinx.coroutines.flow.flowOf(null)
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = null
        override fun getTotalHazardsCount(): Flow<Int> = kotlinx.coroutines.flow.flowOf(0)
        override fun getPotholesCount(): Flow<Int> = kotlinx.coroutines.flow.flowOf(0)
        override fun getPendingReviewCount(): Flow<Int> = kotlinx.coroutines.flow.flowOf(0)
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = emptyList()
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }
}
