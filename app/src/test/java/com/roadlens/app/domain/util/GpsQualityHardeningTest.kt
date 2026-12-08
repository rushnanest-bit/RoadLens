package com.roadlens.app.domain.util

import com.roadlens.app.domain.model.FrameGpsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for GPS accuracy contract (null vs measured 0f), coordinate bounds,
 * monotonic freshness vs wall-clock shifts, overflow/future timestamp guards,
 * and resolveDetectionGps stale-snapshot rejection.
 */
class GpsQualityHardeningTest {

    @Test
    fun evaluateFix_rejectsNullNegativeNanInfiniteAndOverLimitAccuracy_whileAcceptingExplicitZero() {
        val missing = GpsQualityHelper.evaluateFix(12.97, 77.59, null, 10_000L, 10_000L)
        assertEquals("UNLOCATED", missing.locationSource)
        assertNull(missing.latitude)
        assertNull(missing.longitude)

        // Android Location.getAccuracy() contract is @FloatRange(from = 0.0) when hasAccuracy()==true
        val measuredZero = GpsQualityHelper.evaluateFix(12.97, 77.59, 0f, 10_000L, 10_000L)
        assertEquals("GPS", measuredZero.locationSource)
        assertEquals(12.97, measuredZero.latitude!!, 0.0001)
        assertEquals(0f, measuredZero.accuracyM)

        listOf(-0.1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 25.01f).forEach { bad ->
            val res = GpsQualityHelper.evaluateFix(12.97, 77.59, bad, 10_000L, 10_000L)
            assertEquals("Expected UNLOCATED for accuracy=$bad", "UNLOCATED", res.locationSource)
            assertNull(res.latitude)
            assertNull(res.longitude)
        }
    }

    @Test
    fun evaluateFix_validatesLatitudeAndLongitudeBounds() {
        val validMin = GpsQualityHelper.evaluateFix(-90.0, -180.0, 5f, 10_000L, 10_000L)
        val validMax = GpsQualityHelper.evaluateFix(90.0, 180.0, 5f, 10_000L, 10_000L)
        assertEquals("GPS", validMin.locationSource)
        assertEquals("GPS", validMax.locationSource)

        listOf(
            -90.0001 to 77.59,
            90.0001 to 77.59,
            12.97 to -180.0001,
            12.97 to 180.0001,
            12.97 to Double.POSITIVE_INFINITY
        ).forEach { (lat, lon) ->
            val res = GpsQualityHelper.evaluateFix(lat, lon, 5f, 10_000L, 10_000L)
            assertEquals("UNLOCATED", res.locationSource)
            assertNull(res.latitude)
            assertNull(res.longitude)
        }
    }

    @Test
    fun evaluateFix_usesMonotonicFreshnessAcrossWallClockJumps_andRejectsStaleMonotonic() {
        val fixMono = 500_000_000_000L
        val frameMonoFresh = fixMono + 4_000_000_000L // 4s elapsed -> fresh
        val frameMonoStale = fixMono + 10_500_000_000L // 10.5s elapsed -> stale

        // Even if wall-clock jumped forward 1 hour, monotonic delta (4s) governs freshness
        val freshAcrossJump = GpsQualityHelper.evaluateFix(
            latitude = 12.97,
            longitude = 77.59,
            accuracyM = 8f,
            fixTimestampMs = 100_000L,
            frameTimestampMs = 3_700_000L,
            fixElapsedRealtimeNanos = fixMono,
            frameElapsedRealtimeNanos = frameMonoFresh
        )
        assertEquals("GPS", freshAcrossJump.locationSource)
        assertFalse(freshAcrossJump.isStale)

        // Even if wall-clock looks identical, monotonic >10s is rejected
        val staleDespiteWallClock = GpsQualityHelper.evaluateFix(
            latitude = 12.97,
            longitude = 77.59,
            accuracyM = 8f,
            fixTimestampMs = 100_000L,
            frameTimestampMs = 100_000L,
            fixElapsedRealtimeNanos = fixMono,
            frameElapsedRealtimeNanos = frameMonoStale
        )
        assertEquals("UNLOCATED", staleDespiteWallClock.locationSource)
        assertTrue(staleDespiteWallClock.isStale)
        assertNull(staleDespiteWallClock.latitude)

        // Monotonic fix unreasonably in future (>1s) is rejected
        val futureMono = GpsQualityHelper.isMonotonicFixStale(fixMono + 2_000_000_000L, fixMono)
        assertTrue(futureMono)
    }

    @Test
    fun isFixStale_handlesInvalidReferenceFutureSkewAndOverflowBoundaries() {
        assertTrue(GpsQualityHelper.isFixStale(10_000L, 0L))
        assertTrue(GpsQualityHelper.isFixStale(10_000L, -500L))
        assertTrue(GpsQualityHelper.isFixStale(10_000L, Long.MIN_VALUE))
        assertTrue(GpsQualityHelper.isFixStale(Long.MIN_VALUE, 10_000L))
        assertTrue(GpsQualityHelper.isFixStale(Long.MAX_VALUE, 10_000L))
        assertTrue(GpsQualityHelper.isFixStale(15_000L, 10_000L)) // +5s future > 1s skew
        assertFalse(GpsQualityHelper.isFixStale(10_500L, 10_000L)) // +0.5s minor skew tolerated
        assertTrue(GpsQualityHelper.isFixStale(10_000L, 10_000L, maxAgeMs = -1L))
    }

    @Test
    fun resolveDetectionGps_rejectsExplicitlyStaleSnapshotAndUsesMonotonicTimestamps() {
        val markedStale = FrameGpsSnapshot(
            latitude = 12.97,
            longitude = 77.59,
            accuracyM = 5f,
            gpsTimestampMs = 10_000L,
            frameEntryTimestampMs = 10_000L,
            locationSource = "GPS",
            isStale = true
        )
        assertFalse(markedStale.isValidGps)
        val staleRes = GpsQualityHelper.resolveDetectionGps(markedStale, null, null, null, null, 10_000L)
        assertEquals("UNLOCATED", staleRes.locationSource)
        assertTrue(staleRes.isStale)
        assertNull(staleRes.latitude)
        assertNull(staleRes.longitude)

        // Monotonic-fresh snapshot stays GPS even if wall-clock jumped
        val monoSnap = GpsQualityHelper.captureFrameSnapshot(
            latitude = 12.97,
            longitude = 77.59,
            accuracyM = 6f,
            gpsTimestampMs = 10_000L,
            frameEntryTimestampMs = 999_000L,
            gpsElapsedRealtimeNanos = 200_000_000_000L,
            frameEntryElapsedRealtimeNanos = 203_000_000_000L
        )
        assertTrue(monoSnap.isValidGps)
        val monoRes = GpsQualityHelper.resolveDetectionGps(monoSnap, null, null, null, null, 999_000L)
        assertEquals("GPS", monoRes.locationSource)
        assertEquals(12.97, monoRes.latitude!!, 0.0001)
    }
}
