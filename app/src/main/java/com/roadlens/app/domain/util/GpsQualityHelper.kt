package com.roadlens.app.domain.util

import android.location.Location
import com.roadlens.app.domain.model.FrameGpsSnapshot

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
enum class GpsFixStatus { ACQUIRING, STALE, WEAK, LOCKED }

/**
 * Pure validation utilities for GPS accuracy, coordinate bounds, and monotonic/wall-clock freshness.
 * Per Android Location contract: Location.getAccuracy() is @FloatRange(from = 0.0) and only valid
 * when Location.hasAccuracy() is true (otherwise defaulting to 0f); missing accuracy is mapped to null
 * and rejected as UNLOCATED, whereas explicit measured 0f with hasAccuracy()==true is valid within 0..25m.
 * Strictly under 200 lines per project engineering rules.
 */
object GpsQualityHelper {

    const val MAX_ACCURACY_METERS = 25f
    const val MAX_FIX_AGE_MS = 10_000L
    const val MAX_FUTURE_SKEW_MS = 1_000L
    private const val NANOS_PER_MS = 1_000_000L

    fun areCoordinatesValid(latitude: Double?, longitude: Double?): Boolean =
        latitude != null && longitude != null &&
            latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0

    fun isMonotonicFixStale(
        fixElapsedRealtimeNanos: Long?,
        referenceElapsedRealtimeNanos: Long?,
        maxAgeMs: Long = MAX_FIX_AGE_MS
    ): Boolean {
        if (fixElapsedRealtimeNanos == null || fixElapsedRealtimeNanos <= 0L) return true
        if (referenceElapsedRealtimeNanos == null || referenceElapsedRealtimeNanos <= 0L || maxAgeMs < 0L) return true
        val maxAgeNanos = if (maxAgeMs > Long.MAX_VALUE / NANOS_PER_MS) Long.MAX_VALUE else maxAgeMs * NANOS_PER_MS
        val maxFutureNanos = MAX_FUTURE_SKEW_MS * NANOS_PER_MS
        return if (referenceElapsedRealtimeNanos >= fixElapsedRealtimeNanos) {
            (referenceElapsedRealtimeNanos - fixElapsedRealtimeNanos) > maxAgeNanos
        } else {
            (fixElapsedRealtimeNanos - referenceElapsedRealtimeNanos) > maxFutureNanos
        }
    }

    /**
     * Wall-clock epoch fallback used only when monotonic elapsedRealtimeNanos timestamps are unavailable
     * on either the GPS fix or frame entry. Rejects non-positive values, avoids overflow, and rejects
     * fixes unreasonably ahead of reference time (> MAX_FUTURE_SKEW_MS).
     */
    fun isFixStale(fixTimestampMs: Long?, referenceTimestampMs: Long, maxAgeMs: Long = MAX_FIX_AGE_MS): Boolean {
        if (fixTimestampMs == null || fixTimestampMs <= 0L) return true
        if (referenceTimestampMs <= 0L || maxAgeMs < 0L) return true
        return if (referenceTimestampMs >= fixTimestampMs) {
            (referenceTimestampMs - fixTimestampMs) > maxAgeMs
        } else {
            (fixTimestampMs - referenceTimestampMs) > MAX_FUTURE_SKEW_MS
        }
    }

    fun evaluateFix(
        latitude: Double?,
        longitude: Double?,
        accuracyM: Float?,
        fixTimestampMs: Long?,
        frameTimestampMs: Long,
        maxAccuracyM: Float = MAX_ACCURACY_METERS,
        maxAgeMs: Long = MAX_FIX_AGE_MS,
        fixElapsedRealtimeNanos: Long? = null,
        frameElapsedRealtimeNanos: Long? = null
    ): EvaluatedGpsFix {
        if (!areCoordinatesValid(latitude, longitude)) {
            return EvaluatedGpsFix(null, null, accuracyM, "UNLOCATED", isStale = false)
        }
        val useMonotonic = fixElapsedRealtimeNanos != null && fixElapsedRealtimeNanos > 0L &&
            frameElapsedRealtimeNanos != null && frameElapsedRealtimeNanos > 0L
        val stale = if (useMonotonic) isMonotonicFixStale(fixElapsedRealtimeNanos, frameElapsedRealtimeNanos, maxAgeMs)
        else isFixStale(fixTimestampMs, frameTimestampMs, maxAgeMs)
        val validMaxAcc = maxAccuracyM.isFinite() && maxAccuracyM >= 0f
        val accurate = validMaxAcc && accuracyM != null && accuracyM.isFinite() && accuracyM in 0f..maxAccuracyM
        if (stale || !accurate) return EvaluatedGpsFix(null, null, accuracyM, "UNLOCATED", isStale = stale)
        return EvaluatedGpsFix(latitude, longitude, accuracyM, "GPS", isStale = false)
    }

