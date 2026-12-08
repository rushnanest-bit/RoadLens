package com.roadlens.app.data.location

import android.content.Context
import android.location.Location
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.tasks.CancellationToken
import com.roadlens.app.domain.util.GpsQualityHelper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests for [LocationTracker] lifecycle, idempotency, cancellation,
 * and Android [Location] accuracy/timestamp preservation.
 */
@RunWith(AndroidJUnit4::class)
class LocationTrackerInstrumentedTest {

    private lateinit var context: Context
    private lateinit var tracker: LocationTracker

    private class FakeAndroidLocationGateway : LocationClientGateway {
        var requestUpdatesCalls = 0
        var removeUpdatesCalls = 0
        val tokens = mutableListOf<CancellationToken>()
        val currentLocationCallbacks = mutableListOf<(Location?) -> Unit>()
        var activeCallback: LocationCallback? = null

        override fun getLastLocation(onSuccess: (Location?) -> Unit) {}

        override fun getCurrentLocation(
            priority: Int,
            cancellationToken: CancellationToken,
            onSuccess: (Location?) -> Unit
        ) {
            tokens += cancellationToken
            currentLocationCallbacks += onSuccess
        }

        override fun requestLocationUpdates(
            request: LocationRequest,
            callback: LocationCallback,
            looper: Looper?
        ) {
            requestUpdatesCalls++
            activeCallback = callback
        }

        override fun removeLocationUpdates(callback: LocationCallback) {
            removeUpdatesCalls++
            if (activeCallback === callback) activeCallback = null
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tracker = LocationTracker(context)
    }

    @Test
    fun testInitialState_isNull() {
        assertNull(tracker.currentLocation.value)
    }

    @Test
    fun testStartAndStopTracking_doesNotCrash() {
        // Must handle missing permission or mock location gracefully without uncaught exceptions
        tracker.startTracking()
        tracker.stopTracking()
        // If it reaches here without crash, lifecycle calls runCatching succeeded
        assertTrue(true)
    }

    @Test
    fun testRepeatedStartAndStop_registersOnceAndCancelsPendingInitialLocation() {
        val gateway = FakeAndroidLocationGateway()
        val fakeTracker = LocationTracker(gateway)

        fakeTracker.startTracking()
        fakeTracker.startTracking()
        assertEquals(1, gateway.requestUpdatesCalls)
        assertEquals(1, gateway.tokens.size)
        assertFalse(gateway.tokens.single().isCancellationRequested)

        fakeTracker.stopTracking()
        fakeTracker.stopTracking()
        assertEquals(1, gateway.removeUpdatesCalls)
        assertTrue(gateway.tokens.single().isCancellationRequested)

        val lateLoc = Location("gps").apply {
            latitude = 12.9716
            longitude = 77.5946
            accuracy = 4.2f
            time = 50_000L
            elapsedRealtimeNanos = 500_000_000_000L
        }
        gateway.currentLocationCallbacks.single().invoke(lateLoc)
        assertNull(fakeTracker.currentLocation.value)
    }

    @Test
    fun testRestartAfterStop_deliversActiveAndroidLocationWithAccuracyAndTimestamps() {
        val gateway = FakeAndroidLocationGateway()
        val fakeTracker = LocationTracker(gateway)

        fakeTracker.startTracking()
        fakeTracker.stopTracking()
        fakeTracker.startTracking()

        assertEquals(2, gateway.requestUpdatesCalls)
        assertFalse(gateway.tokens[1].isCancellationRequested)

        val validLoc = Location("gps").apply {
            latitude = 12.9750
            longitude = 77.6010
            accuracy = 5.0f
            time = 60_000L
            elapsedRealtimeNanos = 600_000_000_000L
        }
        gateway.activeCallback!!.onLocationResult(LocationResult.create(listOf(validLoc)))

        val stored = fakeTracker.currentLocation.value
        assertNotNull(stored)
        assertEquals(5.0f, stored!!.accuracy, 0.001f)
        assertEquals(60_000L, stored.time)
        assertEquals(600_000_000_000L, stored.elapsedRealtimeNanos)

        val snap = GpsQualityHelper.captureFrameSnapshot(stored, 61_000L, 601_000_000_000L)
        assertTrue(snap.isValidGps)
        assertEquals("GPS", snap.locationSource)
    }
}
