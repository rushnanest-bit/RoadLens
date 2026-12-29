package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure JVM formatter transforming RoadLens sessions, detections, and audit trails
 * into structured PDF report data. Strictly under 150 lines per project engineering rules.
 */
object ReportPdfFormatter {

    private val dateFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }

    fun buildDocument(
        sessions: List<ScanSessionEntity>,
        events: List<DetectionEventEntity>,
        reviewActions: List<ReviewActionEntity> = emptyList(),
        targetSession: ScanSessionEntity? = null,
        generatedAtMs: Long = System.currentTimeMillis(),
        isDemo: Boolean = false
    ): PdfReportDocumentData {
        val formatter = dateFormatThreadLocal.get() ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val scopedSessions = if (targetSession != null) listOf(targetSession) else sessions
        val scopedEvents = if (targetSession != null) {
            events.filter { it.sessionId == targetSession.sessionId }
        } else {
            events
        }
        val scopedEventIds = scopedEvents.mapTo(HashSet()) { it.eventId }
        val scopedActions = reviewActions.filter { it.eventId in scopedEventIds }
        val actionsByEvent = scopedActions.groupBy { it.eventId }
        val sessionMap = scopedSessions.associateBy { it.sessionId }
        val eventsBySession = scopedEvents.groupBy { it.sessionId }

        val activeEvents = scopedEvents.filter { it.reviewStatus != ReviewStatus.DISMISSED.name }
        val potholes = activeEvents.count { it.effectiveClassId == 3 }
        val cracks = activeEvents.count { it.effectiveClassId in listOf(0, 1, 2) }
        val totalDistanceM = scopedSessions
            .sumOf { s -> s.distanceM.takeIf { it.isFinite() && it >= 0f }?.toDouble() ?: 0.0 }
            .toFloat()
        val totalFrames = scopedSessions.sumOf { it.totalAnalyzedFrames.coerceAtLeast(0) }
        val totalGpsFixes = scopedSessions.sumOf { it.validGpsFixCount.coerceAtLeast(0) }
        val sessionDurations = scopedSessions.mapNotNull { SessionDurationFormatter.computeDurationMs(it.startedAt, it.endedAt) }
        val totalDurationMs = sessionDurations.fold(0L) { acc, d ->
            if (Long.MAX_VALUE - acc < d) Long.MAX_VALUE else acc + d
        }
        val formattedTotalDuration = when {
            scopedSessions.isEmpty() -> "0s"
            targetSession != null -> SessionDurationFormatter.formatSessionDuration(
                targetSession.startedAt,
                targetSession.endedAt,
                targetSession.status
            )
            sessionDurations.isNotEmpty() -> SessionDurationFormatter.formatDuration(totalDurationMs)
            scopedSessions.any { it.status.trim() != "COMPLETED" } -> "In progress"
            else -> "N/A"
        }
        val overallFindingsPerKm = GeoDistanceHelper.formatFindingsPerKm(
            GeoDistanceHelper.computeFindingsPerKm(activeEvents.size, totalDistanceM)
        )

        val summary = PdfReportSummary(
            totalSessions = scopedSessions.size,
            totalDefects = scopedEvents.size,
            activeDefects = activeEvents.size,
            potholes = potholes,
            cracks = cracks,
            otherDefects = activeEvents.size - potholes - cracks,
            confirmedCount = scopedEvents.count { it.reviewStatus == ReviewStatus.CONFIRMED.name },
            pendingCount = scopedEvents.count { it.reviewStatus == ReviewStatus.PENDING.name },
            dismissedCount = scopedEvents.count { it.reviewStatus == ReviewStatus.DISMISSED.name },
            criticalCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == DefectSeverity.CRITICAL },
            highCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == DefectSeverity.HIGH },
            mediumCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == DefectSeverity.MEDIUM },
            lowCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == DefectSeverity.LOW },
            unassignedSeverityCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == null },
            totalAuditActions = scopedActions.size,
            totalDistanceM = totalDistanceM,
            formattedTotalDistance = GeoDistanceHelper.formatDistance(totalDistanceM),
            totalAnalyzedFrames = totalFrames,
            totalValidGpsFixes = totalGpsFixes,
            totalDurationMs = totalDurationMs,
            formattedTotalDuration = formattedTotalDuration,
            overallFindingsPerKmText = overallFindingsPerKm
        )

        val sessionRows = scopedSessions.map { session ->
            ReportPdfRowBuilder.buildSessionRow(session, eventsBySession[session.sessionId].orEmpty(), formatter)
        }
        val defectMap = scopedEvents.associateBy { it.eventId }
        val defectRows = scopedEvents.map { event ->
            ReportPdfRowBuilder.buildDefectRow(event, sessionMap[event.sessionId], actionsByEvent[event.eventId].orEmpty(), formatter)
        }
        val auditEntries = ReportPdfRowBuilder.buildAuditEntries(scopedActions, defectMap, formatter)

        val operators = scopedSessions.mapNotNull { it.operatorLabel?.trim()?.takeIf { op -> op.isNotEmpty() } }.distinct()
        val operatorSummary = operators.joinToString(", ").ifBlank { "Not provided" }
        val earliestStart = scopedSessions.minOfOrNull { it.startedAt }?.takeIf { it > 0L }
        val latestEnd = scopedSessions.mapNotNull { it.endedAt?.takeIf { e -> e > 0L } }.maxOrNull()
        val inspectionWindowText = when {
            earliestStart != null && latestEnd != null -> "${formatter.format(Date(earliestStart))} -> ${formatter.format(Date(latestEnd))}"
            earliestStart != null -> "Started ${formatter.format(Date(earliestStart))}"
            else -> ""
        }
        val modes = scopedSessions.map { it.sourceMode.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
        val models = scopedSessions.map { it.modelVersion.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
        val telemetryParts = listOfNotNull(
            modes.takeIf { it.isNotEmpty() }?.let { "Mode: $it" },
            models.takeIf { it.isNotEmpty() }?.let { "Model: $it" },
            "Distance: ${summary.formattedTotalDistance}",
            "Frames: $totalFrames",
            "GPS Fixes: $totalGpsFixes"
        )

        val title = when {
            isDemo && targetSession != null -> "RoadLens Demo Session Inspection Report"
            isDemo -> "RoadLens Demo Fleet Inspection Report"
            targetSession != null -> "RoadLens Session Inspection Report"
            else -> "RoadLens Fleet Inspection Report"
        }
        val subtitle = if (targetSession != null) {
            "Vehicle: ${targetSession.vehicleLabel} | Route: ${targetSession.routeLabel}"
        } else {
            "Consolidated Inspection & Review Audit Summary"
        }
        val demoDisclosure = if (isDemo) DemoExportLabeling.DEMO_DISCLOSURE else ""

        return PdfReportDocumentData(
            title = title,
            subtitle = subtitle,
            generatedAtText = formatter.format(Date(generatedAtMs)),
            isSingleSession = targetSession != null,
            summary = summary,
            sessions = sessionRows,
            defects = defectRows,
            operatorSummary = operatorSummary,
            inspectionWindowText = inspectionWindowText,
            telemetrySummary = telemetryParts.joinToString(" | "),
            auditEntries = auditEntries,
            isDemo = isDemo,
            demoDisclosure = demoDisclosure
        )
    }
}
