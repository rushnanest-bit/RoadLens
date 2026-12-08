package com.roadlens.app.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SessionTelemetryTracker] distance accumulation, jitter rejection,
 * teleport filtering, and GPS fix deduplication.
 * Strictly under 150 lines per project engineering rules.
 */
class SessionTelemetryTrackerTest {

    @Test
    fun recordGpsSample_rejectsInvalidOrStaleFixes_andDeduplicatesIdenticalFix() {
        val tracker = SessionTelemetryTracker()

        // Poor accuracy (> 25m) rejected
        assertFalse(tracker.recordGpsSample(12.9716, 77.5946, 35f, 10_000L, 10_000L))
        // Stale (> 15s) rejected
        assertFalse(tracker.recordGpsSample(12.9716, 77.5946, 8f, 1_000L, 25_000L))
        // Valid fix accepted
        assertTrue(tracker.recordGpsSample(12.9716, 77.5946, 8f, 25_000L, 25_500L))
        // Duplicate timestamp + coords ignored
        assertFalse(tracker.recordGpsSample(12.9716, 77.5946, 8f, 25_000L, 26_000L))

        val snap = tracker.snapshot()
        assertEquals(1, snap.validGpsFixCount)
        assertEquals(0f, snap.distanceM, 0.01f)
    }

    @Test
    fun recordGpsSample_accumulatesPlausibleSteps_andFiltersJitterAndTeleports() {
        val tracker = SessionTelemetryTracker()

        // Initial point
        assertTrue(tracker.recordGpsSample(12.9716, 77.5946, 5f, 10_000L, 10_000L))

        // Stationary jitter (< 1.5m): accepted as valid GPS fix, distance remains 0
        assertTrue(tracker.recordGpsSample(12.971605, 77.5946, 5f, 11_000L, 11_000L))
        assertEquals(0f, tracker.snapshot().distanceM, 0.01f)

        // Plausible step (~22m in 2s = 11 m/s): accumulated
        assertTrue(tracker.recordGpsSample(12.9718, 77.5946, 5f, 13_000L, 13_000L))
        val afterStep = tracker.snapshot().distanceM
        assertTrue(afterStep in 20f..25f)

        // Teleport spike (~11km in 1s): rejected from distance
        assertTrue(tracker.recordGpsSample(13.0718, 77.5946, 5f, 14_000L, 14_000L))
        assertEquals(afterStep, tracker.snapshot().distanceM, 0.01f)
        assertEquals(4, tracker.snapshot().validGpsFixCount)
    }

    @Test
    fun recordAnalyzedFrame_andReset_manageCountersCleanly() {
        val tracker = SessionTelemetryTracker()
        tracker.recordGpsSample(12.9716, 77.5946, 5f, 10_000L, 10_000L)
        tracker.recordGpsSample(12.9718, 77.5946, 5f, 12_000L, 12_000L)
        tracker.recordAnalyzedFrame()
        val snap = tracker.recordAnalyzedFrame()

        assertEquals(2, snap.totalAnalyzedFrames)
        assertEquals(2, snap.validGpsFixCount)
        assertTrue(snap.distanceM > 20f)

        tracker.reset()
        assertEquals(SessionTelemetrySnapshot(), tracker.snapshot())
    }
}
