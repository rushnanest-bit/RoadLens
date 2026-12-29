package com.roadlens.app.data.repository

import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.ReportGeoJsonExporter
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DemoInMemoryRepositoryClusteringTest {

    private fun pothole(conf: Float = 0.88f) = RoadDetection(3, "Pothole (D40)", conf, 10f, 10f, 60f, 60f, 640, 480)
    private fun crack(conf: Float = 0.82f) = RoadDetection(0, "Longitudinal Crack (D00)", conf, 10f, 10f, 60f, 60f, 640, 480)
    private fun alligator(conf: Float = 0.85f) = RoadDetection(2, "Alligator Crack (D20)", conf, 10f, 10f, 60f, 60f, 640, 480)
    private fun fixture(lat: Double?, lon: Double?, ts: Long) =
        FrameGpsSnapshot(lat, lon, null, null, ts, DemoInMemoryRepository.DEMO_FIXTURE_SOURCE)

    @Test
    fun gpsOnlyAndDemoFixtureOnlyClustering_enforce25mAndClassSeparation() = runBlocking {
        val gpsRepo = DemoInMemoryRepository()
        val sGps1 = gpsRepo.startSession("LIVE-DEMO-1", "Route G", "CAMERA")
        val sGps2 = gpsRepo.startSession("LIVE-DEMO-2", "Route G", "CAMERA")
        gpsRepo.recordDetections(sGps1, listOf(pothole()), 1_000L, 12.9716, 77.5946, 5f, gpsTimestampMs = 1_000L)
        // ~11.1m north, same class -> merges
        gpsRepo.recordDetections(sGps2, listOf(pothole()), 2_000L, 12.9717, 77.5946, 5f, gpsTimestampMs = 2_000L)
        // Same spot, different class -> separate cluster
        gpsRepo.recordDetections(sGps2, listOf(crack()), 3_000L, 12.9716, 77.5946, 5f, gpsTimestampMs = 3_000L)
        // ~33.4m north (> 25m), pothole -> separate cluster
        gpsRepo.recordDetections(sGps2, listOf(pothole()), 4_000L, 12.9719, 77.5946, 5f, gpsTimestampMs = 4_000L)

        val gpsClusters = gpsRepo.getAllClusters().first()
        assertEquals(3, gpsClusters.size)
        val gpsMerged = gpsClusters.first()
        assertEquals(2, gpsMerged.eventCount)
        assertEquals(2, gpsMerged.distinctSessionCount)
        assertEquals("Pothole (D40)", gpsMerged.damageClass)
        assertEquals("HIGH", gpsMerged.triageLevel)

        // DEMO_FIXTURE-only clustering + invalid coordinate rejection
        val fixRepo = DemoInMemoryRepository()
        val sFix = fixRepo.startSession("FIX-1", "Route F", "VIDEO")
        fixRepo.recordDetections(sFix, listOf(pothole()), 1_000L, gpsSnapshot = fixture(12.9716, 77.5946, 1_000L))
        fixRepo.recordDetections(sFix, listOf(pothole()), 2_000L, gpsSnapshot = fixture(12.9717, 77.5946, 2_000L))
        fixRepo.recordDetections(sFix, listOf(pothole()), 3_000L, gpsSnapshot = fixture(Double.NaN, 77.5946, 3_000L))
        fixRepo.recordDetections(sFix, listOf(pothole()), 4_000L, gpsSnapshot = fixture(91.0, 77.5946, 4_000L))

        val fixClusters = fixRepo.getAllClusters().first()
        assertEquals(1, fixClusters.size)
        assertEquals(2, fixClusters.single().eventCount)
        val fixEvents = fixRepo.getAllEvents().first().sortedBy { it.eventId }
        assertEquals("DEMO_FIXTURE", fixEvents[0].locationSource)
        assertEquals(fixClusters.single().clusterId, fixEvents[0].clusterId)
        assertEquals(2, fixEvents[0].observationCount)
        assertEquals("DEMO_FIXTURE", fixEvents[1].locationSource)
        assertEquals(fixClusters.single().clusterId, fixEvents[1].clusterId)
        assertEquals(2, fixEvents[1].observationCount)
        assertNull(fixEvents[2].clusterId)
        assertEquals(1, fixEvents[2].observationCount)
        assertNull(fixEvents[3].clusterId)
        assertEquals(1, fixEvents[3].observationCount)
    }

    @Test
    fun mixedGpsAndDemoFixture_clusterTogetherAndOrderDeterministically() = runBlocking {
        val repo = DemoInMemoryRepository()
        val s1 = repo.startSession("V1", "Corridor-A", "VIDEO")
        val s2 = repo.startSession("V2", "Corridor-A", "CAMERA")
        val s3 = repo.startSession("V3", "Corridor-B", "VIDEO")

        // Cluster A: 3 events across 3 sessions (1 DEMO_FIXTURE + 2 GPS within ~11m)
        repo.recordDetections(s1, listOf(crack(0.70f)), 1_000L, gpsSnapshot = fixture(12.9716, 77.5946, 1_000L))
        repo.recordDetections(s2, listOf(crack(0.72f)), 2_000L, 12.9717, 77.5946, 5f, gpsTimestampMs = 2_000L)
        repo.recordDetections(s3, listOf(crack(0.74f)), 3_000L, gpsSnapshot = fixture(12.97165, 77.59465, 3_000L))

        // Cluster B: 1 alligator crack far away at newer timestamp 5_000L
        repo.recordDetections(s3, listOf(alligator()), 5_000L, gpsSnapshot = fixture(12.9800, 77.6000, 5_000L))
        // Cluster C: 1 pothole far away at older timestamp 4_000L
        repo.recordDetections(s2, listOf(pothole()), 4_000L, 12.9900, 77.6100, 5f, gpsTimestampMs = 4_000L)

        // Telemetry-only / session-only mutations must not alter cluster state
        val clustersBeforeSessionOps = repo.getAllClusters().first()
        repo.updateSessionTelemetry(s1, 300f, 8, 25)
        repo.finishSessionWithTelemetry(s1, 500f, 12, 40, "Depot")
        val clusters = repo.getAllClusters().first()
        assertEquals(clustersBeforeSessionOps, clusters)

        // Ordering: eventCount DESC (3, then 1, 1), then lastSeenAt DESC (5_000L before 4_000L), then clusterId ASC
        assertEquals(3, clusters.size)
        assertEquals(listOf(3, 1, 1), clusters.map { it.eventCount })
        assertEquals(listOf(3_000L, 5_000L, 4_000L), clusters.map { it.lastSeenAt })
        assertEquals("HIGH", clusters[0].triageLevel)
        assertEquals(3, clusters[0].distinctSessionCount)

        // Verify provenance preserved on mixed cluster events
        val mixedEvents = repo.getAllEvents().first().filter { it.clusterId == clusters[0].clusterId }.sortedBy { it.eventId }
        assertEquals(listOf("DEMO_FIXTURE", "GPS", "DEMO_FIXTURE"), mixedEvents.map { it.locationSource })
        assertEquals(listOf(3, 3, 3), mixedEvents.map { it.observationCount })
    }

    @Test
    fun reviewDismissReopenRelabelSeverityAndSessionDelete_reconcileClustersAndPreserveImmutables() = runBlocking {
        val repo = DemoInMemoryRepository()
        val s1 = repo.startSession("V1", "Loop-1", "VIDEO")
        val s2 = repo.startSession("V2", "Loop-1", "VIDEO")

        // Single crack (LOW), and a pothole pair in s1 + s2 (~11m apart)
        repo.recordDetections(s1, listOf(crack(0.70f)), 1_000L, gpsSnapshot = fixture(12.9716, 77.5946, 1_000L))
        repo.recordDetections(s1, listOf(pothole(0.65f)), 2_000L, gpsSnapshot = fixture(12.9750, 77.5950, 2_000L))
        repo.recordDetections(s2, listOf(pothole(0.68f)), 3_000L, gpsSnapshot = fixture(12.9751, 77.5950, 3_000L))

        val events = repo.getAllEvents().first().sortedBy { it.eventId }
        val crackId = events[0].eventId
        val pothole1Id = events[1].eventId
        val pothole2Id = events[2].eventId

        assertEquals("LOW", repo.getAllClusters().first().first { it.damageClass == "Longitudinal Crack (D00)" }.triageLevel)

        // Confirming crack upgrades triage to MEDIUM; notes-only update preserves cluster cleanly
        repo.updateReview(crackId, "CONFIRMED", reviewedAt = 4_000L)
        assertEquals("MEDIUM", repo.getAllClusters().first().first { it.damageClass == "Longitudinal Crack (D00)" }.triageLevel)
        val beforeNotes = repo.getAllClusters().first()
        repo.updateReview(crackId, "CONFIRMED", notes = "Hairline edge crack", reviewedAt = 4_500L)
        assertEquals(beforeNotes, repo.getAllClusters().first())

        // Severity update escalates cluster triage to HIGH without altering membership; clearing restores MEDIUM
        repo.updateSeverity(crackId, "CRITICAL", reviewerLabel = "Lead", note = "Urgent", reviewedAt = 5_000L)
        val afterSeverity = repo.getAllClusters().first().first { it.damageClass == "Longitudinal Crack (D00)" }
        assertEquals("HIGH", afterSeverity.triageLevel)
        assertEquals(1, afterSeverity.eventCount)
        repo.updateSeverity(crackId, null, reviewerLabel = "Lead", note = "Downgraded", reviewedAt = 5_200L)
        assertEquals("MEDIUM", repo.getAllClusters().first().first { it.damageClass == "Longitudinal Crack (D00)" }.triageLevel)

        // Dismissing pothole2 shrinks pothole cluster to 1 and resets dismissed event metadata
        repo.updateReview(pothole2Id, "DISMISSED", reviewedAt = 6_000L)
        val afterDismissEvents = repo.getAllEvents().first().associateBy { it.eventId }
        assertNull(afterDismissEvents.getValue(pothole2Id).clusterId)
        assertEquals(1, afterDismissEvents.getValue(pothole2Id).observationCount)
        assertEquals(1, afterDismissEvents.getValue(pothole1Id).observationCount)
        assertEquals("MEDIUM", repo.getAllClusters().first().first { it.damageClass == "Pothole (D40)" }.triageLevel)

        // Reopening pothole2 restores cluster of 2 across 2 sessions (HIGH triage)
        repo.updateReview(pothole2Id, "PENDING", reviewedAt = 7_000L)
        val afterReopenEvents = repo.getAllEvents().first().associateBy { it.eventId }
        assertNotNull(afterReopenEvents.getValue(pothole2Id).clusterId)
        assertEquals(afterReopenEvents.getValue(pothole1Id).clusterId, afterReopenEvents.getValue(pothole2Id).clusterId)
        assertEquals(2, afterReopenEvents.getValue(pothole1Id).observationCount)
        assertEquals(2, afterReopenEvents.getValue(pothole2Id).observationCount)

        // Relabeling crackId to Pothole (D40) at a distant spot removes the old crack cluster and creates a Pothole cluster
        repo.updateReview(crackId, "CONFIRMED", finalClassId = 3, reviewerClass = "Pothole (D40)", reviewedAt = 8_000L)
        val afterRelabel = repo.getAllClusters().first()
        assertTrue(afterRelabel.none { it.damageClass == "Longitudinal Crack (D00)" })
        assertEquals(2, afterRelabel.size)
        val relabelledEvent = repo.getAllEvents().first().first { it.eventId == crackId }
        assertEquals(0, relabelledEvent.classId)
        assertEquals("Longitudinal Crack (D00)", relabelledEvent.className)
        assertEquals(3, relabelledEvent.effectiveClassId)
        assertNotNull(relabelledEvent.clusterId)

        // Deleting s2 removes pothole2 -> pothole pair shrinks to 1 observation, and crack cluster in s1 remains
        repo.deleteSession(s2)
        val afterDeleteEvents = repo.getAllEvents().first().associateBy { it.eventId }
        assertFalse(afterDeleteEvents.containsKey(pothole2Id))
        assertEquals(1, afterDeleteEvents.getValue(pothole1Id).observationCount)
        assertEquals(2, repo.getAllClusters().first().size)

        // Deleting s1 removes all remaining clusters cleanly
        repo.deleteSession(s1)
        assertTrue(repo.getAllClusters().first().isEmpty())
    }

    @Test
    fun snapshotsImmutabilityExportConsistencyAndFailureRollback_areGuaranteed() = runBlocking {
        val repo = DemoInMemoryRepository()
        val s1 = repo.startSession("V-SNAP", "Route S", "VIDEO")
        repo.recordDetections(s1, listOf(pothole()), 1_000L, gpsSnapshot = fixture(12.9716, 77.5946, 1_000L))

        val emittedEvents1 = repo.getAllEvents().first()
        val emittedClusters1 = repo.getAllClusters().first()
        assertEquals(1, emittedEvents1.single().observationCount)
        assertEquals(1, emittedClusters1.single().eventCount)

        // Insert nearby second detection -> previously emitted lists remain immutable
        repo.recordDetections(s1, listOf(pothole()), 2_000L, gpsSnapshot = fixture(12.9717, 77.5946, 2_000L))
        assertEquals(1, emittedEvents1.single().observationCount)
        assertEquals(1, emittedClusters1.single().eventCount)

        val fleetSnap = repo.getFleetExportSnapshot()
        val sessSnap = repo.getSessionExportSnapshot(s1)!!
        val expectedClusterId = repo.getAllClusters().first().single().clusterId
        assertEquals(2, fleetSnap.events.size)
        assertTrue(fleetSnap.events.all { it.clusterId == expectedClusterId && it.observationCount == 2 })
        assertTrue(sessSnap.events.all { it.clusterId == expectedClusterId && it.observationCount == 2 })
        val geoJson = ReportGeoJsonExporter.generateGeoJson(fleetSnap.sessions, fleetSnap.events, fleetSnap.reviewActions, isDemo = true)
        assertTrue(geoJson.contains("\"cluster_id\":$expectedClusterId"))
        assertTrue(geoJson.contains("\"observation_count\":2"))
        assertTrue(geoJson.contains("\"data_provenance\":\"DEMO_FIXTURE\""))

        // Verify incremental centroid recalculation during sorted ingestion:
        // e1 at 12.97160, e2 at 12.97178 (~20.0m north) -> centroid shifts to 12.97169,
        // so e3 at 12.97188 (~21.1m from new centroid, ~31.1m from e1) joins the same cluster!
        val driftRepo = DemoInMemoryRepository()
        val sd = driftRepo.startSession("V-DRIFT", "Route D", "VIDEO")
        driftRepo.recordDetections(sd, listOf(pothole()), 1_000L, gpsSnapshot = fixture(12.97160, 77.59460, 1_000L))
        driftRepo.recordDetections(sd, listOf(pothole()), 2_000L, gpsSnapshot = fixture(12.97178, 77.59460, 2_000L))
        driftRepo.recordDetections(sd, listOf(pothole()), 3_000L, gpsSnapshot = fixture(12.97188, 77.59460, 3_000L))
        val driftCluster = driftRepo.getAllClusters().first().single()
        assertEquals(3, driftCluster.eventCount)
        assertEquals((12.97160 + 12.97178 + 12.97188) / 3.0, driftCluster.centroidLat, 1e-6)

        // Failed validations & recompute failure leave events, clusters, reviewActions, and ID counters unchanged
        val actionsBeforeFailure = repo.getAllReviewActions().first()
        val eventsBeforeFailure = repo.getAllEvents().first()
        val clustersBeforeFailure = repo.getAllClusters().first()
        val e1Id = eventsBeforeFailure.minOf { it.eventId }

        assertTrue(runCatching { repo.updateReview(e1Id, "BOGUS_STATUS") }.isFailure)
        assertTrue(runCatching { repo.updateReview(e1Id, "CONFIRMED", finalClassId = 999) }.isFailure)
        assertTrue(runCatching { repo.updateReview(e1Id, "CONFIRMED", finalClassId = 0, reviewerClass = "Pothole (D40)") }.isFailure)
        assertTrue(runCatching { repo.updateReview(e1Id, "CONFIRMED", severity = "HIGH", clearSeverity = true) }.isFailure)
        assertTrue(runCatching { DemoInMemoryClustering.recompute(eventsBeforeFailure, radiusMeters = -1.0) }.isFailure)

        assertEquals(eventsBeforeFailure, repo.getAllEvents().first())
        assertEquals(clustersBeforeFailure, repo.getAllClusters().first())
        assertEquals(actionsBeforeFailure, repo.getAllReviewActions().first())

        // Verify nextEventId & nextActionId did not advance on failed operations
        repo.recordDetections(s1, listOf(crack()), 3_000L, gpsSnapshot = fixture(12.9800, 77.6000, 3_000L))
        assertEquals(3L, repo.getAllEvents().first().maxOf { it.eventId })
        repo.updateSeverity(e1Id, "HIGH", reviewedAt = 4_000L)
        assertEquals(1L, repo.getAllReviewActions().first().single().actionId)
    }

    @Test
    fun retiredRepositoryAndCancellation_guardClustersFlowWithoutBreakingLiveRepository() = runBlocking {
        // Test pre-admitted and post-retirement getAllClusters() guard + concurrent cancellation
        val repo = DemoInMemoryRepository()
        val sid = repo.startSession("V-RET", "Route R", "VIDEO")
        repo.recordDetections(sid, listOf(pothole()), 1_000L, gpsSnapshot = fixture(12.9716, 77.5946, 1_000L))

        val preEmissions = mutableListOf<List<HazardClusterEntity>>()
        val subscribed = CompletableDeferred<Unit>()
        val preJob = launch(Dispatchers.Unconfined) {
            repo.getAllClusters().collect {
                preEmissions += it
                if (!subscribed.isCompleted) subscribed.complete(Unit)
            }
        }
        subscribed.await()
        assertEquals(1, preEmissions.size)

        // Cancelled coroutine before dispatching mutation leaves repository state intact
        val cancelledJob = launch(Dispatchers.Default) {
            repo.recordDetections(sid, listOf(pothole()), 2_000L, gpsSnapshot = fixture(12.9717, 77.5946, 2_000L))
        }
        cancelledJob.cancelAndJoin()
        val currentCount = repo.getAllEvents().first().size
        assertTrue(currentCount == 1 || currentCount == 2)
        assertEquals(currentCount, repo.getAllClusters().first().single().eventCount)

        // Concurrent retirement never leaks emission on getAllClusters() after markRetired() returns
        val markRetiredReturned = AtomicBoolean(false)
        val emittedAfterRetire = AtomicBoolean(false)
        val clusterObs = launch(Dispatchers.Unconfined) {
            repo.getAllClusters().collect { if (markRetiredReturned.get()) emittedAfterRetire.set(true) }
        }
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val writer = async(Dispatchers.Default) {
            ready.countDown(); assertTrue(go.await(5, TimeUnit.SECONDS))
            runCatching { repo.recordDetections(sid, listOf(crack()), 3_000L, gpsSnapshot = fixture(12.9800, 77.6000, 3_000L)) }.exceptionOrNull()
        }
        val retirer = async(Dispatchers.Default) {
            ready.countDown(); assertTrue(go.await(5, TimeUnit.SECONDS))
            repo.markRetired(); markRetiredReturned.set(true)
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS)); go.countDown()
        val writerErr = writer.await(); retirer.await()
        preJob.cancel(); clusterObs.cancel()
        assertTrue(writerErr == null || writerErr is DemoRepositoryRetiredException)
        assertFalse(emittedAfterRetire.get())
        assertTrue(runCatching { repo.getAllClusters().first() }.exceptionOrNull() is DemoRepositoryRetiredException)

        // Verify LIVE RoadInspectionRepository remains isolated & still rejects DEMO_FIXTURE
        val liveEvents = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
        val liveClusters = MutableStateFlow<List<HazardClusterEntity>>(emptyList())
        val liveRepo = RoadInspectionRepository(
            injectedSessionDao = NoOpLiveSessionDao(),
            injectedEventDao = FakeLiveEventDao(liveEvents),
            injectedClusterDao = FakeLiveClusterDao(liveClusters)
        )
        liveEvents.value = listOf(
            DetectionEventEntity(
                eventId = 1L, sessionId = "live-s1", capturedAt = 1_000L, classId = 3, className = "Pothole (D40)",
                confidence = 0.9f, left = 0f, top = 0f, right = 10f, bottom = 10f,
                latitude = 12.9716, longitude = 77.5946, locationSource = "DEMO_FIXTURE"
            )
        )
        assertTrue(liveRepo.reclusterAllHazards().isEmpty())
        assertNotEquals(repo.isRetired(), false)
    }

    private class NoOpLiveSessionDao : ScanSessionDao {
        override suspend fun insertSession(session: ScanSessionEntity) = Unit
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = MutableStateFlow(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override fun getTotalSessionsCount(): Flow<Int> = MutableStateFlow(0)
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = 1
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun deleteSessionById(sessionId: String) = Unit
    }

    private class FakeLiveEventDao(val events: MutableStateFlow<List<DetectionEventEntity>>) : DetectionEventDao {
        override suspend fun insertEvent(event: DetectionEventEntity) = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = events
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> = events.value
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = events
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = events
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = events.map { l -> l.firstOrNull { it.eventId == eventId } }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? = events.value.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = events.map { l -> l.count { it.reviewStatus != "DISMISSED" } }
        override fun getPotholesCount(): Flow<Int> = events.map { l -> l.count { it.effectiveClassId == 3 && it.reviewStatus != "DISMISSED" } }
        override fun getPendingReviewCount(): Flow<Int> = events.map { l -> l.count { it.reviewStatus == "PENDING" } }
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) = Unit
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events.value
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = events.value.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
    }

    private class FakeLiveClusterDao(val clusters: MutableStateFlow<List<HazardClusterEntity>>) : HazardClusterDao {
        override suspend fun insertCluster(cluster: HazardClusterEntity) = 1L
        override suspend fun updateCluster(cluster: HazardClusterEntity) = Unit
        override fun getAllClusters(): Flow<List<HazardClusterEntity>> = clusters
        override suspend fun getAllClustersOnce(): List<HazardClusterEntity> = clusters.value
        override suspend fun getClusterById(clusterId: Long): HazardClusterEntity? = clusters.value.firstOrNull { it.clusterId == clusterId }
        override fun getClustersByClass(damageClass: String): Flow<List<HazardClusterEntity>> = clusters
        override suspend fun deleteClusterById(clusterId: Long) = Unit
        override suspend fun deleteAllClusters() { clusters.value = emptyList() }
    }
}
