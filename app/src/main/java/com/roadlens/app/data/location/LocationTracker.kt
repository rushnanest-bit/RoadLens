package com.roadlens.app.data.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.os.Looper
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal interface LocationClientGateway {
    fun getLastLocation(onSuccess: (Location?) -> Unit)
    fun getCurrentLocation(priority: Int, cancellationToken: CancellationToken, onSuccess: (Location?) -> Unit)
    fun requestLocationUpdates(request: LocationRequest, callback: LocationCallback, looper: Looper?)
    fun removeLocationUpdates(callback: LocationCallback)
}

private class FusedLocationClientGateway(
    private val client: FusedLocationProviderClient
) : LocationClientGateway {
    @SuppressLint("MissingPermission")
    override fun getLastLocation(onSuccess: (Location?) -> Unit) {
        client.lastLocation.addOnSuccessListener { onSuccess(it) }
    }

    @SuppressLint("MissingPermission")
    override fun getCurrentLocation(priority: Int, cancellationToken: CancellationToken, onSuccess: (Location?) -> Unit) {
        client.getCurrentLocation(priority, cancellationToken).addOnSuccessListener { onSuccess(it) }
    }

    @SuppressLint("MissingPermission")
    override fun requestLocationUpdates(request: LocationRequest, callback: LocationCallback, looper: Looper?) {
        client.requestLocationUpdates(request, callback, looper)
    }

    override fun removeLocationUpdates(callback: LocationCallback) {
        client.removeLocationUpdates(callback)
    }
}

/**
 * Manages fused GPS tracking for geo-tagging road inspection events with idempotent start/stop
 * lifecycle management and cancellation of stale initial location requests.
 * Maintained well below 200 lines strictly per project engineering rules.
 */
class LocationTracker internal constructor(
    private val gateway: LocationClientGateway,
    private val looperProvider: () -> Looper? = { Looper.getMainLooper() }
) {
    constructor(context: Context) : this(
        gateway = FusedLocationClientGateway(
            LocationServices.getFusedLocationProviderClient(context.applicationContext)
        )
    )

    private val lock = Any()
    private val _currentLocation = MutableStateFlow<Location?>(null)
    val currentLocation: StateFlow<Location?> = _currentLocation.asStateFlow()

    @Volatile
    private var isTracking: Boolean = false
    private var trackingGeneration: Long = 0L
    private var currentLocationCancellationSource: CancellationTokenSource? = null

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val candidate = result.lastLocation ?: return
            synchronized(lock) {
                if (isTracking) {
                    updateIfNewer(candidate)
                }
            }
        }
    }

    fun startTracking() {
        synchronized(lock) {
            if (isTracking) return
            isTracking = true
            val generation = ++trackingGeneration
            currentLocationCancellationSource?.cancel()
            val cancellationSource = CancellationTokenSource()
            currentLocationCancellationSource = cancellationSource

            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1500L)
                .setMinUpdateIntervalMillis(1000L)
                .build()

            runCatching {
                gateway.getLastLocation { loc ->
                    loc?.let { deliverIfActive(generation, it) }
                }
            }
            runCatching {
                gateway.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancellationSource.token) { loc ->
                    loc?.let { deliverIfActive(generation, it) }
                }
            }
            val registered = runCatching {
                gateway.requestLocationUpdates(request, callback, looperProvider())
            }.isSuccess
            if (!registered) {
                isTracking = false
                if (currentLocationCancellationSource === cancellationSource) {
                    currentLocationCancellationSource = null
                }
                runCatching { cancellationSource.cancel() }
            }
        }
    }

    private fun deliverIfActive(generation: Long, candidate: Location) {
        synchronized(lock) {
            if (isTracking && trackingGeneration == generation) {
                updateIfNewer(candidate)
            }
        }
    }

    private fun updateIfNewer(candidate: Location) {
        val existing = _currentLocation.value
        val isNewer = when {
            existing == null -> true
            candidate.elapsedRealtimeNanos > 0L && existing.elapsedRealtimeNanos > 0L ->
                candidate.elapsedRealtimeNanos >= existing.elapsedRealtimeNanos
            else -> candidate.time >= existing.time
        }
        if (isNewer) {
            _currentLocation.value = candidate
        }
    }

    fun stopTracking() {
        val cancellationSource: CancellationTokenSource?
        synchronized(lock) {
            if (!isTracking) return
            isTracking = false
            cancellationSource = currentLocationCancellationSource
            currentLocationCancellationSource = null
        }
        runCatching { cancellationSource?.cancel() }
        runCatching { gateway.removeLocationUpdates(callback) }
    }
}
