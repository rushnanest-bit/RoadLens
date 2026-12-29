package com.roadlens.app.data.demo

import com.roadlens.app.domain.model.RoadDetection

/**
 * Lightweight detection snapshot for a single decoded video timestamp.
 * Stores upright source dimensions and raw YOLO detections without retaining Bitmaps.
 */
data class SampledVideoFrameDetections(
    val timestampMs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
    val detections: List<RoadDetection>
)

/**
 * Generation-scoped, timestamp-indexed detection timeline produced by pre-analysis.
 * Decoupled from persistence deduplication so visible overlays reflect every analyzed frame.
 */
data class DemoVideoAnalysisTimeline(
    val source: DemoVideoSource,
    val generationId: Long,
    val sampleIntervalMs: Long,
    val durationMs: Long,
    val videoWidth: Int,
    val videoHeight: Int,
    val frames: List<SampledVideoFrameDetections>
) {
    fun clampPositionMs(positionMs: Long): Long =
        positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L))

    /**
     * Resolves the active sampled frame for [positionMs] using binary search and
     * sample-and-hold within [sampleIntervalMs]. Missing decoded frames create explicit
     * gaps instead of holding stale detections indefinitely.
     */
    fun frameAt(positionMs: Long): SampledVideoFrameDetections? {
        if (frames.isEmpty() || sampleIntervalMs <= 0L) return null
        val clamped = clampPositionMs(positionMs)
        var low = 0
        var high = frames.lastIndex
        var candidateIndex = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val midTs = frames[mid].timestampMs
            if (midTs <= clamped) {
                candidateIndex = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (candidateIndex < 0) return null
        val candidate = frames[candidateIndex]
        val ageMs = clamped - candidate.timestampMs
        val isFinalTailBoundary =
            (clamped == durationMs) && (candidate.timestampMs + sampleIntervalMs >= durationMs)
        return if (ageMs < sampleIntervalMs || isFinalTailBoundary) candidate else null
    }

    fun detectionsAt(positionMs: Long): List<RoadDetection> =
        frameAt(positionMs)?.detections.orEmpty()

    companion object {
        internal fun build(
            source: DemoVideoSource,
            generationId: Long,
            sampleIntervalMs: Long,
            metadata: DemoVideoMetadata,
            frames: List<SampledVideoFrameDetections>
        ): DemoVideoAnalysisTimeline {
            val (uprightW, uprightH) = VideoFrameSamplingMath.computeUprightDimensions(
                rawWidth = metadata.width,
                rawHeight = metadata.height,
                rotationDegrees = metadata.rotationDegrees
            )
            val fallbackFrame = frames.firstOrNull { it.imageWidth > 0 && it.imageHeight > 0 }
            val resolvedW = if (uprightW > 0) uprightW else fallbackFrame?.imageWidth ?: 0
            val resolvedH = if (uprightH > 0) uprightH else fallbackFrame?.imageHeight ?: 0
            val sortedFrames = frames
                .sortedBy { it.timestampMs }
                .map { it.copy(detections = it.detections.toList()) }
            return DemoVideoAnalysisTimeline(
                source = source,
                generationId = generationId,
                sampleIntervalMs = sampleIntervalMs,
                durationMs = metadata.durationMs.coerceAtLeast(0L),
                videoWidth = resolvedW,
                videoHeight = resolvedH,
                frames = sortedFrames
            )
        }
    }
}
