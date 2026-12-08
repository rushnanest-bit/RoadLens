package com.roadlens.app.domain.model

/**
 * Immutable GPS snapshot captured when a camera frame enters ImageAnalysis before YOLO inference.
 * Keeps GPS fix timestamps (both epoch ms and monotonic elapsedRealtimeNanos) separate from
 * analyzer-entry timestamps so freshness cannot be skewed by wall-clock changes or inference delay.
 */
data class FrameGpsSnapshot(
    val latitude: Double?,
    val longitude: Double?,
    val accuracyM: Float?,
    val gpsTimestampMs: Long?,
    val frameEntryTimestampMs: Long,
    val locationSource: String,
    val isStale: Boolean = false,
    val gpsElapsedRealtimeNanos: Long? = null,
    val frameEntryElapsedRealtimeNanos: Long? = null
) {
    val isValidGps: Boolean
        get() = locationSource == "GPS" && !isStale && latitude != null && longitude != null
}
