package com.roadlens.app.domain.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for PreviewOverlayTransform verifying FIT_CENTER letterboxing,
 * FILL_CENTER cropping/clamping, and zero/invalid dimension fallbacks.
 * Strictly under 200 lines per project engineering rules.
 */
class PreviewOverlayTransformTest {

    @Test
    fun mapNormalizedBox_fitCenter_portraitImageInLandscapeView_appliesHorizontalLetterbox() {
        // Upright portrait image 480x640 (3:4) in 1000x800 view:
        // scale = min(1000/480, 800/640) = min(2.0833, 1.25) = 1.25
        // drawn = 600x800, offsetX = (1000 - 600)/2 = 200, offsetY = 0
        val rect = PreviewOverlayTransform.mapNormalizedBox(
            normLeft = 0.25f,
            normTop = 0.1f,
            normRight = 0.75f,
            normBottom = 0.6f,
            imageWidth = 480,
            imageHeight = 640,
            viewWidth = 1000f,
            viewHeight = 800f,
            scaleMode = OverlayScaleMode.FIT_CENTER
        )

        assertEquals(200f + 0.25f * 600f, rect.left, 0.01f)
        assertEquals(0.1f * 800f, rect.top, 0.01f)
        assertEquals(200f + 0.75f * 600f, rect.right, 0.01f)
        assertEquals(0.6f * 800f, rect.bottom, 0.01f)
    }

    @Test
    fun mapNormalizedBox_fitCenter_landscapeImageInSquareView_appliesVerticalLetterbox() {
        // 1280x640 (2:1) in 400x400 view:
        // scale = 400 / 1280 = 0.3125 -> drawn = 400x200, offsetX = 0, offsetY = 100
        val rect = PreviewOverlayTransform.mapNormalizedBox(
            normLeft = 0f,
            normTop = 0f,
            normRight = 1f,
            normBottom = 1f,
            imageWidth = 1280,
            imageHeight = 640,
            viewWidth = 400f,
            viewHeight = 400f,
            scaleMode = OverlayScaleMode.FIT_CENTER
        )

        assertEquals(0f, rect.left, 0.01f)
        assertEquals(100f, rect.top, 0.01f)
        assertEquals(400f, rect.right, 0.01f)
        assertEquals(300f, rect.bottom, 0.01f)
    }

    @Test
    fun mapNormalizedBox_fillCenter_cropsOverflowAndClampsToViewBounds() {
        // 640x480 in 400x400 view:
        // scale = max(400/640, 400/480) = 400/480 = 0.8333333 -> drawnWidth = 533.3333, offsetX = -66.6667
        val rect = PreviewOverlayTransform.mapNormalizedBox(
            normLeft = 0f,
            normTop = 0.25f,
            normRight = 1f,
            normBottom = 0.75f,
            imageWidth = 640,
            imageHeight = 480,
            viewWidth = 400f,
            viewHeight = 400f,
            scaleMode = OverlayScaleMode.FILL_CENTER
        )

        assertEquals(0f, rect.left, 0.01f)
        assertEquals(100f, rect.top, 0.01f)
        assertEquals(400f, rect.right, 0.01f)
        assertEquals(300f, rect.bottom, 0.01f)
    }

    @Test
    fun mapNormalizedBox_invalidViewOrImageDimensions_fallbacksSafely() {
        val zeroView = PreviewOverlayTransform.mapNormalizedBox(
            0.2f, 0.2f, 0.8f, 0.8f, 640, 480, 0f, 400f
        )
        assertEquals(OverlayRect(0f, 0f, 0f, 0f), zeroView)

        val unknownImage = PreviewOverlayTransform.mapNormalizedBox(
            0.2f, 0.3f, 0.8f, 0.7f, 0, 0, 500f, 400f
        )
        assertEquals(100f, unknownImage.left, 0.01f)
        assertEquals(120f, unknownImage.top, 0.01f)
        assertEquals(400f, unknownImage.right, 0.01f)
        assertEquals(280f, unknownImage.bottom, 0.01f)
    }
}
