package com.roadlens.app.domain.util

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Utility helper for formatting and exporting inspection CSV reports with RFC-4180 escaping.
 * Strictly under 120 lines per project engineering rules.
 */
object ReportExportHelper {

    private const val CSV_HEADER =
        "Event ID,Session ID,Vehicle,Route,Timestamp,Hazard Type,Confidence,Latitude,Longitude," +
            "GPS Accuracy (m),Location Source,Review Status,Reviewer Class,Notes," +
            "BBox Left,BBox Top,BBox Right,BBox Bottom,Evidence Path,Original Evidence Path\n"

    private val dateFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }

    fun escapeCsv(value: String, alwaysQuote: Boolean = false): String {
        val escaped = value.replace("\"", "\"\"")
        val needsQuotes = alwaysQuote ||
            escaped.contains(',') ||
            escaped.contains('"') ||
            escaped.contains('\n') ||
            escaped.contains('\r')
        return if (needsQuotes) "\"$escaped\"" else escaped
    }

    fun generateCsv(sessions: List<ScanSessionEntity>, events: List<DetectionEventEntity>): String {
        val sb = StringBuilder(CSV_HEADER)
        val formatter = dateFormatThreadLocal.get() ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sessionMap = sessions.associateBy { it.sessionId }
        for (event in events) {
            val session = sessionMap[event.sessionId]
            val vehicle = session?.vehicleLabel ?: "Unknown"
            val route = session?.routeLabel ?: "Unknown"
            val formattedTime = formatter.format(Date(event.capturedAt))
            val lat = event.latitude?.toString() ?: "N/A"
            val lon = event.longitude?.toString() ?: "N/A"
            val accuracy = event.gpsAccuracyM?.let { String.format(Locale.US, "%.1f", it) } ?: "N/A"
            val row = listOf(
                event.eventId.toString(),
                escapeCsv(event.sessionId),
                escapeCsv(vehicle, alwaysQuote = true),
                escapeCsv(route),
                escapeCsv(formattedTime, alwaysQuote = true),
                escapeCsv(event.className, alwaysQuote = true),
                String.format(Locale.US, "%.2f", event.confidence),
                lat,
                lon,
                accuracy,
                escapeCsv(event.locationSource),
                escapeCsv(event.reviewStatus),
                escapeCsv(event.reviewerClass.orEmpty()),
                escapeCsv(event.notes.orEmpty()),
                String.format(Locale.US, "%.1f", event.left),
                String.format(Locale.US, "%.1f", event.top),
                String.format(Locale.US, "%.1f", event.right),
                String.format(Locale.US, "%.1f", event.bottom),
                escapeCsv(event.evidencePath.orEmpty()),
                escapeCsv(event.originalEvidencePath.orEmpty())
            )
            sb.append(row.joinToString(",")).append('\n')
        }
        return sb.toString()
    }

    fun generateSessionCsv(session: ScanSessionEntity, events: List<DetectionEventEntity>): String {
        val sessionEvents = events.filter { it.sessionId == session.sessionId }
        return generateCsv(listOf(session), sessionEvents)
    }

    fun sessionFilePrefix(session: ScanSessionEntity): String =
        "roadlens_session_${session.sessionId}"

    fun sessionShareSubject(session: ScanSessionEntity): String =
        "RoadLens Session Report - ${session.vehicleLabel}"

    fun shareCsvReport(
        context: Context,
        csvContent: String,
        fileNamePrefix: String = "roadlens_inspection_report",
        subject: String = "RoadLens Road Inspection Report"
    ) {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safePrefix = fileNamePrefix
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .ifBlank { "roadlens_inspection_report" }
        val file = File(exportDir, "${safePrefix}_${System.currentTimeMillis()}.csv")
        file.writeText(csvContent)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share Inspection Report via"))
    }
}
