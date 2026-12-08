package com.roadlens.app.ai

import com.roadlens.app.domain.model.RoadDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * JVM concurrency and lifecycle unit tests for [OnnxYoloDetector].
 */
class OnnxYoloDetectorLifecycleTest {

    private class ControllableBackend(
        private val onRunEntered: (() -> Unit)? = null,
        private val runGate: CountDownLatch? = null
    ) : OnnxYoloDetector.InferenceBackend {
        val runCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)
        val runAfterCloseDetected = AtomicBoolean(false)
        @Volatile
        var closed: Boolean = false

        override fun run(inputData: FloatArray, destination: FloatArray): FloatArray {
            if (closed) {
                runAfterCloseDetected.set(true)
                throw IllegalStateException("Backend used after close")
            }
            runCalls.incrementAndGet()
            onRunEntered?.invoke()
            runGate?.await(5, TimeUnit.SECONDS)
            if (closed) {
                runAfterCloseDetected.set(true)
                throw IllegalStateException("Backend closed mid-inference")
            }
            return destination
        }

        override fun close() {
            closed = true
            closeCalls.incrementAndGet()
        }
    }

    private fun newDetector(backend: OnnxYoloDetector.InferenceBackend?): OnnxYoloDetector {
        val sampleDetection = RoadDetection(3, "Pothole", 0.9f, 10f, 10f, 50f, 50f, 640, 640)
        return OnnxYoloDetector(
            backendFactory = { backend },
            postprocessFn = { _, _, _ -> listOf(sampleDetection) }
        )
    }

    @Test
    fun close_makesIsModelLoadedFalse_andRejectsSubsequentInference() {
        val backend = ControllableBackend()
        val detector = newDetector(backend)

        assertTrue(detector.isModelLoaded())
        val initialResult = detector.runSynchronizedInference(640, 640) { FloatArray(4) }
        assertEquals(1, initialResult.size)
        assertEquals(1, backend.runCalls.get())

        detector.close()

        assertFalse(detector.isModelLoaded())
        val postCloseResult = detector.runSynchronizedInference(640, 640) { FloatArray(4) }
        assertTrue(postCloseResult.isEmpty())
        assertEquals(1, backend.runCalls.get())
        assertFalse(backend.runAfterCloseDetected.get())
        assertEquals(1, backend.closeCalls.get())
    }

    @Test
    fun repeatedClose_isSafeAndClosesBackendExactlyOnce() {
        val backend = ControllableBackend()
        val detector = newDetector(backend)

        detector.close()
        detector.close()
        detector.close()

        assertFalse(detector.isModelLoaded())
        assertEquals(1, backend.closeCalls.get())
    }

    @Test
    fun initFailure_setsIsModelLoadedFalse_andSkipsInference() {
        val detector = OnnxYoloDetector(backendFactory = { throw IllegalStateException("Missing model") })

        assertFalse(detector.isModelLoaded())
        assertTrue(detector.runSynchronizedInference(640, 640) { FloatArray(4) }.isEmpty())
        detector.close()
        assertFalse(detector.isModelLoaded())
    }

    @Test
    fun closeDuringInProgressInference_waitsForInferenceAndDoesNotCloseActiveBackendMidRun() {
        val enteredRun = CountDownLatch(1)
        val allowRunFinish = CountDownLatch(1)
        val closeCompleted = CountDownLatch(1)
        val backend = ControllableBackend(
            onRunEntered = { enteredRun.countDown() },
            runGate = allowRunFinish
        )
        val detector = newDetector(backend)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val inferenceFuture = executor.submit<List<RoadDetection>> {
                detector.runSynchronizedInference(640, 640) { FloatArray(4) }
            }
            assertTrue(enteredRun.await(5, TimeUnit.SECONDS))

            val closeFuture = executor.submit {
                detector.close()
                closeCompleted.countDown()
            }

            // close() must wait for the in-progress inference to complete before closing backend
            assertFalse(closeCompleted.await(120, TimeUnit.MILLISECONDS))
            assertFalse(detector.isModelLoaded())
            assertEquals(0, backend.closeCalls.get())

            allowRunFinish.countDown()
            val detections = inferenceFuture.get(5, TimeUnit.SECONDS)
            closeFuture.get(5, TimeUnit.SECONDS)

            assertEquals(1, detections.size)
            assertEquals(1, backend.closeCalls.get())
            assertFalse(backend.runAfterCloseDetected.get())
            assertFalse(detector.isModelLoaded())
        } finally {
            allowRunFinish.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentInferenceAndClose_neverUsesClosedBackend_andClosesAtMostOnce() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            repeat(25) {
                val backend = ControllableBackend()
                val detector = newDetector(backend)
                val startGate = CountDownLatch(1)
                val workers = (0 until 3).map {
                    executor.submit {
                        startGate.await()
                        repeat(10) {
                            detector.runSynchronizedInference(640, 640) { FloatArray(4) }
                        }
                    }
                }
                val closer = executor.submit {
                    startGate.await()
                    detector.close()
                    detector.close()
                }
                startGate.countDown()
                workers.forEach { it.get(5, TimeUnit.SECONDS) }
                closer.get(5, TimeUnit.SECONDS)

                assertFalse(detector.isModelLoaded())
                assertEquals(1, backend.closeCalls.get())
                assertFalse(backend.runAfterCloseDetected.get())
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
