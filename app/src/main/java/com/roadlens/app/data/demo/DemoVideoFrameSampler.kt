package com.roadlens.app.data.demo

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.core.graphics.scale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Open video decoding session providing upright, resolution-bounded frames for replay inference.
 */
interface VideoFrameSession : AutoCloseable {
    val metadata: DemoVideoMetadata
    fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap?
}

/**
 * Opens [DemoVideoSource] instances as [VideoFrameSession]s.
 */
interface DemoVideoFrameSampler {
    fun openSession(source: DemoVideoSource): VideoFrameSession
}

/**
 * Pure sampling timeline and upright scaling calculations shared by Android and JVM unit tests.
 */
internal object VideoFrameSamplingMath {

    fun normalizeRotation(rotationDegrees: Int): Int =
        ((rotationDegrees % 360) + 360) % 360

    fun computeUprightDimensions(rawWidth: Int, rawHeight: Int, rotationDegrees: Int): Pair<Int, Int> {
        if (rawWidth <= 0 || rawHeight <= 0) return 0 to 0
        val rot = normalizeRotation(rotationDegrees)
        return if (rot == 90 || rot == 270) rawHeight to rawWidth else rawWidth to rawHeight
    }

    fun computeBoundedDimensions(
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        maxDimensionPx: Int
    ): Pair<Int, Int> {
        require(maxDimensionPx > 0) { "maxDimensionPx must be positive" }
        val (uprightW, uprightH) = computeUprightDimensions(rawWidth, rawHeight, rotationDegrees)
        if (uprightW <= 0 || uprightH <= 0) return 0 to 0
        val longest = maxOf(uprightW, uprightH)
        if (longest <= maxDimensionPx) return uprightW to uprightH
        val scale = maxDimensionPx.toFloat() / longest.toFloat()
        return (uprightW * scale).roundToInt().coerceAtLeast(1) to
            (uprightH * scale).roundToInt().coerceAtLeast(1)
    }

    fun computeSampleTimestampsMs(
        durationMs: Long,
        sampleIntervalMs: Long = DemoVideoReplayConfig.DEFAULT_SAMPLE_INTERVAL_MS
    ): List<Long> {
        require(sampleIntervalMs > 0L) { "sampleIntervalMs must be positive" }
        if (durationMs <= 0L) return emptyList()
        val timestamps = ArrayList<Long>(((durationMs / sampleIntervalMs) + 1L).toInt().coerceAtLeast(1))
        var t = 0L
        while (t < durationMs) {
            timestamps.add(t)
            t += sampleIntervalMs
        }
        return timestamps
    }

    fun ensureSoftwareBitmap(bitmap: Bitmap): Bitmap {
        if (bitmap.config != Bitmap.Config.HARDWARE) return bitmap
        val software = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            ?: throw IllegalStateException("Failed to convert hardware frame bitmap to ARGB_8888")
        if (software !== bitmap && !bitmap.isRecycled) {
            bitmap.recycle()
        }
        return software
    }

    fun parseHasVideoTrack(rawValue: String?): Boolean? = when (rawValue?.trim()?.lowercase()) {
        "yes", "true", "1" -> true
        "no", "false", "0" -> false
        else -> null
    }

    fun scaleDownIfNeeded(bitmap: Bitmap, maxDimensionPx: Int): Bitmap {
        require(maxDimensionPx > 0) { "maxDimensionPx must be positive" }
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxDimensionPx) return bitmap
        val scale = maxDimensionPx.toFloat() / longest.toFloat()
        val targetW = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = bitmap.scale(targetW, targetH)
        if (scaled !== bitmap && !bitmap.isRecycled) {
            bitmap.recycle()
        }
        return scaled
    }
}

/**
 * Android [MediaMetadataRetriever]-backed implementation extracting upright frames scaled to <= 960 px.
 */
class AndroidDemoVideoFrameSampler(
    private val context: Context
) : DemoVideoFrameSampler {

    override fun openSession(source: DemoVideoSource): VideoFrameSession {
        val retriever = MediaMetadataRetriever()
        try {
            when (source) {
                is DemoVideoSource.BundledAsset -> {
                    require(source.assetPath.isNotBlank()) { "Asset path must not be blank" }
                    context.assets.openFd(source.assetPath).use { afd ->
                        retriever.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    }
                }
                is DemoVideoSource.ContentUri -> {
                    retriever.setDataSource(context, source.uri)
                }
            }
            val hasVideoTrack = VideoFrameSamplingMath.parseHasVideoTrack(
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            )
            require(hasVideoTrack != false) { "Selected file does not contain a video track." }
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            return RetrieverVideoFrameSession(
                retriever = retriever,
                metadata = DemoVideoMetadata(durationMs, width, height, rotation, hasVideoTrack)
            )
        } catch (t: Throwable) {
            runCatching { retriever.release() }
            throw t
        }
    }

    private class RetrieverVideoFrameSession(
        private val retriever: MediaMetadataRetriever,
        override val metadata: DemoVideoMetadata
    ) : VideoFrameSession {

        private val closed = AtomicBoolean(false)

        override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? {
            if (closed.get()) return null
            require(maxDimensionPx > 0) { "maxDimensionPx must be positive" }
            val timeUs = timeMs.coerceAtLeast(0L) * 1_000L
            val (targetW, targetH) = VideoFrameSamplingMath.computeBoundedDimensions(
                rawWidth = metadata.width,
                rawHeight = metadata.height,
                rotationDegrees = metadata.rotationDegrees,
                maxDimensionPx = maxDimensionPx
            )
            val rawBitmap = if (targetW > 0 && targetH > 0) {
                retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, targetW, targetH)
                    ?: retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetW, targetH)
            } else {
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            return rawBitmap?.let { bmp ->
                var current = bmp
                try {
                    current = VideoFrameSamplingMath.ensureSoftwareBitmap(current)
                    VideoFrameSamplingMath.scaleDownIfNeeded(current, maxDimensionPx)
                } catch (t: Throwable) {
                    if (!current.isRecycled) current.recycle()
                    throw t
                }
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { retriever.release() }
            }
        }
    }
}
