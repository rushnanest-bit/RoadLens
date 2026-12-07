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
 * into structured PDF report data. Strictly under 200 lines per project engineering rules.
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
        generatedAtMs: Long = System.currentTimeMillis()
    ): PdfReportDocumentData {
        val formatter = dateFormatThreadLocal.get() ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val scopedSessions = if (targetSession != null) listOf(targetSession) else sessions
        val scopedEvents = if (targetSession != null) {
            events.filter { it.sessionId == targetSession.sessionId }
        } else {
            events
        }
        val scopedEventIds = scopedEvents.mapTo(HashSet()) { it.eventId }
        val actionsByEvent = reviewActions
            .filter { it.eventId in scopedEventIds }
            .groupBy { it.eventId }

        val sessionMap = scopedSessions.associateBy { it.sessionId }
        val eventsBySession = scopedEvents.groupBy { it.sessionId }

        val activeEvents = scopedEvents.filter { it.reviewStatus != ReviewStatus.DISMISSED.name }
        val potholes = activeEvents.count { it.effectiveClassId == 3 }
        val cracks = activeEvents.count { it.effectiveClassId in listOf(0, 1, 2) }
        val other = activeEvents.size - potholes - cracks

        val summary = PdfReportSummary(
            totalSessions = scopedSessions.size,
            totalDefects = scopedEvents.size,
            activeDefects = activeEvents.size,
            potholes = potholes,
            cracks = cracks,
            otherDefects = other,
            confirmedCount = scopedEvents.count { it.reviewStatus == ReviewStatus.CONFIRMED.name },
            pendingCount = scopedEvents.count { it.reviewStatus == ReviewStatus.PENDING.name },
            dismissedCount = scopedEvents.count { it.reviewStatus == ReviewStatus.DISMISSED.name },
            criticalCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == DefectSeverity.CRITICAL },
            highCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == DefectSeverity.HIGH },
            mediumCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == DefectSeverity.MEDIUM },
            lowCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == DefectSeverity.LOW },
            unassignedSeverityCount = scopedEvents.count { DefectSeverity.fromDbValue(it.severity) == null },
            totalAuditActions = actionsByEvent.values.sumOf { it.size }
        )

        val sessionRows = scopedSessions.map { session ->
            val sessionEvents = eventsBySession[session.sessionId].orEmpty()
            val sessionActive = sessionEvents.filter { it.reviewStatus != ReviewStatus.DISMISSED.name }
            val start = session.startLocation?.takeIf { it.isNotBlank() } ?: "Origin"
            val stop = session.stopLocation?.takeIf { it.isNotBlank() } ?: "In progress"
            PdfSessionRow(
                sessionId = session.sessionId,
                vehicleLabel = session.vehicleLabel,
                routeLabel = session.routeLabel,
                routePath = "$start -> $stop",
                status = session.status,
                startedAtText = formatter.format(Date(session.startedAt)),
                endedAtText = session.endedAt?.let { formatter.format(Date(it)) } ?: "Active",
                activeDefectCount = sessionActive.size,
                potholeCount = sessionActive.count { it.effectiveClassId == 3 },
                crackCount = sessionActive.count { it.effectiveClassId in listOf(0, 1, 2) },
                snapshotCount = sessionActive.mapNotNull { it.evidencePath ?: it.originalEvidencePath }.distinct().size,
                operatorLabel = session.operatorLabel?.trim().orEmpty(),
                sourceMode = session.sourceMode,
                modelVersion = session.modelVersion
            )
        }

        val defectMap = scopedEvents.associateBy { it.eventId }
        val defectRows = scopedEvents.map { event ->
            val session = sessionMap[event.sessionId]
            val chronological = ReviewAuditFormatter.sortChronological(actionsByEvent[event.eventId].orEmpty())
            val lastAction = chronological.lastOrNull()
            val lastAuditSummary = lastAction?.let {
                val formatted = ReviewAuditFormatter.format(it)
                "${formatter.format(Date(it.actionAt))} | ${it.action}: ${formatted.description}"
            }.orEmpty()
            val lastReviewer = chronological.lastOrNull { !it.reviewerLabel.isNullOrBlank() }?.reviewerLabel.orEmpty()
            val gpsText = if (event.latitude != null && event.longitude != null) {
                String.format(Locale.US, "%.5f, %.5f", event.latitude, event.longitude)
            } else {
                "N/A"
            }
            val severity = DefectSeverity.fromDbValue(event.severity)?.label ?: "Unassigned"
            PdfDefectRow(
                eventId = event.eventId,
                sessionLabel = session?.let { "${it.vehicleLabel} (${it.routeLabel})" } ?: event.sessionId,
                capturedAtText = formatter.format(Date(event.capturedAt)),
                effectiveClassification = event.effectiveClassName,
                originalAiClassification = event.className,
                isRelabelled = event.isRelabelled,
                confidenceText = String.format(Locale.US, "%.0f%%", event.confidence * 100f),
                gpsText = gpsText,
                locationSource = event.locationSource,
                reviewStatus = event.reviewStatus,
                severityText = severity,
                reviewedAtText = event.reviewedAt?.let { formatter.format(Date(it)) } ?: "Not reviewed",
                notes = event.notes?.takeIf { it.isNotBlank() }.orEmpty(),
                auditActionCount = chronological.size,
                lastAuditSummary = lastAuditSummary,
                lastReviewer = lastReviewer
            )
        }

        val auditEntries = ReviewAuditFormatter
            .sortChronological(reviewActions.filter { it.eventId in scopedEventIds })
            .map { action ->
                val formatted = ReviewAuditFormatter.format(action)
                val ev = defectMap[action.eventId]
                val defectLabel = ev?.let { "#${it.eventId} ${it.effectiveClassName}" } ?: "#${action.eventId}"
                PdfAuditEntry(
                    eventId = action.eventId,
                    defectLabel = defectLabel,
                    timestampText = formatter.format(Date(action.actionAt)),
                    actionType = action.action,
                    title = formatted.title,
                    description = formatted.description,
                    reviewerLabel = formatted.reviewerLabel.orEmpty()
                )
            }

        val operators = scopedSessions.mapNotNull { it.operatorLabel?.trim()?.takeIf { op -> op.isNotEmpty() } }.distinct()
        val operatorSummary = operators.joinToString(", ")
        val earliestStart = scopedSessions.minOfOrNull { it.startedAt }
        val latestEnd = scopedSessions.mapNotNull { it.endedAt }.maxOrNull()
        val inspectionWindowText = when {
            earliestStart != null && latestEnd != null -> "${formatter.format(Date(earliestStart))} -> ${formatter.format(Date(latestEnd))}"
            earliestStart != null -> "Started ${formatter.format(Date(earliestStart))}"
            else -> ""
        }
        val modes = scopedSessions.map { it.sourceMode }.filter { it.isNotBlank() }.distinct().joinToString(", ")
        val models = scopedSessions.map { it.modelVersion }.filter { it.isNotBlank() }.distinct().joinToString(", ")
        val totalGpsFixes = scopedSessions.sumOf { it.validGpsFixCount }
        val telemetryParts = listOfNotNull(
            modes.takeIf { it.isNotEmpty() }?.let { "Mode: $it" },
            models.takeIf { it.isNotEmpty() }?.let { "Model: $it" },
            totalGpsFixes.takeIf { it > 0 }?.let { "GPS Fixes: $it" }
        )

        val title = if (targetSession != null) {
            "RoadLens Session Inspection Report"
        } else {
            "RoadLens Fleet Inspection Report"
        }
        val subtitle = if (targetSession != null) {
            "Vehicle: ${targetSession.vehicleLabel} | Route: ${targetSession.routeLabel}"
        } else {
            "Consolidated Inspection & Review Audit Summary"
        }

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
            auditEntries = auditEntries
        )
    }
}
