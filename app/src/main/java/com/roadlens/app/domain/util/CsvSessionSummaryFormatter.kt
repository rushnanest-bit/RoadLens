package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.SessionDetailReport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Formats Section 1 (Session Summary) and RFC 4180 / spreadsheet-safe CSV primitives for [ReportExportHelper].
 * Strictly under 150 lines per project engineering rules.
 */
internal object CsvSessionSummaryFormatter {

    const val SECTION_1_TITLE = "SECTION 1: SESSION SUMMARY"
    const val SECTION_2_TITLE = "SECTION 2: DETECTION EVENTS"
    const val SESSION_SUMMARY_HEADER =
        "Session ID,Status,Vehicle,Operator,Route,Start Location,Stop Location,Started At,Ended At," +
            "Duration,Distance,Total Analyzed Frames,Valid GPS Fixes,Active Findings,Dismissed Findings," +
            "Findings per km,Source Mode,Model Version"

    private val FORMULA_TRIGGER_CHARS = charArrayOf('=', '+', '-', '@', '\t', '\r')
    private val dateFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }

    fun formatTimestamp(timestampMs: Long?, status: String? = null, isEndTimestamp: Boolean = false): String {
        if (timestampMs == null || timestampMs <= 0L) {
            return if (isEndTimestamp && status?.trim() != "COMPLETED") "In progress" else "N/A"
        }
        val formatter = dateFormatThreadLocal.get() ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return formatter.format(Date(timestampMs))
    }

    fun sanitizeUntrustedText(value: String): String {
        if (value.isEmpty()) return value
        val trimmed = value.trimStart { it.isWhitespace() || it == '\u00A0' || it < ' ' }
        val isDangerous = value[0] in FORMULA_TRIGGER_CHARS ||
            (trimmed.isNotEmpty() && trimmed[0] in FORMULA_TRIGGER_CHARS)
        return if (isDangerous) "'$value" else value
    }

    fun escapeCsv(value: String, alwaysQuote: Boolean = false): String {
        val escaped = value.replace("\"", "\"\"")
        val needsQuotes = alwaysQuote || escaped.contains(',') || escaped.contains('"') ||
            escaped.contains('\n') || escaped.contains('\r')
        return if (needsQuotes) "\"$escaped\"" else escaped
    }

    fun escapeUntrustedText(value: String, alwaysQuote: Boolean = false): String =
        escapeCsv(sanitizeUntrustedText(value), alwaysQuote = alwaysQuote)

    fun formatCoordinate(coord: Double?): String {
        if (coord == null || !coord.isFinite()) return "N/A"
        val normalized = if (coord == -0.0) 0.0 else coord
        return String.format(Locale.US, "%.5f", normalized)
    }

    fun formatConfidence(confidence: Float): String =
        if (confidence.isFinite()) String.format(Locale.US, "%.2f", confidence) else "0.00"

    fun formatAccuracyMeters(accuracyM: Float?): String =
        accuracyM?.takeIf { it.isFinite() && it >= 0f }?.let { String.format(Locale.US, "%.1f", it) } ?: "N/A"

    fun formatBboxCoord(value: Float): String =
        if (value.isFinite()) String.format(Locale.US, "%.1f", value) else "0.0"

    fun appendSessionSummarySection(
        sb: StringBuilder,
        sessions: List<ScanSessionEntity>,
        eventsBySession: Map<String, List<DetectionEventEntity>>
    ) {
        sb.append(SECTION_1_TITLE).append('\n')
        sb.append(SESSION_SUMMARY_HEADER).append('\n')
        for (session in sessions) {
            val detail = SessionDetailReport.from(session, eventsBySession[session.sessionId].orEmpty())
            val startLoc = session.startLocation?.trim()?.ifBlank { null } ?: "Origin"
            val stopLoc = session.stopLocation?.trim()?.ifBlank { null }
                ?: if (detail.status == "COMPLETED") "Not provided" else "In progress"
            val startedAt = formatTimestamp(session.startedAt, detail.status, isEndTimestamp = false)
            val endedAt = formatTimestamp(session.endedAt, detail.status, isEndTimestamp = true)
            val row = listOf(
                escapeUntrustedText(session.sessionId),
                escapeUntrustedText(detail.status),
                escapeUntrustedText(session.vehicleLabel),
                escapeUntrustedText(detail.operatorLabel ?: "Not provided"),
                escapeUntrustedText(detail.routeLabel ?: "Not provided"),
                escapeUntrustedText(startLoc),
                escapeUntrustedText(stopLoc),
                escapeCsv(startedAt),
                escapeCsv(endedAt),
                escapeCsv(detail.formattedDuration),
                escapeCsv(detail.formattedDistance),
                detail.totalAnalyzedFrames.toString(),
                detail.validGpsFixCount.toString(),
                detail.activeFindingsCount.toString(),
                detail.dismissedFindingsCount.toString(),
                escapeCsv(detail.formattedFindingsPerKm),
                escapeUntrustedText(session.sourceMode.trim().ifBlank { "Not provided" }),
                escapeUntrustedText(session.modelVersion.trim().ifBlank { "Not provided" })
            )
            sb.append(row.joinToString(",")).append('\n')
        }
        sb.append('\n')
    }
}
