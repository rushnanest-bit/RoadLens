package com.roadlens.app.domain.util

import com.roadlens.app.domain.model.RoadDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for LiveDetectionDeduplicator covering consecutive duplicate suppression,
 * controlled stationary re-capture, expiry, multi-defect frames, and session isolation.
 * Strictly under 200 lines per project engineering rules.
 */
class LiveDetectionDeduplicatorTest {

    private fun det(
        classIndex: Int = 3,
        name: String = "Pothole (D40)",
        confidence: Float = 0.85f,
        left: Float = 100f,
        top: Float = 100f,
        right: Float = 200f,
        bottom: Float = 200f
    ) = RoadDetection(classIndex, name, confidence, left, top, right, bottom, 640, 480)

    @Test
    fun filterAccepted_consecutiveDuplicateFrames_suppressesDuplicates() {
        val dedup = LiveDetectionDeduplicator(trackingExpiryMs = 3500L, recaptureIntervalMs = 10000L)
        val f1 = det(confidence = 0.80f)
        val f2 = det(confidence = 0.86f, left = 105f, top = 102f, right = 205f, bottom = 202f)
        val f3 = det(confidence = 0.84f, left = 110f, top = 105f, right = 210f, bottom = 205f)

        assertEquals(1, dedup.filterAccepted("s1", listOf(f1), 1000L).size)
        assertTrue(dedup.filterAccepted("s1", listOf(f2), 2000L).isEmpty())
        assertTrue(dedup.filterAccepted("s1", listOf(f3), 3000L).isEmpty())
    }

    @Test
    fun filterAccepted_stationaryVehicle_allowsControlledRecaptureAtInterval() {
        val dedup = LiveDetectionDeduplicator(trackingExpiryMs = 3500L, recaptureIntervalMs = 10000L)
        val d = det()

        // Initial capture at t=0
        assertEquals(1, dedup.filterAccepted("s1", listOf(d), 0L).size)

        // Suppressed at 1s..9s while defect stays in view
        for (sec in 1..9) {
            assertTrue(
                "Expected suppression at ${sec}s",
                dedup.filterAccepted("s1", listOf(d), sec * 1000L).isEmpty()
            )
        }

        // Re-captured at 10s
        assertEquals(1, dedup.filterAccepted("s1", listOf(d), 10000L).size)

        // Suppressed again immediately after re-capture at 11s
        assertTrue(dedup.filterAccepted("s1", listOf(d), 11000L).isEmpty())
    }

    @Test
    fun filterAccepted_afterExpiryWindow_acceptsAsNewDefect() {
        val dedup = LiveDetectionDeduplicator(trackingExpiryMs = 3500L, recaptureIntervalMs = 10000L)
        val d = det()

        assertEquals(1, dedup.filterAccepted("s1", listOf(d), 1000L).size)
        // Gap > 3500ms without seeing defect
        assertEquals(1, dedup.filterAccepted("s1", listOf(d), 5000L).size)
    }

    @Test
    fun filterAccepted_multipleDifferentDefectsInOneFrame_acceptsAllDistinct() {
        val dedup = LiveDetectionDeduplicator()
        val pothole = det(classIndex = 3, name = "Pothole (D40)", left = 50f, top = 50f, right = 150f, bottom = 150f)
        val crack = det(classIndex = 0, name = "Longitudinal Crack (D00)", left = 55f, top = 55f, right = 155f, bottom = 155f)
        val farPothole = det(classIndex = 3, name = "Pothole (D40)", left = 450f, top = 300f, right = 550f, bottom = 400f)

        val accepted = dedup.filterAccepted("s1", listOf(pothole, crack, farPothole), 1000L)
        assertEquals(3, accepted.size)
    }

    @Test
    fun filterAccepted_switchingSessions_resetsTrackerState() {
        val dedup = LiveDetectionDeduplicator()
        val d = det()

        assertEquals(1, dedup.filterAccepted("session-A", listOf(d), 1000L).size)
        assertTrue(dedup.filterAccepted("session-A", listOf(d), 2000L).isEmpty())

        // Different session at t=2000ms must NOT suppress
        assertEquals(1, dedup.filterAccepted("session-B", listOf(d), 2500L).size)
    }

    @Test
    fun filterAccepted_emptyDetections_returnsEmptyAndAllowsExpiry() {
        val dedup = LiveDetectionDeduplicator(trackingExpiryMs = 2000L)
        val d = det()

        assertEquals(1, dedup.filterAccepted("s1", listOf(d), 1000L).size)
        assertTrue(dedup.filterAccepted("s1", emptyList(), 2000L).isEmpty())
        assertEquals(1, dedup.filterAccepted("s1", listOf(d), 4000L).size)
    }
}
