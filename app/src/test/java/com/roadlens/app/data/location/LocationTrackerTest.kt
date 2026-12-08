package com.roadlens.app.data.location

import android.location.Location
import android.os.Looper
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.tasks.CancellationToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying [LocationTracker] idempotency, CancellationTokenSource cancellation,
 * late-result rejection, restart safety, and monotonic/timestamp freshness ordering.
 */
class LocationTrackerTest {

    private class FakeLocationGateway : LocationClientGateway {
        var lastLocationCalls = 0
        var currentLocationCalls = 0
        var requestUpdatesCalls = 0
        var removeUpdatesCalls = 0
        var throwOnRequestUpdates: Throwable? = null

        val lastLocationCallbacks = mutableListOf<(Location?) -> Unit>()
        val currentLocationTokens = mutableListOf<CancellationToken>()
        val currentLocationCallbacks = mutableListOf<(Location?) -> Unit>()
        val registeredCallbacks = mutableListOf<LocationCallback>()

        override fun getLastLocation(onSuccess: (Location?) -> Unit) {
            lastLocationCalls++
            lastLocationCallbacks += onSuccess
        }

        override fun getCurrentLocation(
            priority: Int,
            cancellationToken: CancellationToken,
            onSuccess: (Location?) -> Unit
        ) {
            currentLocationCalls++
            currentLocationTokens += cancellationToken
            currentLocationCallbacks += onSuccess
        }

        override fun requestLocationUpdates(
            request: LocationRequest,
            callback: LocationCallback,
            looper: Looper?
        ) {
            throwOnRequestUpdates?.let { throw it }
            requestUpdatesCalls++
            registeredCallbacks += callback
        }

        override fun removeLocationUpdates(callback: LocationCallback) {
            removeUpdatesCalls++
            registeredCallbacks.remove(callback)
        }
    }

    private fun testLocation(
        lat: Double = 12.9716,
        lon: Double = 77.5946,
        accuracyM: Float = 5f,
        timeMs: Long = 10_000L,
        monoNanos: Long = 100_000_000_000L
    ): Location = object : Location("gps") {
        override fun getLatitude(): Double = lat
        override fun getLongitude(): Double = lon
        override fun hasAccuracy(): Boolean = true
        override fun getAccuracy(): Float = accuracyM
        override fun getTime(): Long = timeMs
        override fun getElapsedRealtimeNanos(): Long = monoNanos
    }

    @Test
    fun startTracking_isIdempotentAndRegistersOnlyOneCallback() {
        val gateway = FakeLocationGateway()
        val tracker = LocationTracker(gateway, looperProvider = { null })

        tracker.startTracking()
        tracker.startTracking()
        tracker.startTracking()

        assertEquals(1, gateway.lastLocationCalls)
        assertEquals(1, gateway.currentLocationCalls)
        assertEquals(1, gateway.requestUpdatesCalls)
        assertEquals(1, gateway.registeredCallbacks.size)
        assertFalse(gateway.currentLocationTokens.single().isCancellationRequested)
    }

    @Test
    fun stopTracking_whenRepeatedOrWithoutStart_isSafeAndRemovesCallbackOnce() {
        val gateway = FakeLocationGateway()
        val tracker = LocationTracker(gateway, looperProvider = { null })

        tracker.stopTracking()
        assertEquals(0, gateway.removeUpdatesCalls)

        tracker.startTracking()
        tracker.stopTracking()
        tracker.stopTracking()
        tracker.stopTracking()

        assertEquals(1, gateway.removeUpdatesCalls)
        assertTrue(gateway.registeredCallbacks.isEmpty())
        assertTrue(gateway.currentLocationTokens.single().isCancellationRequested)
    }

