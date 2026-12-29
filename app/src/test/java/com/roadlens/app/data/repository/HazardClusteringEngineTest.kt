package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HazardClusteringEngineTest {

    private class FakeEventDao(initial: List<DetectionEventEntity> = emptyList()) : DetectionEventDao {
        val events = MutableStateFlow(initial)
        override suspend fun insertEvent(event: DetectionEventEntity): Long = event.eventId
        override suspend fun insertEvents(events: List<DetectionEventEntity>) { this.events.value += events }
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = events.map { l -> l.filter { it.sessionId == sessionId } }
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = events.value.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = events
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = events.map { l -> l.filter { it.reviewStatus == status } }
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = events.map { l -> l.firstOrNull { it.eventId == eventId } }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = events.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = events.map { l -> l.count { it.reviewStatus != "DISMISSED" } }
        override fun getPotholesCount(): Flow<Int> = events.map { l -> l.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" } }
        override fun getPendingReviewCount(): Flow<Int> = events.map { l -> l.count { it.reviewStatus == "PENDING" } }
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) {
            events.value = events.value.map {
                if (it.eventId == eventId) it.copy(reviewStatus = status, finalClassId = finalClassId, reviewerClass = reviewerClass, notes = notes, reviewedAt = reviewedAt) else it
            }
        }
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) {
            events.value = events.value.map { if (it.eventId == eventId) it.copy(severity = severity, reviewedAt = reviewedAt) else it }
        }
        override suspend fun deleteEventById(eventId: Long) { events.value = events.value.filterNot { it.eventId == eventId } }
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events.value
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = events.value.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) {
            events.value = events.value.map { if (it.eventId == eventId) it.copy(clusterId = clusterId, observationCount = observationCount) else it }
        }
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) {
            events.value = events.value.map { if (it.clusterId == oldClusterId) it.copy(clusterId = newClusterId, observationCount = observationCount) else it }
        }
    }

    private class FakeClusterDao : HazardClusterDao {
        val clusters = MutableStateFlow<List<HazardClusterEntity>>(emptyList())
        private var nextId = 1L
        override suspend fun insertCluster(cluster: HazardClusterEntity): Long {
            val id = if (cluster.clusterId > 0L) cluster.clusterId else nextId++
            clusters.value += cluster.copy(clusterId = id)
            return id
        }
        override suspend fun updateCluster(cluster: HazardClusterEntity) {
            clusters.value = clusters.value.map { if (it.clusterId == cluster.clusterId) cluster else it }
        }
        override fun getAllClusters(): Flow<List<HazardClusterEntity>> = clusters
        override suspend fun getAllClustersOnce(): List<HazardClusterEntity> = clusters.value
        override suspend fun getClusterById(clusterId: Long): HazardClusterEntity? = clusters.value.firstOrNull { it.clusterId == clusterId }
        override fun getClustersByClass(damageClass: String): Flow<List<HazardClusterEntity>> = clusters.map { l -> l.filter { it.damageClass == damageClass } }
        override suspend fun deleteClusterById(clusterId: Long) { clusters.value = clusters.value.filterNot { it.clusterId == clusterId } }
        override suspend fun deleteAllClusters() { clusters.value = emptyList() }
    }

    private fun event(
        id: Long,
        sessionId: String,
        capturedAt: Long,
        lat: Double? = 12.9716,
        lon: Double? = 77.5946,
        source: String = "GPS",
        status: String = "PENDING"
    ) = DetectionEventEntity(
        eventId = id,
        sessionId = sessionId,
        capturedAt = capturedAt,
        classId = 3,
        className = "Pothole (D40)",
        confidence = 0.89f,
        left = 10f,
        top = 10f,
        right = 50f,
        bottom = 50f,
        latitude = lat,
        longitude = lon,
        locationSource = source,
        reviewStatus = status
    )

    @Test
    fun defaultLiveEngine_acceptsValidGpsAndRejectsDemoFixtureAndInvalidCoordinates() = runBlocking {
        val gps1 = event(1L, "s1", 1_000L, lat = 12.9716, lon = 77.5946, source = "GPS")
        val fixture = event(2L, "s1", 2_000L, lat = 12.9716, lon = 77.5946, source = "DEMO_FIXTURE")
        val invalidLat = event(3L, "s1", 3_000L, lat = 95.0, lon = 77.5946, source = "GPS")
        val nanLon = event(4L, "s1", 4_000L, lat = 12.9716, lon = Double.NaN, source = "GPS")

        val eventDao = FakeEventDao(listOf(gps1, fixture, invalidLat, nanLon))
        val clusterDao = FakeClusterDao()
        val liveEngine = HazardClusteringEngine(eventDao, clusterDao)

        liveEngine.clusterUnassignedForSession("s1")

        val clusters = clusterDao.getAllClustersOnce()
        assertEquals(1, clusters.size)
        assertEquals(1, clusters.single().eventCount)
        assertNotNull(eventDao.getEventById(1L)?.clusterId)
        assertNull(eventDao.getEventById(2L)?.clusterId)
        assertNull(eventDao.getEventById(3L)?.clusterId)
        assertNull(eventDao.getEventById(4L)?.clusterId)
    }

    @Test
    fun demoFixtureEnabledEngine_clustersGpsAndDemoFixtureTogetherAndSupportsReconcile() = runBlocking {
        val e1 = event(1L, "s1", 1_000L, lat = 12.9716, lon = 77.5946, source = "DEMO_FIXTURE")
        val e2 = event(2L, "s2", 2_000L, lat = 12.9717, lon = 77.5946, source = " DEMO_FIXTURE ")
        val e3 = event(3L, "s3", 3_000L, lat = 12.9716, lon = 77.5946, source = "GPS")
        val e4Dismissed = event(4L, "s3", 4_000L, lat = 12.9716, lon = 77.5946, source = "DEMO_FIXTURE", status = "DISMISSED")
        val e5Far = event(5L, "s4", 5_000L, lat = 12.9722, lon = 77.5946, source = "DEMO_FIXTURE")

        val eventDao = FakeEventDao(listOf(e1, e2, e3, e4Dismissed, e5Far))
        val clusterDao = FakeClusterDao()
        val demoEngine = HazardClusteringEngine(eventDao, clusterDao, allowDemoFixture = true)

        val rebuilt = demoEngine.reclusterAll()
        assertEquals(2, rebuilt.size)
        val merged = rebuilt.first { it.eventCount == 3 }
        assertEquals(3, merged.distinctSessionCount)
        assertEquals(1_000L, merged.firstSeenAt)
        assertEquals(3_000L, merged.lastSeenAt)
        assertEquals("HIGH", merged.triageLevel)
        assertEquals(3, eventDao.getEventById(1L)?.observationCount)
        assertEquals(3, eventDao.getEventById(2L)?.observationCount)
        assertEquals(3, eventDao.getEventById(3L)?.observationCount)
        assertNull(eventDao.getEventById(4L)?.clusterId)

        // Reopen dismissed fixture -> merges into existing 3-event cluster -> 4 events
        eventDao.updateReviewDetails(4L, "CONFIRMED", null, null, null, 6_000L)
        demoEngine.reconcileEventAfterChange(4L)
        assertEquals(merged.clusterId, eventDao.getEventById(4L)?.clusterId)
        assertEquals(4, clusterDao.getClusterById(merged.clusterId)?.eventCount)
        assertEquals(4, eventDao.getEventById(1L)?.observationCount)

        // Verify far fixture formed its own cluster of 1
        assertTrue(rebuilt.any { it.eventCount == 1 && it.clusterId == eventDao.getEventById(5L)?.clusterId })
    }
}
