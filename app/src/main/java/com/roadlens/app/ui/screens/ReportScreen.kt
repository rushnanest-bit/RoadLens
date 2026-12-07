package com.roadlens.app.ui.screens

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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.util.PdfReportDocumentData
import com.roadlens.app.domain.util.ReportExportHelper
import com.roadlens.app.ui.components.ReportMetricItem
import com.roadlens.app.ui.components.ReportSessionCard
import com.roadlens.app.ui.components.SessionDetailDialog
import com.roadlens.app.ui.viewmodel.ReportViewModel

/**
 * Enterprise road inspection reporting screen with history list and CSV/PDF export.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun ReportScreen(
    viewModel: ReportViewModel,
    modifier: Modifier = Modifier,
    onShareCsv: ((csvContent: String, fileNamePrefix: String, subject: String) -> Unit)? = null,
    onSharePdf: ((pdfData: PdfReportDocumentData, fileNamePrefix: String, subject: String) -> Unit)? = null
) {
    val context = LocalContext.current
    val sessions by viewModel.sessionReports.collectAsState()
    val rawSessions by viewModel.rawSessions.collectAsState()
    val rawEvents by viewModel.rawEvents.collectAsState()
    val activeHazards by viewModel.totalActiveHazards.collectAsState()
    val activePotholes by viewModel.totalActivePotholes.collectAsState()
    val selectedDetail by viewModel.selectedSessionDetail.collectAsState()

    val brandNavy = Color(0xFF0B1F3A)
    val shareCsv: (String, String, String) -> Unit = { csv, prefix, subject ->
        onShareCsv?.invoke(csv, prefix, subject)
            ?: ReportExportHelper.shareCsvReport(context, csv, prefix, subject)
    }
    val sharePdf: (PdfReportDocumentData, String, String) -> Unit = { pdfData, prefix, subject ->
        onSharePdf?.invoke(pdfData, prefix, subject)
            ?: ReportExportHelper.sharePdfReport(context, pdfData, prefix, subject)
    }
    val exportSessionCsv: (ScanSessionEntity) -> Unit = { session ->
        shareCsv(
            viewModel.generateSessionCsv(session),
            ReportExportHelper.sessionFilePrefix(session),
            ReportExportHelper.sessionShareSubject(session)
        )
    }
    val exportSessionPdf: (ScanSessionEntity) -> Unit = { session ->
        sharePdf(
            viewModel.buildSessionPdfReport(session),
            ReportExportHelper.sessionFilePrefix(session),
            "${ReportExportHelper.sessionShareSubject(session)} (PDF)"
        )
    }

    val exportAllCsv: () -> Unit = {
        viewModel.generateAllSessionsCsv()?.let { csv ->
            shareCsv(csv, "roadlens_inspection_report", "RoadLens Road Inspection Report")
        }
    }
    val exportAllPdf: () -> Unit = {
        viewModel.buildAllSessionsPdfReport()?.let { pdfData ->
            sharePdf(pdfData, "roadlens_inspection_report", "RoadLens Road Inspection Report (PDF)")
        }
    }

    selectedDetail?.let { detail ->
        SessionDetailDialog(
            detail = detail,
            onDismiss = { viewModel.selectSession(null) },
            onExportCsv = { exportSessionCsv(detail.session) },
            onExportPdf = { exportSessionPdf(detail.session) },
            onDeleteSession = { viewModel.deleteSession(detail.session.sessionId) }
        )
    }

    val hasExportableData = rawEvents.isNotEmpty() || rawSessions.isNotEmpty()
    var exportMenuExpanded by remember { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxSize().background(Color(0xFFF8FAFC)).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text("Road Reports", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = brandNavy)
            Text("Fleet road inspection logs & summaries", fontSize = 12.sp, color = Color(0xFF6B7280))
        }

        Spacer(Modifier.height(10.dp))
        Box(modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { exportMenuExpanded = true },
                colors = ButtonDefaults.buttonColors(containerColor = brandNavy),
                shape = RoundedCornerShape(10.dp),
                enabled = hasExportableData,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Export", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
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
                        exportAllCsv()
                    }
                )
                DropdownMenuItem(
                    text = { Text("Export as PDF", color = brandNavy, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) },
                    onClick = {
                        exportMenuExpanded = false
                        exportAllPdf()
                    }
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Surface(
            color = Color.White,
            shape = RoundedCornerShape(14.dp),
            shadowElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.SpaceAround
            ) {
                ReportMetricItem("Total Drives", sessions.size.toString(), brandNavy)
                ReportMetricItem("Logged Hazards", activeHazards.toString(), Color(0xFF0EA5A4))
                ReportMetricItem("Potholes", activePotholes.toString(), Color(0xFFF59E0B))
            }
        }

        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("INSPECTION SESSIONS", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF6B7280))
            if (sessions.isNotEmpty()) {
                Text("Tap a session to view or export", fontSize = 11.sp, color = Color(0xFF9CA3AF))
            }
        }
        Spacer(Modifier.height(8.dp))

        if (sessions.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No scanning sessions recorded yet.\nStart a live road scan to log data.", color = Color(0xFF9CA3AF), fontSize = 13.sp)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                items(sessions) { item ->
                    ReportSessionCard(
                        item = item,
                        onClick = { viewModel.selectSession(item.session) },
                        onExport = { exportSessionCsv(item.session) }
                    )
                }
            }
        }
    }
}