    @Test
    fun stopTracking_cancelsPendingInitialLocationAndIgnoresLateResults() {
        val gateway = FakeLocationGateway()
        val tracker = LocationTracker(gateway, looperProvider = { null })

        tracker.startTracking()
        val token = gateway.currentLocationTokens.single()
        val activeCallback = gateway.registeredCallbacks.single()
        assertFalse(token.isCancellationRequested)

        tracker.stopTracking()
        assertTrue(token.isCancellationRequested)

        val lateCurrent = testLocation(lat = 12.98, timeMs = 20_000L, monoNanos = 200_000_000_000L)
        val lateLast = testLocation(lat = 12.99, timeMs = 30_000L, monoNanos = 300_000_000_000L)
        val lateUpdate = testLocation(lat = 13.00, timeMs = 40_000L, monoNanos = 400_000_000_000L)

        gateway.currentLocationCallbacks.single().invoke(lateCurrent)
        gateway.lastLocationCallbacks.single().invoke(lateLast)
        activeCallback.onLocationResult(LocationResult.create(listOf(lateUpdate)))

        assertNull(tracker.currentLocation.value)
    }

    @Test
    fun restartTracking_worksAfterStopAndBlocksPreviousGenerationInitialResults() {
        val gateway = FakeLocationGateway()
        val tracker = LocationTracker(gateway, looperProvider = { null })

        tracker.startTracking()
        val gen1Token = gateway.currentLocationTokens[0]
        val gen1CurrentCallback = gateway.currentLocationCallbacks[0]

        tracker.stopTracking()
        assertTrue(gen1Token.isCancellationRequested)

        tracker.startTracking()
        val gen2Token = gateway.currentLocationTokens[1]
        val gen2CurrentCallback = gateway.currentLocationCallbacks[1]
        assertFalse(gen2Token.isCancellationRequested)
        assertEquals(2, gateway.requestUpdatesCalls)
        assertEquals(1, gateway.registeredCallbacks.size)

        // Even if gen1 had a higher timestamp, stale gen1 initial callback must be ignored
        val staleGen1Loc = testLocation(lat = 12.91, timeMs = 99_000L, monoNanos = 999_000_000_000L)
        gen1CurrentCallback.invoke(staleGen1Loc)
        assertNull(tracker.currentLocation.value)

        val activeGen2Loc = testLocation(lat = 12.97, timeMs = 50_000L, monoNanos = 500_000_000_000L)
        gen2CurrentCallback.invoke(activeGen2Loc)
        assertSame(activeGen2Loc, tracker.currentLocation.value)
    }

    @Test
    fun activeTracking_preservesAccuracyAndMonotonicTimestampOrdering() {
        val gateway = FakeLocationGateway()
        val tracker = LocationTracker(gateway, looperProvider = { null })
        tracker.startTracking()

        val callback = gateway.registeredCallbacks.single()
        val first = testLocation(accuracyM = 4.5f, timeMs = 10_000L, monoNanos = 200_000_000_000L)
        val staleMono = testLocation(accuracyM = 3.0f, timeMs = 20_000L, monoNanos = 150_000_000_000L)
        val newerMono = testLocation(accuracyM = 6.0f, timeMs = 15_000L, monoNanos = 250_000_000_000L)

        callback.onLocationResult(LocationResult.create(listOf(first)))
        assertSame(first, tracker.currentLocation.value)
        assertEquals(4.5f, tracker.currentLocation.value?.accuracy)

        callback.onLocationResult(LocationResult.create(listOf(staleMono)))
        assertSame(first, tracker.currentLocation.value)

        callback.onLocationResult(LocationResult.create(listOf(newerMono)))
        assertSame(newerMono, tracker.currentLocation.value)
    }

    @Test
    fun requestLocationUpdatesFailure_resetsTrackingStateSoSubsequentStartWorks() {
        val gateway = FakeLocationGateway().apply {
            throwOnRequestUpdates = SecurityException("Missing location permission")
        }
        val tracker = LocationTracker(gateway, looperProvider = { null })

        tracker.startTracking()
        assertTrue(gateway.currentLocationTokens.single().isCancellationRequested)
        assertEquals(0, gateway.requestUpdatesCalls)

        gateway.throwOnRequestUpdates = null
        tracker.startTracking()
        assertEquals(1, gateway.requestUpdatesCalls)
        assertFalse(gateway.currentLocationTokens[1].isCancellationRequested)
    }
}
