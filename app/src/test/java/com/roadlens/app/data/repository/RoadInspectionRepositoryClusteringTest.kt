package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for 25 m spatial hazard clustering, repeat-pass counting, triage escalation,
 * review/relabel/delete reconciliation, and cluster merge/split operations.
 * Strictly under 200 lines per project engineering rules.
 */
class RoadInspectionRepositoryClusteringTest {

    private class FakeSessionDao : ScanSessionDao {
        val sessions = MutableStateFlow<List<ScanSessionEntity>>(emptyList())
        override suspend fun insertSession(session: ScanSessionEntity) { sessions.value += session }
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = sessions
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = sessions.value.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = sessions.map { it.size }
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = Unit
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = Unit
        override suspend fun updateSessionStatus(sessionId: String, status: String) = Unit
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = Unit
        override suspend fun deleteSessionById(sessionId: String) { sessions.value = sessions.value.filterNot { it.sessionId == sessionId } }
    }

    private class FakeEventDao(private val sessionDao: FakeSessionDao) : DetectionEventDao {
        val events = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
        private var nextId = 1L
        override suspend fun insertEvent(event: DetectionEventEntity): Long {
            val id = nextId++
            events.value += event.copy(eventId = id)
            return id
        }
        override suspend fun insertEvents(events: List<DetectionEventEntity>) { events.forEach { insertEvent(it) } }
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
        fun simulateCascadeForSession(sessionId: String) {
            if (sessionDao.sessions.value.none { it.sessionId == sessionId }) events.value = events.value.filterNot { it.sessionId == sessionId }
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

    private lateinit var sessionDao: FakeSessionDao
    private lateinit var eventDao: FakeEventDao
    private lateinit var clusterDao: FakeClusterDao
    private lateinit var repo: RoadInspectionRepository

    private fun pothole(conf: Float = 0.88f) = RoadDetection(3, "Pothole (D40)", conf, 10f, 10f, 60f, 60f, 640, 480)
    private fun crack(conf: Float = 0.80f) = RoadDetection(0, "Longitudinal Crack (D00)", conf, 10f, 10f, 60f, 60f, 640, 480)

    @Before
    fun setUp() {
        sessionDao = FakeSessionDao()
        eventDao = FakeEventDao(sessionDao)
        clusterDao = FakeClusterDao()
        repo = RoadInspectionRepository(injectedSessionDao = sessionDao, injectedEventDao = eventDao, injectedClusterDao = clusterDao)
    }

    @Test
    fun recordDetections_clustersWithin25mAcrossSessions_andSplitsBeyond25mOrDifferentClass() = runBlocking {
        repo.recordDetections("s1", listOf(pothole()), 1_000L, 12.9716, 77.5946, 6f, gpsTimestampMs = 1_000L)
        // ~11m away, same class, new session -> merges into same cluster and escalates triage to HIGH
        repo.recordDetections("s2", listOf(pothole()), 2_000L, 12.9717, 77.5946, 6f, gpsTimestampMs = 2_000L)
        // Same location, different class (crack) -> separate cluster
        repo.recordDetections("s2", listOf(crack()), 3_000L, 12.9716, 77.5946, 6f, gpsTimestampMs = 3_000L)
        // ~45m away, pothole -> separate cluster
        repo.recordDetections("s3", listOf(pothole()), 4_000L, 12.9720, 77.5946, 6f, gpsTimestampMs = 4_000L)

        val clusters = repo.getAllClusters().first()
        assertEquals(3, clusters.size)
        val mergedPothole = clusters.first { it.eventCount == 2 }
        assertEquals("Pothole (D40)", mergedPothole.damageClass)
        assertEquals(2, mergedPothole.distinctSessionCount)
        assertEquals("HIGH", mergedPothole.triageLevel)
        assertTrue(repo.explainClusterTriage(mergedPothole, eventDao.getAllEventsOnce()).reason.contains("2 distinct sessions"))
    }

    @Test
    fun updateReview_dismissAndRelabelReconcileClustersAndObservationCounts() = runBlocking {
        repo.recordDetections("s1", listOf(pothole()), 1_000L, 12.9716, 77.5946, 6f, gpsTimestampMs = 1_000L)
        repo.recordDetections("s2", listOf(pothole()), 2_000L, 12.9717, 77.5946, 6f, gpsTimestampMs = 2_000L)
        val e1 = eventDao.events.value[0].eventId
        val e2 = eventDao.events.value[1].eventId
        assertEquals(2, eventDao.getEventById(e1)?.observationCount)

        // Dismiss e2 -> cluster shrinks to 1 event and LOW/MEDIUM triage
        repo.updateReview(e2, "DISMISSED")
        assertNull(eventDao.getEventById(e2)?.clusterId)
        assertEquals(1, eventDao.getEventById(e1)?.observationCount)
        assertEquals("MEDIUM", clusterDao.getAllClustersOnce().single().triageLevel)

        // Relabel e1 -> Longitudinal Crack -> moves to crack cluster, old pothole cluster deleted
        repo.updateReview(e1, "CONFIRMED", finalClassId = 0)
        val afterRelabel = clusterDao.getAllClustersOnce().single()
        assertEquals("Longitudinal Crack (D00)", afterRelabel.damageClass)
        assertEquals(afterRelabel.clusterId, eventDao.getEventById(e1)?.clusterId)
    }

    @Test
    fun mergeAndSplitClusters_updateAssignmentsAndRecalculateMetadata() = runBlocking {
        repo.recordDetections("s1", listOf(pothole()), 1_000L, 12.9716, 77.5946, 6f, gpsTimestampMs = 1_000L)
        repo.recordDetections("s2", listOf(pothole()), 2_000L, 12.9722, 77.5946, 6f, gpsTimestampMs = 2_000L)
        val c1 = clusterDao.getAllClustersOnce()[0].clusterId
        val c2 = clusterDao.getAllClustersOnce()[1].clusterId
        assertNotEquals(c1, c2)

        val merged = repo.mergeHazardClusters(c1, listOf(c2))!!
        assertEquals(c1, merged.clusterId)
        assertEquals(2, merged.eventCount)
        assertEquals(2, merged.distinctSessionCount)
        assertEquals(1, clusterDao.getAllClustersOnce().size)

        val secondEventId = eventDao.events.value[1].eventId
        val splitId = repo.splitHazardCluster(c1, listOf(secondEventId))!!
        assertEquals(2, clusterDao.getAllClustersOnce().size)
        assertEquals(1, clusterDao.getClusterById(c1)?.eventCount)
        assertNotNull(clusterDao.getClusterById(splitId))
        assertEquals(1, clusterDao.getClusterById(splitId)?.eventCount)
    }

    @Test
    fun unlocatedEvents_excludedFromClustering_andReclusterAllRebuildsCleanly() = runBlocking {
        repo.recordDetections("s1", listOf(crack()), 1_000L, null, null, null)
        assertTrue(clusterDao.getAllClustersOnce().isEmpty())

        val s1 = repo.startSession("V1", "R1", "CAMERA")
        repo.recordDetections(s1, listOf(crack()), 2_000L, 12.9716, 77.5946, 6f, gpsTimestampMs = 2_000L)
        assertEquals(1, clusterDao.getAllClustersOnce().size)

        sessionDao.deleteSessionById(s1)
        eventDao.simulateCascadeForSession(s1)
        repo.reclusterAllHazards()
        assertTrue(clusterDao.getAllClustersOnce().isEmpty())
    }
}
