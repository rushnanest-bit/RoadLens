package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.DefectSeverity
import kotlin.math.max
import kotlin.math.min

/**
 * Mapped detection overlay ready for dynamic rendering on top of an evidence image.
 */
data class EvidenceBoxOverlay(
    val eventId: Long,
    val isPrimary: Boolean,
    val effectiveClassId: Int,
    val effectiveClassName: String,
    val originalClassName: String,
    val confidence: Float,
    val severity: DefectSeverity?,
    val label: String,
    val rect: OverlayRect
)

/**
 * Computes aspect-ratio-preserving overlay geometry and labels from stored detection coordinates.
 * Strictly under 100 lines per project engineering rules.
 */
object EvidenceOverlayHelper {

    fun resolveSourceDimensions(
        event: DetectionEventEntity,
        fallbackWidth: Int,
        fallbackHeight: Int
    ): Pair<Int, Int> {
        val width = if (event.imageWidth > 1) event.imageWidth else fallbackWidth.coerceAtLeast(0)
        val height = if (event.imageHeight > 1) event.imageHeight else fallbackHeight.coerceAtLeast(0)
        return width to height
    }

    fun formatBoxLabel(event: DetectionEventEntity): String {
        val pct = "${(event.confidence * 100f).toInt()}%"
        val sev = DefectSeverity.fromDbValue(event.severity)
        return if (sev != null) "${event.effectiveClassName} $pct • ${sev.label}" else "${event.effectiveClassName} $pct"
    }

    fun mapEventsToOverlays(
        primaryEvent: DetectionEventEntity,
        relatedEvents: List<DetectionEventEntity>,
        viewWidth: Float,
        viewHeight: Float,
        fallbackImageWidth: Int = 0,
        fallbackImageHeight: Int = 0
    ): List<EvidenceBoxOverlay> {
        if (viewWidth <= 0f || viewHeight <= 0f) return emptyList()
        val ordered = relatedEvents.filter { it.eventId != primaryEvent.eventId } + primaryEvent
        return ordered.mapNotNull { item ->
            val (srcW, srcH) = resolveSourceDimensions(item, fallbackImageWidth, fallbackImageHeight)
            if (srcW <= 0 || srcH <= 0) return@mapNotNull null
            val rawLeft = min(item.left, item.right)
            val rawRight = max(item.left, item.right)
            val rawTop = min(item.top, item.bottom)
            val rawBottom = max(item.top, item.bottom)
            if (rawRight <= rawLeft || rawBottom <= rawTop) return@mapNotNull null

            val rect = PreviewOverlayTransform.mapNormalizedBox(
                normLeft = (rawLeft / srcW.toFloat()).coerceIn(0f, 1f),
                normTop = (rawTop / srcH.toFloat()).coerceIn(0f, 1f),
                normRight = (rawRight / srcW.toFloat()).coerceIn(0f, 1f),
                normBottom = (rawBottom / srcH.toFloat()).coerceIn(0f, 1f),
                imageWidth = srcW,
                imageHeight = srcH,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                scaleMode = OverlayScaleMode.FIT_CENTER
            )
            EvidenceBoxOverlay(
                eventId = item.eventId,
                isPrimary = item.eventId == primaryEvent.eventId,
                effectiveClassId = item.effectiveClassId,
                effectiveClassName = item.effectiveClassName,
                originalClassName = item.className,
                confidence = item.confidence,
                severity = DefectSeverity.fromDbValue(item.severity),
                label = formatBoxLabel(item),
                rect = rect
            )
        }
    }
}
