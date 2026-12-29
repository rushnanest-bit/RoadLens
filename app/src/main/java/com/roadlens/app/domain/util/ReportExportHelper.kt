package com.roadlens.app.domain.util

import android.content.Context
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DefectSeverity
import java.io.File

/**
 * Utility helper for formatting and exporting two-section inspection CSV & PDF reports.
 * Strictly under 150 lines per project engineering rules.
 */
object ReportExportHelper {

    private const val CSV_HEADER =
        "Event ID,Session ID,Vehicle,Route,Timestamp,Hazard Type,Confidence,Latitude,Longitude," +
            "GPS Accuracy (m),Location Source,Review Status,Severity,Reviewer Class,Original Class ID," +
            "Final Class ID,Final Classification,Notes,Reviewed At,Audit Action Count,Last Audit Action," +
            "Last Reviewer,Audit Trail,BBox Left,BBox Top,BBox Right,BBox Bottom,Evidence Path,Original Evidence Path\n"

    fun escapeCsv(value: String, alwaysQuote: Boolean = false): String =
        CsvSessionSummaryFormatter.escapeCsv(value, alwaysQuote = alwaysQuote)

    fun generateCsv(
        sessions: List<ScanSessionEntity>,
        events: List<DetectionEventEntity>,
        reviewActions: List<ReviewActionEntity> = emptyList(),
        isDemo: Boolean = false
    ): String {
        val sb = StringBuilder()
        val sessionMap = sessions.associateBy { it.sessionId }
        val eventsBySession = events.groupBy { it.sessionId }
        val actionsByEvent = reviewActions.groupBy { it.eventId }

        if (isDemo) {
            sb.append("ROADLENS DEMONSTRATION EXPORT").append('\n')
            sb.append("Data Mode,").append(CsvSessionSummaryFormatter.escapeUntrustedText(DemoExportLabeling.DEMO_MODE_CODE)).append('\n')
            sb.append("Disclosure,").append(CsvSessionSummaryFormatter.escapeUntrustedText(DemoExportLabeling.DEMO_DISCLOSURE)).append('\n')
            sb.append('\n')
        }
        CsvSessionSummaryFormatter.appendSessionSummarySection(sb, sessions, eventsBySession)
        sb.append(CsvSessionSummaryFormatter.SECTION_2_TITLE).append('\n')
        sb.append(CSV_HEADER)

        for (event in events) {
            val session = sessionMap[event.sessionId]
            val accuracy = CsvSessionSummaryFormatter.formatAccuracyMeters(event.gpsAccuracyM)
            val severity = DefectSeverity.fromDbValue(event.severity)?.name.orEmpty()
            val reviewedAtText = event.reviewedAt?.takeIf { it > 0L }
                ?.let { CsvSessionSummaryFormatter.formatTimestamp(it) }
                .orEmpty()
            val chronologicalActions = ReviewAuditFormatter.sortChronological(actionsByEvent[event.eventId].orEmpty())
            val lastAction = chronologicalActions.lastOrNull()?.action.orEmpty()
            val lastReviewer = chronologicalActions.lastOrNull { !it.reviewerLabel.isNullOrBlank() }?.reviewerLabel.orEmpty()
            val auditTrail = chronologicalActions.joinToString(" | ") { action ->
                val formatted = ReviewAuditFormatter.format(action)
                val ts = CsvSessionSummaryFormatter.formatTimestamp(action.actionAt)
                val reviewerSuffix = formatted.reviewerLabel?.let { " ($it)" } ?: ""
                "[$ts] ${action.action}: ${formatted.description}$reviewerSuffix"
            }

            val row = listOf(
                event.eventId.toString(),
                CsvSessionSummaryFormatter.escapeUntrustedText(event.sessionId),
                CsvSessionSummaryFormatter.escapeUntrustedText(session?.vehicleLabel ?: "Unknown", alwaysQuote = true),
                CsvSessionSummaryFormatter.escapeUntrustedText(session?.routeLabel ?: "Unknown"),
                escapeCsv(CsvSessionSummaryFormatter.formatTimestamp(event.capturedAt), alwaysQuote = true),
                CsvSessionSummaryFormatter.escapeUntrustedText(event.className, alwaysQuote = true),
                CsvSessionSummaryFormatter.formatConfidence(event.confidence),
                CsvSessionSummaryFormatter.formatCoordinate(event.latitude),
                CsvSessionSummaryFormatter.formatCoordinate(event.longitude),
                accuracy,
                CsvSessionSummaryFormatter.escapeUntrustedText(event.locationSource),
                CsvSessionSummaryFormatter.escapeUntrustedText(event.reviewStatus),
                CsvSessionSummaryFormatter.escapeUntrustedText(severity),
                CsvSessionSummaryFormatter.escapeUntrustedText(event.reviewerClass.orEmpty()),
                event.classId.toString(),
                event.effectiveClassId.toString(),
                CsvSessionSummaryFormatter.escapeUntrustedText(event.effectiveClassName, alwaysQuote = true),
                CsvSessionSummaryFormatter.escapeUntrustedText(event.notes.orEmpty()),
                escapeCsv(reviewedAtText, alwaysQuote = reviewedAtText.isNotEmpty()),
                chronologicalActions.size.toString(),
                CsvSessionSummaryFormatter.escapeUntrustedText(lastAction),
                CsvSessionSummaryFormatter.escapeUntrustedText(lastReviewer),
                CsvSessionSummaryFormatter.escapeUntrustedText(auditTrail),
                CsvSessionSummaryFormatter.formatBboxCoord(event.left),
                CsvSessionSummaryFormatter.formatBboxCoord(event.top),
                CsvSessionSummaryFormatter.formatBboxCoord(event.right),
                CsvSessionSummaryFormatter.formatBboxCoord(event.bottom),
                CsvSessionSummaryFormatter.escapeUntrustedText(event.evidencePath.orEmpty()),
                CsvSessionSummaryFormatter.escapeUntrustedText(event.originalEvidencePath.orEmpty())
            )
            sb.append(row.joinToString(",")).append('\n')
        }
        return sb.toString()
    }

