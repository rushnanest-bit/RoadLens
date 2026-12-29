package com.roadlens.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.util.GpsQualityHelper
import com.roadlens.app.domain.util.effectiveClassId
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.ui.util.rememberEvidenceImage
import java.util.Locale

/**
 * Detection event list item for [SessionDetailDialog] with cached evidence thumbnail.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
internal fun SessionDetectionRow(
    ev: DetectionEventEntity,
    brandNavy: Color,
    onInspect: () -> Unit
) {
    val isDismissed = ev.reviewStatus == ReviewStatus.DISMISSED.name
    val chipColor = when {
        isDismissed -> Color(0xFFF1F5F9)
        ev.effectiveClassId == 3 -> Color(0xFFFEE2E2)
        else -> Color(0xFFFEF3C7)
    }
    val textColor = when {
        isDismissed -> Color(0xFF64748B)
        ev.effectiveClassId == 3 -> Color(0xFF991B1B)
        else -> Color(0xFF92400E)
    }
    val thumbPath = ev.evidencePath ?: ev.originalEvidencePath
    val thumbBitmap by rememberEvidenceImage(thumbPath, maxDimensionPx = 160)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White, RoundedCornerShape(8.dp))
            .then(if (thumbPath != null) Modifier.clickable(onClick = onInspect) else Modifier)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (thumbPath != null) {
            Box(
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFFE2E8F0)),
                contentAlignment = Alignment.Center
            ) {
                val bmp = thumbBitmap
                if (bmp != null) {
                    Image(bmp, contentDescription = ev.effectiveClassName, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Text("Photo", fontSize = 9.sp, color = Color(0xFF64748B))
                }
            }
            Spacer(Modifier.width(10.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(color = chipColor, shape = RoundedCornerShape(4.dp)) {
                    Text(ev.effectiveClassName, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = textColor)
                }
                if (isDismissed) {
                    Surface(color = Color(0xFFE2E8F0), shape = RoundedCornerShape(4.dp)) {
                        Text("DISMISSED", modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp), fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color(0xFF475569))
                    }
                }
            }
            val locationSource = ev.locationSource.trim().ifBlank { "UNLOCATED" }
            val locationText = if (locationSource != "UNLOCATED" &&
                GpsQualityHelper.areCoordinatesValid(ev.latitude, ev.longitude)
            ) {
                String.format(Locale.US, "%s: %.5f, %.5f", locationSource, ev.latitude, ev.longitude)
            } else {
                "Location ($locationSource): N/A, N/A"
            }
            Text(locationText, fontSize = 11.sp, color = Color(0xFF9CA3AF))
        }
        Column(horizontalAlignment = Alignment.End) {
            Text("${(ev.confidence * 100).toInt()}%", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = brandNavy)
            if (thumbPath != null) Text("View", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF0EA5A4))
        }
    }
}
