package com.roadlens.app.domain.util

import android.content.Context
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DefectSeverity
import java.io.File

/**
 * Pure-Kotlin RFC 7946 GeoJSON FeatureCollection formatter and FileProvider share helper.
 * Strictly under 170 lines per project engineering rules.
 */
object ReportGeoJsonExporter {

    const val GEOJSON_EXTENSION = "geojson"
    const val GEOJSON_MIME_TYPE = "application/geo+json"

    fun generateGeoJson(
        sessions: List<ScanSessionEntity>,
        events: List<DetectionEventEntity>,
        reviewActions: List<ReviewActionEntity> = emptyList(),
        targetSession: ScanSessionEntity? = null,
        isDemo: Boolean = false
    ): String {
        val scopedSessions = if (targetSession != null) listOf(targetSession) else sessions
        val scopedEvents = if (targetSession != null) {
            events.filter { it.sessionId == targetSession.sessionId }
        } else {
            events
        }
        val sessionMap = scopedSessions.associateBy { it.sessionId }
        val actionsByEvent = reviewActions.groupBy { it.eventId }

        val sb = StringBuilder(256 + scopedEvents.size * 384)
        sb.append("{\"type\":\"FeatureCollection\"")
        if (isDemo) {
            sb.append(",\"metadata\":{")
            appendPropString(sb, "data_mode", DemoExportLabeling.DEMO_MODE_CODE, first = true)
            appendPropBool(sb, "is_demonstration_data", true)
            appendPropString(sb, "disclosure", DemoExportLabeling.DEMO_DISCLOSURE)
            sb.append('}')
        }
        sb.append(",\"features\":[")
        scopedEvents.forEachIndexed { index, event ->
            if (index > 0) sb.append(',')
            val session = sessionMap[event.sessionId]
            val eventActions = actionsByEvent[event.eventId].orEmpty()
            appendFeature(sb, event, session, eventActions, isDemo)
        }
        sb.append("]}")
        return sb.toString()
    }

    fun generateSessionGeoJson(
        session: ScanSessionEntity,
        events: List<DetectionEventEntity>,
        reviewActions: List<ReviewActionEntity> = emptyList(),
        isDemo: Boolean = false
    ): String = generateGeoJson(
        sessions = listOf(session),
        events = events,
        reviewActions = reviewActions,
        targetSession = session,
        isDemo = isDemo
    )

    fun exportGeoJsonFile(
        context: Context,
        geoJsonContent: String,
        fileNamePrefix: String = "roadlens_inspection_report"
    ): File {
        val file = ExportFileHelper.createExportFile(context, fileNamePrefix, GEOJSON_EXTENSION)
        return ExportFileHelper.writeUtf8Text(file, geoJsonContent)
    }

    fun shareGeoJsonReport(
        context: Context,
        geoJsonContent: String,
        fileNamePrefix: String = "roadlens_inspection_report",
        subject: String = "RoadLens Road Inspection Report (GeoJSON)"
    ) {
        val file = exportGeoJsonFile(context, geoJsonContent, fileNamePrefix)
        ExportFileHelper.shareExportFile(
            context = context,
            file = file,
            mimeType = GEOJSON_MIME_TYPE,
            subject = subject,
            chooserTitle = "Share Inspection GeoJSON via"
        )
    }

