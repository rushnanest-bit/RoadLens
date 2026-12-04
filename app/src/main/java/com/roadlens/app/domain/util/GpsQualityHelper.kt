package com.roadlens.app.domain.util

import android.location.Location
import kotlin.math.abs

/**
 * Result of evaluating GPS coordinate accuracy and timestamp freshness against frame capture time.
 */
data class EvaluatedGpsFix(
    val latitude: Double?,
    val longitude: Double?,
    val accuracyM: Float?,
    val locationSource: String,
    val isStale: Boolean = false
)

/**
 * Display status category for live GPS readiness telemetry.
 */
enum class GpsFixStatus {
    ACQUIRING,
    STALE,
    WEAK,
    LOCKED
}

/**
 * Pure validation utilities for GPS accuracy and timestamp staleness gating.
 * Strictly under 100 lines per project engineering rules.
 */
object GpsQualityHelper {

    const val MAX_ACCURACY_METERS = 25f
    const val MAX_FIX_AGE_MS = 10_000L

    fun isFixStale(
        fixTimestampMs: Long?,
        referenceTimestampMs: Long,
        maxAgeMs: Long = MAX_FIX_AGE_MS
    ): Boolean {
        if (fixTimestampMs == null || fixTimestampMs <= 0L) return true
        return abs(referenceTimestampMs - fixTimestampMs) > maxAgeMs
    }

    fun evaluateFix(
        latitude: Double?,
        longitude: Double?,
        accuracyM: Float?,
        fixTimestampMs: Long?,
        frameTimestampMs: Long,
        maxAccuracyM: Float = MAX_ACCURACY_METERS,
        maxAgeMs: Long = MAX_FIX_AGE_MS
    ): EvaluatedGpsFix {
        if (latitude == null || longitude == null || !latitude.isFinite() || !longitude.isFinite()) {
            return EvaluatedGpsFix(null, null, accuracyM, "UNLOCATED", isStale = false)
        }
        val stale = isFixStale(fixTimestampMs, frameTimestampMs, maxAgeMs)
        val accurate = accuracyM == null || (accuracyM.isFinite() && accuracyM in 0f..maxAccuracyM)
        if (stale || !accurate) {
            return EvaluatedGpsFix(null, null, accuracyM, "UNLOCATED", isStale = stale)
        }
        return EvaluatedGpsFix(latitude, longitude, accuracyM, "GPS", isStale = false)
    }

    fun classifyStatus(
        location: Location?,
        nowMs: Long = System.currentTimeMillis()
    ): GpsFixStatus {
        if (location == null) return GpsFixStatus.ACQUIRING
        if (isFixStale(location.time, nowMs)) return GpsFixStatus.STALE
        if (location.hasAccuracy() && location.accuracy > MAX_ACCURACY_METERS) return GpsFixStatus.WEAK
        return GpsFixStatus.LOCKED
    }

    fun formatStatusLabel(
        location: Location?,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<GpsFixStatus, String> = when (classifyStatus(location, nowMs)) {
        GpsFixStatus.ACQUIRING -> GpsFixStatus.ACQUIRING to "GPS: Acquiring satellite fix..."
        GpsFixStatus.STALE -> GpsFixStatus.STALE to "GPS: Stale fix (reacquiring...)"
        GpsFixStatus.WEAK -> GpsFixStatus.WEAK to "GPS: Weak fix (${location?.accuracy?.toInt() ?: 0}m)"
        GpsFixStatus.LOCKED -> GpsFixStatus.LOCKED to "GPS: Locked (${location?.accuracy?.toInt() ?: 0}m accuracy)"
    }
}
