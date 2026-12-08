package com.roadlens.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Room SQLite integration tests for session telemetry persistence,
 * 25 m spatial hazard clustering, repeat-pass triage, merge/split, and cascade cleanup.
 * Strictly under 150 lines per project engineering rules.
 */
@RunWith(AndroidJUnit4::class)
class RoadLensClusteringInstrumentedTest {

    private lateinit var db: RoadLensDatabase
    private lateinit var repo: RoadInspectionRepository

    private fun pothole(conf: Float = 0.90f) = RoadDetection(3, "Pothole (D40)", conf, 10f, 10f, 60f, 60f, 640, 480)
    private fun crack(conf: Float = 0.80f) = RoadDetection(0, "Longitudinal Crack (D00)", conf, 10f, 10f, 60f, 60f, 640, 480)

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = RoadInspectionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun updateSessionTelemetry_persistsInRoomSqlite() = runBlocking {
        val sid = repo.startSession("TRUCK-1", "Route A", "CAMERA", "Depot", "Operator-X")
        repo.updateSessionTelemetry(sid, distanceM = 842.5f, validGpsFixCount = 19, totalAnalyzedFrames = 64)

        val saved = repo.getSessionById(sid)!!
        assertEquals("Operator-X", saved.operatorLabel)
        assertEquals(842.5f, saved.distanceM, 0.01f)
        assertEquals(19, saved.validGpsFixCount)
        assertEquals(64, saved.totalAnalyzedFrames)
    }

    @Test
    fun repositoryClusteringMergeSplitAndSessionCascade_workEndToEndInRoom() = runBlocking {
        val s1 = repo.startSession("V1", "Route 1", "CAMERA")
        val s2 = repo.startSession("V2", "Route 1", "CAMERA")
        val s3 = repo.startSession("V3", "Route 2", "CAMERA")

        // s1 and s2 within ~11m -> cluster together (HIGH triage)
        repo.recordDetections(s1, listOf(pothole()), 1_000L, 12.9716, 77.5946, 5f, gpsTimestampMs = 1_000L)
        repo.recordDetections(s2, listOf(pothole()), 2_000L, 12.9717, 77.5946, 5f, gpsTimestampMs = 2_000L)
        // s3 ~65m away -> separate cluster
        repo.recordDetections(s3, listOf(pothole()), 3_000L, 12.9722, 77.5946, 5f, gpsTimestampMs = 3_000L)
        // Unlocated detection stays unclustered
        repo.recordDetections(s1, listOf(crack()), 4_000L, null, null, null)

        val clusters = repo.getAllClusters().first()
        assertEquals(2, clusters.size)
        val mainCluster = clusters.first { it.eventCount == 2 }
        val farCluster = clusters.first { it.eventCount == 1 }
        assertEquals(2, mainCluster.distinctSessionCount)
        assertEquals("HIGH", mainCluster.triageLevel)

        val s1Clustered = repo.getEventsForSession(s1).first().first { it.locationSource == "GPS" }
        val s1Unlocated = repo.getEventsForSession(s1).first().first { it.locationSource == "UNLOCATED" }
        assertEquals(2, s1Clustered.observationCount)
        assertNull(s1Unlocated.clusterId)

        // Merge farCluster into mainCluster -> 3 events across 3 sessions
        val merged = repo.mergeHazardClusters(mainCluster.clusterId, listOf(farCluster.clusterId))!!
        assertEquals(3, merged.eventCount)
        assertEquals(3, merged.distinctSessionCount)
        assertEquals(1, db.hazardClusterDao().getAllClustersOnce().size)

        // Split s3 event out -> 2 clusters again
        val s3EventId = repo.getEventsForSession(s3).first().single().eventId
        val newClusterId = repo.splitHazardCluster(merged.clusterId, listOf(s3EventId))!!
        assertNotEquals(merged.clusterId, newClusterId)
        assertEquals(2, db.hazardClusterDao().getAllClustersOnce().size)
        assertNotNull(repo.getClusterById(newClusterId))

        // Deleting s3 cascades detection_events and reconciles empty split cluster
        repo.deleteSession(s3)
        assertNull(repo.getClusterById(newClusterId))
        assertEquals(1, db.hazardClusterDao().getAllClustersOnce().size)
        assertTrue(repo.getEventsForSession(s3).first().isEmpty())
    }
}
