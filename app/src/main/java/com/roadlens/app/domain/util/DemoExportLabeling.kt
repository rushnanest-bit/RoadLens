package com.roadlens.app.domain.util

/**
 * Centralized filename prefixes, share subjects, and standardized demonstration-data
 * disclosures for Demo Mode exports. Preserves all LIVE naming rules identically.
 */
internal object DemoExportLabeling {

    const val LIVE_FLEET_PREFIX = "roadlens_inspection_report"
    const val DEMO_FLEET_PREFIX = "roadlens_demo_inspection_report"

    const val LIVE_FLEET_CSV_SUBJECT = "RoadLens Road Inspection Report"
    const val LIVE_FLEET_GEOJSON_SUBJECT = "RoadLens Road Inspection Report (GeoJSON)"
    const val LIVE_FLEET_PDF_SUBJECT = "RoadLens Road Inspection Report (PDF)"

    const val DEMO_SUBJECT_PREFIX = "[DEMO] "
    const val DEMO_MODE_CODE = "DEMO"
    const val PROVENANCE_DEMO_FIXTURE = "DEMO_FIXTURE"
    const val PROVENANCE_AI_REPLAY = "AI_REPLAY"
    const val DEMO_README_ENTRY_NAME = "DEMO_README.txt"

    const val DEMO_DISCLOSURE =
        "DEMONSTRATION DATA ONLY - Generated in RoadLens Demo Mode for evaluation/training; " +
            "not official or evidentiary field inspection records."

    fun fleetFilePrefix(isDemo: Boolean = false): String =
        if (isDemo) DEMO_FLEET_PREFIX else LIVE_FLEET_PREFIX

    fun sessionFilePrefix(sessionId: String, isDemo: Boolean = false): String =
        if (isDemo) "roadlens_demo_session_$sessionId" else "roadlens_session_$sessionId"

    fun fleetShareSubject(baseSubject: String, isDemo: Boolean = false): String =
        if (isDemo) "$DEMO_SUBJECT_PREFIX$baseSubject" else baseSubject

    fun sessionShareSubject(vehicleLabel: String, isDemo: Boolean = false): String =
        if (isDemo) {
            "${DEMO_SUBJECT_PREFIX}RoadLens Session Report - $vehicleLabel"
        } else {
            "RoadLens Session Report - $vehicleLabel"
        }

    fun zipFileName(sessionId: String, isDemo: Boolean = false): String {
        val safeId = sessionId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "session" }
        return if (isDemo) {
            "RoadLens_DEMO_Session_${safeId}_original_images.zip"
        } else {
            "RoadLens_Session_${safeId}_original_images.zip"
        }
    }

    fun buildZipDemoReadme(sessionId: String): String {
        val sessionLine = sessionId.trim().takeIf { it.isNotEmpty() }?.let { "Session ID: $it\n" } ?: ""
        return buildString {
            append("ROADLENS DEMONSTRATION DATA ARCHIVE\n")
            append("==================================\n")
            append("Data Mode: $DEMO_MODE_CODE\n")
            append(sessionLine)
            append('\n')
            append(DEMO_DISCLOSURE).append('\n')
            append("Images under original/ were generated during a RoadLens Demo Mode session ")
            append("and must not be used as official inspection or evidentiary records.\n")
        }
    }
}
