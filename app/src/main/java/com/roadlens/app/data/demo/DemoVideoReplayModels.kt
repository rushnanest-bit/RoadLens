package com.roadlens.app.data.demo

import android.net.Uri

/**
 * Supported video inputs for Demo Mode AI Video Replay.
 * Supports both small bundled app assets and user-selected document/gallery URIs.
 */
sealed interface DemoVideoSource {
    val label: String

    data class BundledAsset(
        val assetPath: String,
        override val label: String = assetPath.substringAfterLast('/').ifBlank { assetPath }
    ) : DemoVideoSource

    data class ContentUri(
        val uri: Uri,
        override val label: String = deriveLabel(runCatching { uri.lastPathSegment }.getOrNull())
    ) : DemoVideoSource {
        companion object {
            internal fun deriveLabel(lastPathSegment: String?): String =
                lastPathSegment?.takeIf { it.isNotBlank() } ?: "Selected Video"
        }
    }
}

/**
 * Basic container metadata extracted before sampling video frames.
 */
data class DemoVideoMetadata(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val hasVideoTrack: Boolean? = null
)

/**
 * Tunable parameters for deterministic AI Video Replay sampling and session metadata.
 */
data class DemoVideoReplayConfig(
    val sampleIntervalMs: Long = DEFAULT_SAMPLE_INTERVAL_MS,
    val maxFrameDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX,
    val vehicleLabel: String = DEFAULT_VEHICLE_LABEL,
    val routeLabelPrefix: String = DEFAULT_ROUTE_PREFIX
) {
    companion object {
        const val DEFAULT_SAMPLE_INTERVAL_MS = 1_000L
        const val DEFAULT_MAX_DIMENSION_PX = 960
        const val DEFAULT_VEHICLE_LABEL = "DEMO-VIDEO"
        const val DEFAULT_ROUTE_PREFIX = "AI Video Replay"
    }
}

/**
 * Observable lifecycle and progress state for Demo Mode AI Video Replay.
 */
sealed interface DemoVideoReplayState {
    data object Idle : DemoVideoReplayState

    data class Running(
        val sourceLabel: String,
        val sessionId: String?,
        val processedFrames: Int,
        val totalFrames: Int,
        val currentPositionMs: Long,
        val durationMs: Long,
        val detectionsPersisted: Int
    ) : DemoVideoReplayState {
        val progressFraction: Float
            get() = if (totalFrames <= 0) 0f else (processedFrames.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
    }

    data class Completed(
        val sourceLabel: String,
        val sessionId: String,
        val processedFrames: Int,
        val totalFrames: Int,
        val durationMs: Long,
        val detectionsPersisted: Int
    ) : DemoVideoReplayState

    data class Cancelled(
        val sourceLabel: String,
        val sessionId: String?,
        val processedFrames: Int,
        val totalFrames: Int,
        val detectionsPersisted: Int,
        val reason: String
    ) : DemoVideoReplayState

    data class Failed(
        val sourceLabel: String,
        val sessionId: String?,
        val processedFrames: Int,
        val totalFrames: Int,
        val detectionsPersisted: Int,
        val message: String
    ) : DemoVideoReplayState
}
