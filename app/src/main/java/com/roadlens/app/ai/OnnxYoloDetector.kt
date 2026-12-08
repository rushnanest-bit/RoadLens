package com.roadlens.app.ai

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.roadlens.app.ai.YoloConstants.CANDIDATE_COUNT
import com.roadlens.app.ai.YoloConstants.CLASS_COUNT
import com.roadlens.app.ai.YoloConstants.INPUT_SIZE
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.RoadDetection
import java.io.Closeable
import java.nio.FloatBuffer

/**
 * Concrete [RoadDefectDetector] backed by Microsoft ONNX Runtime Android.
 * Strictly under 200 lines per project engineering rules.
 */
class OnnxYoloDetector internal constructor(
    backendFactory: () -> InferenceBackend?,
    private val preprocessFn: ((Bitmap) -> FloatArray)? = null,
    private val postprocessFn: ((FloatArray, Int, Int) -> List<RoadDetection>)? = null,
    private val annotateFn: ((Bitmap, List<RoadDetection>) -> Bitmap)? = null
) : RoadDefectDetector {

    internal interface InferenceBackend : Closeable {
        fun run(inputData: FloatArray, destination: FloatArray): FloatArray?
    }

    private class OrtInferenceBackend(
        private val environment: OrtEnvironment,
        private val session: OrtSession
    ) : InferenceBackend {
        private val inputName: String? = session.inputNames.firstOrNull()

        override fun run(inputData: FloatArray, destination: FloatArray): FloatArray? {
            val activeInputName = inputName ?: return null
            val shape = longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
            return try {
                OnnxTensor.createTensor(environment, FloatBuffer.wrap(inputData), shape).use { tensor ->
                    session.run(mapOf(activeInputName to tensor)).use { results ->
                        if (results.size() == 0) throw IllegalStateException("ONNX Runtime returned empty output result")
                        extractPredictions(results[0], destination)
                    }
                }
            } catch (_: Exception) {
                null
            }
        }

        override fun close() = session.close()
    }

    constructor(context: Context) : this(backendFactory = { createOrtBackend(context.applicationContext) })

    private val preprocessor by lazy { YoloPreprocessor() }
    private val postprocessor by lazy { YoloPostprocessor() }
    private val annotationDrawer by lazy { YoloAnnotationDrawer() }
    private val reusablePredictions = FloatArray(EXPECTED_PREDICTION_COUNT)
    private val inferenceLock = Any()

    @Volatile private var backend: InferenceBackend?
    @Volatile private var isLoaded: Boolean = false
    @Volatile private var isClosed: Boolean = false

    init {
        var initializedBackend: InferenceBackend? = null
        try {
            initializedBackend = backendFactory()
            isLoaded = initializedBackend != null
        } catch (_: Exception) {
            initializedBackend = null
            isLoaded = false
        }
        backend = initializedBackend
    }

    override fun isModelLoaded(): Boolean = (!isClosed) && isLoaded && (backend != null)

    override fun detectOnly(bitmap: Bitmap): List<RoadDetection> =
        runSynchronizedInference(bitmap.width, bitmap.height) {
            preprocessFn?.invoke(bitmap) ?: preprocessor.preprocessZeroAlloc(bitmap)
        }

    internal fun runSynchronizedInference(
        imageWidth: Int,
        imageHeight: Int,
        preprocess: () -> FloatArray
    ): List<RoadDetection> {
        if (isClosed || !isLoaded) return emptyList()
        synchronized(inferenceLock) {
            val activeBackend = backend
            if (isClosed || !isLoaded || activeBackend == null) return emptyList()
            val inputData = preprocess()
            val predictions = activeBackend.run(inputData, reusablePredictions) ?: return emptyList()
            return postprocessFn?.invoke(predictions, imageWidth, imageHeight)
                ?: postprocessor.processPredictions(predictions, imageWidth, imageHeight)
        }
    }

    override fun detect(bitmap: Bitmap): DetectionResult {
        val detections = detectOnly(bitmap)
        val annotated = annotateFn?.invoke(bitmap, detections) ?: annotationDrawer.drawDetections(bitmap, detections)
        return DetectionResult(annotatedBitmap = annotated, detections = detections)
    }

    override fun close() {
        isClosed = true
        isLoaded = false
        synchronized(inferenceLock) {
            val activeBackend = backend
            backend = null
            if (activeBackend != null) runCatching { activeBackend.close() }
        }
    }

    companion object {
        internal const val CHANNEL_COUNT = CLASS_COUNT + 4
        internal const val EXPECTED_PREDICTION_COUNT = CHANNEL_COUNT * CANDIDATE_COUNT
        internal val EXPECTED_OUTPUT_SHAPE = longArrayOf(1L, CHANNEL_COUNT.toLong(), CANDIDATE_COUNT.toLong())

        private fun createOrtBackend(context: Context): InferenceBackend {
            val environment = OrtEnvironment.getEnvironment()
            val modelBytes = context.assets.open("yolo11n.onnx").use { it.readBytes() }
            val session = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }.use { options ->
                environment.createSession(modelBytes, options)
            }
            return OrtInferenceBackend(environment, session)
        }

        internal fun extractPredictions(outputValue: OnnxValue, destination: FloatArray): FloatArray {
            val tensor = outputValue as? OnnxTensor
                ?: throw IllegalStateException("Expected OnnxTensor output, but received ${outputValue.type}")
            val info = tensor.info
            if (info.type != OnnxJavaType.FLOAT) {
                throw IllegalStateException("Expected FLOAT ONNX output tensor, but received ${info.type}")
            }
            val shape = info.shape
            if (!shape.contentEquals(EXPECTED_OUTPUT_SHAPE)) {
                throw IllegalStateException(
                    "Unexpected ONNX output tensor shape ${shape.contentToString()}, expected ${EXPECTED_OUTPUT_SHAPE.contentToString()}"
                )
            }
            val floatBuffer = tensor.floatBuffer
                ?: throw IllegalStateException("ONNX output tensor did not provide a FloatBuffer")
            return copyFloatBufferSafely(floatBuffer, destination, EXPECTED_PREDICTION_COUNT)
        }

        internal fun copyFloatBufferSafely(
            source: FloatBuffer,
            destination: FloatArray,
            expectedCount: Int = EXPECTED_PREDICTION_COUNT
        ): FloatArray {
            require(destination.size >= expectedCount) {
                "Destination array too small: ${destination.size}, expected at least $expectedCount"
            }
            val duplicate = source.duplicate()
            if (duplicate.remaining() < expectedCount) {
                throw IllegalStateException(
                    "ONNX output FloatBuffer too small: remaining=${duplicate.remaining()}, expected=$expectedCount"
                )
            }
            duplicate.get(destination, 0, expectedCount)
            return destination
        }
    }
}
