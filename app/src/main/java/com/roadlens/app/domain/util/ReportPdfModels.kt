package com.roadlens.app.domain.util

data class PdfReportSummary(
    val totalSessions: Int,
    val totalDefects: Int,
    val activeDefects: Int,
    val potholes: Int,
    val cracks: Int,
    val otherDefects: Int,
    val confirmedCount: Int,
    val pendingCount: Int,
    val dismissedCount: Int,
    val criticalCount: Int,
    val highCount: Int,
    val mediumCount: Int,
    val lowCount: Int,
    val unassignedSeverityCount: Int,
    val totalAuditActions: Int
)

data class PdfSessionRow(
    val sessionId: String,
    val vehicleLabel: String,
    val routeLabel: String,
    val routePath: String,
    val status: String,
    val startedAtText: String,
    val endedAtText: String,
    val activeDefectCount: Int,
    val potholeCount: Int,
    val crackCount: Int,
    val snapshotCount: Int,
    val operatorLabel: String = "",
    val sourceMode: String = "",
    val modelVersion: String = ""
)

data class PdfDefectRow(
    val eventId: Long,
    val sessionLabel: String,
    val capturedAtText: String,
    val effectiveClassification: String,
    val originalAiClassification: String,
    val isRelabelled: Boolean,
    val confidenceText: String,
    val gpsText: String,
    val locationSource: String,
    val reviewStatus: String,
    val severityText: String,
    val reviewedAtText: String,
    val notes: String,
    val auditActionCount: Int,
    val lastAuditSummary: String,
    val lastReviewer: String
)

data class PdfAuditEntry(
    val eventId: Long,
    val defectLabel: String,
    val timestampText: String,
    val actionType: String,
    val title: String,
    val description: String,
    val reviewerLabel: String
)

data class PdfReportDocumentData(
    val title: String,
    val subtitle: String,
    val generatedAtText: String,
    val isSingleSession: Boolean,
    val summary: PdfReportSummary,
    val sessions: List<PdfSessionRow>,
    val defects: List<PdfDefectRow>,
    val operatorSummary: String = "",
    val inspectionWindowText: String = "",
    val telemetrySummary: String = "",
    val auditEntries: List<PdfAuditEntry> = emptyList()
)
