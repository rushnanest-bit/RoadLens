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
import java.nio.FloatBuffer

/**
 * Concrete implementation of [RoadDefectDetector] using Microsoft ONNX Runtime Android.
 * Orchestrates preprocessing, model execution, and postprocessing.
 */
class OnnxYoloDetector(context: Context) : RoadDefectDetector {

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession?
    private var isLoaded: Boolean = false

    private val preprocessor = YoloPreprocessor()
    private val postprocessor = YoloPostprocessor()
    private val annotationDrawer = YoloAnnotationDrawer()

    private val reusablePredictions = FloatArray(EXPECTED_PREDICTION_COUNT)
    private val inferenceLock = Any()

    init {
        var initializedSession: OrtSession? = null
        try {
            val modelBytes = context.assets.open("yolo11n.onnx").use { it.readBytes() }
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
            }
            initializedSession = environment.createSession(modelBytes, options)
            options.close()
            isLoaded = true
        } catch (_: Exception) {
            initializedSession = null
            isLoaded = false
        }
        session = initializedSession
    }

    override fun isModelLoaded(): Boolean = isLoaded && session != null

    override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = synchronized(inferenceLock) {
        if (!isModelLoaded()) return emptyList()
        val inputData = preprocessor.preprocessZeroAlloc(bitmap)
        val predictions = runInference(inputData) ?: return emptyList()
        return postprocessor.processPredictions(predictions, bitmap.width, bitmap.height)
    }

    override fun detect(bitmap: Bitmap): DetectionResult {
        val detections = detectOnly(bitmap)
        val annotated = annotationDrawer.drawDetections(bitmap, detections)
        return DetectionResult(annotatedBitmap = annotated, detections = detections)
    }

    private fun runInference(inputData: FloatArray): FloatArray? {
        val currentSession = session ?: return null
        val inputName = currentSession.inputNames.firstOrNull() ?: return null
        val tensor = OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(inputData),
            longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        )

        try {
            val results = currentSession.run(mapOf(inputName to tensor))
            try {
                if (results.size() == 0) {
                    throw IllegalStateException("ONNX Runtime returned empty output result")
                }
                return extractPredictions(results[0], reusablePredictions)
            } finally {
                results.close()
            }
        } catch (_: Exception) {
            return null
        } finally {
            tensor.close()
        }
    }

    override fun close() {
        session?.close()
    }

    companion object {
        internal const val CHANNEL_COUNT = CLASS_COUNT + 4
        internal const val EXPECTED_PREDICTION_COUNT = CHANNEL_COUNT * CANDIDATE_COUNT
        internal val EXPECTED_OUTPUT_SHAPE = longArrayOf(
            1L,
            CHANNEL_COUNT.toLong(),
            CANDIDATE_COUNT.toLong()
        )

        internal fun extractPredictions(
            outputValue: OnnxValue,
            destination: FloatArray
        ): FloatArray {
            val tensor = outputValue as? OnnxTensor
                ?: throw IllegalStateException(
                    "Expected OnnxTensor output, but received ${outputValue.type}"
                )
            val info = tensor.info
            if (info.type != OnnxJavaType.FLOAT) {
                throw IllegalStateException(
                    "Expected FLOAT ONNX output tensor, but received ${info.type}"
                )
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
