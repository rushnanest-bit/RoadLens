package com.roadlens.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.domain.model.SessionDetailReport

/**
 * Compact session overview and telemetry summary cards for [SessionDetailDialog].
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
internal fun SessionOverviewCard(detail: SessionDetailReport) {
    val brandNavy = Color(0xFF0B1F3A)
    Surface(
        color = Color(0xFFF8FAFC),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "SESSION OVERVIEW",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF64748B),
                    letterSpacing = 0.5.sp
                )
                SessionStatusBadge(detail.status)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TelemetryField("Vehicle", detail.session.vehicleLabel, brandNavy, Modifier.weight(1f))
                TelemetryField("Duration", detail.formattedDuration, brandNavy, Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TelemetryField("Route", detail.routeLabel ?: "Not provided", Color(0xFF334155), Modifier.weight(1f))
                TelemetryField("Operator", detail.operatorLabel ?: "Not provided", Color(0xFF334155), Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TelemetryField("Started", detail.formattedStartedAt, Color(0xFF334155), Modifier.weight(1f))
                TelemetryField("Ended", detail.formattedEndedAt, Color(0xFF334155), Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun SessionTelemetrySummaryCard(detail: SessionDetailReport) {
    val brandNavy = Color(0xFF0B1F3A)
    val framesText = formatPluralCount(detail.totalAnalyzedFrames, "frame", "frames")
    val gpsFixText = formatPluralCount(detail.validGpsFixCount, "GPS fix", "GPS fixes")

    Surface(
        color = Color(0xFFF1F5F9),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "TELEMETRY SUMMARY",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF64748B),
                    letterSpacing = 0.5.sp
                )
                Text(
                    formatPluralCount(detail.activeFindingsCount, "hazard", "hazards"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = brandNavy
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TelemetryTile("Distance", detail.formattedDistance, brandNavy, Modifier.weight(1f))
                TelemetryTile("Frames", framesText, brandNavy, Modifier.weight(1f))
                TelemetryTile("GPS Fixes", gpsFixText, brandNavy, Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TelemetryTile("Active", "${detail.activeFindingsCount} active", brandNavy, Modifier.weight(1f))
                TelemetryTile("Dismissed", "${detail.dismissedFindingsCount} dismissed", Color(0xFF64748B), Modifier.weight(1f))
                TelemetryTile("Findings / km", detail.formattedFindingsPerKm, Color(0xFF0F766E), Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun SessionStatusBadge(status: String) {
    val (bg, fg) = when (status) {
        "COMPLETED" -> Color(0xFFCCFBF1) to Color(0xFF0F766E)
        "PAUSED" -> Color(0xFFFEF3C7) to Color(0xFFB45309)
        "ACTIVE" -> Color(0xFFDBEAFE) to Color(0xFF1D4ED8)
        else -> Color(0xFFE2E8F0) to Color(0xFF475569)
    }
    Surface(color = bg, shape = RoundedCornerShape(6.dp)) {
        Text(
            text = status,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = fg
        )
    }
}

@Composable
private fun TelemetryField(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(label, fontSize = 9.5.sp, color = Color(0xFF64748B))
        Text(value, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = valueColor, lineHeight = 13.sp)
    }
}

@Composable
private fun TelemetryTile(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(Color.White, RoundedCornerShape(7.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp)
    ) {
        Text(label, fontSize = 9.sp, color = Color(0xFF64748B))
        Text(value, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = valueColor, lineHeight = 13.sp)
    }
}

private fun formatPluralCount(count: Int, singular: String, plural: String): String =
    if (count == 1) "1 $singular" else "$count $plural"
