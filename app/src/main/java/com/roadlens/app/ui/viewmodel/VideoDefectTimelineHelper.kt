package com.roadlens.app.ui.viewmodel

import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.VideoDefectRecord
import com.roadlens.app.domain.util.GeometryUtils
import com.roadlens.app.domain.util.TimeFormatter
import kotlin.math.abs

/**
 * Pure helper deduplicating video scan detections into a sorted [VideoDefectRecord] timeline.
 * Strictly under 50 lines per project engineering rules.
 */
internal object VideoDefectTimelineHelper {

    fun mergeFrameDetections(
        existing: List<VideoDefectRecord>,
        detections: List<RoadDetection>,
        frameTimeMs: Long
    ): List<VideoDefectRecord> {
        val timeline = existing.toMutableList()
        for (det in detections) {
            val idx = timeline.indexOfFirst { r ->
                r.classIndex == det.classIndex && abs(frameTimeMs - r.timestampMs) <= 1200L &&
                    (GeometryUtils.calculateIoU(det.normLeft, det.normTop, det.normRight, det.normBottom, r.normLeft, r.normTop, r.normRight, r.normBottom) > 0.15f ||
                        GeometryUtils.areCentersClose(det.normLeft, det.normTop, det.normRight, det.normBottom, r.normLeft, r.normTop, r.normRight, r.normBottom))
            }
            if (idx >= 0) {
                val cur = timeline[idx]
                if (det.confidence > cur.confidence) {
                    timeline[idx] = cur.copy(confidence = det.confidence, timestampMs = frameTimeMs, timeFormatted = TimeFormatter.formatMmSs(frameTimeMs))
                }
            } else {
                timeline.add(VideoDefectRecord(timeline.size + 1, det.className, det.classIndex, det.confidence, frameTimeMs, TimeFormatter.formatMmSs(frameTimeMs), det.left, det.top, det.right, det.bottom, det.normLeft, det.normTop, det.normRight, det.normBottom))
            }
        }
        timeline.sortBy { it.timestampMs }
        return timeline
    }
}
