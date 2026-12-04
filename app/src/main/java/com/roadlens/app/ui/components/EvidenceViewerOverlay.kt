package com.roadlens.app.ui.components

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.ai.YoloConstants.CLASS_COLORS
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.util.EvidenceOverlayHelper
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.domain.util.isRelabelled
import com.roadlens.app.ui.util.EvidenceImageLoadState
import kotlin.math.max

/**
 * Dynamic bounding-box canvas and classification metadata panel for EvidenceViewerDialog.
 * Strictly under 130 lines per project engineering rules.
 */
@Composable
internal fun DynamicEvidenceImageBox(
    loadState: EvidenceImageLoadState,
    showOriginal: Boolean,
    drawDynamicOverlay: Boolean,
    primaryEvent: DetectionEventEntity,
    relatedEvents: List<DetectionEventEntity>
) {
    val textPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textSize = 24f; isFakeBoldText = true }
    }
    val bgPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }

    Box(
        modifier = Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF0F172A)),
        contentAlignment = Alignment.Center
    ) {
        val loaded = loadState.image
        if (loaded != null) {
            Image(
                bitmap = loaded.bitmap,
                contentDescription = if (showOriginal) "Original frame" else "Annotated frame",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
            if (drawDynamicOverlay) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val overlays = EvidenceOverlayHelper.mapEventsToOverlays(
                        primaryEvent = primaryEvent, relatedEvents = relatedEvents,
                        viewWidth = size.width, viewHeight = size.height,
                        fallbackImageWidth = loaded.sourceWidth, fallbackImageHeight = loaded.sourceHeight
                    )
                    for (overlay in overlays) {
                        val colorInt = CLASS_COLORS.getOrElse(overlay.effectiveClassId) { android.graphics.Color.RED }
                        val strokePx = if (overlay.isPrimary) 3.dp.toPx() else 2.dp.toPx()
                        val alpha = if (overlay.isPrimary) 1f else 0.78f
                        val box = overlay.rect
                        drawRect(Color(colorInt).copy(alpha = alpha), Offset(box.left, box.top), Size(box.right - box.left, box.bottom - box.top), style = Stroke(width = strokePx))
                        val pad = 7f
                        val labelW = textPaint.measureText(overlay.label) + pad * 2
                        val labelH = textPaint.textSize + pad * 2
                        val labelLeft = box.left.coerceIn(0f, max(0f, size.width - labelW))
                        val labelTop = max(0f, box.top - labelH)
                        bgPaint.color = colorInt
                        drawContext.canvas.nativeCanvas.apply {
                            drawRect(labelLeft, labelTop, labelLeft + labelW, labelTop + labelH, bgPaint)
                            drawText(overlay.label, labelLeft + pad, labelTop + textPaint.textSize + pad / 2f, textPaint)
                        }
                    }
                }
            }
        } else {
            val msg = if (loadState.isLoading) "Loading image..." else "Evidence image unavailable on device."
            Text(msg, color = Color(0xFFCBD5E1), fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(16.dp))
        }
    }
}

@Composable
internal fun EvidenceClassificationPanel(
    event: DetectionEventEntity,
    relatedEventsCount: Int
) {
    val severity = DefectSeverity.fromDbValue(event.severity)
    val severityColor = when (severity) {
        DefectSeverity.CRITICAL -> Color(0xFFDC2626)
        DefectSeverity.HIGH -> Color(0xFFEA580C)
        DefectSeverity.MEDIUM -> Color(0xFFD97706)
        DefectSeverity.LOW -> Color(0xFF0284C7)
        null -> Color(0xFF64748B)
    }
    Surface(color = Color(0xFFF8FAFC), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Final: ${event.effectiveClassName}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF0B1F3A), modifier = Modifier.weight(1f))
                if (event.isRelabelled) {
                    Surface(color = Color(0xFFCCFBF1), shape = RoundedCornerShape(4.dp)) {
                        Text("Relabelled", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0F766E), modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
            }
            Text("Original AI: ${event.className} (${(event.confidence * 100).toInt()}%)", fontSize = 11.sp, color = Color(0xFF475569))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Status: ${event.reviewStatus}", fontSize = 11.sp, color = Color(0xFF475569))
                if (severity != null) {
                    Surface(color = severityColor.copy(alpha = 0.14f), shape = RoundedCornerShape(4.dp)) {
                        Text("Severity: ${severity.label}", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = severityColor, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
            }
            if (relatedEventsCount > 0) {
                Text("${relatedEventsCount + 1} detections in frame", fontSize = 11.sp, color = Color(0xFF0EA5A4), fontWeight = FontWeight.Medium)
            }
        }
    }
}
