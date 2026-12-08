package com.roadlens.app.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for GpsQualityHelper accuracy and timestamp staleness validation.
 * Strictly under 200 lines per project engineering rules.
 */
class GpsQualityHelperTest {

    @Test
    fun evaluateFix_withFreshAccurateFix_returnsGpsSourceAndCoordinates() {
        val result = GpsQualityHelper.evaluateFix(
            latitude = 12.9716,
            longitude = 77.5946,
            accuracyM = 12f,
            fixTimestampMs = 95_000L,
            frameTimestampMs = 100_000L
        )
        assertEquals("GPS", result.locationSource)
        assertEquals(12.9716, result.latitude!!, 0.0001)
        assertEquals(77.5946, result.longitude!!, 0.0001)
        assertEquals(12f, result.accuracyM)
        assertFalse(result.isStale)
    }

    @Test
    fun evaluateFix_atExactBoundaryAccuracyAndAge_returnsGps() {
        val result = GpsQualityHelper.evaluateFix(
            latitude = 12.9716,
            longitude = 77.5946,
            accuracyM = GpsQualityHelper.MAX_ACCURACY_METERS,
            fixTimestampMs = 90_000L,
            frameTimestampMs = 90_000L + GpsQualityHelper.MAX_FIX_AGE_MS
        )
        assertEquals("GPS", result.locationSource)
        assertFalse(result.isStale)
        assertEquals(12.9716, result.latitude!!, 0.0001)
    }

    @Test
    fun evaluateFix_withStaleTimestamp_returnsUnlocatedAndNullCoordinates() {
        val result = GpsQualityHelper.evaluateFix(
            latitude = 12.9716,
            longitude = 77.5946,
            accuracyM = 5f,
            fixTimestampMs = 80_000L,
            frameTimestampMs = 95_000L
        )
        assertEquals("UNLOCATED", result.locationSource)
        assertTrue(result.isStale)
        assertNull(result.latitude)
        assertNull(result.longitude)
        assertEquals(5f, result.accuracyM)
    }

    @Test
    fun evaluateFix_withNullOrNonPositiveTimestamp_returnsUnlocatedAndStale() {
        val nullTime = GpsQualityHelper.evaluateFix(12.9716, 77.5946, 5f, null, 50_000L)
        assertEquals("UNLOCATED", nullTime.locationSource)
        assertTrue(nullTime.isStale)
        assertNull(nullTime.latitude)

        val zeroTime = GpsQualityHelper.evaluateFix(12.9716, 77.5946, 5f, 0L, 50_000L)
        assertEquals("UNLOCATED", zeroTime.locationSource)
        assertTrue(zeroTime.isStale)
        assertNull(zeroTime.longitude)
    }

    @Test
    fun evaluateFix_withPoorAccuracy_returnsUnlocatedAndNullCoordinates() {
        val result = GpsQualityHelper.evaluateFix(
            latitude = 12.9716,
            longitude = 77.5946,
            accuracyM = 25.5f,
            fixTimestampMs = 50_000L,
            frameTimestampMs = 50_000L
        )
        assertEquals("UNLOCATED", result.locationSource)
        assertFalse(result.isStale)
        assertNull(result.latitude)
        assertNull(result.longitude)
        assertEquals(25.5f, result.accuracyM)
    }

    @Test
    fun evaluateFix_withMissingOrNonFiniteCoordinates_returnsUnlocated() {
        val missing = GpsQualityHelper.evaluateFix(null, 77.5946, 5f, 50_000L, 50_000L)
        assertEquals("UNLOCATED", missing.locationSource)
        assertNull(missing.latitude)

        val nan = GpsQualityHelper.evaluateFix(Double.NaN, 77.5946, 5f, 50_000L, 50_000L)
        assertEquals("UNLOCATED", nan.locationSource)
        assertNull(nan.latitude)
    }

    @Test
    fun formatStatusLabel_withNullLocation_returnsAcquiring() {
        val (status, label) = GpsQualityHelper.formatStatusLabel(null, 50_000L)
        assertEquals(GpsFixStatus.ACQUIRING, status)
        assertEquals("GPS: Acquiring satellite fix...", label)
    }

    @Test
    fun captureFrameSnapshot_preservesSeparateTimestampsAndRejectsStaleOrInaccurate() {
        val valid = GpsQualityHelper.captureFrameSnapshot(12.9716, 77.5946, 10f, 94_000L, 100_000L)
        assertTrue(valid.isValidGps)
        assertEquals(94_000L, valid.gpsTimestampMs)
        assertEquals(100_000L, valid.frameEntryTimestampMs)

        val stale = GpsQualityHelper.captureFrameSnapshot(12.9716, 77.5946, 10f, 89_000L, 100_000L)
        assertFalse(stale.isValidGps)
        assertTrue(stale.isStale)
        assertNull(stale.latitude)
        assertNull(stale.longitude)
        assertEquals("UNLOCATED", stale.locationSource)

        val inaccurate = GpsQualityHelper.captureFrameSnapshot(12.9716, 77.5946, 25.1f, 99_000L, 100_000L)
        assertFalse(inaccurate.isValidGps)
        assertNull(inaccurate.latitude)
        assertEquals("UNLOCATED", inaccurate.locationSource)
    }

    @Test
    fun resolveDetectionGps_neverFallsBackToNewerLocationWhenSnapshotIsUnlocated() {
        val unlocatedSnap = GpsQualityHelper.captureFrameSnapshot(null, null, null, null, 100_000L)
        val resolved = GpsQualityHelper.resolveDetectionGps(
            snapshot = unlocatedSnap,
            fallbackLat = 12.9716,
            fallbackLon = 77.5946,
            fallbackAccuracyM = 5f,
            fallbackGpsTimestampMs = 101_000L,
            fallbackFrameTimestampMs = 101_000L
        )
        assertEquals("UNLOCATED", resolved.locationSource)
        assertNull(resolved.latitude)
        assertNull(resolved.longitude)
    }
}
