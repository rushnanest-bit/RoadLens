package com.roadlens.app.domain.util

import com.roadlens.app.domain.model.RoadDetection
import kotlin.math.abs

/**
 * Session-scoped spatial/temporal deduplicator for live camera detections.
 * Suppresses consecutive-frame duplicates while supporting controlled re-capture
 * so stationary vehicles do not permanently suppress persistent defects.
 * Strictly under 200 lines per project engineering rules.
 */
class LiveDetectionDeduplicator(
    private val trackingExpiryMs: Long = 3500L,
    private val recaptureIntervalMs: Long = 10000L,
    private val iouThreshold: Float = 0.15f,
    private val maxCenterDistance: Float = 0.25f
) {
    private data class TrackedDefect(
        val classIndex: Int,
        var normLeft: Float,
        var normTop: Float,
        var normRight: Float,
        var normBottom: Float,
        var lastCapturedAtMs: Long,
        var lastSeenAtMs: Long
    )

    private var activeSessionId: String? = null
    private val trackedDefects = mutableListOf<TrackedDefect>()

    @Synchronized
    fun reset(sessionId: String? = null) {
        activeSessionId = sessionId
        trackedDefects.clear()
    }

    @Synchronized
    fun filterAccepted(
        sessionId: String,
        detections: List<RoadDetection>,
        timestampMs: Long
    ): List<RoadDetection> {
        if (activeSessionId != sessionId) {
            activeSessionId = sessionId
            trackedDefects.clear()
        }

        trackedDefects.removeAll { timestampMs - it.lastSeenAtMs > trackingExpiryMs || timestampMs < it.lastSeenAtMs }

        if (detections.isEmpty()) return emptyList()

        val accepted = mutableListOf<RoadDetection>()
        for (det in detections) {
            val match = trackedDefects.firstOrNull { tracked ->
                tracked.classIndex == det.classIndex &&
                    abs(timestampMs - tracked.lastSeenAtMs) <= trackingExpiryMs &&
                    (GeometryUtils.calculateIoU(
                        det.normLeft, det.normTop, det.normRight, det.normBottom,
                        tracked.normLeft, tracked.normTop, tracked.normRight, tracked.normBottom
                    ) > iouThreshold || GeometryUtils.areCentersClose(
                        det.normLeft, det.normTop, det.normRight, det.normBottom,
                        tracked.normLeft, tracked.normTop, tracked.normRight, tracked.normBottom,
                        maxHorizontalDistance = maxCenterDistance,
                        maxVerticalDistance = maxCenterDistance
                    ))
            }

            if (match == null) {
                trackedDefects.add(
                    TrackedDefect(
                        classIndex = det.classIndex,
                        normLeft = det.normLeft,
                        normTop = det.normTop,
                        normRight = det.normRight,
                        normBottom = det.normBottom,
                        lastCapturedAtMs = timestampMs,
                        lastSeenAtMs = timestampMs
                    )
                )
                accepted.add(det)
            } else {
                match.normLeft = det.normLeft
                match.normTop = det.normTop
                match.normRight = det.normRight
                match.normBottom = det.normBottom
                match.lastSeenAtMs = timestampMs

                if (timestampMs - match.lastCapturedAtMs >= recaptureIntervalMs) {
                    match.lastCapturedAtMs = timestampMs
                    accepted.add(det)
                }
            }
        }
        return accepted
    }
}
