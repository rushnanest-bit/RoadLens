package com.roadlens.app.ui.components

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.OverlayScaleMode

/**
 * Stateless Compose Canvas overlay rendering synchronized YOLO bounding boxes over the
 * aspect-ratio-matched Sample Demo video viewport via [com.roadlens.app.domain.util.PreviewOverlayTransform].
 */
@Composable
fun SampleDemoOverlayCanvas(
    detections: List<RoadDetection>,
    imageWidth: Int,
    imageHeight: Int,
    modifier: Modifier = Modifier
) {
    val textPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            textSize = 26f
            isFakeBoldText = true
        }
    }
    val bgPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .testTag("sample_demo_overlay_canvas")
            .semantics {
                contentDescription = "Sample video overlay: ${detections.size} detections"
            }
    ) {
        if (detections.isNotEmpty()) {
            drawCameraScannerDetections(
                detections = detections,
                textPaint = textPaint,
                bgPaint = bgPaint,
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                scaleMode = OverlayScaleMode.FIT_CENTER
            )
        }
    }
}
