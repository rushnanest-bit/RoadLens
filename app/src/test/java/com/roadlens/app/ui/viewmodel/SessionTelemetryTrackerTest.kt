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

    @Test
    fun pauseAndResume_resetsDistanceBaseline_andIgnoresPausedMovement() {
        val tracker = SessionTelemetryTracker()
        assertTrue(tracker.recordGpsSample(12.9716, 77.5946, 5f, 10_000L, 10_000L, 10_000_000_000L, 10_000_000_000L))
        assertTrue(tracker.recordGpsSample(12.9718, 77.5946, 5f, 12_000L, 12_000L, 12_000_000_000L, 12_000_000_000L))
        tracker.recordAnalyzedFrame()
        val prePauseDist = tracker.snapshot().distanceM
        assertTrue(prePauseDist in 20f..25f)

        // Pause: GPS updates & analyzed frames ignored, accumulated telemetry preserved
        tracker.onPause()
        assertFalse(tracker.recordGpsSample(12.9750, 77.5946, 5f, 15_000L, 15_000L, 15_000_000_000L, 15_000_000_000L))
        tracker.recordAnalyzedFrame()
        assertEquals(prePauseDist, tracker.snapshot().distanceM, 0.01f)
        assertEquals(2, tracker.snapshot().validGpsFixCount)
        assertEquals(1, tracker.snapshot().totalAnalyzedFrames)

        // Resume: telemetry preserved, first valid fix sets fresh baseline (0 added across pause gap)
        tracker.onResume()
        assertEquals(prePauseDist, tracker.snapshot().distanceM, 0.01f)
        assertTrue(tracker.recordGpsSample(12.9780, 77.5946, 5f, 25_000L, 25_000L, 25_000_000_000L, 25_000_000_000L))
        assertEquals(prePauseDist, tracker.snapshot().distanceM, 0.01f)
        assertEquals(3, tracker.snapshot().validGpsFixCount)

        // Subsequent valid movement after resume accumulates from new baseline
        assertTrue(tracker.recordGpsSample(12.9782, 77.5946, 5f, 27_000L, 27_000L, 27_000_000_000L, 27_000_000_000L))
        val afterSecondSegment = tracker.snapshot().distanceM
        assertTrue(afterSecondSegment in (prePauseDist + 20f)..(prePauseDist + 25f))
        assertEquals(4, tracker.snapshot().validGpsFixCount)
    }

    @Test
    fun resume_rejectsInvalidStaleAndDuplicateFixes_withoutBecomingBaseline() {
        val tracker = SessionTelemetryTracker()
        assertTrue(tracker.recordGpsSample(12.9716, 77.5946, 5f, 10_000L, 10_000L, 10_000_000_000L, 10_000_000_000L))
        assertTrue(tracker.recordGpsSample(12.9718, 77.5946, 5f, 12_000L, 12_000L, 12_000_000_000L, 12_000_000_000L))
        val prePauseDist = tracker.snapshot().distanceM

        tracker.onPause()
        tracker.onResume()

        // Re-delivered duplicate of last pre-pause fix is ignored
        assertFalse(tracker.recordGpsSample(12.9718, 77.5946, 5f, 12_000L, 13_000L, 12_000_000_000L, 13_000_000_000L))
        // Inaccurate (> 25m), missing accuracy (null), out-of-range, and stale (> 10s monotonic) fixes cannot become baseline
        assertFalse(tracker.recordGpsSample(12.9740, 77.5946, 30f, 15_000L, 15_000L, 15_000_000_000L, 15_000_000_000L))
        assertFalse(tracker.recordGpsSample(12.9740, 77.5946, null, 16_000L, 16_000L, 16_000_000_000L, 16_000_000_000L))
        assertFalse(tracker.recordGpsSample(95.0, 77.5946, 5f, 17_000L, 17_000L, 17_000_000_000L, 17_000_000_000L))
        assertFalse(tracker.recordGpsSample(12.9740, 77.5946, 5f, 20_000L, 20_000L, 5_000_000_000L, 20_000_000_000L))
        assertEquals(2, tracker.snapshot().validGpsFixCount)
        assertEquals(prePauseDist, tracker.snapshot().distanceM, 0.01f)

        // First truly valid fix after resume becomes the baseline (0 added even vs rejected 12.9740)
        assertTrue(tracker.recordGpsSample(12.9790, 77.5946, 5f, 22_000L, 22_000L, 22_000_000_000L, 22_000_000_000L))
        assertEquals(prePauseDist, tracker.snapshot().distanceM, 0.01f)
        assertEquals(3, tracker.snapshot().validGpsFixCount)
    }

    @Test
    fun repeatedPauseResumeCycles_preserveJitterAndTeleportFiltering_andMonotonicTime() {
        val tracker = SessionTelemetryTracker()
        assertTrue(tracker.recordGpsSample(12.9716, 77.5946, 5f, 10_000L, 10_000L, 10_000_000_000L, 10_000_000_000L))
        assertTrue(tracker.recordGpsSample(12.9718, 77.5946, 5f, 12_000L, 12_000L, 12_000_000_000L, 12_000_000_000L))
        val seg1 = tracker.snapshot().distanceM

        // Cycle 1 pause/resume + jitter (<1.5m) + active step
        tracker.onPause()
        tracker.onResume()
        assertTrue(tracker.recordGpsSample(12.9750, 77.5946, 5f, 1_000L, 20_000L, 20_000_000_000L, 20_000_000_000L))
        assertTrue(tracker.recordGpsSample(12.975005, 77.5946, 5f, 900L, 21_000L, 21_000_000_000L, 21_000_000_000L))
        assertEquals(seg1, tracker.snapshot().distanceM, 0.01f)
        assertTrue(tracker.recordGpsSample(12.9752, 77.5946, 5f, 2_000L, 23_000L, 23_000_000_000L, 23_000_000_000L))
        val seg2 = tracker.snapshot().distanceM
        assertTrue(seg2 > seg1 + 18f)

        // Cycle 2 pause/resume + teleport (>70 m/s) rejected + valid active step
        tracker.onPause()
        tracker.onResume()
        assertTrue(tracker.recordGpsSample(12.9800, 77.5946, 5f, 30_000L, 30_000L, 30_000_000_000L, 30_000_000_000L))
        assertEquals(seg2, tracker.snapshot().distanceM, 0.01f)
        assertTrue(tracker.recordGpsSample(13.0800, 77.5946, 5f, 31_000L, 31_000L, 31_000_000_000L, 31_000_000_000L))
        assertEquals(seg2, tracker.snapshot().distanceM, 0.01f)
        assertTrue(tracker.recordGpsSample(12.9802, 77.5946, 5f, 33_000L, 33_000L, 33_000_000_000L, 33_000_000_000L))
        assertTrue(tracker.snapshot().distanceM > seg2 + 18f)
    }

    @Test
    fun resume_acceptsSameCoordinatesWithNewProviderTimestamp_asBaselineWithoutAddingDistance() {
        val tracker = SessionTelemetryTracker()
        assertTrue(tracker.recordGpsSample(12.9716, 77.5946, 5f, 10_000L, 10_000L, 10_000_000_000L, 10_000_000_000L))
        assertTrue(tracker.recordGpsSample(12.9718, 77.5946, 5f, 12_000L, 12_000L, 12_000_000_000L, 12_000_000_000L))
        val prePauseDist = tracker.snapshot().distanceM

        tracker.onPause()
        tracker.onResume()

        // Same coordinates as last pre-pause fix, but provider emitted a fresh timestamp
        assertTrue(tracker.recordGpsSample(12.9718, 77.5946, 5f, 18_000L, 18_000L, 18_000_000_000L, 18_000_000_000L))
        assertEquals(prePauseDist, tracker.snapshot().distanceM, 0.01f)
        assertEquals(3, tracker.snapshot().validGpsFixCount)

        // Subsequent movement accumulates from the new post-resume baseline
        assertTrue(tracker.recordGpsSample(12.9720, 77.5946, 5f, 20_000L, 20_000L, 20_000_000_000L, 20_000_000_000L))
        assertTrue(tracker.snapshot().distanceM in (prePauseDist + 20f)..(prePauseDist + 25f))
    }
}
