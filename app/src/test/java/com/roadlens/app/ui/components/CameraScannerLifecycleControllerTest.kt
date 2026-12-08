package com.roadlens.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JVM unit tests verifying [CameraScannerLifecycleController] lifecycle invariants:
 * disposal before provider readiness, scoped unbinding without unbindAll,
 * idempotent disposal, duplicate-bind prevention, and graceful executor shutdown.
 */
class CameraScannerLifecycleControllerTest {

    private class FakeUseCase(val name: String)

    private class FakeCameraProvider {
        val bound = mutableSetOf<FakeUseCase>()
        var bindCalls = 0
        var unbindCalls = 0
        var unbindAllCalls = 0

        fun bind(vararg useCases: FakeUseCase) {
            bindCalls++
            bound.addAll(useCases)
        }

        fun unbind(vararg useCases: FakeUseCase) {
            unbindCalls++
            bound.removeAll(useCases.toSet())
        }
    }

    private class RecordingExecutorService : AbstractExecutorService() {
        var shutdownCalls = 0
        var shutdownNowCalls = 0
        private var terminated = false

        override fun shutdown() {
            shutdownCalls++
            terminated = true
        }

        override fun shutdownNow(): MutableList<Runnable> {
            shutdownNowCalls++
            terminated = true
            return mutableListOf()
        }

        override fun isShutdown(): Boolean = terminated
        override fun isTerminated(): Boolean = terminated
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun execute(command: Runnable) {
            command.run()
        }
    }

    @Test
    fun disposingBeforeProviderCompletes_preventsBindingAndErrors_andShutsDownExecutor() {
        val executor = RecordingExecutorService()
        val provider = FakeCameraProvider()
        var factoryCalls = 0
        var errorCalls = 0

        val controller = CameraScannerLifecycleController<FakeUseCase, FakeUseCase>(
            executor = executor,
            clearAnalyzerFn = {},
            onError = { _, _ -> errorCalls++ }
        )

        controller.dispose()
        assertTrue(controller.isDisposed)
        assertEquals(1, executor.shutdownCalls)
        assertEquals(0, executor.shutdownNowCalls)

        controller.bindOwnedUseCases(
            createPreview = { factoryCalls++; FakeUseCase("preview") },
            createImageAnalysis = { factoryCalls++; FakeUseCase("analysis") },
            bind = { p, a -> provider.bind(p, a) },
            unbind = { p, a -> provider.unbind(p, a) }
        )
        controller.onProviderError(IllegalStateException("late error"))

        assertFalse(controller.isBound)
        assertEquals(0, factoryCalls)
        assertEquals(0, provider.bindCalls)
        assertEquals(0, provider.unbindCalls)
        assertEquals(0, errorCalls)
        assertTrue(provider.bound.isEmpty())
    }

    @Test
    fun disposingAfterBinding_clearsAnalyzerAndUnbindsOnlyOwnedUseCases() {
        val executor = RecordingExecutorService()
        val provider = FakeCameraProvider()
        val otherConsumerUseCase = FakeUseCase("other-consumer")
        provider.bound.add(otherConsumerUseCase)

        val events = mutableListOf<String>()
        val controller = CameraScannerLifecycleController<FakeUseCase, FakeUseCase>(
            executor = executor,
            clearAnalyzerFn = { events += "clearAnalyzer:${it.name}" }
        )

        val preview = FakeUseCase("owned-preview")
        val analysis = FakeUseCase("owned-analysis")
        controller.bindOwnedUseCases(
            createPreview = { preview },
            createImageAnalysis = { analysis },
            bind = { p, a ->
                events += "bind"
                provider.bind(p, a)
            },
            unbind = { p, a ->
                events += "unbind:${p.name},${a.name}"
                provider.unbind(p, a)
            }
        )

        assertTrue(controller.isBound)
        assertEquals(setOf(otherConsumerUseCase, preview, analysis), provider.bound)

        controller.dispose()

        assertFalse(controller.isBound)
        assertTrue(controller.isDisposed)
        assertEquals(setOf(otherConsumerUseCase), provider.bound)
        assertEquals(0, provider.unbindAllCalls)
        assertEquals(1, provider.unbindCalls)
        assertEquals(1, executor.shutdownCalls)
        assertEquals(
            listOf("bind", "clearAnalyzer:owned-analysis", "unbind:owned-preview,owned-analysis"),
            events
        )
    }

