package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity

/**
 * Pure-Kotlin 25 m spatial clustering primitives shared between LIVE Room clustering
 * and Demo Mode clustering. Strictly <= 200 lines per project engineering rules.
 */
internal object SpatialClusterHelper {

    const val DEFAULT_CLUSTER_RADIUS_METERS = 25.0

    fun isClusterEligible(
        event: DetectionEventEntity,
        allowDemoFixture: Boolean = false
    ): Boolean {
        if (event.reviewStatus == "DISMISSED") return false
        if (!GpsQualityHelper.areCoordinatesValid(event.latitude, event.longitude)) return false
        return event.locationSource == "GPS" ||
            (allowDemoFixture && event.locationSource.trim() == DemoExportLabeling.PROVENANCE_DEMO_FIXTURE)
    }

    fun sortForDeterministicClustering(events: Iterable<DetectionEventEntity>): List<DetectionEventEntity> =
        events.sortedWith(compareBy<DetectionEventEntity> { it.capturedAt }.thenBy { it.eventId })

    fun findNearestCluster(
        event: DetectionEventEntity,
        clusters: Iterable<HazardClusterEntity>,
        radiusMeters: Double = DEFAULT_CLUSTER_RADIUS_METERS
    ): HazardClusterEntity? {
        val lat = event.latitude ?: return null
        val lon = event.longitude ?: return null
        if (!GpsQualityHelper.areCoordinatesValid(lat, lon)) return null
        if (!radiusMeters.isFinite() || radiusMeters < 0.0) return null
        val damageClass = HazardTriageEvaluator.canonicalDamageClass(event)
        return clusters.asSequence()
            .filter { it.damageClass == damageClass }
            .map { it to GeoDistanceHelper.haversineMeters(lat, lon, it.centroidLat, it.centroidLon) }
            .filter { (_, distance) -> distance <= radiusMeters }
            .minByOrNull { (_, distance) -> distance }
            ?.first
    }

    fun buildClusterEntity(
        clusterId: Long,
        damageClass: String,
        activeEvents: List<DetectionEventEntity>
    ): HazardClusterEntity {
        require(activeEvents.isNotEmpty()) { "Cannot build cluster from empty activeEvents" }
        val triage = HazardTriageEvaluator.evaluate(damageClass, activeEvents)
        return HazardClusterEntity(
            clusterId = clusterId,
            centroidLat = activeEvents.mapNotNull { it.latitude }.average(),
            centroidLon = activeEvents.mapNotNull { it.longitude }.average(),
            damageClass = damageClass,
            firstSeenAt = activeEvents.minOf { it.capturedAt },
            lastSeenAt = activeEvents.maxOf { it.capturedAt },
            eventCount = activeEvents.size,
            distinctSessionCount = activeEvents.map { it.sessionId }.distinct().size,
            triageLevel = triage.level
        )
    }
}
