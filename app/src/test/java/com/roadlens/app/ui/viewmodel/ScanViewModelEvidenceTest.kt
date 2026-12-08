package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for ScanViewModel live detection deduplication, multi-defect frame recording,
 * controlled re-capture, session-scoped reset, and DB-failure resilience.
 * Strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanViewModelEvidenceTest {

    private val testDispatcher = StandardTestDispatcher()

    private class StubDetector : RoadDefectDetector {
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun close() = Unit
    }

    private class RecordingSessionDao : ScanSessionDao {
        private val flow = MutableStateFlow<List<ScanSessionEntity>>(emptyList())
        override suspend fun insertSession(session: ScanSessionEntity) {
            flow.value = listOf(session) + flow.value
        }
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flow
        override suspend fun getSessionById(sessionId: String) = flow.value.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = MutableStateFlow(flow.value.size)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int {
            flow.value = flow.value.map {
                if (it.sessionId == sessionId) it.copy(distanceM = distanceM, validGpsFixCount = validGpsFixCount, totalAnalyzedFrames = totalAnalyzedFrames) else it
            }
            return 1
        }
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class RecordingEventDao(var throwOnInsert: Boolean = false) : DetectionEventDao {
        val inserted = mutableListOf<DetectionEventEntity>()
        private val flow = MutableStateFlow<List<DetectionEventEntity>>(emptyList())

        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) {
            if (throwOnInsert) throw IllegalStateException("Simulated SQLite write error")
            inserted.addAll(events)
            flow.value = inserted.toList()
        }
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = flow
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
            inserted.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flow
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            MutableStateFlow(inserted.filter { it.reviewStatus == status })
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            MutableStateFlow(inserted.firstOrNull { it.eventId == eventId })
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            inserted.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = MutableStateFlow(inserted.size)
        override fun getPotholesCount(): Flow<Int> = MutableStateFlow(inserted.count { it.classId == 3 })
        override fun getPendingReviewCount(): Flow<Int> = MutableStateFlow(inserted.size)
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long,
            status: String,
            finalClassId: Int?,
            reviewerClass: String?,
            notes: String?,
            reviewedAt: Long
        ) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) {
            inserted.removeAll { it.eventId == eventId }
        }
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = inserted.toList()
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = inserted.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private val noOpStorage = object : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private fun pothole(left: Float = 100f) =
        RoadDetection(3, "Pothole", 0.92f, left, 100f, left + 100f, 200f, 640, 640)

    private fun crack(left: Float = 350f) =
        RoadDetection(0, "Longitudinal Crack", 0.85f, left, 120f, left + 120f, 260f, 640, 640)

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun processCameraFrame_deduplicatesConsecutiveFramesAndRecapturesAfterInterval() = runTest {
        val eventDao = RecordingEventDao()
        val repo = RoadInspectionRepository(injectedSessionDao = RecordingSessionDao(), injectedEventDao = eventDao, evidenceStorage = noOpStorage)
        val vm = ScanViewModel(StubDetector(), repo, noOpStorage)
        vm.startCameraScan("KA01", "Gate")
        testDispatcher.scheduler.advanceUntilIdle()

        vm.processCameraFrame(listOf(pothole(), crack()), 1_000L, 12.97, 77.59, 10f, null)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, eventDao.inserted.size)
        assertEquals(2, vm.uiState.value.cameraState.totalDetectionsInSession)

        // Consecutive duplicate at +1s must be suppressed
        vm.processCameraFrame(listOf(pothole(), crack()), 2_000L, 12.97, 77.59, 10f, null)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, eventDao.inserted.size)

        // Stationary vehicle re-capture at +10s (11_000L) must accept again
        vm.processCameraFrame(listOf(pothole()), 11_000L, 12.97, 77.59, 10f, null)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(3, eventDao.inserted.size)
        assertNull(eventDao.inserted.first().evidencePath)
        assertNull(eventDao.inserted.first().originalEvidencePath)
    }

    @Test
    fun processCameraFrame_whenDbInsertFails_doesNotCrashScanning() = runTest {
        val eventDao = RecordingEventDao(throwOnInsert = true)
        val repo = RoadInspectionRepository(injectedSessionDao = RecordingSessionDao(), injectedEventDao = eventDao, evidenceStorage = noOpStorage)
        val vm = ScanViewModel(StubDetector(), repo, noOpStorage)
        vm.startCameraScan("KA02", "North")
        testDispatcher.scheduler.advanceUntilIdle()

        vm.processCameraFrame(listOf(pothole()), 1_000L, null, null, null, null)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, eventDao.inserted.size)
        assertEquals(true, vm.uiState.value.cameraState.isScanning)
    }

    @Test
    fun startCameraScan_newSessionResetsDeduplicatorState() = runTest {
        val eventDao = RecordingEventDao()
        val repo = RoadInspectionRepository(injectedSessionDao = RecordingSessionDao(), injectedEventDao = eventDao, evidenceStorage = noOpStorage)
        val vm = ScanViewModel(StubDetector(), repo, noOpStorage)

        vm.startCameraScan("KA03", "Depot A")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.processCameraFrame(listOf(pothole()), 1_000L, null, null, null, null)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, eventDao.inserted.size)

        vm.stopCameraScan("Depot B")
        vm.startCameraScan("KA03", "Depot B")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.processCameraFrame(listOf(pothole()), 1_500L, null, null, null, null)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, eventDao.inserted.size)
    }
}