    fun generateSessionCsv(
        session: ScanSessionEntity,
        events: List<DetectionEventEntity>,
        reviewActions: List<ReviewActionEntity> = emptyList(),
        isDemo: Boolean = false
    ): String = generateCsv(
        sessions = listOf(session),
        events = events.filter { it.sessionId == session.sessionId },
        reviewActions = reviewActions,
        isDemo = isDemo
    )

    fun sessionFilePrefix(session: ScanSessionEntity, isDemo: Boolean = false): String =
        DemoExportLabeling.sessionFilePrefix(session.sessionId, isDemo)

    fun sessionShareSubject(session: ScanSessionEntity, isDemo: Boolean = false): String =
        DemoExportLabeling.sessionShareSubject(session.vehicleLabel, isDemo)

    fun exportCsvFile(
        context: Context,
        csvContent: String,
        fileNamePrefix: String = "roadlens_inspection_report"
    ): File {
        val file = ExportFileHelper.createExportFile(context, fileNamePrefix, "csv")
        return ExportFileHelper.writeUtf8BomText(file, csvContent)
    }

    fun shareCsvReport(
        context: Context,
        csvContent: String,
        fileNamePrefix: String = "roadlens_inspection_report",
        subject: String = "RoadLens Road Inspection Report"
    ) {
        val file = exportCsvFile(context, csvContent, fileNamePrefix)
        ExportFileHelper.shareExportFile(
            context = context,
            file = file,
            mimeType = "text/csv",
            subject = subject,
            chooserTitle = "Share Inspection Report via"
        )
    }

    fun sharePdfReport(
        context: Context,
        pdfData: PdfReportDocumentData,
        fileNamePrefix: String = "roadlens_inspection_report",
        subject: String = "RoadLens Road Inspection Report (PDF)"
    ) = ReportPdfExporter.sharePdfReport(context, pdfData, fileNamePrefix, subject)
}
