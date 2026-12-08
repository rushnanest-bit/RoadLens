package com.roadlens.app.domain.model

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.util.GeoDistanceHelper
import com.roadlens.app.domain.util.SessionDurationFormatter

/**
 * Domain presentation models for fleet road inspection reports.
 * Maintained well below 100 lines per project engineering rules.
 */
data class ExportDataSnapshot(
    val sessions: List<ScanSessionEntity>,
    val events: List<DetectionEventEntity>,
    val reviewActions: List<com.roadlens.app.data.local.entity.ReviewActionEntity> = emptyList()
)

data class SessionReportItem(
    val session: ScanSessionEntity,
    val totalHazards: Int,
    val potholes: Int,
    val cracks: Int,
    val otherHazards: Int,
    val snapshotCount: Int = 0
)

data class SessionDetailReport(
    val session: ScanSessionEntity,
    val events: List<DetectionEventEntity>,
    val formattedDistance: String = GeoDistanceHelper.formatDistance(session.distanceM),
    val totalAnalyzedFrames: Int = session.totalAnalyzedFrames.coerceAtLeast(0),
    val validGpsFixCount: Int = session.validGpsFixCount.coerceAtLeast(0),
    val activeFindingsCount: Int = events.count { it.reviewStatus != ReviewStatus.DISMISSED.name },
    val dismissedFindingsCount: Int = events.count { it.reviewStatus == ReviewStatus.DISMISSED.name },
    val findingsPerKm: Float? = GeoDistanceHelper.computeFindingsPerKm(activeFindingsCount, session.distanceM),
    val formattedFindingsPerKm: String = GeoDistanceHelper.formatFindingsPerKm(findingsPerKm),
    val durationMs: Long? = SessionDurationFormatter.computeDurationMs(session.startedAt, session.endedAt),
    val formattedDuration: String = SessionDurationFormatter.formatSessionDuration(
        session.startedAt,
        session.endedAt,
        session.status
    ),
    val startedAtMs: Long = session.startedAt,
    val endedAtMs: Long? = session.endedAt,
    val formattedStartedAt: String = SessionDurationFormatter.formatTimestamp(session.startedAt, session.status),
    val formattedEndedAt: String = SessionDurationFormatter.formatTimestamp(
        session.endedAt,
        session.status,
        isEndTimestamp = true
    ),
    val status: String = session.status.trim().ifBlank { "UNKNOWN" },
    val operatorLabel: String? = session.operatorLabel?.trim()?.ifBlank { null },
    val routeLabel: String? = session.routeLabel.trim().ifBlank { null },
    val routeSummary: String = buildRouteSummary(session)
) {
    companion object {
        fun from(session: ScanSessionEntity, events: List<DetectionEventEntity>): SessionDetailReport {
            val activeCount = events.count { it.reviewStatus != ReviewStatus.DISMISSED.name }
            val dismissedCount = events.size - activeCount
            val density = GeoDistanceHelper.computeFindingsPerKm(activeCount, session.distanceM)
            val cleanStatus = session.status.trim().ifBlank { "UNKNOWN" }
            return SessionDetailReport(
                session = session,
                events = events,
                formattedDistance = GeoDistanceHelper.formatDistance(session.distanceM),
                totalAnalyzedFrames = session.totalAnalyzedFrames.coerceAtLeast(0),
                validGpsFixCount = session.validGpsFixCount.coerceAtLeast(0),
                activeFindingsCount = activeCount,
                dismissedFindingsCount = dismissedCount,
                findingsPerKm = density,
                formattedFindingsPerKm = GeoDistanceHelper.formatFindingsPerKm(density),
                durationMs = SessionDurationFormatter.computeDurationMs(session.startedAt, session.endedAt),
                formattedDuration = SessionDurationFormatter.formatSessionDuration(
                    session.startedAt,
                    session.endedAt,
                    cleanStatus
                ),
                startedAtMs = session.startedAt,
                endedAtMs = session.endedAt,
                formattedStartedAt = SessionDurationFormatter.formatTimestamp(session.startedAt, cleanStatus),
                formattedEndedAt = SessionDurationFormatter.formatTimestamp(
                    session.endedAt,
                    cleanStatus,
                    isEndTimestamp = true
                ),
                status = cleanStatus,
                operatorLabel = session.operatorLabel?.trim()?.ifBlank { null },
                routeLabel = session.routeLabel.trim().ifBlank { null },
                routeSummary = buildRouteSummary(session)
            )
        }

        private fun buildRouteSummary(session: ScanSessionEntity): String {
            val start = session.startLocation?.trim()?.ifBlank { null } ?: "Origin"
            val stop = session.stopLocation?.trim()?.ifBlank { null }
                ?: if (session.status.trim() == "COMPLETED") "Not provided" else "In progress"
            return "$start → $stop"
        }
    }
}
