package com.roadlens.app.ai

import ai.onnxruntime.OnnxValue
import ai.onnxruntime.ValueInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.FloatBuffer

/**
 * JVM unit tests for ONNX output parser guards and FloatBuffer duplication safety.
 */
class OnnxYoloDetectorParserTest {

    private class FakeNonTensorOnnxValue(
        private val valueType: OnnxValue.OnnxValueType
    ) : OnnxValue {
        override fun getType(): OnnxValue.OnnxValueType = valueType
        override fun getValue(): Any = emptyMap<String, Float>()
        override fun getInfo(): ValueInfo = throw UnsupportedOperationException("No ValueInfo")
        override fun isClosed(): Boolean = false
        override fun close() = Unit
    }

    @Test
    fun extractPredictions_nonTensorOnnxValue_throwsControlledError() {
        val destination = FloatArray(OnnxYoloDetector.EXPECTED_PREDICTION_COUNT)
        val nonTensor = FakeNonTensorOnnxValue(OnnxValue.OnnxValueType.ONNX_TYPE_MAP)

        val ex = assertThrows(IllegalStateException::class.java) {
            OnnxYoloDetector.extractPredictions(nonTensor, destination)
        }
        assertTrue(ex.message?.contains("OnnxTensor") == true)
        assertTrue(ex.message?.contains("ONNX_TYPE_MAP") == true)
    }

    @Test
    fun copyFloatBufferSafely_preservesSourceBufferPositionAndCopiesValues() {
        val expectedCount = OnnxYoloDetector.EXPECTED_PREDICTION_COUNT
        val backing = FloatArray(expectedCount + 4) { idx -> idx.toFloat() * 0.25f }
        val source = FloatBuffer.wrap(backing).apply { position(4) }
        val destination = FloatArray(expectedCount)

        val result = OnnxYoloDetector.copyFloatBufferSafely(source, destination, expectedCount)

        assertEquals(4, source.position())
        assertEquals(backing.size, source.limit())
        assertArrayEquals(
            backing.copyOfRange(4, backing.size),
            result,
            1e-6f
        )
    }

    @Test
    fun copyFloatBufferSafely_insufficientRemainingOrSmallDestination_throws() {
        val expectedCount = OnnxYoloDetector.EXPECTED_PREDICTION_COUNT
        val smallBuffer = FloatBuffer.allocate(expectedCount - 1)
        val destination = FloatArray(expectedCount)

        assertThrows(IllegalStateException::class.java) {
            OnnxYoloDetector.copyFloatBufferSafely(smallBuffer, destination, expectedCount)
        }

        val fullBuffer = FloatBuffer.allocate(expectedCount)
        val smallDest = FloatArray(expectedCount - 1)

        assertThrows(IllegalArgumentException::class.java) {
            OnnxYoloDetector.copyFloatBufferSafely(fullBuffer, smallDest, expectedCount)
        }
    }
}
