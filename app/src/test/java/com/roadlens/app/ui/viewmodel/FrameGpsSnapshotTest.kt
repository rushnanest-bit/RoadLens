package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.GpsQualityHelper
import com.roadlens.app.ui.components.captureAndAnalyzeCameraFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Deterministic unit tests for frame-entry GPS snapshot capture, inference isolation,
 * UNLOCATED gating (missing/stale/inaccurate), and evidence/timestamp association.
 * Strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FrameGpsSnapshotTest {

    private val testDispatcher = StandardTestDispatcher()

    private class StubDetector : RoadDefectDetector {
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun close() = Unit
    }

    private fun pothole(left: Float = 80f) =
        RoadDetection(3, "Pothole", 0.92f, left, 80f, left + 100f, 180f, 480, 640)

    private fun newVm(
        eventDao: FakeReviewEventDao = FakeReviewEventDao(),
        storage: EvidenceStorage? = null
    ): ScanViewModel {
        val repo = RoadInspectionRepository(
            injectedSessionDao = FakeReviewSessionDao(),
            injectedEventDao = eventDao,
            evidenceStorage = storage
        )
        return ScanViewModel(StubDetector(), repo, storage)
    }

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun snapshotCapturedBeforeInference_ignoresGpsChangesDuringInference() = runTest {
        val eventDao = FakeReviewEventDao()
        val vm = newVm(eventDao)
        vm.startCameraScan("KA01", "Gate")
        testDispatcher.scheduler.advanceUntilIdle()

        var liveLat = 12.9716
        var liveLon = 77.5946
        var liveGpsTime = 9_500L
        val frameEntryTime = 10_000L

        // captureAndAnalyzeCameraFrame evaluates gpsSnapshotProvider BEFORE detector/bitmap work
        val capturedOrder = mutableListOf<String>()
        captureAndAnalyzeCameraFrame(
            rawBitmapProvider = { capturedOrder.add("bitmap"); null },
            rotationDegrees = 0,
            detector = StubDetector(),
            captureSnapshot = false
        ) {
            capturedOrder.add("gps")
            GpsQualityHelper.captureFrameSnapshot(liveLat, liveLon, 6f, liveGpsTime, frameEntryTime)
        }
        assertEquals(listOf("gps", "bitmap"), capturedOrder)

        val frameSnapshot = GpsQualityHelper.captureFrameSnapshot(liveLat, liveLon, 6f, liveGpsTime, frameEntryTime)
        // Simulate GPS moving significantly during YOLO inference
        liveLat = 13.0500
        liveLon = 77.7200
        liveGpsTime = 11_200L

        vm.processCameraFrame(listOf(pothole()), timestampMs = frameEntryTime, gpsSnapshot = frameSnapshot)
        testDispatcher.scheduler.advanceUntilIdle()

        val saved = eventDao.eventsFlow.value.single()
        assertEquals("GPS", saved.locationSource)
        assertEquals(12.9716, saved.latitude!!, 0.00001)
        assertEquals(77.5946, saved.longitude!!, 0.00001)
        assertEquals(frameEntryTime, saved.capturedAt)
    }

    @Test
    fun multipleFrames_retainIndependentSnapshots() = runTest {
        val eventDao = FakeReviewEventDao()
        val vm = newVm(eventDao)
        vm.startCameraScan("KA01", "Hub")
        testDispatcher.scheduler.advanceUntilIdle()

        val snap1 = GpsQualityHelper.captureFrameSnapshot(12.9716, 77.5946, 5f, 9_800L, 10_000L)
        val snap2 = GpsQualityHelper.captureFrameSnapshot(12.9820, 77.6100, 7f, 20_800L, 21_000L)

        vm.processCameraFrame(listOf(pothole(left = 50f)), 10_000L, gpsSnapshot = snap1)
        vm.processCameraFrame(listOf(pothole(left = 250f)), 21_000L, gpsSnapshot = snap2)
        testDispatcher.scheduler.advanceUntilIdle()

        val events = eventDao.eventsFlow.value
        assertEquals(2, events.size)
        assertEquals(12.9716, events[0].latitude!!, 0.00001)
        assertEquals(77.5946, events[0].longitude!!, 0.00001)
        assertEquals(10_000L, events[0].capturedAt)
        assertEquals(12.9820, events[1].latitude!!, 0.00001)
        assertEquals(77.6100, events[1].longitude!!, 0.00001)
        assertEquals(21_000L, events[1].capturedAt)
    }

    @Test
    fun missingStaleAndInaccurateSnapshots_persistUnlocatedWithNullCoordinates() = runTest {
        val eventDao = FakeReviewEventDao()
        val vm = newVm(eventDao)
        vm.startCameraScan("KA01", "Hub")
        testDispatcher.scheduler.advanceUntilIdle()

        val missing = GpsQualityHelper.captureFrameSnapshot(null, null, null, null, 1_000L)
        val stale = GpsQualityHelper.captureFrameSnapshot(12.9716, 77.5946, 5f, 1_000L, 12_000L)
        val inaccurate = GpsQualityHelper.captureFrameSnapshot(12.9716, 77.5946, 26f, 23_000L, 23_000L)

        assertFalse(missing.isValidGps)
        assertTrue(stale.isStale && !stale.isValidGps)
        assertFalse(inaccurate.isValidGps)

        vm.processCameraFrame(listOf(pothole(left = 40f)), 1_000L, gpsSnapshot = missing)
        vm.processCameraFrame(listOf(pothole(left = 180f)), 12_000L, gpsSnapshot = stale)
        vm.processCameraFrame(listOf(pothole(left = 320f)), 23_000L, gpsSnapshot = inaccurate)
        testDispatcher.scheduler.advanceUntilIdle()

        val events = eventDao.eventsFlow.value
        assertEquals(3, events.size)
        events.forEach { ev ->
            assertEquals("UNLOCATED", ev.locationSource)
            assertNull(ev.latitude)
            assertNull(ev.longitude)
        }
    }

    @Test
    fun newerValidFixDuringInference_doesNotReplaceInvalidFrameEntrySnapshot() = runTest {
        val eventDao = FakeReviewEventDao()
        val vm = newVm(eventDao)
        vm.startCameraScan("KA01", "Hub")
        testDispatcher.scheduler.advanceUntilIdle()

        // Frame entered with poor accuracy (40m) -> UNLOCATED snapshot
        val invalidSnapshot = GpsQualityHelper.captureFrameSnapshot(12.9716, 77.5946, 40f, 9_500L, 10_000L)
        // Even if newer valid lat/lon are present in fallback args or updated later, invalid snapshot wins
        vm.processCameraFrame(
            detections = listOf(pothole()),
            timestampMs = 10_000L,
            lat = 12.9999,
            lon = 77.7000,
            accuracy = 4f,
            gpsTimestampMs = 10_500L,
            gpsSnapshot = invalidSnapshot
        )
        testDispatcher.scheduler.advanceUntilIdle()

        val saved = eventDao.eventsFlow.value.single()
        assertEquals("UNLOCATED", saved.locationSource)
        assertNull(saved.latitude)
        assertNull(saved.longitude)
    }

    @Test
    fun frameEntryAgeEvaluatedAgainstFrameTime_notInferenceCompletionTime_andDimensionsPreserved() = runTest {
        val eventDao = FakeReviewEventDao()
        val storage = object : EvidenceStorage {
            override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? =
                EvidencePaths("ann_$timestampMs.jpg", "orig_$timestampMs.jpg")
            override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
            override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
        }
        val vm = newVm(eventDao, storage)
        vm.startCameraScan("KA01", "Hub")
        testDispatcher.scheduler.advanceUntilIdle()

        // Fix age at frame entry = 10_000 - 2_000 = 8_000ms (valid <= 10s), even if persisted much later
        val snap = FrameGpsSnapshot(
            latitude = 12.9716,
            longitude = 77.5946,
            accuracyM = 8f,
            gpsTimestampMs = 2_000L,
            frameEntryTimestampMs = 10_000L,
            locationSource = "GPS",
            isStale = false
        )
        vm.processCameraFrame(listOf(pothole()), timestampMs = 25_000L, gpsSnapshot = snap)
        testDispatcher.scheduler.advanceUntilIdle()

        val saved = eventDao.eventsFlow.value.single()
        assertEquals("GPS", saved.locationSource)
        assertEquals(10_000L, saved.capturedAt)
        assertEquals(480, saved.imageWidth)
        assertEquals(640, saved.imageHeight)
    }
}
