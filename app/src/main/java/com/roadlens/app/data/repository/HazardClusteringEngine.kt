package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.domain.util.HazardTriageEvaluator
import com.roadlens.app.domain.util.SpatialClusterHelper

/**
 * Spatial hazard clustering (25 m default radius), repeat-pass counting,
 * explainable triage evaluation, and cluster merge/split engine.
 * Strictly under 200 lines per project engineering rules.
 */
internal class HazardClusteringEngine(
    private val eventDao: DetectionEventDao,
    private val clusterDao: HazardClusterDao,
    private val allowDemoFixture: Boolean = false
) {

    suspend fun clusterUnassignedForSession(sessionId: String, radiusMeters: Double = DEFAULT_CLUSTER_RADIUS_METERS) {
        val unclustered = SpatialClusterHelper.sortForDeterministicClustering(
            eventDao.getEventsForSessionOnce(sessionId).filter { it.clusterId == null && isEligible(it) }
        )
        if (unclustered.isEmpty()) return
        val clusters = clusterDao.getAllClustersOnce().toMutableList()
        for (event in unclustered) assignEventToCluster(event, clusters, radiusMeters)
    }

    suspend fun reconcileEventAfterChange(eventId: Long, radiusMeters: Double = DEFAULT_CLUSTER_RADIUS_METERS) {
        val event = eventDao.getEventById(eventId) ?: return
        val oldClusterId = event.clusterId
        if (!isEligible(event)) {
            if (oldClusterId != null) {
                eventDao.updateClusterAssignment(eventId, null, 1)
                recalculateCluster(oldClusterId)
            }
            return
        }
        val canonicalClass = HazardTriageEvaluator.canonicalDamageClass(event)
        val currentCluster = oldClusterId?.let { clusterDao.getClusterById(it) }
        if (currentCluster != null && currentCluster.damageClass == canonicalClass) {
            recalculateCluster(currentCluster.clusterId)
        } else {
            if (oldClusterId != null) {
                eventDao.updateClusterAssignment(eventId, null, 1)
                recalculateCluster(oldClusterId)
            }
            val clusters = clusterDao.getAllClustersOnce().toMutableList()
            assignEventToCluster(event.copy(clusterId = null), clusters, radiusMeters)
        }
    }

    suspend fun reconcileAfterSessionDeletion() {
        for (cluster in clusterDao.getAllClustersOnce()) recalculateCluster(cluster.clusterId)
    }

    suspend fun mergeClusters(targetClusterId: Long, sourceClusterIds: List<Long>): HazardClusterEntity? {
        val target = clusterDao.getClusterById(targetClusterId) ?: return null
        val distinctSources = sourceClusterIds.distinct().filter { it != targetClusterId }
        if (distinctSources.isEmpty()) return recalculateCluster(targetClusterId)
        for (sourceId in distinctSources) {
            val source = clusterDao.getClusterById(sourceId) ?: continue
            require(source.damageClass == target.damageClass) { "Cannot merge clusters of different classes (${target.damageClass} vs ${source.damageClass})" }
            eventDao.reassignClusterEvents(sourceId, targetClusterId, 1)
            clusterDao.deleteClusterById(sourceId)
        }
        return recalculateCluster(targetClusterId)
    }

    suspend fun splitCluster(clusterId: Long, eventIdsToMove: List<Long>): Long? {
        val existing = clusterDao.getClusterById(clusterId) ?: return null
        val activeEvents = eventDao.getEventsForClusterOnce(clusterId).filter(::isEligible)
        val moveSet = eventIdsToMove.toSet()
        val toMove = activeEvents.filter { it.eventId in moveSet }
        val toKeep = activeEvents.filterNot { it.eventId in moveSet }
        require(toMove.isNotEmpty() && toKeep.isNotEmpty()) { "Split requires at least 1 event in both the original and new cluster" }
        val newClusterId = clusterDao.insertCluster(SpatialClusterHelper.buildClusterEntity(0L, existing.damageClass, toMove))
        for (ev in toMove) eventDao.updateClusterAssignment(ev.eventId, newClusterId, toMove.size)
        recalculateCluster(clusterId)
        return newClusterId
    }

    suspend fun reclusterAll(radiusMeters: Double = DEFAULT_CLUSTER_RADIUS_METERS): List<HazardClusterEntity> {
        val allEvents = eventDao.getAllEventsOnce()
        for (event in allEvents) {
            if (event.clusterId != null || event.observationCount != 1) eventDao.updateClusterAssignment(event.eventId, null, 1)
        }
        clusterDao.deleteAllClusters()
        val eligible = SpatialClusterHelper.sortForDeterministicClustering(allEvents.filter(::isEligible))
        val clusters = mutableListOf<HazardClusterEntity>()
        for (event in eligible) assignEventToCluster(event.copy(clusterId = null, observationCount = 1), clusters, radiusMeters)
        return clusterDao.getAllClustersOnce()
    }

    private suspend fun assignEventToCluster(event: DetectionEventEntity, clusters: MutableList<HazardClusterEntity>, radiusMeters: Double) {
        if (!isEligible(event)) return
        val damageClass = HazardTriageEvaluator.canonicalDamageClass(event)
        val nearest = SpatialClusterHelper.findNearestCluster(event, clusters, radiusMeters)
        if (nearest == null) {
            val createdId = clusterDao.insertCluster(SpatialClusterHelper.buildClusterEntity(0L, damageClass, listOf(event)))
            eventDao.updateClusterAssignment(event.eventId, createdId, 1)
            clusterDao.getClusterById(createdId)?.let { clusters.add(it) }
        } else {
            eventDao.updateClusterAssignment(event.eventId, nearest.clusterId, nearest.eventCount + 1)
            val updated = recalculateCluster(nearest.clusterId)
            val idx = clusters.indexOfFirst { it.clusterId == nearest.clusterId }
            if (idx >= 0 && updated != null) clusters[idx] = updated
        }
    }

    private suspend fun recalculateCluster(clusterId: Long): HazardClusterEntity? {
        val existing = clusterDao.getClusterById(clusterId) ?: return null
        val activeEvents = eventDao.getEventsForClusterOnce(clusterId).filter(::isEligible)
        if (activeEvents.isEmpty()) {
            clusterDao.deleteClusterById(clusterId)
            return null
        }
        val updated = SpatialClusterHelper.buildClusterEntity(clusterId, existing.damageClass, activeEvents)
        clusterDao.updateCluster(updated)
        for (ev in activeEvents) {
            if (ev.observationCount != updated.eventCount) eventDao.updateClusterAssignment(ev.eventId, clusterId, updated.eventCount)
        }
        return updated
    }

    private fun isEligible(event: DetectionEventEntity): Boolean =
        SpatialClusterHelper.isClusterEligible(event, allowDemoFixture)

    companion object {
        const val DEFAULT_CLUSTER_RADIUS_METERS = SpatialClusterHelper.DEFAULT_CLUSTER_RADIUS_METERS

        fun isClusterEligible(event: DetectionEventEntity, allowDemoFixture: Boolean = false): Boolean =
            SpatialClusterHelper.isClusterEligible(event, allowDemoFixture)
    }
}
