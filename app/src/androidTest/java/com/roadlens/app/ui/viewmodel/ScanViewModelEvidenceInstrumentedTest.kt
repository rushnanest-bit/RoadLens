package com.roadlens.app.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.data.storage.LocalEvidenceStorage
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented tests verifying real Bitmap single-recycle ownership, partial storage failure,
 * DB insertion failure cleanup, coroutine cancellation cleanup, and multi-defect shared evidence.
 */
@RunWith(AndroidJUnit4::class)
class ScanViewModelEvidenceInstrumentedTest {

    private lateinit var context: Context
    private lateinit var rootDir: File
    private lateinit var db: RoadLensDatabase
    private lateinit var viewModelStore: ViewModelStore

    private val stubDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun close() = Unit
    }

    private fun pothole(left: Float = 80f) =
        RoadDetection(3, "Pothole", 0.94f, left, 80f, left + 100f, 180f, 640, 480)

    private fun crack(left: Float = 300f) =
        RoadDetection(0, "Longitudinal Crack", 0.87f, left, 90f, left + 120f, 220f, 640, 480)

    private fun createTrackedViewModel(repo: RoadInspectionRepository, storage: EvidenceStorage): ScanViewModel {
        val vm = ScanViewModel(stubDetector, repo, storage)
        viewModelStore.put("svm_${System.nanoTime()}", vm)
        return vm
    }

    private suspend fun awaitActiveSessionId(vm: ScanViewModel): String {
        repeat(100) {
            vm.uiState.value.cameraState.activeSessionId?.let { return it }
            delay(25)
        }
        error("Timed out waiting for activeSessionId")
    }

    private suspend fun awaitEvents(sessionId: String, expectedCount: Int): List<DetectionEventEntity> {
        repeat(100) {
            val events = db.detectionEventDao().getEventsForSessionOnce(sessionId)
            if (events.size >= expectedCount) return events
            delay(25)
        }
        return db.detectionEventDao().getEventsForSessionOnce(sessionId)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        rootDir = File(context.cacheDir, "svm_evidence_${System.nanoTime()}").apply { mkdirs() }
        viewModelStore = ViewModelStore()
        db = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        db.close()
        rootDir.deleteRecursively()
    }

    @Test
    fun multipleDefectsInOneFrame_persistSharedEvidenceAndRecycleBitmapOnce() = runBlocking {
        val storage = LocalEvidenceStorage(rootDir = rootDir, ioDispatcher = Dispatchers.IO)
        val repo = RoadInspectionRepository(db, evidenceStorage = storage)
        val vm = createTrackedViewModel(repo, storage)

        vm.startCameraScan("KA-99-AA-1111", "Hub")
        val sid = awaitActiveSessionId(vm)

        val frame = createBitmap(64, 48)
        vm.processCameraFrame(listOf(pothole(), crack()), 5_000L, 12.9716, 77.5946, 8f, frame, gpsTimestampMs = 4_500L)

        val events = awaitEvents(sid, 2)
        repeat(40) { if (!frame.isRecycled) delay(25) }

        assertTrue(frame.isRecycled)
        assertEquals(2, events.size)
        assertEquals("GPS", events[0].locationSource)
        assertNotNull(events[0].evidencePath)
        assertNotNull(events[0].originalEvidencePath)
        assertEquals(events[0].evidencePath, events[1].evidencePath)
        assertEquals(events[0].originalEvidencePath, events[1].originalEvidencePath)
        assertTrue(File(events[0].evidencePath!!).exists())
        assertTrue(File(events[0].originalEvidencePath!!).exists())
    }

    @Test
    fun pausedOrDuplicateFrame_recyclesBitmapImmediatelyWithoutSavingFiles() = runBlocking {
        val storage = LocalEvidenceStorage(rootDir = rootDir, ioDispatcher = Dispatchers.IO)
        val repo = RoadInspectionRepository(db, evidenceStorage = storage)
        val vm = createTrackedViewModel(repo, storage)

        val inactiveFrame = createBitmap(32, 32)
        vm.processCameraFrame(listOf(pothole()), 1_000L, null, null, null, inactiveFrame)
        assertTrue(inactiveFrame.isRecycled)

        vm.startCameraScan("KA-01", "Depot")
        val sid = awaitActiveSessionId(vm)

        val acceptedFrame = createBitmap(32, 32)
        vm.processCameraFrame(listOf(pothole()), 2_000L, null, null, null, acceptedFrame)
        awaitEvents(sid, 1)
        repeat(40) { if (!acceptedFrame.isRecycled) delay(25) }
        assertTrue(acceptedFrame.isRecycled)

        val dupFrame = createBitmap(32, 32)
        vm.processCameraFrame(listOf(pothole()), 3_000L, null, null, null, dupFrame)
        assertTrue(dupFrame.isRecycled)

        // Already-recycled bitmap does not throw and still persists detection with null paths
        vm.processCameraFrame(listOf(pothole(left = 400f)), 3_500L, null, null, null, dupFrame)
        val events = awaitEvents(sid, 2)
        assertEquals(2, events.size)
        assertNull(events[1].evidencePath)
        assertNull(events[1].originalEvidencePath)
    }

    @Test
    fun partialStorageFailure_persistsDetectionWithNullPathsAndRecyclesBitmap() = runBlocking {
        val failingStorage = object : EvidenceStorage {
            override suspend fun saveDetectionEvidence(
                sessionId: String,
                frameBitmap: Bitmap,
                detections: List<RoadDetection>,
                timestampMs: Long
            ): EvidencePaths? = null
            override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
            override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
        }
        val repo = RoadInspectionRepository(db, evidenceStorage = failingStorage)
        val vm = createTrackedViewModel(repo, failingStorage)

        vm.startCameraScan("KA-02", "North")
        val sid = awaitActiveSessionId(vm)

        val frame = createBitmap(48, 48)
        vm.processCameraFrame(listOf(pothole()), 6_000L, null, null, null, frame)

        val events = awaitEvents(sid, 1)
        repeat(40) { if (!frame.isRecycled) delay(25) }

        assertTrue(frame.isRecycled)
        assertEquals(1, events.size)
        assertNull(events[0].evidencePath)
        assertNull(events[0].originalEvidencePath)
    }

    @Test
    fun dbInsertionFailure_cleansUpSavedEvidenceFilesAndRecyclesBitmap() = runBlocking {
        val storage = LocalEvidenceStorage(rootDir = rootDir, ioDispatcher = Dispatchers.Unconfined)
        val failingEventDao = object : DetectionEventDao {
            override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
            override suspend fun insertEvents(events: List<DetectionEventEntity>) {
                throw IllegalStateException("DB disk full")
            }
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
            override suspend fun updateReviewDetails(
                eventId: Long,
                status: String,
                finalClassId: Int?,
                reviewerClass: String?,
                notes: String?,
                reviewedAt: Long
            ) = Unit
            override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
            override suspend fun deleteEventById(eventId: Long) = Unit
            override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = emptyList()
            override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
            override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
            override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
        }
        val repo = RoadInspectionRepository(injectedSessionDao = db.scanSessionDao(), injectedEventDao = failingEventDao, evidenceStorage = storage)
        val coordinator = LiveEvidenceCoordinator(repo, storage)

        val frame = createBitmap(48, 48)
        var recycleCount = 0
        coordinator.persistAcceptedEvidence(
            sessionId = "sess-dbfail",
            accepted = listOf(pothole()),
            timestampMs = 7_000L,
            latitude = null,
            longitude = null,
            accuracy = null,
            frameBitmap = frame
        ) {
            recycleCount++
            if (!frame.isRecycled) frame.recycle()
        }

        assertEquals(1, recycleCount)
        assertTrue(frame.isRecycled)
        assertTrue(File(rootDir, "sess-dbfail").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun coordinatorCancellation_deletesSavedFilesAndRecyclesBitmapOnce() = runBlocking {
        val storage = LocalEvidenceStorage(rootDir = rootDir, ioDispatcher = Dispatchers.Unconfined)
        val dbInsertStarted = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val blockingEventDao = object : DetectionEventDao {
            override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
            override suspend fun insertEvents(events: List<DetectionEventEntity>) {
                dbInsertStarted.complete(Unit)
                gate.await()
            }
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
            override suspend fun updateReviewDetails(
                eventId: Long,
                status: String,
                finalClassId: Int?,
                reviewerClass: String?,
                notes: String?,
                reviewedAt: Long
            ) = Unit
            override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
            override suspend fun deleteEventById(eventId: Long) = Unit
            override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = emptyList()
            override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = emptyList()
            override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
            override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
        }
        val repo = RoadInspectionRepository(injectedSessionDao = db.scanSessionDao(), injectedEventDao = blockingEventDao, evidenceStorage = storage)
        val coordinator = LiveEvidenceCoordinator(repo, storage)

        val frame = createBitmap(48, 48)
        var recycleCount = 0
        var caughtCancel = false

        val job = launch {
            try {
                coordinator.persistAcceptedEvidence(
                    sessionId = "sess-cancel-coord",
                    accepted = listOf(pothole()),
                    timestampMs = 8_000L,
                    latitude = null,
                    longitude = null,
                    accuracy = null,
                    frameBitmap = frame
                ) {
                    recycleCount++
                    if (!frame.isRecycled) frame.recycle()
                }
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        dbInsertStarted.await()
        assertFalse(File(rootDir, "sess-cancel-coord").listFiles().orEmpty().isEmpty())
        job.cancel()
        job.join()

        assertTrue(caughtCancel)
        assertEquals(1, recycleCount)
        assertTrue(frame.isRecycled)
        assertTrue(File(rootDir, "sess-cancel-coord").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun frameEntryGpsSnapshot_persistsOriginalLocationAndEvidenceAfterLaterGpsChange() = runBlocking {
        val storage = LocalEvidenceStorage(rootDir = rootDir, ioDispatcher = Dispatchers.IO)
        val repo = RoadInspectionRepository(db, evidenceStorage = storage)
        val vm = createTrackedViewModel(repo, storage)

        vm.startCameraScan("KA-77-ZZ-0001", "Gate")
        val sid = awaitActiveSessionId(vm)

        val loc = android.location.Location("gps").apply {
            latitude = 12.9716
            longitude = 77.5946
            accuracy = 7f
            time = 4_800L
        }
        val frameEntryTs = 5_000L
        val snapshot = com.roadlens.app.domain.util.GpsQualityHelper.captureFrameSnapshot(loc, frameEntryTs)
        // Mutate original Location object after snapshot capture
        loc.latitude = 13.5000
        loc.longitude = 78.5000
        loc.time = 8_000L

        val frame = createBitmap(64, 48)
        vm.processCameraFrame(listOf(pothole(), crack()), frameEntryTs, frameBitmap = frame, gpsSnapshot = snapshot)

        val events = awaitEvents(sid, 2)
        repeat(40) { if (!frame.isRecycled) delay(25) }

        assertTrue(frame.isRecycled)
        assertEquals(2, events.size)
        events.forEach { ev ->
            assertEquals("GPS", ev.locationSource)
            assertEquals(12.9716, ev.latitude!!, 0.00001)
            assertEquals(77.5946, ev.longitude!!, 0.00001)
            assertEquals(frameEntryTs, ev.capturedAt)
            assertNotNull(ev.evidencePath)
            assertTrue(File(ev.evidencePath!!).exists())
        }
    }
}
