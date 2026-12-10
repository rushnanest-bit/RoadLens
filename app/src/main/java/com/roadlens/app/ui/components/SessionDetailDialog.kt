package com.roadlens.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.domain.model.SessionDetailReport

/**
 * Inspection session telemetry drilldown dialog with cached evidence thumbnails and full viewer.
 * Maintained strictly under 200 lines per project engineering rules.
 */
@Composable
fun SessionDetailDialog(
    detail: SessionDetailReport,
    onDismiss: () -> Unit,
    onExportCsv: () -> Unit = {},
    onExportPdf: () -> Unit = {},
    onDeleteSession: (() -> Unit)? = null,
    maxContentHeight: Dp = 460.dp,
    reviewActions: List<ReviewActionEntity> = emptyList(),
    onReviewDefect: ((Long) -> Unit)? = null
) {
    val brandNavy = Color(0xFF0B1F3A)
    var inspectedEventId by remember { mutableStateOf<Long?>(null) }
    val inspectedEvent = remember(inspectedEventId, detail.events) {
        inspectedEventId?.let { id -> detail.events.firstOrNull { it.eventId == id } }
    }

    inspectedEvent?.let { ev ->
        val siblings = remember(ev, detail.events) {
            detail.events.filter { other ->
                other.eventId != ev.eventId && (
                    (!ev.originalEvidencePath.isNullOrBlank() && other.originalEvidencePath == ev.originalEvidencePath) ||
                        (!ev.evidencePath.isNullOrBlank() && other.evidencePath == ev.evidencePath)
                    )
            }
        }
        val eventReviewActions = remember(ev.eventId, reviewActions) {
            reviewActions.filter { it.eventId == ev.eventId }
        }
        EvidenceViewerDialog(
            event = ev,
            onDismiss = { inspectedEventId = null },
            relatedEvents = siblings,
            reviewActions = eventReviewActions,
            onReviewDefect = onReviewDefect?.let { cb ->
                { eventId ->
                    inspectedEventId = null
                    cb(eventId)
                }
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(detail.session.vehicleLabel, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = brandNavy)
                    Text(detail.routeSummary, fontSize = 13.sp, color = Color(0xFF6B7280))
                }
                if (onDeleteSession != null) {
                    TextButton(onClick = onDeleteSession, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Text("Delete Session", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFDC2626))
                    }
                }
            }
        },
        text = {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth().heightIn(max = maxContentHeight)
            ) {
                item(key = "session_overview") {
                    SessionOverviewCard(detail = detail)
                }
                item(key = "telemetry_summary") {
                    SessionTelemetrySummaryCard(detail = detail)
                }
                item(key = "detections_header") {
                    Text(
                        "RECORDED DETECTIONS (${detail.events.size})",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF64748B),
                        letterSpacing = 0.5.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                if (detail.events.isEmpty()) {
                    item(key = "empty_events") {
                        Box(modifier = Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                            Text("No road defects recorded in this session.", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                        }
                    }
                } else {
                    items(detail.events, key = { it.eventId }) { ev ->
                        SessionDetectionRow(
                            ev = ev,
                            brandNavy = brandNavy,
                            onInspect = { inspectedEventId = ev.eventId }
                        )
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
