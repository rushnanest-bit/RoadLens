package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.domain.util.isRelabelled
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Read-only inspection metadata, session context, and reviewer notes panel for Stage 2A.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
internal fun ReviewDetailMetadataSection(
    event: DetectionEventEntity,
    session: ScanSessionEntity?,
    modifier: Modifier = Modifier
) {
    val brandNavy = Color(0xFF0B1F3A)
    val status = ReviewStatus.fromDbValue(event.reviewStatus)
    val severity = DefectSeverity.fromDbValue(event.severity)
    val statusColor = when (status) {
        ReviewStatus.CONFIRMED -> Color(0xFF0EA5A4)
        ReviewStatus.DISMISSED -> Color(0xFF64748B)
        ReviewStatus.PENDING, null -> Color(0xFFD97706)
    }
    val formattedDate = remember(event.capturedAt) {
        SimpleDateFormat("dd MMM yyyy • HH:mm:ss", Locale.getDefault()).format(Date(event.capturedAt))
    }
    val gpsText = remember(event.latitude, event.longitude, event.locationSource) {
        if (event.latitude != null && event.longitude != null) {
            String.format(Locale.US, "%.5f, %.5f (%s)", event.latitude, event.longitude, event.locationSource)
        } else {
            "Location unavailable (${event.locationSource})"
        }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(event.effectiveClassName, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = brandNavy)
                if (event.isRelabelled) {
                    Text("AI Prediction: ${event.className}", fontSize = 12.sp, color = Color(0xFF64748B))
                }
            }
            Surface(color = statusColor.copy(alpha = 0.14f), shape = RoundedCornerShape(8.dp)) {
                Text(
                    text = status?.label ?: event.reviewStatus,
                    color = statusColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetadataTile(
                label = "AI Confidence",
                value = String.format(Locale.US, "%.1f%%", event.confidence * 100f),
                modifier = Modifier.weight(1f)
            )
            MetadataTile(
                label = "Reviewer Severity",
                value = severity?.label ?: "Not assigned",
                modifier = Modifier.weight(1f)
            )
        }

        MetadataTile(label = "Captured", value = formattedDate, modifier = Modifier.fillMaxWidth())
        MetadataTile(label = "GPS Coordinates", value = gpsText, modifier = Modifier.fillMaxWidth())

        val sessionValue = if (session != null) {
            val routeSuffix = listOfNotNull(session.startLocation, session.stopLocation)
                .takeIf { it.isNotEmpty() }?.joinToString(" → ")
            buildString {
                append("${session.vehicleLabel} • ${session.routeLabel} (${session.sourceMode})")
                if (routeSuffix != null) append("\n$routeSuffix")
            }
        } else {
            "Session ID: ${event.sessionId}"
        }
        MetadataTile(label = "Session Information", value = sessionValue, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun MetadataTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(color = Color(0xFFF1F5F9), shape = RoundedCornerShape(10.dp), modifier = modifier) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF64748B))
            Spacer(Modifier.height(2.dp))
            Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF0B1F3A))
        }
    }
}
