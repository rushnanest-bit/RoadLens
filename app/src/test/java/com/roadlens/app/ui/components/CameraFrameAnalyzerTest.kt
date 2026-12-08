package com.roadlens.app.ui.components

import androidx.annotation.VisibleForTesting
import com.roadlens.app.domain.model.FrameGpsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for ImageProxy try/finally resource closing, 1 FPS throttling gate,
 * and production vs test-only visibility restrictions on ScanScreen / CameraScanSection.
 */
class CameraFrameAnalyzerTest {

    @Test
    fun processImageProxyWithCloser_closesOnSuccessSkipNullAndException() {
        var closedCount = 0
        var lastAnalyzed = 0L

        // 1. Accepted frame at t=2000 updates lastAnalyzed and closes
        var delivered: CameraFrameAnalysis? = null
        val dummySnap = FrameGpsSnapshot(12.97, 77.59, 5f, 1900L, 2000L, "GPS")
        val dummyAnalysis = CameraFrameAnalysis(emptyList(), null, 640, 480, dummySnap)
        processImageProxyWithCloser(
            isScanningActive = true,
            nowMs = 2000L,
            lastAnalyzedMs = lastAnalyzed,
            onUpdateLastAnalyzedMs = { lastAnalyzed = it },
            closeImage = { closedCount++ },
            analyze = { dummyAnalysis },
            onAnalysisReady = { delivered = it }
        )
        assertEquals(1, closedCount)
        assertEquals(2000L, lastAnalyzed)
        assertEquals(dummyAnalysis, delivered)

        // 2. Throttled frame within 1 FPS window (<1000ms) skips analyze but still closes
        var analyzeCalled = false
        processImageProxyWithCloser(
            isScanningActive = true,
            nowMs = 2500L,
            lastAnalyzedMs = lastAnalyzed,
            onUpdateLastAnalyzedMs = { lastAnalyzed = it },
            closeImage = { closedCount++ },
            analyze = { analyzeCalled = true; dummyAnalysis },
            onAnalysisReady = {}
        )
        assertFalse(analyzeCalled)
        assertEquals(2, closedCount)
        assertEquals(2000L, lastAnalyzed)

        // 3. Exception during analyze must still close ImageProxy
        var threw = false
        try {
            processImageProxyWithCloser(
                isScanningActive = true,
                nowMs = 3500L,
                lastAnalyzedMs = lastAnalyzed,
                onUpdateLastAnalyzedMs = { lastAnalyzed = it },
                closeImage = { closedCount++ },
                analyze = { throw IllegalStateException("Simulated YOLO crash") },
                onAnalysisReady = {}
            )
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(3, closedCount)
    }

    @Test
    fun productionScanComposables_doNotExposeScannerBypassParameters() {
        val cameraSectionMethods = Class.forName("com.roadlens.app.ui.components.CameraScanSectionKt")
            .declaredMethods.filter { it.name == "CameraScanSection" }
        assertTrue(cameraSectionMethods.isNotEmpty())
        // No overload may expose useDefaultCameraScanner (Boolean)
        assertTrue(cameraSectionMethods.none { m -> m.parameterTypes.any { it == Boolean::class.javaPrimitiveType } })
        // Public production overload has no Function3 (scannerContent) parameter; test overload requires @VisibleForTesting(NONE)
        val hasProdOverloadWithoutScanner = cameraSectionMethods.any { m ->
            m.parameterTypes.none { it.name.startsWith("kotlin.jvm.functions.Function3") }
        }
        assertTrue(hasProdOverloadWithoutScanner)
        cameraSectionMethods.filter { m ->
            m.parameterTypes.any { it.name.startsWith("kotlin.jvm.functions.Function3") }
        }.forEach { testOverload ->
            val vft = testOverload.getAnnotation(VisibleForTesting::class.java)
            assertEquals(VisibleForTesting.NONE, vft?.otherwise)
        }

        val scanScreenMethods = Class.forName("com.roadlens.app.ui.screens.ScanScreenKt")
            .declaredMethods.filter { it.name == "ScanScreen" }
        assertTrue(scanScreenMethods.any { m ->
            m.parameterTypes.none { it.name.startsWith("kotlin.jvm.functions.Function3") }
        })
        scanScreenMethods.filter { m ->
            m.parameterTypes.any { it.name.startsWith("kotlin.jvm.functions.Function3") }
        }.forEach { testOverload ->
            val vft = testOverload.getAnnotation(VisibleForTesting::class.java)
            assertEquals(VisibleForTesting.NONE, vft?.otherwise)
        }
    }
}
