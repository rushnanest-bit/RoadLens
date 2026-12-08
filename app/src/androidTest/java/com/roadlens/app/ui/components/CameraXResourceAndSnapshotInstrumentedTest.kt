package com.roadlens.app.ui.components

import android.location.Location
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.domain.util.GpsFixStatus
import com.roadlens.app.domain.util.GpsQualityHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android instrumented tests verifying Android Location contract behavior (hasAccuracy(),
 * measured 0f accuracy, elapsedRealtimeNanos monotonic freshness) and ImageProxy closer guarantees.
 */
@RunWith(AndroidJUnit4::class)
class CameraXResourceAndSnapshotInstrumentedTest {

    @Test
    fun captureFrameSnapshot_rejectsLocationWithoutHasAccuracy_andAcceptsMeasuredZeroAccuracy() {
        val noAccuracyLoc = Location("gps").apply {
            latitude = 12.9716
            longitude = 77.5946
            time = 9_500L
            elapsedRealtimeNanos = 500_000_000_000L
            // Note: getAccuracy() returns 0.0f by default, but hasAccuracy() is false!
        }
        assertFalse(noAccuracyLoc.hasAccuracy())
        val missingAccSnap = GpsQualityHelper.captureFrameSnapshot(
            location = noAccuracyLoc,
            frameEntryTimestampMs = 10_000L,
            frameEntryElapsedRealtimeNanos = 502_000_000_000L
        )
        assertFalse(missingAccSnap.isValidGps)
        assertEquals("UNLOCATED", missingAccSnap.locationSource)
        assertNull(missingAccSnap.latitude)
        assertNull(missingAccSnap.longitude)
        assertEquals(GpsFixStatus.ACQUIRING, GpsQualityHelper.classifyStatus(noAccuracyLoc, 10_000L, 502_000_000_000L))

        val measuredZeroLoc = Location("gps").apply {
            latitude = 12.9716
            longitude = 77.5946
            accuracy = 0f
            time = 9_500L
            elapsedRealtimeNanos = 500_000_000_000L
        }
        assertTrue(measuredZeroLoc.hasAccuracy())
        val zeroAccSnap = GpsQualityHelper.captureFrameSnapshot(
            location = measuredZeroLoc,
            frameEntryTimestampMs = 10_000L,
            frameEntryElapsedRealtimeNanos = 502_000_000_000L
        )
        assertTrue(zeroAccSnap.isValidGps)
        assertEquals("GPS", zeroAccSnap.locationSource)
        assertEquals(12.9716, zeroAccSnap.latitude!!, 0.00001)
    }

    @Test
    fun captureFrameSnapshot_usesMonotonicElapsedRealtimeNanosAcrossWallClockShift() {
        val loc = Location("gps").apply {
            latitude = 12.9716
            longitude = 77.5946
            accuracy = 6f
            time = 10_000L
            elapsedRealtimeNanos = 200_000_000_000L
        }
        // Wall clock jumped +1 hour, but monotonic delta is only 3 seconds
        val snap = GpsQualityHelper.captureFrameSnapshot(
            location = loc,
            frameEntryTimestampMs = 3_610_000L,
            frameEntryElapsedRealtimeNanos = 203_000_000_000L
        )
        assertTrue(snap.isValidGps)
        assertFalse(snap.isStale)
        assertEquals(200_000_000_000L, snap.gpsElapsedRealtimeNanos)
        assertEquals(203_000_000_000L, snap.frameEntryElapsedRealtimeNanos)
    }

    @Test
    fun processImageProxyWithCloser_closesEvenWhenAnalysisThrows() {
        var closed = false
        var failed = false
        try {
            processImageProxyWithCloser(
                isScanningActive = true,
                nowMs = 5_000L,
                lastAnalyzedMs = 0L,
                onUpdateLastAnalyzedMs = {},
                closeImage = { closed = true },
                analyze = { throw RuntimeException("ImageProxy failure") },
                onAnalysisReady = {}
            )
        } catch (_: RuntimeException) {
            failed = true
        }
        assertTrue(failed)
        assertTrue(closed)
    }
}
