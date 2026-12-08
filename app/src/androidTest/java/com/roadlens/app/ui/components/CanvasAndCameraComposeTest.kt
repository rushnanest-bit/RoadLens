package com.roadlens.app.ui.components

import android.graphics.Bitmap
import android.graphics.Paint
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.ComposeSemanticsTestHelper
import com.roadlens.app.ui.theme.RoadLensTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct Composable mounting test for LiveVideoDetectorCanvas with safe URI.
 */
@RunWith(AndroidJUnit4::class)
class CanvasAndCameraComposeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val fakeDetector = object : RoadDefectDetector {
        override fun isModelLoaded(): Boolean = true
        override fun detect(bitmap: Bitmap): DetectionResult =
            DetectionResult(bitmap, emptyList())
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
        override fun close() {}
    }

    @Test
    fun testLiveVideoDetectorCanvas_emptyUriHandledGracefully() {
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    LiveVideoDetectorCanvas(
                        videoUri = Uri.EMPTY,
                        detector = fakeDetector,
                        isPlaying = false,
                        seekToMs = null,
                        onPlaybackStateChanged = { _, _, _ -> },
                        onFrameAnalyzed = { _, _ -> }
                    )
                }
            }
        }
    }

    @Test
    fun testShouldAnalyzeCameraFrame_respectsActiveAndInterval() {
        assertFalse(shouldAnalyzeCameraFrame(isScanningActive = false, nowMs = 5000L, lastAnalyzedMs = 0L))
        assertFalse(shouldAnalyzeCameraFrame(isScanningActive = true, nowMs = 1999L, lastAnalyzedMs = 1000L))
        assertTrue(shouldAnalyzeCameraFrame(isScanningActive = true, nowMs = 2000L, lastAnalyzedMs = 1000L))
        assertTrue(shouldAnalyzeCameraFrame(isScanningActive = true, nowMs = 2500L, lastAnalyzedMs = 1000L))
    }

    @Test
    fun testProcessCameraFrameBitmap_handlesNullRotationAndErrors() {
        var detectorCalls = 0
        val sampleDetections = listOf(
            RoadDetection(3, "Pothole", 0.91f, 10f, 10f, 30f, 30f, 40, 80)
        )
        var capturedSize: Pair<Int, Int>? = null
        val recordingDetector = object : RoadDefectDetector {
            override fun isModelLoaded(): Boolean = true
            override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, sampleDetections)
            override fun detectOnly(bitmap: Bitmap): List<RoadDetection> {
                detectorCalls++
                capturedSize = bitmap.width to bitmap.height
                return sampleDetections
            }
            override fun close() {}
        }

        assertNull(processCameraFrameBitmap(null, 0, recordingDetector))
        assertEquals(0, detectorCalls)

        val unrotated = createBitmap(80, 40)
        val unrotatedResult = processCameraFrameBitmap(unrotated, 0, recordingDetector)
        assertEquals(sampleDetections, unrotatedResult)
        assertEquals(80 to 40, capturedSize)
        assertTrue(unrotated.isRecycled)

        val rotated90 = createBitmap(80, 40)
        val rotatedResult = processCameraFrameBitmap(rotated90, 90, recordingDetector)
        assertEquals(sampleDetections, rotatedResult)
        assertEquals(40 to 80, capturedSize)
        assertTrue(rotated90.isRecycled)

        val rotated180 = createBitmap(80, 40)
        val rotated180Result = processCameraFrameBitmap(rotated180, 180, recordingDetector)
        assertNotNull(rotated180Result)
        assertEquals(80 to 40, capturedSize)
        assertTrue(rotated180.isRecycled)

        val failingDetector = object : RoadDefectDetector {
            override fun isModelLoaded(): Boolean = true
            override fun detect(bitmap: Bitmap): DetectionResult = error("fail")
            override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = throw IllegalStateException("inference error")
            override fun close() {}
        }
        val errorBitmap = createBitmap(64, 64)
        val errorResult = processCameraFrameBitmap(errorBitmap, 0, failingDetector)
        assertNull(errorResult)
        assertTrue(errorBitmap.isRecycled)
    }

    @Test
    fun testDrawCameraScannerDetections_rendersKnownAndFallbackDetections() {
        val detections = listOf(
            RoadDetection(3, "Pothole", 0.94f, 100f, 150f, 300f, 350f, 640, 640),
            RoadDetection(99, "Unknown", 0.72f, 20f, 0f, 120f, 100f, 640, 640)
        )
        var drew = false

        activityRule.scenario.onActivity { activity ->
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK
                textSize = 26f
                isFakeBoldText = true
            }
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            activity.setContent {
                RoadLensTheme {
                    Canvas(modifier = Modifier.size(300.dp)) {
                        drawCameraScannerDetections(detections, textPaint, bgPaint)
                        drew = true
                    }
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(drew)
    }

    @Test
    fun testCameraXLiveScannerView_surfacesCameraUnavailableErrorWithoutCrashing() {
        var capturedError: Throwable? = null
        val failedFuture = object : com.google.common.util.concurrent.ListenableFuture<androidx.camera.lifecycle.ProcessCameraProvider> {
            override fun addListener(listener: Runnable, executor: java.util.concurrent.Executor) {
                executor.execute(listener)
            }
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
            override fun isCancelled(): Boolean = false
            override fun isDone(): Boolean = true
            override fun get(): androidx.camera.lifecycle.ProcessCameraProvider {
                throw java.util.concurrent.ExecutionException(
                    androidx.camera.core.InitializationException(
                        androidx.camera.core.CameraUnavailableException(
                            androidx.camera.core.CameraUnavailableException.CAMERA_UNAVAILABLE_DO_NOT_DISTURB,
                            "Available cameras: 0"
                        )
                    )
                )
            }
            override fun get(timeout: Long, unit: java.util.concurrent.TimeUnit): androidx.camera.lifecycle.ProcessCameraProvider = get()
        }

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                RoadLensTheme {
                    CameraXLiveScannerView(
                        detector = fakeDetector,
                        isScanningActive = true,
                        onFrameAnalyzed = { _, _ -> },
                        onCameraError = { capturedError = it },
                        cameraProviderFutureProvider = { failedFuture }
                    )
                }
            }
        }

        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Available cameras: 0", substring = true))
        assertNotNull(capturedError)
        assertTrue(capturedError is androidx.camera.core.InitializationException)
    }

    @Test
    fun testAnalyzeCameraFrameWithSnapshot_transfersIndependentUprightCopyAndRecyclesRaw() {
        val sampleDetections = listOf(
            RoadDetection(3, "Pothole", 0.91f, 10f, 10f, 30f, 30f, 40, 80)
        )
        val detWithHits = object : RoadDefectDetector {
            override fun isModelLoaded(): Boolean = true
            override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, sampleDetections)
            override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = sampleDetections
            override fun close() {}
        }

        // 1. With detections & captureSnapshot=true: snapshot is non-null, upright (40x80 for 90 deg), not recycled, and raw is recycled
        val raw90 = createBitmap(80, 40)
        val analysisWithHit = analyzeCameraFrameWithSnapshot(raw90, 90, detWithHits, captureSnapshot = true)
        assertNotNull(analysisWithHit)
        assertTrue(raw90.isRecycled)
        assertEquals(40, analysisWithHit!!.imageWidth)
        assertEquals(80, analysisWithHit.imageHeight)
        val snap = analysisWithHit.snapshotBitmap
        assertNotNull(snap)
        assertFalse(snap!!.isRecycled)
        assertEquals(40, snap.width)
        assertEquals(80, snap.height)
        snap.recycle()

        // 2. With empty detections: snapshotBitmap must remain null (do not save every frame)
        val rawEmpty = createBitmap(64, 48)
        val analysisEmpty = analyzeCameraFrameWithSnapshot(rawEmpty, 270, fakeDetector, captureSnapshot = true)
        assertNotNull(analysisEmpty)
        assertTrue(rawEmpty.isRecycled)
        assertEquals(48, analysisEmpty!!.imageWidth)
        assertEquals(64, analysisEmpty.imageHeight)
        assertNull(analysisEmpty.snapshotBitmap)
    }

    @Test
    fun testDrawCameraScannerDetections_withFitCenterAspectMismatch_rendersSafely() {
        val detections = listOf(
            RoadDetection(3, "Pothole", 0.89f, 120f, 80f, 360f, 240f, 480, 640)
        )
        var drew = false
        activityRule.scenario.onActivity { activity ->
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textSize = 24f }
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            activity.setContent {
                RoadLensTheme {
                    Canvas(modifier = Modifier.size(width = 360.dp, height = 220.dp)) {
                        drawCameraScannerDetections(
                            detections = detections,
                            textPaint = textPaint,
                            bgPaint = bgPaint,
                            imageWidth = 480,
                            imageHeight = 640,
                            scaleMode = com.roadlens.app.domain.util.OverlayScaleMode.FIT_CENTER
                        )
                        drew = true
                    }
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertTrue(drew)
    }

    @Test
    fun testCaptureAndAnalyzeCameraFrame_capturesGpsBeforeInferenceAndPreservesDimensionsAndEvidence() {
        var currentLocation: android.location.Location? = android.location.Location("gps").apply {
            latitude = 12.9716
            longitude = 77.5946
            accuracy = 6f
            time = 9_500L
        }
        val frameEntryTime = 10_000L
        val sampleDetections = listOf(RoadDetection(3, "Pothole", 0.92f, 10f, 10f, 30f, 30f, 40, 80))
        val mutatingDetector = object : RoadDefectDetector {
            override fun isModelLoaded(): Boolean = true
            override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, sampleDetections)
            override fun detectOnly(bitmap: Bitmap): List<RoadDetection> {
                // Mutate and replace LocationTracker value mid-inference
                currentLocation?.latitude = 99.0
                currentLocation = android.location.Location("gps").apply {
                    latitude = 13.0500
                    longitude = 77.7200
                    accuracy = 4f
                    time = 12_000L
                }
                return sampleDetections
            }
            override fun close() {}
        }

        val raw90 = createBitmap(80, 40)
        val analysis = captureAndAnalyzeCameraFrame(
            rawBitmapProvider = { raw90 },
            rotationDegrees = 90,
            detector = mutatingDetector,
            captureSnapshot = true
        ) {
            com.roadlens.app.domain.util.GpsQualityHelper.captureFrameSnapshot(currentLocation, frameEntryTime)
        }

        assertNotNull(analysis)
        assertTrue(raw90.isRecycled)
        assertEquals(40, analysis!!.imageWidth)
        assertEquals(80, analysis.imageHeight)
        assertNotNull(analysis.snapshotBitmap)
        assertEquals(40, analysis.snapshotBitmap!!.width)
        assertEquals(80, analysis.snapshotBitmap!!.height)
        analysis.snapshotBitmap!!.recycle()

        val snap = analysis.gpsSnapshot
        assertNotNull(snap)
        assertEquals("GPS", snap!!.locationSource)
        assertEquals(12.9716, snap.latitude!!, 0.00001)
        assertEquals(77.5946, snap.longitude!!, 0.00001)
        assertEquals(9_500L, snap.gpsTimestampMs)
        assertEquals(frameEntryTime, snap.frameEntryTimestampMs)
    }

    @Test
    fun testCameraXLiveScannerView_disposalBeforeFutureCompletes_ignoresLateCompletion() {
        val pendingListeners = mutableListOf<Pair<Runnable, java.util.concurrent.Executor>>()
        var futureError: Throwable? = null
        val pendingFuture = object : com.google.common.util.concurrent.ListenableFuture<androidx.camera.lifecycle.ProcessCameraProvider> {
            override fun addListener(listener: Runnable, executor: java.util.concurrent.Executor) {
                pendingListeners += listener to executor
            }
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
            override fun isCancelled(): Boolean = false
            override fun isDone(): Boolean = futureError != null
            override fun get(): androidx.camera.lifecycle.ProcessCameraProvider {
                throw java.util.concurrent.ExecutionException(futureError ?: IllegalStateException("pending"))
            }
            override fun get(timeout: Long, unit: java.util.concurrent.TimeUnit): androidx.camera.lifecycle.ProcessCameraProvider = get()
        }

        val showScanner = mutableStateOf(true)
        var capturedError: Throwable? = null

        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val visible by showScanner
                RoadLensTheme {
                    if (visible) {
                        CameraXLiveScannerView(
                            detector = fakeDetector,
                            isScanningActive = true,
                            onCameraError = { capturedError = it },
                            cameraProviderFutureProvider = { pendingFuture }
                        )
                    } else {
                        androidx.compose.material3.Text("Scanner Disposed")
                    }
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertEquals(1, pendingListeners.size)

        // Dispose CameraXLiveScannerView before cameraProviderFuture completes
        activityRule.scenario.onActivity {
            showScanner.value = false
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Scanner Disposed"))

        // Complete the future after disposal -> listener must ignore it without invoking onCameraError
        futureError = IllegalStateException("late provider completion")
        activityRule.scenario.onActivity {
            val (listener, executor) = pendingListeners.single()
            executor.execute(listener)
        }
        ComposeSemanticsTestHelper.waitForIdle()
        assertNull(capturedError)
    }

    @Test
    fun testCameraXLiveScannerView_realCameraProviderAttachAndDispose_doesNotCrash() {
        val showScanner = mutableStateOf(true)
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val visible by showScanner
                RoadLensTheme {
                    if (visible) {
                        CameraXLiveScannerView(
                            detector = fakeDetector,
                            isScanningActive = true
                        )
                    } else {
                        androidx.compose.material3.Text("Real Scanner Disposed")
                    }
                }
            }
        }
        ComposeSemanticsTestHelper.waitForIdle()
        Thread.sleep(300L)
        activityRule.scenario.onActivity {
            showScanner.value = false
        }
        assertTrue(ComposeSemanticsTestHelper.waitUntilText(activityRule, "Real Scanner Disposed"))
    }
}
