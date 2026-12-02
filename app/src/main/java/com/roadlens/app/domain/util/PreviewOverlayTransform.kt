package com.roadlens.app.domain.util

import kotlin.math.max
import kotlin.math.min

/**
 * Preview scaling mode used to align normalized detection boxes with CameraX PreviewView.
 */
enum class OverlayScaleMode {
    FIT_CENTER,
    FILL_CENTER
}

/**
 * Mapped bounding box rectangle in target Canvas/view pixel coordinates.
 */
data class OverlayRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

/**
 * Maps normalized [0.0, 1.0] detection coordinates from an upright analyzed image
 * into PreviewView overlay coordinates while accounting for aspect-ratio letterboxing or cropping.
 * Strictly under 100 lines per project engineering rules.
 */
object PreviewOverlayTransform {

    fun mapNormalizedBox(
        normLeft: Float,
        normTop: Float,
        normRight: Float,
        normBottom: Float,
        imageWidth: Int,
        imageHeight: Int,
        viewWidth: Float,
        viewHeight: Float,
        scaleMode: OverlayScaleMode = OverlayScaleMode.FIT_CENTER
    ): OverlayRect {
        if (viewWidth <= 0f || viewHeight <= 0f) {
            return OverlayRect(0f, 0f, 0f, 0f)
        }
        if (imageWidth <= 0 || imageHeight <= 0) {
            return OverlayRect(
                left = normLeft * viewWidth,
                top = normTop * viewHeight,
                right = normRight * viewWidth,
                bottom = normBottom * viewHeight
            )
        }

        val scale = when (scaleMode) {
            OverlayScaleMode.FIT_CENTER -> min(viewWidth / imageWidth, viewHeight / imageHeight)
            OverlayScaleMode.FILL_CENTER -> max(viewWidth / imageWidth, viewHeight / imageHeight)
        }

        val drawnWidth = imageWidth * scale
        val drawnHeight = imageHeight * scale
        val offsetX = (viewWidth - drawnWidth) / 2f
        val offsetY = (viewHeight - drawnHeight) / 2f

        val left = (offsetX + normLeft * drawnWidth).coerceIn(0f, viewWidth)
        val top = (offsetY + normTop * drawnHeight).coerceIn(0f, viewHeight)
        val right = (offsetX + normRight * drawnWidth).coerceIn(0f, viewWidth)
        val bottom = (offsetY + normBottom * drawnHeight).coerceIn(0f, viewHeight)

        return OverlayRect(left = left, top = top, right = right, bottom = bottom)
    }
}
