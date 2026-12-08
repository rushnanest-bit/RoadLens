package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.SessionDetailReport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure JVM builder constructing [PdfSessionRow], [PdfDefectRow], and [PdfAuditEntry] items
 * using [SessionDetailReport] telemetry definitions. Strictly under 150 lines.
 */
internal object ReportPdfRowBuilder {

    fun buildSessionRow(
        session: ScanSessionEntity,
        sessionEvents: List<DetectionEventEntity>,
        formatter: SimpleDateFormat
    ): PdfSessionRow {
        val detail = SessionDetailReport.from(session, sessionEvents)
        val activeEvents = sessionEvents.filter { it.reviewStatus != ReviewStatus.DISMISSED.name }
        val start = session.startLocation?.trim()?.ifBlank { null } ?: "Origin"
        val stop = session.stopLocation?.trim()?.ifBlank { null }
            ?: if (detail.status == "COMPLETED") "Not provided" else "In progress"
        val startedAtText = if (session.startedAt > 0L) formatter.format(Date(session.startedAt)) else "N/A"
        val endedAtText = session.endedAt?.takeIf { it > 0L }?.let { formatter.format(Date(it)) }
            ?: if (detail.status == "COMPLETED") "N/A" else "In progress"
        val snapshotCount = sessionEvents
            .mapNotNull { ev -> ev.evidencePath?.takeIf { it.isNotBlank() } ?: ev.originalEvidencePath?.takeIf { it.isNotBlank() } }
            .distinct()
            .size

        return PdfSessionRow(
            sessionId = session.sessionId,
            vehicleLabel = session.vehicleLabel,
            routeLabel = detail.routeLabel ?: "Not provided",
            routePath = "$start -> $stop",
            status = detail.status,
            startedAtText = startedAtText,
            endedAtText = endedAtText,
            activeDefectCount = detail.activeFindingsCount,
            potholeCount = activeEvents.count { it.effectiveClassId == 3 },
            crackCount = activeEvents.count { it.effectiveClassId in listOf(0, 1, 2) },
            snapshotCount = snapshotCount,
            operatorLabel = detail.operatorLabel ?: "Not provided",
            sourceMode = session.sourceMode.trim().ifBlank { "Not provided" },
            modelVersion = session.modelVersion.trim().ifBlank { "Not provided" },
            durationText = detail.formattedDuration,
            formattedDistance = detail.formattedDistance,
            totalAnalyzedFrames = detail.totalAnalyzedFrames,
            validGpsFixCount = detail.validGpsFixCount,
            dismissedDefectCount = detail.dismissedFindingsCount,
            findingsPerKmText = detail.formattedFindingsPerKm
        )
    }

    fun buildDefectRow(
        event: DetectionEventEntity,
        session: ScanSessionEntity?,
        actions: List<ReviewActionEntity>,
        formatter: SimpleDateFormat
    ): PdfDefectRow {
        val chronological = ReviewAuditFormatter.sortChronological(actions)
        val lastAction = chronological.lastOrNull()
        val lastAuditSummary = lastAction?.let {
            val formatted = ReviewAuditFormatter.format(it)
            "${formatter.format(Date(it.actionAt))} | ${it.action}: ${formatted.description}"
        }.orEmpty()
        val lastReviewer = chronological.lastOrNull { !it.reviewerLabel.isNullOrBlank() }?.reviewerLabel.orEmpty()
        val lat = event.latitude
        val lon = event.longitude
        val gpsText = if (lat != null && lon != null && lat.isFinite() && lon.isFinite()) {
            String.format(Locale.US, "%.5f, %.5f", if (lat == -0.0) 0.0 else lat, if (lon == -0.0) 0.0 else lon)
        } else {
            "N/A"
        }
        val gpsAccuracyText = event.gpsAccuracyM?.takeIf { it.isFinite() && it >= 0f }
            ?.let { String.format(Locale.US, "%.1f m", it) }
            ?: "N/A"
        val hasAnn = !event.evidencePath.isNullOrBlank()
        val hasOrig = !event.originalEvidencePath.isNullOrBlank()
        val evidenceAvailability = when {
            hasAnn && hasOrig -> "Annotated + Original"
            hasAnn -> "Annotated only"
            hasOrig -> "Original only"
            else -> "Not captured"
        }
        val refPath = event.evidencePath?.takeIf { it.isNotBlank() } ?: event.originalEvidencePath?.takeIf { it.isNotBlank() }
        val evidenceReference = refPath?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
        val confidenceText = if (event.confidence.isFinite()) {
            String.format(Locale.US, "%.0f%%", event.confidence * 100f)
        } else {
            "0%"
        }

        return PdfDefectRow(
            eventId = event.eventId,
            sessionLabel = session?.let { "${it.vehicleLabel} (${it.routeLabel})" } ?: event.sessionId,
            capturedAtText = if (event.capturedAt > 0L) formatter.format(Date(event.capturedAt)) else "N/A",
            effectiveClassification = event.effectiveClassName,
            originalAiClassification = event.className,
            isRelabelled = event.isRelabelled,
            confidenceText = confidenceText,
            gpsText = gpsText,
            locationSource = event.locationSource,
            reviewStatus = event.reviewStatus,
            severityText = DefectSeverity.fromDbValue(event.severity)?.label ?: "Unassigned",
            reviewedAtText = event.reviewedAt?.takeIf { it > 0L }?.let { formatter.format(Date(it)) } ?: "Not reviewed",
            notes = event.notes?.takeIf { it.isNotBlank() }.orEmpty(),
            auditActionCount = chronological.size,
            lastAuditSummary = lastAuditSummary,
            lastReviewer = lastReviewer,
            reviewerClass = event.reviewerClass?.trim().orEmpty(),
            gpsAccuracyText = gpsAccuracyText,
            evidenceReference = evidenceReference,
            evidenceAvailability = evidenceAvailability
        )
    }

    fun buildAuditEntries(
        actions: List<ReviewActionEntity>,
        defectMap: Map<Long, DetectionEventEntity>,
        formatter: SimpleDateFormat
    ): List<PdfAuditEntry> = ReviewAuditFormatter
        .sortChronological(actions)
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
}
