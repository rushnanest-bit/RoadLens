package com.roadlens.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.util.GpsQualityHelper
import com.roadlens.app.domain.util.effectiveClassId
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.domain.util.isRelabelled
import com.roadlens.app.ui.util.EvidenceImageLoadState
import com.roadlens.app.ui.util.rememberEvidenceImageState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clickable queue card showing a road defect summary for Stage 1 review browsing.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun ReviewQueueCard(
    event: DetectionEventEntity,
    onClick: (DetectionEventEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    val thumbPath = event.evidencePath?.takeIf { it.isNotBlank() }
        ?: event.originalEvidencePath?.takeIf { it.isNotBlank() }
    val imageState by rememberEvidenceImageState(thumbPath, maxDimensionPx = 240)
    val severity = DefectSeverity.fromDbValue(event.severity)
    val status = ReviewStatus.fromDbValue(event.reviewStatus)
    val statusColor = when (status) {
        ReviewStatus.CONFIRMED -> Color(0xFF0EA5A4)
        ReviewStatus.DISMISSED -> Color(0xFF64748B)
        ReviewStatus.PENDING, null -> Color(0xFFD97706)
    }
    val formattedDate = remember(event.capturedAt) {
        SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date(event.capturedAt))
    }
    val locationSource = event.locationSource.trim().ifBlank { "UNLOCATED" }
    val hasDisplayableCoords = remember(event.latitude, event.longitude, locationSource) {
        locationSource != "UNLOCATED" && GpsQualityHelper.areCoordinatesValid(event.latitude, event.longitude)
    }
    val locationLabel = remember(event.latitude, event.longitude, locationSource, hasDisplayableCoords) {
        if (hasDisplayableCoords) {
            String.format(Locale.US, "%s %.4f, %.4f", locationSource, event.latitude, event.longitude)
        } else {
            "Location unavailable ($locationSource)"
        }
    }

    Surface(
        onClick = { onClick(event) },
        color = Color.White,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Color(0xFFE2E8F0)),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            ReviewThumbnailBox(imageState, event.effectiveClassName, effectiveClassAccentColor(event.effectiveClassId))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = event.effectiveClassName,
                        color = Color(0xFF0B1F3A),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    ReviewTagPill(status?.label ?: event.reviewStatus, statusColor, statusColor.copy(alpha = 0.14f), FontWeight.Bold)
                }

                if (event.isRelabelled) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = "Original AI: ${event.className}",
                        color = Color(0xFF64748B),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    ReviewTagPill(String.format(Locale.US, "AI %.0f%%", event.confidence * 100f), Color(0xFF0B1F3A), Color(0xFFF1F5F9))
                    if (event.isRelabelled) ReviewTagPill("Relabelled", Color(0xFF0369A1), Color(0xFFE0F2FE))
                    severity?.let { sev ->
                        val sevColor = severityBadgeColor(sev)
                        ReviewTagPill("Severity: ${sev.name}", sevColor, sevColor.copy(alpha = 0.14f), FontWeight.Bold)
                    }
                }

                Spacer(Modifier.height(8.dp))
                Text(text = formattedDate, color = Color(0xFF6B7280), fontSize = 11.sp)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = locationLabel,
                    color = if (hasDisplayableCoords) Color(0xFF0F766E) else Color(0xFF94A3B8),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun ReviewTagPill(
    text: String,
    textColor: Color,
    backgroundColor: Color,
    fontWeight: FontWeight = FontWeight.SemiBold
) {
    Surface(color = backgroundColor, shape = RoundedCornerShape(6.dp)) {
        Text(
            text = text,
            color = textColor,
            fontSize = 10.sp,
            fontWeight = fontWeight,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun ReviewThumbnailBox(imageState: EvidenceImageLoadState, contentDescription: String, accentColor: Color) {
    Box(
        modifier = Modifier.size(76.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFFF1F5F9)),
        contentAlignment = Alignment.Center
    ) {
        val loaded = imageState.image
        when {
            loaded != null -> Image(loaded.bitmap, contentDescription, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            imageState.isLoading -> CircularProgressIndicator(color = accentColor, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
            else -> Text("No image", color = Color(0xFF94A3B8), fontSize = 10.sp, lineHeight = 12.sp, textAlign = TextAlign.Center)
        }
    }
}

private fun effectiveClassAccentColor(classId: Int): Color = when (classId) {
    3 -> Color(0xFFF59E0B)
    in 0..2 -> Color(0xFFEF4444)
    else -> Color(0xFF8B5CF6)
}

private fun severityBadgeColor(severity: DefectSeverity): Color = when (severity) {
    DefectSeverity.CRITICAL -> Color(0xFFDC2626)
    DefectSeverity.HIGH -> Color(0xFFEA580C)
    DefectSeverity.MEDIUM -> Color(0xFFD97706)
    DefectSeverity.LOW -> Color(0xFF0284C7)
}
