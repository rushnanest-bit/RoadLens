package com.roadlens.app.ui.components

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.ai.YoloConstants.CLASS_COLORS
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.OverlayScaleMode
import com.roadlens.app.domain.util.PreviewOverlayTransform
import java.util.Locale
import kotlin.math.max

/**
 * Result of analyzing a camera frame along with an optional upright immutable snapshot copy.
 */
internal data class CameraFrameAnalysis(
    val detections: List<RoadDetection>,
    val snapshotBitmap: Bitmap?,
    val imageWidth: Int,
    val imageHeight: Int
)

internal fun shouldAnalyzeCameraFrame(
    isScanningActive: Boolean,
    nowMs: Long,
    lastAnalyzedMs: Long,
    minIntervalMs: Long = 1000L
): Boolean = isScanningActive && (nowMs - lastAnalyzedMs >= minIntervalMs)

internal fun processCameraFrameBitmap(
    rawBitmap: Bitmap?,
    rotationDegrees: Int,
    detector: RoadDefectDetector
): List<RoadDetection>? =
    analyzeCameraFrameWithSnapshot(rawBitmap, rotationDegrees, detector, captureSnapshot = false)?.detections

internal fun analyzeCameraFrameWithSnapshot(
    rawBitmap: Bitmap?,
    rotationDegrees: Int,
    detector: RoadDefectDetector,
    captureSnapshot: Boolean = true
): CameraFrameAnalysis? {
    if (rawBitmap == null) return null
    val uprightBitmap = if (rotationDegrees != 0) {
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
        rawBitmap.recycle()
        rotated
    } else {
        rawBitmap
    }

    return try {
        val detections = runCatching { detector.detectOnly(uprightBitmap) }.getOrNull() ?: return null
        val snapshotCopy = if (captureSnapshot && detections.isNotEmpty()) {
            runCatching { uprightBitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        } else {
            null
        }
        CameraFrameAnalysis(detections, snapshotCopy, uprightBitmap.width, uprightBitmap.height)
    } finally {
        if (!uprightBitmap.isRecycled) uprightBitmap.recycle()
    }
}

internal fun DrawScope.drawCameraScannerDetections(
    detections: List<RoadDetection>,
    textPaint: Paint,
    bgPaint: Paint,
    imageWidth: Int = 0,
    imageHeight: Int = 0,
    scaleMode: OverlayScaleMode = OverlayScaleMode.FIT_CENTER
) {
    for (det in detections) {
        val colorInt = CLASS_COLORS.getOrElse(det.classIndex) { android.graphics.Color.RED }
        val effW = if (imageWidth > 0) imageWidth else det.imageWidth
        val effH = if (imageHeight > 0) imageHeight else det.imageHeight
        val box = PreviewOverlayTransform.mapNormalizedBox(
            det.normLeft, det.normTop, det.normRight, det.normBottom, effW, effH, size.width, size.height, scaleMode
        )
        drawRect(Color(colorInt), Offset(box.left, box.top), Size(box.right - box.left, box.bottom - box.top), style = Stroke(width = 3.dp.toPx()))

        val label = "${det.className} ${String.format(Locale.US, "%.2f", det.confidence)}"
        val padding = 8f
        val labelWidth = textPaint.measureText(label) + (padding * 2)
        val labelHeight = textPaint.textSize + (padding * 2)
        val labelTop = max(0f, box.top - labelHeight)
        bgPaint.color = colorInt
        drawContext.canvas.nativeCanvas.apply {
            drawRect(box.left, labelTop, box.left + labelWidth, labelTop + labelHeight, bgPaint)
            drawText(label, box.left + padding, labelTop + textPaint.textSize + (padding / 2), textPaint)
        }
    }
}
