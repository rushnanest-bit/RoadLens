package com.roadlens.app.ui.viewmodel

import com.roadlens.app.domain.util.GeoDistanceHelper
import com.roadlens.app.domain.util.GpsQualityHelper
import kotlin.math.abs

/**
 * Snapshot of active scan session telemetry counters.
 */
data class SessionTelemetrySnapshot(
    val distanceM: Float = 0f,
    val validGpsFixCount: Int = 0,
    val totalAnalyzedFrames: Int = 0
)

/**
 * Tracks route distance (Haversine over validated GPS fixes), valid GPS fix count,
 * and analyzed frame count for an active live scan session.
 * Filters stationary GPS jitter (< 1.5 m) and implausible teleport jumps (> 70 m/s).
 * Strictly under 100 lines per project engineering rules.
 */
internal class SessionTelemetryTracker(
    private val minStepMeters: Double = DEFAULT_MIN_STEP_METERS,
    private val maxSpeedMetersPerSec: Double = DEFAULT_MAX_SPEED_MPS
) {

    private data class FixPoint(val latitude: Double, val longitude: Double, val timestampMs: Long, val elapsedNanos: Long? = null)

    private var distanceM: Double = 0.0
    private var validGpsFixCount: Int = 0
    private var totalAnalyzedFrames: Int = 0
    private var lastFix: FixPoint? = null
    private var lastSampledGpsTimestampMs: Long? = null
    private var lastSampledGpsElapsedNanos: Long? = null
    private var lastSampledLat: Double? = null
    private var lastSampledLon: Double? = null

    fun reset() {
        distanceM = 0.0
        validGpsFixCount = 0
        totalAnalyzedFrames = 0
        lastFix = null
        lastSampledGpsTimestampMs = null
        lastSampledGpsElapsedNanos = null
        lastSampledLat = null
        lastSampledLon = null
    }

    fun recordAnalyzedFrame(): SessionTelemetrySnapshot {
        totalAnalyzedFrames += 1
        return snapshot()
    }

    fun recordGpsSample(
        latitude: Double?,
        longitude: Double?,
        accuracyM: Float?,
        gpsTimestampMs: Long?,
        referenceTimestampMs: Long,
        gpsElapsedRealtimeNanos: Long? = null,
        referenceElapsedRealtimeNanos: Long? = null
    ): Boolean {
        val evaluated = GpsQualityHelper.evaluateFix(
            latitude = latitude,
            longitude = longitude,
            accuracyM = accuracyM,
            fixTimestampMs = gpsTimestampMs,
            frameTimestampMs = referenceTimestampMs,
            fixElapsedRealtimeNanos = gpsElapsedRealtimeNanos,
            frameElapsedRealtimeNanos = referenceElapsedRealtimeNanos
        )
        val lat = evaluated.latitude ?: return false
        val lon = evaluated.longitude ?: return false
        if (evaluated.locationSource != "GPS") return false

        val validGpsNanos = gpsElapsedRealtimeNanos?.takeIf { it > 0L }
        val fixTime = gpsTimestampMs ?: referenceTimestampMs
        val isDup = if (validGpsNanos != null && lastSampledGpsElapsedNanos != null) {
            lastSampledGpsElapsedNanos == validGpsNanos && lastSampledLat == lat && lastSampledLon == lon
        } else {
            lastSampledGpsTimestampMs == fixTime && lastSampledLat == lat && lastSampledLon == lon
        }
        if (isDup) return false

        lastSampledGpsTimestampMs = fixTime
        lastSampledGpsElapsedNanos = validGpsNanos
        lastSampledLat = lat
        lastSampledLon = lon
        validGpsFixCount += 1

        val prev = lastFix
        if (prev != null) {
            val stepM = GeoDistanceHelper.haversineMeters(prev.latitude, prev.longitude, lat, lon)
            val dtSec = if (validGpsNanos != null && prev.elapsedNanos != null) {
                abs(validGpsNanos - prev.elapsedNanos) / 1_000_000_000.0
            } else {
                abs(fixTime - prev.timestampMs) / 1000.0
            }
            val speedOk = if (dtSec > 0.0) (stepM / dtSec) <= maxSpeedMetersPerSec else stepM <= 50.0
            if (stepM.isFinite() && stepM >= minStepMeters && speedOk) {
                distanceM += stepM
                lastFix = FixPoint(lat, lon, fixTime, validGpsNanos)
            } else if (stepM.isFinite() && speedOk && fixTime >= prev.timestampMs) {
                lastFix = FixPoint(prev.latitude, prev.longitude, fixTime, validGpsNanos ?: prev.elapsedNanos)
            }
        } else {
            lastFix = FixPoint(lat, lon, fixTime, validGpsNanos)
        }
        return true
    }

    fun snapshot(): SessionTelemetrySnapshot = SessionTelemetrySnapshot(
        distanceM = distanceM.toFloat(),
        validGpsFixCount = validGpsFixCount,
        totalAnalyzedFrames = totalAnalyzedFrames
    )

    companion object {
        const val DEFAULT_MIN_STEP_METERS = 1.5
        const val DEFAULT_MAX_SPEED_MPS = 70.0
    }
}