    private fun appendFeature(
        sb: StringBuilder,
        event: DetectionEventEntity,
        session: ScanSessionEntity?,
        eventActions: List<ReviewActionEntity>,
        isDemo: Boolean
    ) {
        val isFixture = isDemo && event.locationSource.trim() == DemoExportLabeling.PROVENANCE_DEMO_FIXTURE
        val hasValidCoords = (event.locationSource == "GPS" || isFixture) &&
            GpsQualityHelper.areCoordinatesValid(event.latitude, event.longitude)
        val reviewDetails = EvidenceReviewSummaryHelper.build(event, eventActions)
        val capturedAtIso = if (event.capturedAt > 0L) JsonWriterHelper.formatIsoUtc(event.capturedAt) else null
        val reviewedAtIso = reviewDetails.reviewedAtMs?.let { JsonWriterHelper.formatIsoUtc(it) }

        sb.append("{\"type\":\"Feature\",\"id\":")
        sb.append(event.eventId)
        sb.append(",\"geometry\":")
        if (hasValidCoords) {
            sb.append("{\"type\":\"Point\",\"coordinates\":[")
            sb.append(JsonWriterHelper.normalizeZero(event.longitude!!))
            sb.append(',')
            sb.append(JsonWriterHelper.normalizeZero(event.latitude!!))
            sb.append("]}")
        } else {
            sb.append("null")
        }

        sb.append(",\"properties\":{")
        appendPropString(sb, "event_id", null, rawLong = event.eventId, first = true)
        appendPropString(sb, "session_id", event.sessionId)
        appendPropString(sb, "vehicle", session?.vehicleLabel?.trim()?.ifBlank { null })
        appendPropString(sb, "route", session?.routeLabel?.trim()?.ifBlank { null })
        appendPropString(sb, "source_mode", session?.sourceMode?.trim()?.ifBlank { null })
        appendPropString(sb, "model_version", session?.modelVersion?.trim()?.ifBlank { null })
        appendPropString(sb, "app_version", session?.appVersion?.trim()?.ifBlank { null })
        appendPropString(sb, "operator", session?.operatorLabel?.trim()?.ifBlank { null })
        appendPropLong(sb, "captured_at_ms", event.capturedAt)
        appendPropString(sb, "captured_at_iso", capturedAtIso)
        appendPropInt(sb, "original_class_id", event.classId)
        appendPropString(sb, "original_class_name", event.className)
        appendPropInt(sb, "final_class_id", event.effectiveClassId)
        appendPropString(sb, "final_class_name", event.effectiveClassName)
        appendPropString(sb, "reviewer_class", event.reviewerClass?.trim()?.ifBlank { null })
        appendPropBool(sb, "is_relabelled", event.isRelabelled)
        appendPropFloat(sb, "confidence", event.confidence.takeIf { it.isFinite() })
        appendPropString(sb, "location_source", event.locationSource)
        appendPropFloat(sb, "gps_accuracy_m", event.gpsAccuracyM?.takeIf { it.isFinite() && it >= 0f })
        appendPropString(sb, "review_status", event.reviewStatus)
        appendPropString(sb, "severity", DefectSeverity.fromDbValue(event.severity)?.name)
        appendPropString(sb, "notes", event.notes?.trim()?.ifBlank { null })
        appendPropLong(sb, "reviewed_at_ms", reviewDetails.reviewedAtMs)
        appendPropString(sb, "reviewed_at_iso", reviewedAtIso)
        appendPropString(sb, "reviewer", reviewDetails.reviewerIdentity)
        appendPropInt(sb, "audit_action_count", eventActions.size)
        appendPropLong(sb, "cluster_id", event.clusterId)
        appendPropInt(sb, "observation_count", event.observationCount)
        if (isDemo) {
            appendPropBool(sb, "is_demonstration", true)
            appendPropString(sb, "data_mode", DemoExportLabeling.DEMO_MODE_CODE)
            appendPropString(sb, "data_provenance", resolveDemoProvenance(event))
        }
        sb.append("}}")
    }

    private fun resolveDemoProvenance(event: DetectionEventEntity): String? =
        if (event.locationSource.trim() == DemoExportLabeling.PROVENANCE_DEMO_FIXTURE) {
            DemoExportLabeling.PROVENANCE_DEMO_FIXTURE
        } else {
            null
        }

    private fun appendPropString(
        sb: StringBuilder,
        key: String,
        value: String?,
        rawLong: Long? = null,
        first: Boolean = false
    ) {
        JsonWriterHelper.appendPropertyKey(sb, key, first)
        if (rawLong != null) sb.append(rawLong) else JsonWriterHelper.appendNullableString(sb, value)
    }

    private fun appendPropLong(sb: StringBuilder, key: String, value: Long?) {
        JsonWriterHelper.appendPropertyKey(sb, key, first = false)
        JsonWriterHelper.appendNullableLong(sb, value)
    }

    private fun appendPropInt(sb: StringBuilder, key: String, value: Int) {
        JsonWriterHelper.appendPropertyKey(sb, key, first = false)
        sb.append(value)
    }

    private fun appendPropBool(sb: StringBuilder, key: String, value: Boolean) {
        JsonWriterHelper.appendPropertyKey(sb, key, first = false)
        sb.append(value)
    }

    private fun appendPropFloat(sb: StringBuilder, key: String, value: Float?) {
        JsonWriterHelper.appendPropertyKey(sb, key, first = false)
        JsonWriterHelper.appendNullableFloat(sb, value)
    }
}
