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
import com.roadlens.app.domain.util.ExportFileHelper
import com.roadlens.app.domain.util.MediaStoreDownloadsWriter
import com.roadlens.app.domain.util.PdfReportDocumentData
import com.roadlens.app.domain.util.ReportExportHelper
import com.roadlens.app.domain.util.ReportGeoJsonExporter
import com.roadlens.app.domain.util.ReportPdfExporter
import com.roadlens.app.ui.components.FleetExportMenuButton
import com.roadlens.app.ui.components.ReportExportFeedbackDialogs
import com.roadlens.app.ui.components.ReportMetricItem
import com.roadlens.app.ui.components.ReportSessionCard
import com.roadlens.app.ui.components.SessionDetailDialog
import com.roadlens.app.ui.viewmodel.ReportViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream

/**
 * Enterprise road inspection reporting screen with history list and snapshot-backed CSV/PDF/ZIP export.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun ReportScreen(
    viewModel: ReportViewModel,
    modifier: Modifier = Modifier,
    onShareCsv: ((csvContent: String, fileNamePrefix: String, subject: String) -> Unit)? = null,
    onSharePdf: ((pdfData: PdfReportDocumentData, fileNamePrefix: String, subject: String) -> Unit)? = null,
    onShareGeoJson: ((geoJsonContent: String, fileNamePrefix: String, subject: String) -> Unit)? = null,
    onDownloadSessionOriginalZip: (suspend (fileName: String, writeZip: (OutputStream) -> Unit) -> Unit)? = null,
    onReviewDefect: ((Long) -> Unit)? = null
) {
    val context = LocalContext.current
    val sessions by viewModel.sessionReports.collectAsState()
    val rawSessions by viewModel.rawSessions.collectAsState()
    val rawEvents by viewModel.rawEvents.collectAsState()
    val rawReviewActions by viewModel.rawReviewActions.collectAsState()
    val activeHazards by viewModel.totalActiveHazards.collectAsState()
    val activePotholes by viewModel.totalActivePotholes.collectAsState()
    val selectedDetail by viewModel.selectedSessionDetail.collectAsState()
    val isExporting by viewModel.isExporting.collectAsState()
    val exportError by viewModel.exportError.collectAsState()
    val exportSuccessMessage by viewModel.exportSuccessMessage.collectAsState()

    val brandNavy = Color(0xFF0B1F3A)
    val downloadsWriter = remember(context) { MediaStoreDownloadsWriter(context) }
    val shareCsv: suspend (String, String, String) -> Unit = { csv, prefix, subject ->
        if (onShareCsv != null) onShareCsv.invoke(csv, prefix, subject)
        else {
            val file = withContext(Dispatchers.IO) { ReportExportHelper.exportCsvFile(context, csv, prefix) }
            ExportFileHelper.shareExportFile(context, file, "text/csv", subject, "Share Inspection Report via")
        }
    }
    val sharePdf: suspend (PdfReportDocumentData, String, String) -> Unit = { pdfData, prefix, subject ->
        if (onSharePdf != null) onSharePdf.invoke(pdfData, prefix, subject)
        else {
            val file = withContext(Dispatchers.IO) { ReportPdfExporter.exportPdfFile(context, pdfData, prefix) }
            ExportFileHelper.shareExportFile(context, file, "application/pdf", subject, "Share Inspection PDF via")
        }
    }
    val shareGeoJson: suspend (String, String, String) -> Unit = { geoJson, prefix, subject ->
        if (onShareGeoJson != null) onShareGeoJson.invoke(geoJson, prefix, subject)
        else {
            val file = withContext(Dispatchers.IO) { ReportGeoJsonExporter.exportGeoJsonFile(context, geoJson, prefix) }
            ExportFileHelper.shareExportFile(context, file, ReportGeoJsonExporter.GEOJSON_MIME_TYPE, subject, "Share Inspection GeoJSON via")
        }
    }
    val writeSessionZip: suspend (String, (OutputStream) -> Unit) -> Unit = { fileName, writeZip ->
        if (onDownloadSessionOriginalZip != null) onDownloadSessionOriginalZip.invoke(fileName, writeZip)
        else downloadsWriter.writeZip(fileName, writeZip)
    }
    val exportSessionCsv: (ScanSessionEntity) -> Unit = { viewModel.exportSessionCsv(it.sessionId, shareCsv) }
    val exportSessionPdf: (ScanSessionEntity) -> Unit = { viewModel.exportSessionPdf(it.sessionId, onReady = sharePdf) }
    val exportSessionGeoJson: (ScanSessionEntity) -> Unit = { viewModel.exportSessionGeoJson(it.sessionId, shareGeoJson) }

    selectedDetail?.let { detail ->
        SessionDetailDialog(
            detail = detail,
            onDismiss = { viewModel.selectSession(null) },
            onExportCsv = { exportSessionCsv(detail.session) },
            onExportPdf = { exportSessionPdf(detail.session) },
            onExportGeoJson = { exportSessionGeoJson(detail.session) },
            onDeleteSession = { viewModel.deleteSession(detail.session.sessionId) },
            reviewActions = rawReviewActions,
            onReviewDefect = onReviewDefect
        )
    }

    ReportExportFeedbackDialogs(
        exportError = exportError,
        exportSuccessMessage = exportSuccessMessage,
        onDismissError = { viewModel.clearExportError() },
        onDismissSuccess = { viewModel.clearExportSuccess() },
        brandNavy = brandNavy
    )

    val hasExportableData = rawEvents.isNotEmpty() || rawSessions.isNotEmpty()
    Column(modifier = modifier.fillMaxSize().background(Color(0xFFF8FAFC)).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text("Road Reports", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = brandNavy)
            Text("Fleet road inspection logs & summaries", fontSize = 12.sp, color = Color(0xFF6B7280))
        }

        Spacer(Modifier.height(10.dp))
        FleetExportMenuButton(
            enabled = hasExportableData && !isExporting,
            brandNavy = brandNavy,
            onExportCsv = { viewModel.exportFleetCsv(shareCsv) },
            onExportPdf = { viewModel.exportFleetPdf(onReady = sharePdf) },
            onExportGeoJson = { viewModel.exportFleetGeoJson(shareGeoJson) }
        )
        if (isExporting) {
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Color(0xFF0EA5A4))
        }

        Spacer(Modifier.height(14.dp))
        Surface(
            color = Color.White,
            shape = RoundedCornerShape(14.dp),
            shadowElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(modifier = Modifier.padding(16.dp), horizontalArrangement = Arrangement.SpaceAround) {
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
            if (sessions.isNotEmpty()) Text("Tap a session to view or export", fontSize = 11.sp, color = Color(0xFF9CA3AF))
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
                        onExport = { exportSessionCsv(item.session) },
                        onDownloadImagesZip = { viewModel.exportSessionOriginalImagesZip(item.session.sessionId, writeSessionZip) },
                        isExporting = isExporting
                    )
                }
            }
        }
    }
}
