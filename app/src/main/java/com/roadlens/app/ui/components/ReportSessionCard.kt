package com.roadlens.app.ui.components

import androidx.compose.foundation.clickable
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.domain.model.SessionReportItem
import com.roadlens.app.domain.util.GeoDistanceHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Summary card representing an inspection session in [com.roadlens.app.ui.screens.ReportScreen].
 * Strictly under 120 lines per project engineering rules.
 */
@Composable
internal fun ReportMetricItem(label: String, value: String, valueColor: Color = Color(0xFF0B1F3A)) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = valueColor)
        Text(label, fontSize = 11.sp, color = Color(0xFF6B7280))
    }
}

@Composable
internal fun ReportSessionCard(
    item: SessionReportItem,
    onClick: () -> Unit,
    onExport: () -> Unit,
    onDownloadImagesZip: () -> Unit = {},
    isExporting: Boolean = false
) {
    val timeFormat = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
    val start = item.session.startLocation ?: "Origin"
    val stop = item.session.stopLocation ?: "In progress"

    Surface(
        color = Color.White,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.session.vehicleLabel,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    color = Color(0xFF0B1F3A),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val isDone = item.session.status == "COMPLETED"
                    Surface(color = if (isDone) Color(0xFFCCFBF1) else Color(0xFFFEF3C7), shape = RoundedCornerShape(6.dp)) {
                        Text(
                            item.session.status,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isDone) Color(0xFF0F766E) else Color(0xFFB45309)
                        )
                    }
                    Surface(color = Color(0xFFF1F5F9), shape = RoundedCornerShape(6.dp), modifier = Modifier.clickable(enabled = !isExporting, onClick = onExport)) {
                        Text(
                            "Export",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF0B1F3A)
                        )
                    }
                    Surface(
                        color = Color(0xFFE0F2FE),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier
                            .semantics { contentDescription = "Download original images ZIP for ${item.session.vehicleLabel}" }
                            .clickable(enabled = !isExporting, onClick = onDownloadImagesZip)
                    ) {
                        Text(
                            "Images ZIP",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF0369A1)
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text("$start → $stop", fontSize = 12.sp, color = Color(0xFF4B5563))
            if (item.session.distanceM > 0f || item.session.totalAnalyzedFrames > 0) {
                Spacer(Modifier.height(3.dp))
                Text(
                    "Distance: ${GeoDistanceHelper.formatDistance(item.session.distanceM)} • ${item.session.totalAnalyzedFrames} frames",
                    fontSize = 11.sp,
                    color = Color(0xFF6B7280)
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(timeFormat.format(Date(item.session.startedAt)), fontSize = 11.sp, color = Color(0xFF9CA3AF))
                Text("${item.totalHazards} defects (${item.potholes} potholes, ${item.cracks} cracks)", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF0B1F3A))
            }
            if (item.snapshotCount > 0) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "${item.snapshotCount} visual snapshot${if (item.snapshotCount == 1) "" else "s"} captured",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFF0EA5A4)
                )
            }
        }
    }
}
