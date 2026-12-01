package com.roadlens.app.ai

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.YoloConstants.INPUT_SIZE
import com.roadlens.app.domain.model.RoadDetection
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests for YOLO preprocessing, ONNX inference, and Canvas annotation drawing.
 * Runs on real Android Runtime with native Skia graphics and ONNX JNI.
 */
@RunWith(AndroidJUnit4::class)
class YoloPipelineInstrumentedTest {

    private lateinit var context: Context
    private lateinit var preprocessor: YoloPreprocessor
    private lateinit var annotationDrawer: YoloAnnotationDrawer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        preprocessor = YoloPreprocessor()
        annotationDrawer = YoloAnnotationDrawer()
    }

    @Test
    fun testPreprocessor_withValidBitmap_returnsNormalizedNCHWFloats() {
        val bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        val inputFloats = preprocessor.preprocessZeroAlloc(bitmap)

        assertNotNull(inputFloats)
        val expectedSize = 3 * INPUT_SIZE * INPUT_SIZE
        assertEquals(expectedSize, inputFloats.size)

        // Verify values are bounded within [0.0, 1.0]
        var nonZeroFound = false
        for (f in inputFloats) {
            assertTrue("Value $f should be >= 0.0", f >= 0.0f)
            assertTrue("Value $f should be <= 1.0", f <= 1.0f)
            if (f > 0.0f) nonZeroFound = true
        }
        assertTrue("Letterbox padding should produce normalized non-zero floats (approx 114/255)", nonZeroFound)
    }

    @Test
    fun testAnnotationDrawer_withDetections_producesAnnotatedBitmap() {
        val original = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        val detections = listOf(
            RoadDetection(
                classIndex = 3,
                className = "Pothole",
                confidence = 0.94f,
                left = 100f,
                top = 150f,
                right = 300f,
                bottom = 350f
            ),
            RoadDetection(
                classIndex = 1,
                className = "Longitudinal Crack",
                confidence = 0.82f,
                left = 400f,
                top = 200f,
                right = 550f,
                bottom = 450f
            ),
            RoadDetection(
                classIndex = 99, // Fallback color branch
                className = "Unknown Hazard",
                confidence = 0.65f,
                left = 50f,
                top = 50f,
                right = 120f,
                bottom = 120f
            )
        )

        val annotated = annotationDrawer.drawDetections(original, detections)

        assertNotNull(annotated)
        assertTrue("Annotated bitmap must be mutable", annotated.isMutable)
        assertEquals(800, annotated.width)
        assertEquals(600, annotated.height)
    }

    @Test
    fun testOnnxYoloDetector_initializationAndDetection() {
        val detector = OnnxYoloDetector(context)
        val isLoaded = detector.isModelLoaded()

        if (isLoaded) {
            val testBitmap = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888)
            val detectOnlyResult = detector.detectOnly(testBitmap)
            assertNotNull(detectOnlyResult)

            val fullResult = detector.detect(testBitmap)
            assertNotNull(fullResult)
            assertNotNull(fullResult.annotatedBitmap)
            assertNotNull(fullResult.detections)
        }
        detector.close()
    }

    @Test
    fun testYoloModelInspector_lifecycleAndReport() {
        val inspector = YoloModelInspector(context)

        var threwBeforeLoad = false
        try {
            inspector.inspectModel()
        } catch (_: IllegalStateException) {
            threwBeforeLoad = true
        }
        assertTrue(threwBeforeLoad)

        inspector.loadModel()
        val report = inspector.inspectModel()
        assertTrue(report.contains("YOLO MODEL INFORMATION"))
        assertTrue(report.contains("INPUT TENSORS"))
        assertTrue(report.contains("OUTPUT TENSORS"))
        assertTrue(report.contains("Name:"))
        assertTrue(report.contains("Shape:"))
        assertTrue(report.contains("Type:"))

        inspector.close()
        var threwAfterClose = false
        try {
            inspector.inspectModel()
        } catch (_: IllegalStateException) {
            threwAfterClose = true
        }
        assertTrue(threwAfterClose)
    }
}