    fun captureFrameSnapshot(location: Location?, frameEntryTimestampMs: Long, frameEntryElapsedRealtimeNanos: Long? = null): FrameGpsSnapshot =
        captureFrameSnapshot(
            latitude = location?.latitude,
            longitude = location?.longitude,
            accuracyM = if (location != null && location.hasAccuracy()) location.accuracy else null,
            gpsTimestampMs = location?.time,
            frameEntryTimestampMs = frameEntryTimestampMs,
            gpsElapsedRealtimeNanos = location?.elapsedRealtimeNanos?.takeIf { it > 0L },
            frameEntryElapsedRealtimeNanos = frameEntryElapsedRealtimeNanos?.takeIf { it > 0L }
        )

    fun captureFrameSnapshot(
        latitude: Double?,
        longitude: Double?,
        accuracyM: Float?,
        gpsTimestampMs: Long?,
        frameEntryTimestampMs: Long,
        gpsElapsedRealtimeNanos: Long? = null,
        frameEntryElapsedRealtimeNanos: Long? = null
    ): FrameGpsSnapshot {
        val evaluated = evaluateFix(
            latitude, longitude, accuracyM, gpsTimestampMs, frameEntryTimestampMs,
            fixElapsedRealtimeNanos = gpsElapsedRealtimeNanos, frameElapsedRealtimeNanos = frameEntryElapsedRealtimeNanos
        )
        return FrameGpsSnapshot(
            evaluated.latitude, evaluated.longitude, evaluated.accuracyM, gpsTimestampMs, frameEntryTimestampMs,
            evaluated.locationSource, evaluated.isStale,
            gpsElapsedRealtimeNanos?.takeIf { it > 0L }, frameEntryElapsedRealtimeNanos?.takeIf { it > 0L }
        )
    }

    fun resolveDetectionGps(
        snapshot: FrameGpsSnapshot?,
        fallbackLat: Double?,
        fallbackLon: Double?,
        fallbackAccuracyM: Float?,
        fallbackGpsTimestampMs: Long?,
        fallbackFrameTimestampMs: Long
    ): EvaluatedGpsFix {
        if (snapshot == null) return evaluateFix(fallbackLat, fallbackLon, fallbackAccuracyM, fallbackGpsTimestampMs, fallbackFrameTimestampMs)
        if (snapshot.isStale || snapshot.locationSource != "GPS") return EvaluatedGpsFix(null, null, snapshot.accuracyM, "UNLOCATED", isStale = snapshot.isStale)
        return evaluateFix(
            snapshot.latitude, snapshot.longitude, snapshot.accuracyM, snapshot.gpsTimestampMs, snapshot.frameEntryTimestampMs,
            fixElapsedRealtimeNanos = snapshot.gpsElapsedRealtimeNanos, frameElapsedRealtimeNanos = snapshot.frameEntryElapsedRealtimeNanos
        )
    }

    fun classifyStatus(location: Location?, nowMs: Long = System.currentTimeMillis(), nowElapsedRealtimeNanos: Long? = null): GpsFixStatus {
        if (location == null || !areCoordinatesValid(location.latitude, location.longitude) ||
            !location.hasAccuracy() || !location.accuracy.isFinite() || location.accuracy < 0f
        ) return GpsFixStatus.ACQUIRING
        val useMonotonic = location.elapsedRealtimeNanos > 0L && nowElapsedRealtimeNanos != null && nowElapsedRealtimeNanos > 0L
        val stale = if (useMonotonic) isMonotonicFixStale(location.elapsedRealtimeNanos, nowElapsedRealtimeNanos) else isFixStale(location.time, nowMs)
        if (stale) return GpsFixStatus.STALE
        return if (location.accuracy > MAX_ACCURACY_METERS) GpsFixStatus.WEAK else GpsFixStatus.LOCKED
    }

    fun formatStatusLabel(location: Location?, nowMs: Long = System.currentTimeMillis(), nowElapsedRealtimeNanos: Long? = null): Pair<GpsFixStatus, String> =
        when (classifyStatus(location, nowMs, nowElapsedRealtimeNanos)) {
            GpsFixStatus.ACQUIRING -> GpsFixStatus.ACQUIRING to "GPS: Acquiring satellite fix..."
            GpsFixStatus.STALE -> GpsFixStatus.STALE to "GPS: Stale fix (reacquiring...)"
            GpsFixStatus.WEAK -> GpsFixStatus.WEAK to "GPS: Weak fix (${location?.accuracy?.toInt() ?: 0}m)"
            GpsFixStatus.LOCKED -> GpsFixStatus.LOCKED to "GPS: Locked (${location?.accuracy?.toInt() ?: 0}m accuracy)"
        }
}
