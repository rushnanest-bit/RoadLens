package com.roadlens.app.ai

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.ValueInfo
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.ai.YoloConstants.CANDIDATE_COUNT
import com.roadlens.app.ai.YoloConstants.CLASS_COUNT
import com.roadlens.app.ai.YoloConstants.INPUT_SIZE
import com.roadlens.app.domain.model.RoadDetection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.DoubleBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Instrumented tests for YOLO preprocessing, ONNX tensor validation, inference equivalence,
 * and Canvas annotation drawing. Runs on real Android Runtime with Skia graphics and ONNX JNI.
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
        val bitmap = createBitmap(1280, 720)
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
        val original = createBitmap(800, 600)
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
        assertTrue("yolo11n.onnx must load in assets", isLoaded)

        val testBitmap = createBitmap(640, 640)
        val detectOnlyResult = detector.detectOnly(testBitmap)
        assertNotNull(detectOnlyResult)

        val fullResult = detector.detect(testBitmap)
        assertNotNull(fullResult)
        assertNotNull(fullResult.annotatedBitmap)
        assertNotNull(fullResult.detections)
        detector.close()
        org.junit.Assert.assertFalse(detector.isModelLoaded())
    }

    @Test
    fun testOnnxYoloDetector_closeAndConcurrentInferenceAreThreadSafe() {
        val detector = OnnxYoloDetector(context)
        val bitmap = createBitmap(640, 640)
        try {
            assertTrue(detector.isModelLoaded())
            val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                val startGate = java.util.concurrent.CountDownLatch(1)
                val inferenceFuture = executor.submit<List<RoadDetection>> {
                    startGate.await()
                    detector.detectOnly(bitmap)
                }
                val closeFuture = executor.submit {
                    startGate.await()
                    detector.close()
                    detector.close()
                }
                startGate.countDown()
                assertNotNull(inferenceFuture.get(15, java.util.concurrent.TimeUnit.SECONDS))
                closeFuture.get(15, java.util.concurrent.TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }

            org.junit.Assert.assertFalse(detector.isModelLoaded())
            assertTrue(detector.detectOnly(bitmap).isEmpty())
            val postCloseResult = detector.detect(bitmap)
            assertTrue(postCloseResult.detections.isEmpty())
            postCloseResult.annotatedBitmap.recycle()
        } finally {
            detector.close()
            bitmap.recycle()
        }
    }

    @Test
    fun testOnnxOutputValidation_rejectsUnexpectedTypesAndInvalidShapes() {
        val env = OrtEnvironment.getEnvironment()
        val destination = FloatArray(OnnxYoloDetector.EXPECTED_PREDICTION_COUNT)

        // 1. Non-OnnxTensor OnnxValue
        val fakeMapValue = object : OnnxValue {
            override fun getType(): OnnxValue.OnnxValueType = OnnxValue.OnnxValueType.ONNX_TYPE_SEQUENCE
            override fun getValue(): Any = emptyList<Any>()
            override fun getInfo(): ValueInfo = throw UnsupportedOperationException()
            override fun isClosed(): Boolean = false
            override fun close() = Unit
        }
        assertThrows(IllegalStateException::class.java) {
            OnnxYoloDetector.extractPredictions(fakeMapValue, destination)
        }

        // 2. Unexpected element types (INT32, DOUBLE)
        val intTensor = OnnxTensor.createTensor(
            env,
            IntBuffer.wrap(IntArray(OnnxYoloDetector.EXPECTED_PREDICTION_COUNT)),
            longArrayOf(1L, OnnxYoloDetector.CHANNEL_COUNT.toLong(), CANDIDATE_COUNT.toLong())
        )
        intTensor.use {
            val ex = assertThrows(IllegalStateException::class.java) {
                OnnxYoloDetector.extractPredictions(it, destination)
            }
            assertTrue(ex.message?.contains("FLOAT") == true)
        }

        val doubleTensor = OnnxTensor.createTensor(
            env,
            DoubleBuffer.wrap(DoubleArray(OnnxYoloDetector.EXPECTED_PREDICTION_COUNT)),
            longArrayOf(1L, OnnxYoloDetector.CHANNEL_COUNT.toLong(), CANDIDATE_COUNT.toLong())
        )
        doubleTensor.use {
            val ex = assertThrows(IllegalStateException::class.java) {
                OnnxYoloDetector.extractPredictions(it, destination)
            }
            assertTrue(ex.message?.contains("DOUBLE") == true)
        }

        // 3. Invalid tensor shapes (wrong candidate count, wrong batch, wrong rank, transposed layout)
        val invalidShapes = listOf(
            longArrayOf(1L, OnnxYoloDetector.CHANNEL_COUNT.toLong(), 100L) to (OnnxYoloDetector.CHANNEL_COUNT * 100),
            longArrayOf(2L, OnnxYoloDetector.CHANNEL_COUNT.toLong(), CANDIDATE_COUNT.toLong()) to (2 * OnnxYoloDetector.EXPECTED_PREDICTION_COUNT),
            longArrayOf(OnnxYoloDetector.CHANNEL_COUNT.toLong(), CANDIDATE_COUNT.toLong()) to OnnxYoloDetector.EXPECTED_PREDICTION_COUNT,
            longArrayOf(1L, CANDIDATE_COUNT.toLong(), OnnxYoloDetector.CHANNEL_COUNT.toLong()) to OnnxYoloDetector.EXPECTED_PREDICTION_COUNT
        )
        for ((shape, size) in invalidShapes) {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(size)), shape).use { badShapeTensor ->
                val ex = assertThrows(IllegalStateException::class.java) {
                    OnnxYoloDetector.extractPredictions(badShapeTensor, destination)
                }
                assertTrue(ex.message?.contains("shape") == true)
            }
        }
    }

    @Test
    fun testOnnxOutputExtraction_preservesBufferPositionAndMatchesLegacyOutput() {
        val env = OrtEnvironment.getEnvironment()
        val expectedCount = OnnxYoloDetector.EXPECTED_PREDICTION_COUNT
        val raw = FloatArray(expectedCount)

        // Populate synthetic multi-class road defects in [1, 8, 8400] channel-first order:
        // Candidate 10: Pothole (class 3), 0.92f
        raw[0 * CANDIDATE_COUNT + 10] = 320f
        raw[1 * CANDIDATE_COUNT + 10] = 240f
        raw[2 * CANDIDATE_COUNT + 10] = 120f
        raw[3 * CANDIDATE_COUNT + 10] = 80f
        raw[(4 + 3) * CANDIDATE_COUNT + 10] = 0.92f

        // Candidate 11: Overlapping lower-confidence Pothole (suppressed by NMS)
        raw[0 * CANDIDATE_COUNT + 11] = 322f
        raw[1 * CANDIDATE_COUNT + 11] = 241f
        raw[2 * CANDIDATE_COUNT + 11] = 120f
        raw[3 * CANDIDATE_COUNT + 11] = 80f
        raw[(4 + 3) * CANDIDATE_COUNT + 11] = 0.65f

        // Candidate 250: Longitudinal Crack (class 0), 0.81f
        raw[0 * CANDIDATE_COUNT + 250] = 140f
        raw[1 * CANDIDATE_COUNT + 250] = 420f
        raw[2 * CANDIDATE_COUNT + 250] = 60f
        raw[3 * CANDIDATE_COUNT + 250] = 180f
        raw[(4 + 0) * CANDIDATE_COUNT + 250] = 0.81f

        val shape = longArrayOf(1L, OnnxYoloDetector.CHANNEL_COUNT.toLong(), CANDIDATE_COUNT.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(raw), shape).use { tensor ->
            val tensorBuffer = tensor.floatBuffer
            assertNotNull(tensorBuffer)
            assertEquals(0, tensorBuffer.position())
            OnnxYoloDetector.copyFloatBufferSafely(tensorBuffer, FloatArray(expectedCount), expectedCount)
            assertEquals(0, tensorBuffer.position())

            val newPredictions = OnnxYoloDetector.extractPredictions(tensor, FloatArray(expectedCount))
            val legacyPredictions = extractLegacyStyle(tensor)
            assertArrayEquals(legacyPredictions, newPredictions, 1e-6f)

            val postprocessor = YoloPostprocessor()
            val newDetections = postprocessor.processPredictions(newPredictions, 1280, 720)
            val legacyDetections = postprocessor.processPredictions(legacyPredictions, 1280, 720)
            assertDetectionsEquivalent(legacyDetections, newDetections)
            assertEquals(2, newDetections.size)
        }
    }

    @Test
    fun testRealYolo11nModel_beforeAfterInferenceEquivalenceOnRepresentativeBitmap() {
        val env = OrtEnvironment.getEnvironment()
        val modelBytes = context.assets.open("yolo11n.onnx").use { it.readBytes() }
        val bitmap = createBitmap(1280, 720).apply {
            val canvas = Canvas(this)
            canvas.drawColor(Color.rgb(90, 92, 95))
            val patchPaint = Paint().apply { color = Color.rgb(35, 35, 38) }
            canvas.drawOval(420f, 360f, 640f, 500f, patchPaint)
        }
        val inputFloats = preprocessor.preprocessZeroAlloc(bitmap)
        val inputShape = longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())

        val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        val session = env.createSession(modelBytes, options)
        options.close()

        val legacyDetections: List<RoadDetection>
        val newDetectionsFromTensor: List<RoadDetection>

        try {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputFloats), inputShape).use { inputTensor ->
                session.run(mapOf(session.inputNames.first() to inputTensor)).use { results ->
                    val outputTensor = results[0] as OnnxTensor
                    val info = outputTensor.info as TensorInfo
                    assertEquals(OnnxJavaType.FLOAT, info.type)
                    assertArrayEquals(OnnxYoloDetector.EXPECTED_OUTPUT_SHAPE, info.shape)

                    val legacyPredictions = extractLegacyStyle(outputTensor)
                    val newPredictions = OnnxYoloDetector.extractPredictions(
                        outputTensor,
                        FloatArray(OnnxYoloDetector.EXPECTED_PREDICTION_COUNT)
                    )
                    assertArrayEquals(legacyPredictions, newPredictions, 1e-6f)

                    val postprocessor = YoloPostprocessor()
                    legacyDetections = postprocessor.processPredictions(legacyPredictions, bitmap.width, bitmap.height)
                    newDetectionsFromTensor = postprocessor.processPredictions(newPredictions, bitmap.width, bitmap.height)
                }
            }
        } finally {
            session.close()
        }

        val detector = OnnxYoloDetector(context)
        try {
            val detectorDetections = detector.detectOnly(bitmap)
            assertDetectionsEquivalent(legacyDetections, newDetectionsFromTensor)
            assertDetectionsEquivalent(legacyDetections, detectorDetections)
        } finally {
            detector.close()
            bitmap.recycle()
        }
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

    private fun extractLegacyStyle(value: OnnxValue): FloatArray {
        val out = FloatArray(OnnxYoloDetector.EXPECTED_PREDICTION_COUNT)
        val batchArray = value.value as Array<*>
        val channelMatrix = batchArray[0] as Array<*>
        for (channel in 0 until (CLASS_COUNT + 4)) {
            val channelRow = channelMatrix[channel] as FloatArray
            channelRow.copyInto(out, channel * CANDIDATE_COUNT)
        }
        return out
    }

    private fun assertDetectionsEquivalent(
        expected: List<RoadDetection>,
        actual: List<RoadDetection>
    ) {
        assertEquals("Detection count mismatch", expected.size, actual.size)
        for (idx in expected.indices) {
            val exp = expected[idx]
            val act = actual[idx]
            assertEquals("Class ID mismatch at index $idx", exp.classIndex, act.classIndex)
            assertEquals("Confidence mismatch at index $idx", exp.confidence, act.confidence, 1e-6f)
            assertEquals("Left coordinate mismatch at index $idx", exp.left, act.left, 1e-4f)
            assertEquals("Top coordinate mismatch at index $idx", exp.top, act.top, 1e-4f)
            assertEquals("Right coordinate mismatch at index $idx", exp.right, act.right, 1e-4f)
            assertEquals("Bottom coordinate mismatch at index $idx", exp.bottom, act.bottom, 1e-4f)
        }
    }
}
