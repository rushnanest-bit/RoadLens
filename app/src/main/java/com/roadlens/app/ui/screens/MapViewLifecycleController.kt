package com.roadlens.app.ui.screens

import androidx.lifecycle.Lifecycle
import org.maplibre.android.maps.MapView

/**
 * Minimal lifecycle contract for a map view host so ordering invariants
 * can be verified deterministically in JVM unit tests.
 */
internal interface MapViewLifecycleTarget {
    fun onCreate()
    fun onStart()
    fun onResume()
    fun onPause()
    fun onStop()
    fun onDestroy()
}

/**
 * Single lifecycle owner for a [MapView] instance hosted in Compose.
 * Enforces MapLibre's strict lifecycle ordering:
 * onCreate -> onStart -> onResume -> onPause -> onStop -> onDestroy,
 * prevents duplicate transitions, unwinds active states before destruction,
 * and blocks all callbacks once destroyed.
 */
internal class MapViewLifecycleController(
    private val target: MapViewLifecycleTarget,
    private val onDestroyed: () -> Unit = {}
) {
    constructor(mapView: MapView, onDestroyed: () -> Unit = {}) : this(
        target = object : MapViewLifecycleTarget {
            override fun onCreate() = mapView.onCreate(null)
            override fun onStart() = mapView.onStart()
            override fun onResume() = mapView.onResume()
            override fun onPause() = mapView.onPause()
            override fun onStop() = mapView.onStop()
            override fun onDestroy() = mapView.onDestroy()
        },
        onDestroyed = onDestroyed
    )

    var isCreated: Boolean = false
        private set
    var isStarted: Boolean = false
        private set
    var isResumed: Boolean = false
        private set
    var isDestroyed: Boolean = false
        private set

    fun onCreate() {
        if (isDestroyed || isCreated) return
        target.onCreate()
        isCreated = true
    }

    fun onLifecycleEvent(event: Lifecycle.Event) {
        if (isDestroyed) return
        when (event) {
            Lifecycle.Event.ON_CREATE -> onCreate()
            Lifecycle.Event.ON_START -> start()
            Lifecycle.Event.ON_RESUME -> resume()
            Lifecycle.Event.ON_PAUSE -> pause()
            Lifecycle.Event.ON_STOP -> stop()
            Lifecycle.Event.ON_DESTROY -> destroy()
            Lifecycle.Event.ON_ANY -> Unit
        }
    }

    private fun start() {
        if (isDestroyed || isStarted) return
        if (!isCreated) onCreate()
        target.onStart()
        isStarted = true
    }

    private fun resume() {
        if (isDestroyed || isResumed) return
        if (!isStarted) start()
        target.onResume()
        isResumed = true
    }

    private fun pause() {
        if (isDestroyed || !isResumed) return
        target.onPause()
        isResumed = false
    }

    private fun stop() {
        if (isDestroyed || !isStarted) return
        if (isResumed) pause()
        target.onStop()
        isStarted = false
    }

    fun destroy() {
        if (isDestroyed) return
        if (isResumed) pause()
        if (isStarted) stop()
        if (isCreated) {
            target.onDestroy()
        }
        isDestroyed = true
        onDestroyed()
    }
}
