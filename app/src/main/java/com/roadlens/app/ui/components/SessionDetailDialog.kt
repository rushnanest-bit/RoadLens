package com.roadlens.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.SessionDetailReport
import com.roadlens.app.domain.util.effectiveClassId
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.ui.util.rememberEvidenceImage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Inspection session defect drilldown dialog with cached evidence thumbnails and full viewer.
 * Maintained strictly under 200 lines per project engineering rules.
 */
@Composable
fun SessionDetailDialog(
    detail: SessionDetailReport,
    onDismiss: () -> Unit,
    onExportCsv: () -> Unit = {},
    onExportPdf: () -> Unit = {},
    onDeleteSession: (() -> Unit)? = null
) {
    val brandNavy = Color(0xFF0B1F3A)
    val timeFormat = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
    var inspectedEvent by remember { mutableStateOf<DetectionEventEntity?>(null) }

    inspectedEvent?.let { ev ->
        val siblings = remember(ev, detail.events) {
            detail.events.filter { other ->
                other.eventId != ev.eventId && (
                    (!ev.originalEvidencePath.isNullOrBlank() && other.originalEvidencePath == ev.originalEvidencePath) ||
                        (!ev.evidencePath.isNullOrBlank() && other.evidencePath == ev.evidencePath)
                    )
            }
        }
        EvidenceViewerDialog(
            event = ev,
            onDismiss = { inspectedEvent = null },
            relatedEvents = siblings
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(detail.session.vehicleLabel, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = brandNavy)
                    val start = detail.session.startLocation ?: "Origin"
                    val stop = detail.session.stopLocation ?: "In progress"
                    Text("$start → $stop", fontSize = 13.sp, color = Color(0xFF6B7280))
                }
                if (onDeleteSession != null) {
                    TextButton(onClick = onDeleteSession, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Text("Delete Session", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFDC2626))
                    }
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                Surface(color = Color(0xFFF1F5F9), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("Total Logged", fontSize = 11.sp, color = Color(0xFF6B7280))
                            Text("${detail.events.size} hazards", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = brandNavy)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("Started", fontSize = 11.sp, color = Color(0xFF6B7280))
                            Text(timeFormat.format(Date(detail.session.startedAt)), fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = Color(0xFF374151))
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                if (detail.events.isEmpty()) {
                    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("No road defects recorded in this session.", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                    }
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f, fill = false)) {
                        items(detail.events, key = { it.eventId }) { ev ->
                            val chipColor = if (ev.effectiveClassId == 3) Color(0xFFFEE2E2) else Color(0xFFFEF3C7)
                            val textColor = if (ev.effectiveClassId == 3) Color(0xFF991B1B) else Color(0xFF92400E)
                            val thumbPath = ev.evidencePath ?: ev.originalEvidencePath
                            val thumbBitmap by rememberEvidenceImage(thumbPath, maxDimensionPx = 160)

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color.White, RoundedCornerShape(8.dp))
                                    .then(if (thumbPath != null) Modifier.clickable { inspectedEvent = ev } else Modifier)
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
                                    Surface(color = chipColor, shape = RoundedCornerShape(4.dp)) {
                                        Text(ev.effectiveClassName, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = textColor)
                                    }
                                    val lat = ev.latitude?.let { String.format(Locale.US, "%.5f", it) } ?: "N/A"
                                    val lon = ev.longitude?.let { String.format(Locale.US, "%.5f", it) } ?: "N/A"
                                    Text("GPS: $lat, $lon", fontSize = 11.sp, color = Color(0xFF9CA3AF))
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("${(ev.confidence * 100).toInt()}%", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = brandNavy)
                                    if (thumbPath != null) Text("View", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF0EA5A4))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            var exportMenuExpanded by remember { mutableStateOf(false) }
            Box {
                Button(
                    onClick = { exportMenuExpanded = true },
                    colors = ButtonDefaults.buttonColors(containerColor = brandNavy),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Export Report", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
                DropdownMenu(
                    expanded = exportMenuExpanded,
                    onDismissRequest = { exportMenuExpanded = false },
                    modifier = Modifier.background(Color.White)
                ) {
                    DropdownMenuItem(
                        text = { Text("Export as CSV", color = brandNavy, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) },
                        onClick = {
                            exportMenuExpanded = false
                            onExportCsv()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Export as PDF", color = brandNavy, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) },
                        onClick = {
                            exportMenuExpanded = false
                            onExportPdf()
                        }
                    )
                }
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss, shape = RoundedCornerShape(10.dp)) {
                Text("Close", color = Color(0xFF4B5563), fontWeight = FontWeight.SemiBold)
            }
        },
        containerColor = Color.White,
        shape = RoundedCornerShape(16.dp)
    )
}