    @Test
    fun repeatedDisposalAndRecompositionBindCalls_areIdempotent() {
        val executor = RecordingExecutorService()
        val provider = FakeCameraProvider()
        var clearCalls = 0
        val controller = CameraScannerLifecycleController<FakeUseCase, FakeUseCase>(
            executor = executor,
            clearAnalyzerFn = { clearCalls++ }
        )

        controller.bindOwnedUseCases(
            createPreview = { FakeUseCase("p1") },
            createImageAnalysis = { FakeUseCase("a1") },
            bind = { p, a -> provider.bind(p, a) },
            unbind = { p, a -> provider.unbind(p, a) }
        )
        // Duplicate bind call (e.g. recomposition / repeated listener) must be ignored
        controller.bindOwnedUseCases(
            createPreview = { FakeUseCase("p2") },
            createImageAnalysis = { FakeUseCase("a2") },
            bind = { p, a -> provider.bind(p, a) },
            unbind = { p, a -> provider.unbind(p, a) }
        )

        assertEquals(1, provider.bindCalls)
        assertEquals(2, provider.bound.size)

        controller.dispose()
        controller.dispose()
        controller.dispose()

        assertEquals(1, clearCalls)
        assertEquals(1, provider.unbindCalls)
        assertEquals(1, executor.shutdownCalls)
        assertTrue(provider.bound.isEmpty())
    }

    @Test
    fun executorShutdown_letsActiveAnalyzerFinishAndCloseImageWithoutInterruption() {
        val realExecutor = Executors.newSingleThreadExecutor()
        val provider = FakeCameraProvider()
        val analyzerStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val analyzerInterrupted = AtomicBoolean(false)
        val imageClosed = AtomicBoolean(false)
        val analysisDelivered = AtomicBoolean(false)

        val controller = CameraScannerLifecycleController<FakeUseCase, FakeUseCase>(
            executor = realExecutor,
            clearAnalyzerFn = {}
        )

        controller.bindOwnedUseCases(
            createPreview = { FakeUseCase("preview") },
            createImageAnalysis = { exec ->
                exec.execute {
                    analyzerStarted.countDown()
                    allowFinish.await(3, TimeUnit.SECONDS)
                    analyzerInterrupted.set(Thread.currentThread().isInterrupted)
                    processImageProxyWithCloser(
                        isScanningActive = !controller.isDisposed,
                        nowMs = 5_000L,
                        lastAnalyzedMs = 0L,
                        onUpdateLastAnalyzedMs = {},
                        closeImage = { imageClosed.set(true) },
                        analyze = { CameraFrameAnalysis(emptyList(), null, 640, 480) },
                        onAnalysisReady = { analysisDelivered.set(true) }
                    )
                }
                FakeUseCase("analysis")
            },
            bind = { p, a -> provider.bind(p, a) },
            unbind = { p, a -> provider.unbind(p, a) }
        )

        assertTrue(analyzerStarted.await(2, TimeUnit.SECONDS))
        controller.dispose()
        allowFinish.countDown()

        assertTrue(realExecutor.awaitTermination(3, TimeUnit.SECONDS))
        assertFalse(analyzerInterrupted.get())
        assertTrue(imageClosed.get())
        assertFalse(analysisDelivered.get())
        assertTrue(provider.bound.isEmpty())
    }

    @Test
    fun bindFailure_cleansUpOwnedUseCasesAndReportsErrorOnlyWhenActive() {
        val executor = RecordingExecutorService()
        val provider = FakeCameraProvider()
        var clearCalls = 0
        var reportedError: Throwable? = null
        var reportedFallback: String? = null

        val controller = CameraScannerLifecycleController<FakeUseCase, FakeUseCase>(
            executor = executor,
            clearAnalyzerFn = { clearCalls++ },
            onError = { err, fallback ->
                reportedError = err
                reportedFallback = fallback
            }
        )

        controller.bindOwnedUseCases(
            createPreview = { FakeUseCase("preview") },
            createImageAnalysis = { FakeUseCase("analysis") },
            bind = { _, _ -> throw IllegalStateException("bind failed") },
            unbind = { p, a -> provider.unbind(p, a) }
        )

        assertFalse(controller.isBound)
        assertEquals(1, clearCalls)
        assertEquals(1, provider.unbindCalls)
        assertEquals("bind failed", reportedError?.message)
        assertEquals("Failed to bind camera", reportedFallback)
    }
}
