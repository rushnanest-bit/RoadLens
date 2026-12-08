package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end ViewModel tests for P1.1 pause/resume distance baseline reset and telemetry retention.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanViewModelPauseResumeTelemetryTest {

    private val testDispatcher = StandardTestDispatcher()

    private class StubDetector : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
        override fun close() = Unit
    }

    private lateinit var viewModel: ScanViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        viewModel = ScanViewModel(StubDetector())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun validSnapshot(lat: Double, lon: Double, tsMs: Long, nanos: Long, acc: Float = 5f) =
        FrameGpsSnapshot(lat, lon, acc, tsMs, tsMs, "GPS", isStale = false, gpsElapsedRealtimeNanos = nanos, frameEntryElapsedRealtimeNanos = nanos)

    @Test
    fun pauseAndResume_excludesPausedTravel_andEstablishesFreshBaseline() = runTest {
        viewModel.startCameraScan(vehicleLabel = "KA-01-AB-1234", startLocation = "Depot")
        testDispatcher.scheduler.advanceUntilIdle()

        // Active segment 1 (~22.2m)
        viewModel.recordLiveLocation(12.9716, 77.5946, 5f, 10_000L, 10_000L, 10_000_000_000L, 10_000_000_000L)
        viewModel.processCameraFrame(emptyList(), 12_000L, gpsSnapshot = validSnapshot(12.9718, 77.5946, 12_000L, 12_000_000_000L))
        testDispatcher.scheduler.advanceUntilIdle()
        val distAfterSeg1 = viewModel.uiState.value.cameraState.distanceM
        assertTrue(distAfterSeg1 in 20f..25f)
        assertEquals(2, viewModel.uiState.value.cameraState.validGpsFixCount)
        assertEquals(1, viewModel.uiState.value.cameraState.totalAnalyzedFrames)

        // Pause: movement & frames while paused must contribute zero distance or counts
        viewModel.pauseCameraScan()
        viewModel.recordLiveLocation(12.9760, 77.5946, 5f, 15_000L, 15_000L, 15_000_000_000L, 15_000_000_000L)
        viewModel.processCameraFrame(emptyList(), 16_000L, gpsSnapshot = validSnapshot(12.9770, 77.5946, 16_000L, 16_000_000_000L))
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(distAfterSeg1, viewModel.uiState.value.cameraState.distanceM, 0.01f)
        assertEquals(2, viewModel.uiState.value.cameraState.validGpsFixCount)
        assertEquals(1, viewModel.uiState.value.cameraState.totalAnalyzedFrames)

        // Resume: counts/distance preserved; first valid fix (~1km away) becomes baseline with 0 distance added
        viewModel.resumeCameraScan()
        assertEquals(distAfterSeg1, viewModel.uiState.value.cameraState.distanceM, 0.01f)
        assertEquals(2, viewModel.uiState.value.cameraState.validGpsFixCount)
        assertEquals(1, viewModel.uiState.value.cameraState.totalAnalyzedFrames)

        // Invalid & stale fixes right after resume must not become baseline
        viewModel.recordLiveLocation(12.9800, 77.5946, 40f, 20_000L, 20_000L, 20_000_000_000L, 20_000_000_000L)
        viewModel.recordLiveLocation(12.9805, 77.5946, 5f, 21_000L, 21_000L, 5_000_000_000L, 21_000_000_000L)
        assertEquals(2, viewModel.uiState.value.cameraState.validGpsFixCount)

        // First valid fix after resume sets baseline (0 added), second accumulates segment 2 (~22.2m)
        viewModel.recordLiveLocation(12.9810, 77.5946, 5f, 25_000L, 25_000L, 25_000_000_000L, 25_000_000_000L)
        assertEquals(distAfterSeg1, viewModel.uiState.value.cameraState.distanceM, 0.01f)
        assertEquals(3, viewModel.uiState.value.cameraState.validGpsFixCount)

        viewModel.processCameraFrame(emptyList(), 27_000L, gpsSnapshot = validSnapshot(12.9812, 77.5946, 27_000L, 27_000_000_000L))
        testDispatcher.scheduler.advanceUntilIdle()
        val distAfterSeg2 = viewModel.uiState.value.cameraState.distanceM
        assertTrue(distAfterSeg2 in (distAfterSeg1 + 20f)..(distAfterSeg1 + 25f))
        assertEquals(4, viewModel.uiState.value.cameraState.validGpsFixCount)
        assertEquals(2, viewModel.uiState.value.cameraState.totalAnalyzedFrames)

        viewModel.stopCameraScan("Hub")
        testDispatcher.scheduler.advanceUntilIdle()
        val summary = viewModel.uiState.value.cameraState.completedSummary!!
        assertEquals(distAfterSeg2, summary.distanceM, 0.01f)
        assertEquals(4, summary.validGpsFixCount)
        assertEquals(2, summary.totalAnalyzedFrames)
    }

    @Test
    fun repeatedPauseResumeCycles_andDuplicatePrePauseFix_accumulateOnlyActiveSegments() = runTest {
        viewModel.startCameraScan()
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.recordLiveLocation(12.9716, 77.5946, 5f, 10_000L, 10_000L, 10_000_000_000L, 10_000_000_000L)
        viewModel.recordLiveLocation(12.9718, 77.5946, 5f, 12_000L, 12_000L, 12_000_000_000L, 12_000_000_000L)
        val seg1 = viewModel.uiState.value.cameraState.distanceM

        // Cycle 1
        viewModel.pauseCameraScan()
        viewModel.resumeCameraScan()
        // Re-emitted duplicate pre-pause fix must be deduplicated
        viewModel.recordLiveLocation(12.9718, 77.5946, 5f, 12_000L, 14_000L, 12_000_000_000L, 14_000_000_000L)
        assertEquals(2, viewModel.uiState.value.cameraState.validGpsFixCount)

        viewModel.recordLiveLocation(12.9750, 77.5946, 5f, 16_000L, 16_000L, 16_000_000_000L, 16_000_000_000L)
        viewModel.recordLiveLocation(12.9752, 77.5946, 5f, 18_000L, 18_000L, 18_000_000_000L, 18_000_000_000L)
        val seg2 = viewModel.uiState.value.cameraState.distanceM
        assertTrue(seg2 in (seg1 + 20f)..(seg1 + 25f))

        // Cycle 2
        viewModel.pauseCameraScan()
        viewModel.resumeCameraScan()
        viewModel.recordLiveLocation(12.9820, 77.5946, 5f, 25_000L, 25_000L, 25_000_000_000L, 25_000_000_000L)
        assertEquals(seg2, viewModel.uiState.value.cameraState.distanceM, 0.01f)
        viewModel.recordLiveLocation(12.9822, 77.5946, 5f, 27_000L, 27_000L, 27_000_000_000L, 27_000_000_000L)
        val seg3 = viewModel.uiState.value.cameraState.distanceM
        assertTrue(seg3 in (seg2 + 20f)..(seg2 + 25f))
        assertEquals(6, viewModel.uiState.value.cameraState.validGpsFixCount)
    }
}
